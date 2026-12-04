#include "inference.h"

#include <fstream>
#include <iostream>
#include <sys/resource.h>

int main(int argc, char **argv) {
    if (argc < 4 || argc > 6) return 2;
    const std::string mode = argv[2];
    if (mode != "mmap" && mode != "none") return 2;
    const std::string extra = argv[3];
    if (extra != "repack" && extra != "plain") return 2;
    const int cap = argc >= 5 && std::string(argv[4]) == "large-context" ? 2048 : 128;
    const std::string cache = argc == 6 ? argv[5] : "";
    std::ofstream token_trace;
    if (const auto *path = std::getenv("JP_PROBE_TOKEN_TRACE")) {
        token_trace.open(path, std::ios::binary | std::ios::trunc);
        if (!token_trace) return 2;
    }
    llama_log_set([](ggml_log_level, const char *text, void *) {
        LoadStages::observe(text);
        observe_cpu_context(text);
        if (std::strstr(text, "model buffer size") || std::strstr(text, "KV buffer size") ||
            std::strstr(text, "compute buffer size")) std::cerr << text;
    }, nullptr);
    llama_backend_init();
    int status = 0;
    try {
        Inference engine;
        const auto load = engine.load(argv[1], true, nullptr, 4,
            mode == "mmap" ? LLAMA_LOAD_MODE_MMAP : LLAMA_LOAD_MODE_NONE, extra == "repack", cache,
            std::getenv("JP_PROBE_CACHE_OVERLAP") != nullptr);
        const auto &stages = engine.load_profile();
        std::cout << "load\t" << stages.load_mode << '\t' << extra << '\t' << load << '\t'
                  << stages.metadata_ms << '\t' << stages.map_setup_ms << '\t' << stages.weights_ms
                  << '\t' << stages.mapped_mib << '\t' << stages.repacked_mib << '\t' << stages.cache_status
                  << '\t' << stages.cache_bytes << '\t' << stages.cache_read_ms << '\t' << stages.cache_write_ms << '\n';
        for (int run = 1; run <= 2; ++run) {
            std::vector<llama_token> tokens;
            const auto stats = engine.translate(
                "Translate the following text into English. Note that you should only output the translated result"
                " without any additional explanation:\n\nすみません、駅はどこですか？",
                4, [](const char *, int) {}, cap, {}, Inference::Sampling::Greedy,
                LLAMA_DEFAULT_SEED, {4, 256, true, false, true}, false, &tokens);
            std::cout << "request\t" << run << '\t' << stats.context_ms << '\t' << stats.first_token_ms
                      << '\t' << stats.prefill_tokens << '\t' << stats.prefill_ms << '\t' << stats.decode_tokens
                      << '\t' << stats.decode_ms << '\t' << stats.decode_per_second << '\t' << stats.prefill_per_second
                      << '\t' << XXH3_64bits(tokens.data(), tokens.size() * sizeof(llama_token)) << '\n';
            if (token_trace.is_open()) {
                for (auto token : tokens) token_trace << token << '\t';
                token_trace << '\n';
                if (!token_trace) status = 1;
            }
            if (stats.hit_limit || stats.decode_tokens == 0) status = 1;
        }
        rusage usage{};
        if (getrusage(RUSAGE_SELF, &usage) == 0) {
            std::cout << "max_rss\t" << usage.ru_maxrss << '\t' << engine.cpu_settings() << '\n';
        }
    } catch (const std::exception &) {
        std::cerr << "Load probe failed.\n";
        status = 1;
    }
    llama_backend_free();
    return status;
}
