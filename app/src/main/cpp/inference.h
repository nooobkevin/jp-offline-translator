#pragma once

#include "llama.h"
#include "cpu-tuning.h"
#include "load-stages.h"
#include "repack-cache.h"

#include <algorithm>
#include <atomic>
#include <chrono>
#include <memory>
#include <stdexcept>
#include <string>
#include <thread>
#include <utility>
#include <vector>

class Inference {
    using Clock = std::chrono::steady_clock;
    using Context = std::unique_ptr<llama_context, decltype(&llama_free)>;
    using Pool = std::unique_ptr<ggml_threadpool, decltype(&ggml_threadpool_free)>;
    static constexpr int base_context_size = 2048;
    static constexpr int max_context_size = 2048;
    static constexpr int max_generation = 1024;
    std::unique_ptr<llama_model, decltype(&llama_model_free)> model{nullptr, llama_model_free};
    Pool pool{nullptr, ggml_threadpool_free};
    Context context{nullptr, llama_free};
    Context line_context{nullptr, llama_free};
    std::string prepared_prefix;
    size_t prepared_tokens = 0;
    double prepared_ms = 0;
    int line_ubatch = 0;
    int line_requested_ubatch = 0;
    int line_width = 0;
    int line_flash = -1;
    bool line_requested_flash_auto = false;
    std::string pool_affinity;
    std::string cpu_report;
    std::string line_cpu_report;
    int pool_threads = 0;
    unsigned microbatch = 0;
    int requested_microbatch = 0;
    bool requested_flash_auto = true;
    int flash_used = -1;
    bool kv_q8_used = false;
    bool gpu = false;
    bool extra_cpu_buffers_used = true;
    std::string cached_prefix;
    std::vector<llama_token> prefix_tokens;
    bool prefix_ready = false;
    std::vector<llama_token> previous_input;
    std::vector<llama_token> previous_output;
    std::string path;
    double load_ms = 0;
    LoadStages load_stages;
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

    static std::vector<llama_token> user_tokens(const llama_vocab *vocab, const std::string &prefix) {
        auto tokens = tokenize(vocab, "<｜hy_begin▁of▁sentence｜><｜hy_User｜>", true);
        if (!prefix.empty()) {
            const auto instruction = tokenize(vocab, prefix, false);
            tokens.insert(tokens.end(), instruction.begin(), instruction.end());
        }
        return tokens;
    }

    static std::vector<llama_token> assistant_input(const llama_vocab *vocab, const std::string &prompt) {
        auto tokens = tokenize(vocab, prompt, false);
        const auto suffix = tokenize(vocab, "<｜hy_Assistant｜>", true);
        tokens.insert(tokens.end(), suffix.begin(), suffix.end());
        return tokens;
    }

    void check_cancelled() const {
        if (cancelled.load()) throw std::runtime_error("Cancelled.");
    }

    Context make_context(int size, int threads, int batch_threads, int ubatch, bool enable_auto) {
        auto params = llama_context_default_params();
        params.n_ctx = size;
        params.n_batch = size;
        params.n_ubatch = ubatch;
        params.n_threads = threads;
        params.n_threads_batch = batch_threads;
        params.flash_attn_type = enable_auto ? LLAMA_FLASH_ATTN_TYPE_AUTO : LLAMA_FLASH_ATTN_TYPE_DISABLED;
        if (enable_auto) {
            params.type_k = GGML_TYPE_Q8_0;
            params.type_v = GGML_TYPE_Q8_0;
        }
        params.abort_callback = [](void *instance) { return static_cast<Inference *>(instance)->cancelled.load(); };
        params.abort_callback_data = this;
        const auto start = Clock::now();
        flash_attention_observed = -1;
        bool used_q8 = enable_auto;
        Context context(llama_init_from_model(model.get(), params), llama_free);
        if (!context && enable_auto) {
            params.type_k = GGML_TYPE_F16;
            params.type_v = GGML_TYPE_F16;
            used_q8 = false;
            flash_attention_observed = -1;
            context.reset(llama_init_from_model(model.get(), params));
        }
        if (!context) throw std::runtime_error("Could not allocate the translation context.");
        context_ms = elapsed(start);
        flash_used = enable_auto ? flash_attention_observed : 0;
        kv_q8_used = used_q8;
        microbatch = llama_n_ubatch(context.get());
        return context;
    }

