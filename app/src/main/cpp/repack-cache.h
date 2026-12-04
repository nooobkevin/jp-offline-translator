#pragma once

#include "ggml-cpu.h"

#define XXH_INLINE_ALL
#include "xxhash.h"
#undef XXH_INLINE_ALL

#include <algorithm>
#include <cerrno>
#include <chrono>
#include <climits>
#include <cstdlib>
#include <cstring>
#include <fcntl.h>
#include <string>
#if defined(__linux__)
#include <sys/auxv.h>
#endif
#include <sys/file.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <sys/statvfs.h>
#include <system_error>
#include <thread>
#include <unistd.h>
#include <utility>
#include <vector>

#include "repack-build.h"

class RepackCache {
    using Clock = std::chrono::steady_clock;
    static constexpr size_t prefix = 64 * 1024;
    static constexpr uint64_t magic = 0x31504b4341504552;
    static constexpr uint64_t reserve = 256 * 1024 * 1024;
    struct Header {
        uint64_t tag;
        uint64_t key;
        uint64_t bytes;
        uint64_t checksum;
    };
    struct Entry {
        void *base;
        size_t bytes;
        uint64_t key;
        std::string file;
        std::string temp;
        int fd;
        bool hit;
    };
    struct Candidate {
        int fd = -1;
        struct stat info{};
        void *mapping = MAP_FAILED;
        size_t total = 0;
        Header header{};
        bool attempted = true;
        bool invalid = false;
        double ms = 0;

        ~Candidate() { release(); }

        void release() {
            if (mapping != MAP_FAILED) munmap(std::exchange(mapping, MAP_FAILED), total);
            if (fd >= 0) close(std::exchange(fd, -1));
        }

        bool unchanged() const {
            struct stat now{};
            if (fstat(fd, &now) != 0 || info.st_size != now.st_size) return false;
#ifdef __APPLE__
            return info.st_mtimespec.tv_sec == now.st_mtimespec.tv_sec &&
                info.st_mtimespec.tv_nsec == now.st_mtimespec.tv_nsec &&
                info.st_ctimespec.tv_sec == now.st_ctimespec.tv_sec &&
                info.st_ctimespec.tv_nsec == now.st_ctimespec.tv_nsec;
#else
            return info.st_mtim.tv_sec == now.st_mtim.tv_sec && info.st_mtim.tv_nsec == now.st_mtim.tv_nsec &&
                info.st_ctim.tv_sec == now.st_ctim.tv_sec && info.st_ctim.tv_nsec == now.st_ctim.tv_nsec;
#endif
        }
    };
    static inline thread_local RepackCache *active = nullptr;
    static constexpr size_t max_entries = 16;
    std::string directory;
    std::string model;
    int lock = -1;
    uint64_t source_key = 0;
    uint64_t layout = 0;
    size_t index = 0;
    std::vector<Entry> entries;
    bool invalid = false;
    bool unavailable = false;
    double read_ms = 0;
    double write_ms = 0;
    Candidate candidate;
    std::thread verifier;

    struct Timer {
        double &ms;
        Clock::time_point start = Clock::now();
        explicit Timer(double &elapsed) : ms(elapsed) {}
        ~Timer() { ms += std::chrono::duration<double, std::milli>(Clock::now() - start).count(); }
    };

    static uint64_t combine(uint64_t seed, const void *value, size_t size) {
        return XXH3_64bits_withSeed(value, size, seed);
    }

    static uint64_t combine(uint64_t seed, const char *value) {
        return combine(seed, value, std::strlen(value));
    }

