#include "inference.h"

#include <iostream>

int main(int argc, char **argv) {
    if (argc != 4) return 2;
    llama_log_set([](ggml_log_level, const char *, void *) {}, nullptr);
    llama_backend_init();
    try {
        const auto sampling = std::string(argv[2]) == "card" ? Inference::Sampling::Card : Inference::Sampling::Greedy;
        const auto seed = std::stoul(argv[3]);
        Inference engine;
        std::cout << engine.load(argv[1], true) << '\0' << std::flush;
        for (std::string prefix, body, cap; std::getline(std::cin, prefix, '\0') &&
             std::getline(std::cin, body, '\0') && std::getline(std::cin, cap, '\0');) {
            std::string output;
            const auto stats = engine.translate(body, 4,
                [&](const char *bytes, int size) { output.append(bytes, size); },
                std::stoi(cap), prefix, sampling, seed);
            std::cout << stats.prefill_tokens << '\t' << stats.decode_tokens << '\t' << stats.reused_tokens
                      << '\t' << stats.hit_limit << '\0' << output << '\0' << std::flush;
        }
    } catch (const std::exception &) {
        std::cerr << "Native regression inference failed.\n";
        return 1;
    }
    llama_backend_free();
}
