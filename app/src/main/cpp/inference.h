#pragma once

#include "llama.h"

#include <algorithm>
#include <atomic>
#include <chrono>
#include <memory>
#include <stdexcept>
#include <string>
#include <vector>

class Inference {
    using Clock = std::chrono::steady_clock;
    using Context = std::unique_ptr<llama_context, decltype(&llama_free)>;
    static constexpr int context_size = 2048;
    std::unique_ptr<llama_model, decltype(&llama_model_free)> model{nullptr, llama_model_free};
    Context context{nullptr, llama_free};
    std::string cached_prefix;
    std::vector<llama_token> prefix_tokens;
    bool prefix_ready = false;
    std::string path;
    double load_ms = 0;
    std::atomic<bool> cancelled{false};

    static double elapsed(Clock::time_point start) {
        return std::chrono::duration<double, std::milli>(Clock::now() - start).count();
    }

    static std::vector<llama_token> tokenize(const llama_vocab *vocab, const std::string &text, bool special) {
        const auto size = -llama_tokenize(vocab, text.data(), text.size(), nullptr, 0, false, special);
        if (size <= 0) throw std::runtime_error("Could not tokenize translation prompt.");
        std::vector<llama_token> tokens(size);
        if (llama_tokenize(vocab, text.data(), text.size(), tokens.data(), size, false, special) != size) {
            throw std::runtime_error("Could not tokenize translation prompt.");
        }
        return tokens;
    }

    void check_cancelled() const {
        if (cancelled.load()) throw std::runtime_error("Cancelled.");
    }

    Context make_context(int threads) {
        auto params = llama_context_default_params();
        params.n_ctx = context_size;
        params.n_batch = context_size;
        params.n_ubatch = 256;
        params.n_threads = params.n_threads_batch = threads;
        params.abort_callback = [](void *instance) { return static_cast<Inference *>(instance)->cancelled.load(); };
        params.abort_callback_data = this;
        Context context(llama_init_from_model(model.get(), params), llama_free);
        if (!context) throw std::runtime_error("Could not allocate the translation context.");
        return context;
    }

public:
    enum class Sampling { Automatic, Greedy, Card };

    struct Stats {
        double load_ms;
        double prefill_per_second;
        double decode_per_second;
        bool hit_limit;
        size_t prefill_tokens;
        int decode_tokens;
        double prefill_ms;
        double decode_ms;
        size_t reused_tokens;
    };

    void cancel() { cancelled.store(true); }
    void reset_cancel() { cancelled.store(false); }

    double load(const std::string &new_path, bool reload, ggml_backend_dev_t device = nullptr, int threads = 4) {
        check_cancelled();
        if (model && path == new_path && !reload) return load_ms;
        context.reset();
        cached_prefix.clear();
        prefix_tokens.clear();
        prefix_ready = false;
        model.reset();
        const auto start = Clock::now();
        auto params = llama_model_default_params();
        ggml_backend_dev_t devices[] = {device, nullptr};
        params.devices = devices;
        params.n_gpu_layers = device ? -1 : 0;
        params.progress_callback = [](float, void *instance) {
            return !static_cast<Inference *>(instance)->cancelled.load();
        };
        params.progress_callback_user_data = this;
        model.reset(llama_model_load_from_file(new_path.c_str(), params));
        const auto model_ms = elapsed(start);
        try {
            check_cancelled();
            if (!model) throw std::runtime_error("Could not load GGUF. Check the file and available memory.");
            if (device) context = make_context(threads);
            check_cancelled();
        } catch (...) {
            context.reset();
            model.reset();
            throw;
        }
        path = new_path;
        return load_ms = model_ms;
    }