    static bool source_identity(const std::string &path, uint64_t &key, uint64_t *source_bytes = nullptr) {
        const int fd = open(path.c_str(), O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
        if (fd < 0) return false;
        struct stat info{};
        bool ok = fstat(fd, &info) == 0 && S_ISREG(info.st_mode) && info.st_size > 0;
        if (ok) {
            if (source_bytes) *source_bytes = info.st_size;
            const uint64_t identity[] = { uint64_t(info.st_dev), uint64_t(info.st_ino), uint64_t(info.st_size),
#ifdef __APPLE__
                uint64_t(info.st_mtimespec.tv_sec), uint64_t(info.st_mtimespec.tv_nsec),
                uint64_t(info.st_ctimespec.tv_sec), uint64_t(info.st_ctimespec.tv_nsec)
#else
                uint64_t(info.st_mtim.tv_sec), uint64_t(info.st_mtim.tv_nsec),
                uint64_t(info.st_ctim.tv_sec), uint64_t(info.st_ctim.tv_nsec)
#endif
            };
            key = combine(0, identity, sizeof(identity));
            char sample[16 * 1024];
            const auto length = std::min<off_t>(sizeof(sample), info.st_size);
            for (int position = 0; ok && position <= 8; ++position) {
                const auto span = info.st_size - length;
                const auto offset = span / 8 * position + (span % 8) * position / 8;
                ok = pread(fd, sample, length, offset) == length;
                if (ok) key = combine(key, sample, length);
            }
        }
        close(fd);
        return ok;
    }

    static uint64_t platform(uint64_t key) {
        const int features[] = { ggml_cpu_has_neon(), ggml_cpu_has_arm_fma(), ggml_cpu_has_fp16_va(),
            ggml_cpu_has_dotprod(), ggml_cpu_has_matmul_int8(), ggml_cpu_has_sve(), ggml_cpu_get_sve_cnt(),
            ggml_cpu_has_sme(), ggml_cpu_has_sme2(), ggml_cpu_has_avx(), ggml_cpu_has_avx2(),
            ggml_cpu_has_avx_vnni(), ggml_cpu_has_avx512(), ggml_cpu_has_avx512_vnni(),
            ggml_cpu_has_avx512_vbmi(), ggml_cpu_has_amx_int8() };
        key = combine(combine(key, HYMT_REPACK_BUILD), features, sizeof(features));
#if defined(__aarch64__) && defined(__linux__)
        const unsigned long capabilities[] = { getauxval(AT_HWCAP), getauxval(AT_HWCAP2) };
        key = combine(key, capabilities, sizeof(capabilities));
#endif
        for (const char *name : {"GGML_KLEIDIAI_SME", "GGML_TOTAL_THREADS", "GGML_KLEIDIAI_CHUNK_MULTIPLIER"}) {
            const auto value = std::getenv(name);
            key = combine(key, name);
            if (value) key = combine(key, value);
        }
        return key;
    }

    static void verify(Candidate &result, const std::string &file, uint64_t limit,
                       size_t expected_bytes = 0, uint64_t expected_key = 0) {
        Timer timer(result.ms);
        result.fd = open(file.c_str(), O_RDONLY | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK);
        if (result.fd < 0) {
            result.invalid = errno != ENOENT;
            return;
        }
        result.invalid = true;
        if (fstat(result.fd, &result.info) != 0 || !S_ISREG(result.info.st_mode) ||
            result.info.st_size < static_cast<off_t>(prefix)) return;
        const auto total = static_cast<uint64_t>(result.info.st_size);
        if (total > limit) {
            result.attempted = false;
            return;
        }
        if (expected_bytes && total != expected_bytes + prefix) return;
        result.total = total;
        result.mapping = mmap(nullptr, total, PROT_READ, MAP_PRIVATE, result.fd, 0);
        if (result.mapping == MAP_FAILED) return;
        std::memcpy(&result.header, result.mapping, sizeof(result.header));
        if (result.header.tag != magic || result.header.bytes != total - prefix ||
            (expected_bytes && result.header.key != expected_key)) return;
        result.invalid = result.header.checksum != XXH3_64bits(
            static_cast<char *>(result.mapping) + prefix, total - prefix);
    }

    void *allocate(const char *backend, size_t bytes) {
        const auto slot = index++;
        if (slot >= max_entries || bytes > SIZE_MAX - prefix || bytes > INT64_MAX - prefix) {
            unavailable = true;
            return nullptr;
        }
        auto key = combine(combine(platform(source_key), backend), &layout, sizeof(layout));
        key = combine(combine(key, &slot, sizeof(slot)), &bytes, sizeof(bytes));
        const auto file = directory + "/weights-" + std::to_string(slot);
        const auto temp = file + ".tmp";
        const size_t total = bytes + prefix;
        void *mapping = MAP_FAILED;
        const auto take = [&](Candidate &verified) {
            read_ms += verified.ms;
            if (verified.invalid) {
                invalid = true;
            } else if (verified.mapping != MAP_FAILED) {
                if (verified.header.key == key && verified.header.bytes == bytes && verified.unchanged()) {
                    mapping = std::exchange(verified.mapping, MAP_FAILED);
                } else {
                    invalid = true;
                }
            }
        };
        bool prepared = false;
        if (slot == 0 && verifier.joinable()) {
            verifier.join();
            prepared = candidate.attempted;
            if (prepared) take(candidate);
            candidate.release();
        }
        if (!prepared) {
            Candidate synchronous;
            verify(synchronous, file, SIZE_MAX, bytes, key);
            take(synchronous);
        }
        if (mapping != MAP_FAILED) {
            void *base = static_cast<char *>(mapping) + prefix;
            entries.push_back({base, bytes, key, {}, {}, -1, true});
            return base;
        }
        Timer timer(write_ms);
        struct statvfs space{};
        if (statvfs(directory.c_str(), &space) != 0 || !space.f_frsize ||
            total / space.f_frsize + reserve / space.f_frsize + 2 > space.f_bavail) {
            unavailable = true;
            return nullptr;
        }
        const int fd = open(temp.c_str(), O_RDWR | O_CREAT | O_EXCL | O_CLOEXEC | O_NOFOLLOW, 0600);
        if (fd >= 0) {
            if (posix_fallocate(fd, 0, static_cast<off_t>(total)) == 0) {
                mapping = mmap(nullptr, total, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
            }
            if (mapping != MAP_FAILED) {
                void *base = static_cast<char *>(mapping) + prefix;
                entries.push_back({base, bytes, key, file, temp, fd, false});
                return base;
            }
            close(fd);
            unlink(temp.c_str());
        }
        unavailable = true;
        return nullptr;
    }

public:
    RepackCache(const std::string &dir, const std::string &path, bool overlap = false) : directory(dir), model(path) {
        if (directory.empty()) return;
        entries.reserve(max_entries);
        lock = open((directory + "/lock").c_str(), O_CREAT | O_RDWR | O_CLOEXEC | O_NOFOLLOW, 0600);
        uint64_t source_bytes = 0;
        if (lock < 0 || flock(lock, LOCK_EX | LOCK_NB) != 0 || !source_identity(model, source_key, &source_bytes)) return;
        for (size_t slot = 0; slot < max_entries; ++slot) {
            unlink((directory + "/weights-" + std::to_string(slot) + ".tmp").c_str());
        }
        active = this;
        const auto file = directory + "/weights-0";
        const auto limit = std::min<uint64_t>(SIZE_MAX, 2 * source_bytes);
        if (overlap && access(file.c_str(), F_OK) == 0) {
            try {
                verifier = std::thread([this, file, limit] { verify(candidate, file, limit); });
            } catch (const std::system_error &) {
            }
        }
    }

    ~RepackCache() {
        if (verifier.joinable()) verifier.join();
        for (const auto &entry : entries) {
            if (entry.fd < 0) continue;
            close(entry.fd);
            unlink(entry.temp.c_str());
        }
        if (active == this) active = nullptr;
        if (lock >= 0) close(lock);
    }

    RepackCache(const RepackCache &) = delete;
    RepackCache &operator=(const RepackCache &) = delete;

    static bool source_prefetch(bool eligible) {
        if (!eligible) {
            active = nullptr;
            return true;
        }
        return !active || access((active->directory + "/weights-0").c_str(), F_OK) != 0;
    }

    static void describe(ggml_context *ctx, ggml_backend_buffer_type_t buft) {
        if (!active) return;
        const auto name = ggml_backend_buft_name(buft);
        if (std::strcmp(name, "CPU_KLEIDIAI") != 0 && std::strcmp(name, "CPU_REPACK") != 0) return;
        active->layout = combine(0, name);
        for (auto *tensor = ggml_get_first_tensor(ctx); tensor; tensor = ggml_get_next_tensor(ctx, tensor)) {
            const uint64_t shape[] = { uint64_t(tensor->type), uint64_t(ggml_backend_buft_get_alloc_size(buft, tensor)),
                uint64_t(tensor->view_offs), uint64_t(ggml_backend_buft_get_alignment(buft)) };
            active->layout = combine(active->layout, tensor->name);
            active->layout = combine(active->layout, shape, sizeof(shape));
            active->layout = combine(active->layout, tensor->ne, sizeof(tensor->ne));
            active->layout = combine(active->layout, tensor->nb, sizeof(tensor->nb));
        }
    }

    static void *buffer(const char *backend, size_t size) {
        return active ? active->allocate(backend, size) : nullptr;
    }

    static void release(ggml_backend_buffer_t buffer) {
        munmap(static_cast<char *>(ggml_backend_buffer_get_base(buffer)) - prefix,
            ggml_backend_buffer_get_size(buffer) + prefix);
    }

    static bool restored(const ggml_tensor *tensor) {
        if (!active || !tensor->buffer) return false;
        const auto base = ggml_backend_buffer_get_base(tensor->buffer);
        for (const auto &entry : active->entries) {
            if (entry.hit && entry.base == base) return true;
        }
        return false;
    }

    bool finish(bool loaded) {
        if (!loaded || active != this) return true;
        uint64_t current = 0;
        if (!source_identity(model, current) || current != source_key) {
            invalid = true;
            return false;
        }
        bool published = false;
        for (auto &entry : entries) {
            if (entry.hit) continue;
            Timer timer(write_ms);
            const auto mapping = static_cast<char *>(entry.base) - prefix;
            const Header header{magic, entry.key, entry.bytes, XXH3_64bits(entry.base, entry.bytes)};
            std::memcpy(mapping, &header, sizeof(header));
            if (msync(mapping, entry.bytes + prefix, MS_SYNC) != 0 || fsync(entry.fd) != 0 ||
                mprotect(mapping, entry.bytes + prefix, PROT_READ) != 0 ||
                rename(entry.temp.c_str(), entry.file.c_str()) != 0) {
                unavailable = true;
                continue;
            }
            close(entry.fd);
            entry.fd = -1;
            published = true;
        }
        bool removed = false;
        if (!entries.empty() && !unavailable) {
            for (size_t slot = index; slot < max_entries; ++slot) {
                if (unlink((directory + "/weights-" + std::to_string(slot)).c_str()) == 0) removed = true;
            }
        }
        if (published || removed) {
            const int dir_fd = open(directory.c_str(), O_RDONLY | O_CLOEXEC | O_DIRECTORY);
            if (dir_fd >= 0) {
                fsync(dir_fd);
                close(dir_fd);
            }
        }
        return true;
    }

    const char *status() const {
        if (invalid) return "invalid";
        if (active != this || entries.empty() || unavailable) return "disabled";
        for (const auto &entry : entries) if (!entry.hit) return "miss";
        return "hit";
    }

    uint64_t file_bytes() const {
        uint64_t size = 0;
        for (const auto &entry : entries) if (entry.fd < 0) size += entry.bytes + prefix;
        return size;
    }

    double read_time() const { return read_ms; }
    double write_time() const { return write_ms; }
};
