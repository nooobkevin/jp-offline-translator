#include "inference.h"

#include <cstdlib>
#include <iostream>

int main(int argc, char **argv) {
    if (argc != 4) return 2;
    llama_log_set([](ggml_log_level, const char *text, void *) { observe_cpu_context(text); }, nullptr);
    llama_backend_init();
    try {
        const auto sampling = std::string(argv[2]) == "card" ? Inference::Sampling::Card : Inference::Sampling::Greedy;
        const auto seed = std::stoul(argv[3]);
        const auto setting = [](const char *key, int fallback) {
            const auto value = std::getenv(key);
            return value ? std::stoi(value) : fallback;
        };
        const auto threads = std::clamp(setting("JP_CPU_THREADS", 4), 1, 8);
        const CpuTuning tuning{setting("JP_CPU_BATCH_THREADS", 4), setting("JP_CPU_MICROBATCH", 256),
            setting("JP_CPU_RESIDENT_POOL", 1) != 0, false, setting("JP_CPU_FLASH_AUTO", 1) != 0};
        Inference engine;
        const auto *cache = std::getenv("JP_REGRESSION_REPACK_CACHE");
        std::cout << engine.load(argv[1], true, nullptr, threads, LLAMA_LOAD_MODE_AUTO, true, cache ? cache : "")
                  << '\0' << std::flush;
        for (std::string operation, prefix, body, cap; std::getline(std::cin, operation, '\0') &&
             std::getline(std::cin, prefix, '\0') &&
             std::getline(std::cin, body, '\0') && std::getline(std::cin, cap, '\0');) {
            if (operation == "fit") {
                std::cout << engine.prompt_fits(body, prefix, std::stoi(cap)) << '\0' << std::flush;
                continue;
            }
            if (operation != "translate") return 2;
            std::string output;
            const auto stats = engine.translate(body, threads,
                [&](const char *bytes, int size) { output.append(bytes, size); },
                std::stoi(cap), prefix, sampling, seed, tuning);
            std::cout << stats.prefill_tokens << '\t' << stats.decode_tokens << '\t' << stats.reused_tokens
                      << '\t' << stats.hit_limit << '\0' << output << '\0' << std::flush;
        }
    } catch (const std::exception &) {
        std::cerr << "Native regression inference failed.\n";
        return 1;
    }
    llama_backend_free();
}
