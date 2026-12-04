#include "repack-cache.h"

#include <filesystem>
#include <fstream>
#include <iostream>
#include <stdexcept>

namespace fs = std::filesystem;

static void require(bool expected, const char *check) {
    if (!expected) throw std::runtime_error(check);
}

static void check(const fs::path &directory, const fs::path &model, const char *expected,
                  const char *backend = "CPU_REPACK", size_t bytes = 4096) {
    RepackCache cache(directory, model, std::getenv("JP_PROBE_CACHE_OVERLAP") != nullptr);
    auto *base = RepackCache::buffer(backend, bytes);
    if (std::strcmp(expected, "disabled") == 0) {
        require(!base && std::strcmp(cache.status(), expected) == 0, "low disk did not disable caching");
        return;
    }
    require(base, "packed mapping was not allocated");
    const bool hit = std::strcmp(expected, "hit") == 0;
    if (hit) {
        const auto *data = static_cast<const unsigned char *>(base);
        for (size_t offset = 0; offset < bytes; ++offset) require(data[offset] == 0x49, "packed bytes differ");
    } else {
        std::memset(base, 0x49, bytes);
    }
    require(cache.finish(true), "stable input rejected");
    require(std::strcmp(cache.status(), expected) == 0, "unexpected cache status");
    auto *buffer = ggml_backend_cpu_buffer_from_ptr(base, bytes);
    RepackCache::release(buffer);
    ggml_backend_buffer_free(buffer);
}

int main(int argc, char **argv) {
    if (argc != 2) return 2;
    try {
        const fs::path root(argv[1]);
        const auto directory = root / "cache";
        const auto model = root / "synthetic-model";
        fs::create_directory(directory);
        std::ofstream(model) << "synthetic model identity";
        fs::resize_file(model, 128 * 1024);
        std::ofstream(directory / "weights-0.tmp") << "interrupted publish";
        std::ofstream(directory / "weights-1") << "stale slot";
        std::ofstream(directory / "weights-15") << "stale slot";
        std::ofstream(directory / "unrelated") << "keep";
        check(directory, model, "miss");
        require(!fs::exists(directory / "weights-0.tmp"), "temporary payload was not cleaned");
        require(!fs::exists(directory / "weights-1") && !fs::exists(directory / "weights-15"),
                "unused higher slots were not cleaned");
        require(fs::exists(directory / "unrelated"), "unrelated cache file was removed");
        std::ofstream(directory / "weights-15") << "stale slot on cache hit";
        check(directory, model, "hit");
        require(!fs::exists(directory / "weights-15"), "cache hit did not clean unused higher slots");
        {
            std::fstream payload(directory / "weights-0", std::ios::binary | std::ios::in | std::ios::out);
            payload.seekp(-1, std::ios::end);
            payload.put(0x48);
        }
        check(directory, model, "invalid");
        check(directory, model, "hit");
        const auto packed = directory / "weights-0";
        fs::resize_file(packed, fs::file_size(packed) - 1);
        check(directory, model, "invalid");
        check(directory, model, "hit");
        {
            std::fstream payload(packed, std::ios::binary | std::ios::in | std::ios::out);
            payload.seekp(-1743, std::ios::end);
            payload.put(0x48);
        }
        check(directory, model, "invalid");
        check(directory, model, "hit");
        check(directory, model, "invalid", "CPU_KLEIDIAI");
        check(directory, model, "hit", "CPU_KLEIDIAI");
        check(directory, model, "invalid", "CPU_KLEIDIAI", 8192);
        std::ofstream(model, std::ios::app) << "changed";
        check(directory, model, "invalid", "CPU_KLEIDIAI", 8192);
        for (const char *name : {"GGML_KLEIDIAI_SME", "GGML_TOTAL_THREADS", "GGML_KLEIDIAI_CHUNK_MULTIPLIER"}) {
            const auto *old = std::getenv(name);
            setenv(name, old && std::strcmp(old, "123") == 0 ? "124" : "123", 1);
            check(directory, model, "invalid", "CPU_KLEIDIAI", 8192);
            check(directory, model, "hit", "CPU_KLEIDIAI", 8192);
        }
        {
            const auto overflow = root / "low-disk";
            fs::create_directory(overflow);
            struct statvfs space{};
            require(statvfs(overflow.c_str(), &space) == 0, "statvfs failed");
            check(overflow, model, "disabled", "CPU_REPACK", size_t(space.f_bavail) * space.f_frsize);
            require(!fs::exists(overflow / "weights-0.tmp"), "low disk attempted to publish");
        }
        std::cout << "PASS: miss/hit, interrupted temp, stale slots, truncation and checksum fallback, backend/layout/model/CPU policy and low disk\n";
    } catch (const std::exception &error) {
        std::cerr << error.what() << '\n';
        return 1;
    }
}