    double context_ms = 0;

    double setup_lines(int threads, CpuTuning tuning, int batch_threads, const CpuAffinity &affinity, int width) {
        check_cancelled();
        if (!model || gpu) throw std::runtime_error("Parallel lines require a loaded CPU model.");
        const auto start = Clock::now();
        const auto ubatch = std::clamp(tuning.microbatch, 128, 512);
        const bool rebuild = !line_context || line_requested_ubatch != ubatch ||
            line_requested_flash_auto != tuning.flash_auto || line_width != width;
        if (rebuild) {
            prepared_tokens = 0;
            line_context.reset();
            auto params = llama_context_default_params();
            params.n_ctx = max_context_size;
            params.n_batch = max_context_size;
            params.n_ubatch = ubatch;
            params.n_seq_max = width;
            params.kv_unified = true;
            params.n_threads = threads;
            params.n_threads_batch = batch_threads;
            params.flash_attn_type = tuning.flash_auto ? LLAMA_FLASH_ATTN_TYPE_AUTO : LLAMA_FLASH_ATTN_TYPE_DISABLED;
            params.abort_callback = [](void *instance) { return static_cast<Inference *>(instance)->cancelled.load(); };
            params.abort_callback_data = this;
            flash_attention_observed = -1;
            line_context.reset(llama_init_from_model(model.get(), params));
            if (!line_context && (tuning.flash_auto || ubatch != 256)) {
                check_cancelled();
                params.flash_attn_type = LLAMA_FLASH_ATTN_TYPE_DISABLED;
                params.n_ubatch = 256;
                line_context.reset(llama_init_from_model(model.get(), params));
            }
            if (!line_context) throw std::runtime_error("Could not allocate the parallel translation context.");
            line_requested_ubatch = ubatch;
            line_requested_flash_auto = tuning.flash_auto;
            line_ubatch = llama_n_ubatch(line_context.get());
            line_width = width;
            line_flash = params.flash_attn_type == LLAMA_FLASH_ATTN_TYPE_AUTO ? flash_attention_observed : 0;
        }
        llama_set_n_threads(line_context.get(), threads, batch_threads);
        line_cpu_report = "decode_threads=" + std::to_string(threads) +
            " prefill_threads=" + std::to_string(batch_threads) +
            " ubatch=" + std::to_string(line_ubatch) +
            " pool=default affinity=" + (affinity.applied.empty() ? "system" : affinity.applied) +
            " flash=" + (line_flash < 0 ? "unreported" : line_flash ? "on" : "off") +
            " mmap=requested kv=f16 n_ctx=" + std::to_string(llama_n_ctx(line_context.get()));
        return rebuild ? elapsed(start) : 0;
    }

    using Batch = std::unique_ptr<llama_batch_ext, decltype(&llama_batch_ext_free)>;

    static int add_line_token(llama_batch_ext *batch, int sequence, llama_pos position, llama_token token, bool logits) {
        const auto index = llama_batch_ext_add_token(batch, sequence, token);
        if (index < 0 || !llama_batch_ext_set_pos(batch, index, &position) ||
            !llama_batch_ext_set_output_logits(batch, index, logits)) {
            throw std::runtime_error("Could not prepare parallel translation batch.");
        }
        return index;
    }

    double eval_lines(llama_batch_ext *batch) {
        const auto start = Clock::now();
        const auto result = llama_process(line_context.get(), LLAMA_PROCESS_TYPE_DECODE, batch);
        check_cancelled();
        if (result != 0) throw std::runtime_error("Parallel translation evaluation failed.");
        return elapsed(start);
    }

