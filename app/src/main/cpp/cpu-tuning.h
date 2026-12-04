#pragma once

#include "ggml-cpu.h"

#include <algorithm>
#include <cstring>
#include <string>

#ifdef __ANDROID__
#include <fstream>
#include <sched.h>
#include <vector>
#endif

struct CpuTuning {
    int batch_threads = 0;
    int microbatch = 256;
    bool resident_pool = true;
    bool big_cores = false;
    bool flash_auto = true;
};

class CpuAffinity {
public:
    std::string applied;

    CpuAffinity(bool requested, int threads) {
#ifdef __ANDROID__
        if (!requested || threads > 4 || sched_getaffinity(0, sizeof(original), &original) != 0) return;
        std::vector<std::pair<int, int>> capacities;
        for (int cpu = 0; cpu < CPU_SETSIZE; ++cpu) {
            if (!CPU_ISSET(cpu, &original)) continue;
            int capacity = 0;
            if (!(std::ifstream("/sys/devices/system/cpu/cpu" + std::to_string(cpu) + "/cpu_capacity") >> capacity) ||
                capacity <= 0) return;
            capacities.emplace_back(capacity, cpu);
        }
        std::sort(capacities.rbegin(), capacities.rend());
        if (capacities.size() <= 4 || capacities[3].first <= capacities[4].first) return;
        cpu_set_t fast;
        CPU_ZERO(&fast);
        for (int index = 0; index < 4; ++index) CPU_SET(capacities[index].second, &fast);
        std::string description;
        for (int cpu = 0; cpu < CPU_SETSIZE; ++cpu) {
            if (!CPU_ISSET(cpu, &fast)) continue;
            if (!description.empty()) description += ',';
            description += std::to_string(cpu);
        }
        if (sched_setaffinity(0, sizeof(fast), &fast) != 0) return;
        cpu_set_t current;
        if (sched_getaffinity(0, sizeof(current), &current) == 0 && CPU_EQUAL(&current, &fast)) {
            applied.swap(description);
        } else {
            sched_setaffinity(0, sizeof(original), &original);
        }
#endif
    }

    ~CpuAffinity() {
#ifdef __ANDROID__
        if (!applied.empty()) sched_setaffinity(0, sizeof(original), &original);
#endif
    }

    CpuAffinity(const CpuAffinity &) = delete;
    CpuAffinity &operator=(const CpuAffinity &) = delete;

private:
#ifdef __ANDROID__
    cpu_set_t original{};
#endif
};

inline thread_local int flash_attention_observed = -1;

inline void observe_cpu_context(const char *text) {
    if (std::strstr(text, "Flash Attention enabled")) flash_attention_observed = 1;
    if (std::strstr(text, "Flash Attention not supported, set to disabled")) flash_attention_observed = 0;
}
