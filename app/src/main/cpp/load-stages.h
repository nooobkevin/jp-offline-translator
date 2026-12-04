#pragma once

#include <chrono>
#include <cstdint>
#include <cstdio>
#include <cstring>

class LoadStages {
    using Clock = std::chrono::steady_clock;
    Clock::time_point started;
    Clock::time_point tensors;
    Clock::time_point first_weight;
    static inline thread_local LoadStages *active = nullptr;

    static double ms(Clock::time_point from, Clock::time_point to) {
        return std::chrono::duration<double, std::milli>(to - from).count();
    }

public:
    double metadata_ms = -1;
    double map_setup_ms = -1;
    double weights_ms = -1;
    double mapped_mib = 0;
    double repacked_mib = 0;
    double cache_read_ms = 0;
    double cache_write_ms = 0;
    uint64_t cache_bytes = 0;
    const char *cache_status = "disabled";
    char load_mode[32] = "unknown";

    struct Measure {
        explicit Measure(LoadStages &stages) {
            stages = {};
            stages.started = Clock::now();
            active = &stages;
        }

        ~Measure() {
            const auto finished = Clock::now();
            if (active->tensors != Clock::time_point{}) {
                active->metadata_ms = ms(active->started, active->tensors);
                if (active->first_weight != Clock::time_point{}) {
                    active->map_setup_ms = ms(active->tensors, active->first_weight);
                    active->weights_ms = ms(active->first_weight, finished);
                }
            }
            active = nullptr;
        }

        Measure(const Measure &) = delete;
        Measure &operator=(const Measure &) = delete;
    };

    void weight_progress() {
        if (first_weight == Clock::time_point{}) first_weight = Clock::now();
    }

    static void observe(const char *text) {
        if (!active) return;
        if (const auto marker = std::strstr(text, "loading model tensors, this can take a while... (load_mode = ")) {
            active->tensors = Clock::now();
            const auto mode = std::strstr(marker, "load_mode = ") + std::strlen("load_mode = ");
            std::sscanf(mode, "%31[^)]", active->load_mode);
        }
        if (!std::strstr(text, "model buffer size =")) return;
        const auto fields = std::strstr(text, ": ");
        char buffer[64];
        double mib;
        if (!fields || std::sscanf(fields + 2, "%63s model buffer size = %lf MiB", buffer, &mib) != 2) return;
        if (std::strstr(buffer, "Mapped")) active->mapped_mib += mib;
        if (std::strcmp(buffer, "CPU_KLEIDIAI") == 0 || std::strcmp(buffer, "CPU_REPACK") == 0 ||
            std::strcmp(buffer, "AMX") == 0) active->repacked_mib += mib;
    }
};