    double eval_line_prefix(const std::vector<llama_token> &tokens) {
        Batch batch(llama_batch_ext_init(line_context.get()), llama_batch_ext_free);
        for (size_t index = 0; index < tokens.size(); ++index) {
            add_line_token(batch.get(), 0, index, tokens[index], false);
        }
        return eval_lines(batch.get());
    }

public:
    static constexpr int max_line_sequences = 32;
    enum class Sampling { Automatic, Greedy, Card };
    enum class WarmMode { Default, NoPrefix, Draft };
    using LogitObserver = void (*)(void *, size_t, llama_sampler *, const float *, int);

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
        double context_ms;
        double first_token_ms;
        double sampling_ms;
        double gpu_prefill_wait_ms;
        double gpu_decode_wait_ms;
        std::vector<double> decode_samples;
        int draft_proposed;
        int draft_accepted;
    };

    struct LineResult {
        std::string text;
        std::vector<llama_token> tokens;
        size_t prompt_tokens = 0;
        bool hit_limit = false;
        llama_token stop = LLAMA_TOKEN_NULL;
    };

    struct LineStats {
        std::vector<LineResult> results;
        size_t prefill_tokens = 0;
        size_t copied_tokens = 0;
        double prefill_ms = 0;
        double decode_ms = 0;
        double setup_ms = 0;
        double first_ms = -1;
        double sampling_ms = 0;
        double prepared_ms = 0;
        std::vector<double> steps;
    };

    void release_lines() {
        prepared_tokens = 0;
        line_context.reset();
    }

    void prepare_line_prefix(const std::string &prefix, int threads, CpuTuning tuning, int width) {
        if (width < 1 || width > max_line_sequences) throw std::runtime_error("Invalid parallel translation size.");
        prepared_tokens = 0;
        const auto batch_threads = tuning.batch_threads == 0 ? threads : std::clamp(tuning.batch_threads, 1, 8);
        const CpuAffinity affinity(tuning.big_cores, std::max(threads, batch_threads));
        setup_lines(threads, tuning, batch_threads, affinity, width);
        const auto tokens = user_tokens(llama_model_get_vocab(model.get()), prefix);
        if (tokens.size() >= max_context_size) throw std::runtime_error("Parallel prefix is too long.");
        llama_memory_clear(llama_get_memory(line_context.get()), false);
        prepared_ms = eval_line_prefix(tokens);
        prepared_prefix = prefix;
        prepared_tokens = tokens.size();
    }

    LineStats translate_lines(const std::vector<std::string> &bodies, const std::string &prefix,
                              const std::vector<int> &caps, int threads, CpuTuning tuning, bool copy_prefix,
                              LogitObserver observe = nullptr, void *observer_data = nullptr, int width = 8) {
        if (width < 1 || width > max_line_sequences || bodies.empty() ||
            bodies.size() > static_cast<size_t>(width) || bodies.size() != caps.size()) {
            throw std::runtime_error("Invalid parallel translation size.");
        }
        const auto started = Clock::now();
        const auto batch_threads = tuning.batch_threads == 0 ? threads : std::clamp(tuning.batch_threads, 1, 8);
        const CpuAffinity affinity(tuning.big_cores, std::max(threads, batch_threads));
        LineStats stats;
        stats.setup_ms = setup_lines(threads, tuning, batch_threads, affinity, width);
        const auto *vocab = llama_model_get_vocab(model.get());
        const auto shared = user_tokens(vocab, prefix);
        const auto memory = llama_get_memory(line_context.get());
        const size_t sequences = bodies.size();
        const bool prepared = std::exchange(prepared_tokens, 0) == shared.size() && prepared_prefix == prefix && copy_prefix;
        if (!prepared) llama_memory_clear(memory, false);
        using Sampler = std::unique_ptr<llama_sampler, decltype(&llama_sampler_free)>;
        std::vector<Sampler> samplers;
        std::vector<std::vector<llama_token>> inputs;
        size_t needed = copy_prefix ? shared.size() : 0;
        for (size_t seq = 0; seq < sequences; ++seq) {
            auto input = shared;
            const auto body = assistant_input(vocab, bodies[seq]);
            needed += (copy_prefix ? 0 : shared.size()) + body.size() + std::clamp(caps[seq], 1, max_generation);
            input.insert(input.end(), body.begin(), body.end());
            samplers.emplace_back(llama_sampler_chain_init(llama_sampler_chain_default_params()), llama_sampler_free);
            auto *sampler = samplers.back().get();
            llama_sampler_chain_add(sampler, llama_sampler_init_penalties(llama_vocab_n_tokens(vocab), 64, 1.05f, 0, 0));
            llama_sampler_chain_add(sampler, llama_sampler_init_greedy());
            for (auto token : input) llama_sampler_accept(sampler, token);
            inputs.push_back(std::move(input));
        }
        if (needed > llama_n_ctx(line_context.get())) throw std::runtime_error("Parallel translation batch is too long.");
        if (copy_prefix) {
            stats.prepared_ms = prepared ? prepared_ms : 0;
            stats.prefill_ms = prepared ? prepared_ms : eval_line_prefix(shared);
            stats.prefill_tokens = shared.size();
            stats.copied_tokens = shared.size() * (sequences - 1);
            for (size_t seq = 1; seq < sequences; ++seq) llama_memory_seq_cp(memory, 0, seq, 0, shared.size());
        }
        Batch batch(llama_batch_ext_init(line_context.get()), llama_batch_ext_free);
        std::vector<int> logits(sequences, -1);
        const size_t reuse = copy_prefix ? shared.size() : 0;
        for (size_t seq = 0; seq < sequences; ++seq) {
            const auto &input = inputs[seq];
            stats.prefill_tokens += input.size() - reuse;
            for (size_t pos = reuse; pos < input.size(); ++pos) {
                const bool last = pos + 1 == input.size();
                const auto index = add_line_token(batch.get(), seq, pos, input[pos], last);
                if (last) logits[seq] = index;
            }
        }
        stats.prefill_ms += eval_lines(batch.get());
        stats.results.resize(sequences);
        for (size_t seq = 0; seq < sequences; ++seq) stats.results[seq].prompt_tokens = inputs[seq].size();
        std::vector<char> piece(256);
        for (;;) {
            check_cancelled();
            llama_batch_ext_clear(batch.get());
            bool pending = false;
            for (size_t seq = 0; seq < sequences; ++seq) {
                if (logits[seq] < 0) continue;
                const auto sample_start = Clock::now();
                if (observe) observe(observer_data, seq, samplers[seq].get(),
                    llama_get_logits_ith(line_context.get(), logits[seq]), llama_vocab_n_tokens(vocab));
                const auto token = llama_sampler_sample(samplers[seq].get(), line_context.get(), logits[seq]);
                stats.sampling_ms += elapsed(sample_start);
                logits[seq] = -1;
                auto &line = stats.results[seq];
                if (llama_vocab_is_eog(vocab, token)) {
                    line.stop = token;
                    continue;
                }
                const auto position = inputs[seq].size() + line.tokens.size();
                line.tokens.push_back(token);
                int size = llama_token_to_piece(vocab, token, piece.data(), piece.size(), 0, false);
                if (size < 0) {
                    piece.resize(-size);
                    size = llama_token_to_piece(vocab, token, piece.data(), piece.size(), 0, false);
                }
                if (size > 0) {
                    if (stats.first_ms < 0) stats.first_ms = elapsed(started);
                    line.text.append(piece.data(), size);
                }
                line.hit_limit = line.tokens.size() == static_cast<size_t>(std::clamp(caps[seq], 1, max_generation));
                if (!line.hit_limit) {
                    logits[seq] = add_line_token(batch.get(), seq, position, token, true);
                    pending = true;
                }
            }
            if (!pending) break;
            const auto step = eval_lines(batch.get());
            stats.decode_ms += step;
            stats.steps.push_back(step);
        }
        return stats;
    }

    void cancel() { cancelled.store(true); }
    void reset_cancel() { cancelled.store(false); }
    const std::string &cpu_settings(bool parallel = false) const { return parallel ? line_cpu_report : cpu_report; }
    const LoadStages &load_profile() const { return load_stages; }
    double model_load_ms() const { return load_ms; }
    const char *cpu_extra_buffers() const { return gpu ? "n/a" : extra_cpu_buffers_used ? "on" : "off"; }

    bool prompt_fits(const std::string &prompt, const std::string &prefix, int cap) const {
        check_cancelled();
        if (!model) throw std::runtime_error("No model is loaded.");
        const auto *vocab = llama_model_get_vocab(model.get());
        return user_tokens(vocab, prefix).size() + assistant_input(vocab, prompt).size() +
            std::clamp(cap, 64, max_generation) <= max_context_size;
    }

    double load(const std::string &new_path, bool reload, ggml_backend_dev_t device = nullptr, int threads = 4,
                llama_load_mode load_mode = LLAMA_LOAD_MODE_AUTO, bool extra_cpu_buffers = true,
                const std::string &cache_directory = {}, bool overlap_cache_verify = false) {
        check_cancelled();
        if (model && path == new_path && !reload) return load_ms;
        release_lines();
        line_cpu_report.clear();
        context.reset();
        pool.reset();
        context_ms = 0;
        cached_prefix.clear();
        prefix_tokens.clear();
        prefix_ready = false;
        previous_input.clear();
        previous_output.clear();
        model.reset();
        const auto start = Clock::now();
        auto params = llama_model_default_params();
        ggml_backend_dev_t devices[] = {device, nullptr};
        params.devices = devices;
        params.n_gpu_layers = device ? -1 : 0;
        params.load_mode = load_mode;
        params.use_extra_bufts = extra_cpu_buffers;
        params.progress_callback = [](float, void *instance) {
            auto &engine = *static_cast<Inference *>(instance);
            engine.load_stages.weight_progress();
            return !engine.cancelled.load();
        };
        params.progress_callback_user_data = this;
        RepackCache cache(!device && extra_cpu_buffers && load_mode != LLAMA_LOAD_MODE_NONE ?
            cache_directory : std::string{}, new_path, overlap_cache_verify);
        {
            LoadStages::Measure measure(load_stages);
            model.reset(llama_model_load_from_file(new_path.c_str(), params));
        }
        if (!cache.finish(model && !cancelled.load())) {
            model.reset();
            throw std::runtime_error("The GGUF changed during loading. Retry with a stable file.");
        }
        load_stages.cache_status = cache.status();
        load_stages.cache_bytes = cache.file_bytes();
        load_stages.cache_read_ms = cache.read_time();
        load_stages.cache_write_ms = cache.write_time();
        const auto model_ms = elapsed(start);
        try {
            check_cancelled();
            if (!model) throw std::runtime_error("Could not load GGUF. Check the file and available memory.");
            gpu = device != nullptr;
            extra_cpu_buffers_used = extra_cpu_buffers;
            if (gpu) context = make_context(base_context_size, threads, threads, 128, true);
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
                    Sampling sampling = Sampling::Automatic, uint32_t seed = LLAMA_DEFAULT_SEED,
                    CpuTuning tuning = {}, bool detailed = false, std::vector<llama_token> *trace_tokens = nullptr,
                    WarmMode warm_mode = WarmMode::Default, llama_token *trace_stop = nullptr,
                    LogitObserver observe = nullptr, void *observer_data = nullptr) {
        const auto started = Clock::now();
        check_cancelled();
        if (!model) throw std::runtime_error("No model is loaded.");
        const auto *vocab = llama_model_get_vocab(model.get());
        const bool same_prefix = cached_prefix == shared_prefix && !prefix_tokens.empty();
        if (!same_prefix) {
            prefix_ready = false;
            cached_prefix = shared_prefix;
            prefix_tokens = user_tokens(vocab, shared_prefix);
        }
        auto input = prefix_tokens;
        const auto text = assistant_input(vocab, prompt);
        input.insert(input.end(), text.begin(), text.end());

        const int requested_budget = std::clamp(max_output, 1, max_generation);
        const int needed = static_cast<int>(input.size()) + std::max(requested_budget, 64);
        const int active_size = context ? static_cast<int>(llama_n_ctx(context.get())) : base_context_size;
        const int size = needed > base_context_size ? max_context_size : active_size;
        const int capacity = size - static_cast<int>(input.size());
        if (capacity < 64) throw std::runtime_error("Translation prompt is too long.");
        const int budget = std::min(requested_budget, capacity);

        if (gpu) tuning = {threads, 128, false, false, true};
        const auto batch_threads = tuning.batch_threads == 0 ? threads : std::clamp(tuning.batch_threads, 1, 8);
        const auto worker_count = std::max(threads, batch_threads);
        const auto ubatch = std::clamp(tuning.microbatch, 128, 512);
        const CpuAffinity affinity(tuning.big_cores, worker_count);
        const bool replace_pool = pool && (!tuning.resident_pool || pool_threads != worker_count || affinity.applied != pool_affinity);
        const bool rebuild = !context || size > active_size || replace_pool ||
            (!gpu && (requested_flash_auto != tuning.flash_auto || requested_microbatch != ubatch));
        if (rebuild) {
            context.reset();
            if (replace_pool) pool.reset();
            prefix_ready = false;
            previous_input.clear();
            previous_output.clear();
            try {
                context = make_context(size, threads, batch_threads, ubatch, tuning.flash_auto);
            } catch (const std::runtime_error &) {
                check_cancelled();
                if (gpu || (!tuning.flash_auto && ubatch == 256)) throw;
                context = make_context(size, threads, batch_threads, 256, false);
            }
            requested_flash_auto = tuning.flash_auto;
            requested_microbatch = ubatch;
        }
        if (tuning.resident_pool && !pool) {
            auto params = ggml_threadpool_params_default(worker_count);
            params.poll = 50;
            pool_affinity = affinity.applied;
            pool.reset(ggml_threadpool_new(&params));
            pool_threads = worker_count;
        }
        if (pool) llama_attach_threadpool(context.get(), pool.get(), nullptr);
        llama_set_n_threads(context.get(), threads, batch_threads);
        cpu_report = "decode_threads=" + std::to_string(threads) +
            " prefill_threads=" + std::to_string(batch_threads) +
            " ubatch=" + std::to_string(microbatch) +
            " pool=" + (pool ? "resident" : "default") +
            " affinity=" + (affinity.applied.empty() ? "system" : affinity.applied) +
            " flash=" + (flash_used < 0 ? "unreported" : flash_used ? "on" : "off") +
            " mmap=requested kv=" + (kv_q8_used ? "q8_0" : "f16") + " n_ctx=" + std::to_string(llama_n_ctx(context.get()));
        const auto memory = llama_get_memory(context.get());
        const auto reuse = warm_mode != WarmMode::NoPrefix && prefix_ready && !shared_prefix.empty() &&
            llama_memory_seq_rm(memory, 0, prefix_tokens.size(), -1) ? prefix_tokens.size() : 0;
        prefix_ready = false;
        if (reuse == 0) llama_memory_clear(memory, false);

        std::unique_ptr<llama_sampler, decltype(&llama_sampler_free)> sampler(
            llama_sampler_chain_init(llama_sampler_chain_default_params()), llama_sampler_free);
        llama_sampler_chain_add(sampler.get(), llama_sampler_init_penalties(llama_vocab_n_tokens(vocab), 64, 1.05f, 0, 0));
        const bool stochastic = sampling == Sampling::Card || (sampling == Sampling::Automatic && shared_prefix.empty());
        const bool drafting = !gpu && !stochastic && warm_mode == WarmMode::Draft && !shared_prefix.empty();
        if (!drafting) {
            previous_input.clear();
            previous_output.clear();
        }
        if (stochastic) {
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
        const auto prefill_submit = detailed && gpu ? Clock::now() : prefill_start;
        if (detailed && gpu && prefill_result == 0) llama_synchronize(context.get());
        const double prefill_ms = elapsed(prefill_start);
        const double gpu_prefill_wait_ms = detailed && gpu ? elapsed(prefill_submit) : 0;
        check_cancelled();
        if (prefill_result != 0) throw std::runtime_error("Prompt prefill failed.");

        int decoded = 0;
        double decode_ms = 0;
        double first_token_ms = -1;
        double sampling_ms = 0;
        double gpu_decode_wait_ms = 0;
        std::vector<double> decode_samples;
        if (detailed) decode_samples.reserve(budget);
        std::vector<char> piece(256);
        std::vector<llama_token> generated;
        const bool repeat = drafting && previous_input == input;
        bool matching = repeat;
        int proposed = 0;
        int accepted = 0;
        auto sample = [&](int index) {
            const auto sampling_start = detailed ? Clock::now() : started;
            if (observe) observe(observer_data, 0, sampler.get(), llama_get_logits_ith(context.get(), index),
                llama_vocab_n_tokens(vocab));
            const auto token = llama_sampler_sample(sampler.get(), context.get(), index);
            if (detailed) sampling_ms += elapsed(sampling_start);
            return token;
        };
        auto publish = [&](llama_token token) {
            if (drafting) {
                matching = matching && generated.size() < previous_output.size() &&
                    previous_output[generated.size()] == token;
                generated.push_back(token);
            }
            if (trace_tokens) trace_tokens->push_back(token);
            int size = llama_token_to_piece(vocab, token, piece.data(), piece.size(), 0, false);
            if (size < 0) {
                piece.resize(-size);
                size = llama_token_to_piece(vocab, token, piece.data(), piece.size(), 0, false);
            }
            if (size > 0) {
                if (first_token_ms < 0) first_token_ms = elapsed(started);
                emit(piece.data(), size);
            }
        };
        const auto draft_eog = [&](llama_token token) {
            return token == llama_vocab_eos(vocab) || llama_vocab_is_eog(vocab, token);
        };
        llama_token pending = LLAMA_TOKEN_NULL;
        bool stopped = false;
        while (decoded < budget && !stopped) {
            check_cancelled();
            const auto token = pending == LLAMA_TOKEN_NULL ? sample(-1) : std::exchange(pending, LLAMA_TOKEN_NULL);
            if (llama_vocab_is_eog(vocab, token) || (drafting && token == llama_vocab_eos(vocab))) {
                if (trace_stop) *trace_stop = token;
                break;
            }
            publish(token);
            const auto position = input.size() + decoded;
            auto draft = input.end();
            auto draft_end = input.end();
            if (drafting && budget - decoded > 2) {
                if (matching && generated.size() < previous_output.size()) {
                    draft = previous_output.begin() + generated.size();
                    draft_end = previous_output.end();
                } else if (generated.size() >= 2) {
                    const auto previous = generated[generated.size() - 2];
                    for (auto cursor = input.begin() + reuse; cursor + 2 < input.end(); ++cursor) {
                        if (*cursor == previous && cursor[1] == token) {
                            draft = cursor + 2;
                            draft_end = input.end() - 1;
                            break;
                        }
                    }
                }
            }
            const int proposed_count = std::min({static_cast<int>(draft_end - draft), 8, budget - decoded - 1});
            const int count = std::find_if(draft, draft + proposed_count, draft_eog) - draft;
            llama_batch_ext_clear(batch.get());
            add_token(token, position, true);
            for (int index = 0; index < count; ++index) {
                add_token(draft[index], position + index + 1, true);
            }
            const auto decode_start = Clock::now();
            const int result = llama_process(context.get(), LLAMA_PROCESS_TYPE_DECODE, batch.get());
            const auto decode_submit = detailed && gpu ? Clock::now() : decode_start;
            if (detailed && gpu && result == 0) llama_synchronize(context.get());
            const double step_ms = elapsed(decode_start);
            decode_ms += step_ms;
            if (detailed && gpu) gpu_decode_wait_ms += elapsed(decode_submit);
            check_cancelled();
            if (result != 0) throw std::runtime_error("Token decoding failed.");
            if (detailed) decode_samples.push_back(step_ms);
            ++decoded;
            proposed += count;
            for (int index = 0; index < count; ++index) {
                check_cancelled();
                const auto verified = sample(index);
                const bool end = draft_eog(verified);
                if (end || verified != draft[index]) {
                    if (!llama_memory_seq_rm(memory, 0, position + index + 1, -1)) {
                        throw std::runtime_error("Could not discard unverified translation tokens.");
                    }
                    if (end) {
                        if (trace_stop) *trace_stop = verified;
                        stopped = true;
                    } else {
                        pending = verified;
                    }
                    break;
                }
                publish(verified);
                ++decoded;
                ++accepted;
            }
            if (gpu && (decoded & 7) == 0) std::this_thread::sleep_for(std::chrono::milliseconds(1));
        }
        if (drafting) {
            previous_input = std::move(input);
            previous_output = std::move(generated);
        }
        prefix_ready = true;
        const auto prefilled = text.size() + prefix_tokens.size() - reuse;
        const auto setup_ms = std::exchange(context_ms, 0.0);
        return {load_ms, prefilled && prefill_ms > 0 ? prefilled * 1000.0 / prefill_ms : 0.0,
                decoded && decode_ms > 0 ? decoded * 1000.0 / decode_ms : 0.0, decoded == budget,
                prefilled, decoded, prefill_ms, decode_ms, reuse, setup_ms, first_token_ms,
                sampling_ms, gpu_prefill_wait_ms, gpu_decode_wait_ms, std::move(decode_samples), proposed, accepted};
    }
};
