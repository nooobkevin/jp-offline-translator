#include "inference.h"

#include <iostream>

int main(int argc, char **argv) {
    if (argc < 3) return 2;
    llama_log_set([](ggml_log_level level, const char *text, void *) {
        if (level == GGML_LOG_LEVEL_WARN || level == GGML_LOG_LEVEL_ERROR) std::cerr << text;
    }, nullptr);
    llama_backend_init();
    int status = 0;
    try {
        Inference engine;
        engine.load(argv[1], true);
        for (int index = 2; index < argc; ++index) {
            std::string output;
            const auto stats = engine.translate(argv[index], 4,
                [&](const char *bytes, int size) { output.append(bytes, size); });
            std::cout << output << '\0';
            std::cerr << "case " << index - 1 << ": load_ms=" << stats.load_ms
                      << " prefill_tps=" << stats.prefill_per_second
                      << " decode_tps=" << stats.decode_per_second
                      << " hit_limit=" << stats.hit_limit << '\n';
            if (output.empty() || stats.hit_limit) status = 1;
        }
    } catch (const std::exception &error) {
        std::cerr << error.what() << '\n';
        status = 1;
    }
    llama_backend_free();
    return status;
}