    template <typename Sink>
    Stats translate(const std::string &prompt, int threads, Sink emit,
                    int max_output = 1024, const std::string &shared_prefix = {},
                    Sampling sampling = Sampling::Automatic, uint32_t seed = LLAMA_DEFAULT_SEED) {
        check_cancelled();
        if (!model) throw std::runtime_error("No model is loaded.");
        const auto *vocab = llama_model_get_vocab(model.get());
        const bool same_prefix = cached_prefix == shared_prefix && !prefix_tokens.empty();
        if (!same_prefix) {
            prefix_ready = false;
            auto tokens = tokenize(vocab, "<｜hy_begin▁of▁sentence｜><｜hy_User｜>", true);
            if (!shared_prefix.empty()) {
                const auto instruction = tokenize(vocab, shared_prefix, false);
                tokens.insert(tokens.end(), instruction.begin(), instruction.end());
            }
            cached_prefix = shared_prefix;
            prefix_tokens = std::move(tokens);
        }
        auto input = prefix_tokens;
        const auto text = tokenize(vocab, prompt, false);
        const auto suffix = tokenize(vocab, "<｜hy_Assistant｜>", true);
        input.insert(input.end(), text.begin(), text.end());
        input.insert(input.end(), suffix.begin(), suffix.end());

        const int capacity = context_size - static_cast<int>(input.size());
        if (capacity < 64) throw std::runtime_error("Translation prompt is too long.");
        const int budget = std::min(std::clamp(max_output, 1, 1024), capacity);

        if (!context) context = make_context(threads);
        llama_set_n_threads(context.get(), threads, threads);
        const auto memory = llama_get_memory(context.get());
        const auto reuse = prefix_ready && !shared_prefix.empty() &&
            llama_memory_seq_rm(memory, 0, prefix_tokens.size(), -1) ? prefix_tokens.size() : 0;
        prefix_ready = false;
        if (reuse == 0) llama_memory_clear(memory, false);

        std::unique_ptr<llama_sampler, decltype(&llama_sampler_free)> sampler(
            llama_sampler_chain_init(llama_sampler_chain_default_params()), llama_sampler_free);
        llama_sampler_chain_add(sampler.get(), llama_sampler_init_penalties(llama_vocab_n_tokens(vocab), 64, 1.05f, 0, 0));
        if (sampling == Sampling::Card || (sampling == Sampling::Automatic && shared_prefix.empty())) {
            llama_sampler_chain_add(sampler.get(), llama_sampler_init_top_k(20));
            llama_sampler_chain_add(sampler.get(), llama_sampler_init_top_p(0.6f, 1));
            llama_sampler_chain_add(sampler.get(), llama_sampler_init_temp(0.7f));
            llama_sampler_chain_add(sampler.get(), llama_sampler_init_dist(seed));
        } else {
            llama_sampler_chain_add(sampler.get(), llama_sampler_init_greedy());
        }
        for (auto token : input) llama_sampler_accept(sampler.get(), token);

        std::unique_ptr<llama_batch_ext, decltype(&llama_batch_ext_free)> batch(
            llama_batch_ext_init(context.get()), llama_batch_ext_free);
        auto add_token = [&](llama_token token, llama_pos position, bool logits) {
            const auto index = llama_batch_ext_add_token(batch.get(), 0, token);
            if (index < 0 ||
                !llama_batch_ext_set_pos(batch.get(), index, &position) ||
                !llama_batch_ext_set_output_logits(batch.get(), index, logits)) {
                throw std::runtime_error("Could not prepare translation batch.");
            }
        };
        for (size_t index = reuse; index < input.size(); ++index) {
            add_token(input[index], index, index + 1 == input.size());
        }
        const auto prefill_start = Clock::now();
        const int prefill_result = llama_process(context.get(), LLAMA_PROCESS_TYPE_DECODE, batch.get());
        const double prefill_ms = elapsed(prefill_start);
        check_cancelled();
        if (prefill_result != 0) throw std::runtime_error("Prompt prefill failed.");

        int decoded = 0;
        double decode_ms = 0;
        std::vector<char> piece(256);
        for (int step = 0; step < budget; ++step) {
            check_cancelled();
            auto token = llama_sampler_sample(sampler.get(), context.get(), -1);
            if (llama_vocab_is_eog(vocab, token)) break;
            int size = llama_token_to_piece(vocab, token, piece.data(), piece.size(), 0, false);
            if (size < 0) {
                piece.resize(-size);
                size = llama_token_to_piece(vocab, token, piece.data(), piece.size(), 0, false);
            }
            if (size > 0) emit(piece.data(), size);
            llama_batch_ext_clear(batch.get());
            add_token(token, input.size() + step, true);
            const auto decode_start = Clock::now();
            const int result = llama_process(context.get(), LLAMA_PROCESS_TYPE_DECODE, batch.get());
            decode_ms += elapsed(decode_start);
            check_cancelled();
            if (result != 0) throw std::runtime_error("Token decoding failed.");
            ++decoded;
        }
        prefix_ready = true;
        const auto prefilled = input.size() - reuse;
        return {load_ms, prefilled && prefill_ms > 0 ? prefilled * 1000.0 / prefill_ms : 0.0,
                decoded && decode_ms > 0 ? decoded * 1000.0 / decode_ms : 0.0, decoded == budget,
                prefilled, decoded, prefill_ms, decode_ms, reuse};
    }
};
