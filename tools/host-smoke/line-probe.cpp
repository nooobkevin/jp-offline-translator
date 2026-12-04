#include "inference.h"

#include <fcntl.h>
#include <fstream>
#include <future>
#include <iostream>
#include <numeric>
#include <spawn.h>
#include <sys/wait.h>

namespace {
using Clock = std::chrono::steady_clock;
using Result = Inference::LineResult;
using Stats = Inference::LineStats;
constexpr int threads = 3;
constexpr CpuTuning tuning{4, 256, true, true, true};
const std::string prefix = "将以下文本翻译为简体中文，注意只需要输出翻译后的结果，不要额外解释：\n\n";
const std::string benchmark =
    "Translate the following text into English. Note that you should only output the translated result"
    " without any additional explanation:\n\nすみません、駅はどこですか？";
const std::vector<std::string> seven{
    "新宿駅 南口", "営業時間 9:00〜20:00", "入場券 800円", "小学生 300円",
    "お支払いは現金のみ", "毎週火曜日は休館", "ご来場ありがとうございます",
};

double ms(Clock::time_point start) {
    return std::chrono::duration<double, std::milli>(Clock::now() - start).count();
}

int cap(const std::string &text) {
    const auto characters = std::count_if(text.begin(), text.end(), [](unsigned char ch) { return (ch & 0xc0) != 0x80; });
    return std::max(16, 8 + static_cast<int>((3 * std::min<ptrdiff_t>(characters, 252) + 1) / 2));
}

std::string page(const std::vector<std::string> &lines) {
    std::string body =
        "相邻编号行来自同一张图片。\n保留所有行号，逐行翻译，不要合并或添加行。 未知的品牌名请保留原文。\n"
        "\n请结合背景信息将以下文本翻译为简体中文。\n\n【待翻译文本】";
    for (size_t index = 0; index < lines.size(); ++index) {
        body += "\n" + std::to_string(index + 1) + ". " + lines[index];
    }
    return body;
}

void single(Inference &engine, Stats &stats, const std::string &body, const std::string &instruction,
            int limit, Inference::WarmMode mode, Clock::time_point start) {
    Result line;
    const auto before = ms(start);
    const auto run = engine.translate(body, threads, [&](const char *bytes, int size) { line.text.append(bytes, size); },
        limit, instruction, Inference::Sampling::Greedy, LLAMA_DEFAULT_SEED, tuning, true, &line.tokens, mode, &line.stop);
    line.hit_limit = run.hit_limit;
    line.prompt_tokens = run.prefill_tokens + run.reused_tokens;
    stats.results.push_back(std::move(line));
    stats.prefill_tokens += run.prefill_tokens;
    stats.copied_tokens += run.reused_tokens;
    stats.prefill_ms += run.prefill_ms;
    stats.decode_ms += run.decode_ms;
    stats.setup_ms += run.context_ms;
    if (stats.first_ms < 0 && run.first_token_ms >= 0) stats.first_ms = before + run.first_token_ms;
}

double ocr(const char *image) {
    const auto start = Clock::now();
    posix_spawn_file_actions_t actions;
    posix_spawn_file_actions_init(&actions);
    posix_spawn_file_actions_addopen(&actions, STDOUT_FILENO, "/dev/null", O_WRONLY, 0);
    const char *args[]{"tesseract", image, "stdout", "-l", "jpn", "--psm", "6", nullptr};
    pid_t pid;
    const auto launched = posix_spawnp(&pid, args[0], &actions, nullptr, const_cast<char *const *>(args), environ);
    posix_spawn_file_actions_destroy(&actions);
    int status;
    if (launched != 0 || waitpid(pid, &status, 0) != pid || !WIFEXITED(status) || WEXITSTATUS(status) != 0) {
        throw std::runtime_error("Host OCR failed.");
    }
    return ms(start);
}

void append(Stats &total, Stats part, double offset) {
    total.prefill_tokens += part.prefill_tokens;
    total.copied_tokens += part.copied_tokens;
    total.prefill_ms += part.prefill_ms;
    total.decode_ms += part.decode_ms;
    total.setup_ms += part.setup_ms;
    total.prepared_ms += part.prepared_ms;
    if (total.first_ms < 0 && part.first_ms >= 0) total.first_ms = offset + part.first_ms;
    for (auto &line : part.results) total.results.push_back(std::move(line));
}

int distance(const Result &left, const Result &right) {
    auto lhs = left.tokens;
    auto rhs = right.tokens;
    lhs.push_back(left.stop);
    rhs.push_back(right.stop);
    std::vector<int> row(rhs.size() + 1);
    std::iota(row.begin(), row.end(), 0);
    for (auto token : lhs) {
        auto diagonal = row.front()++;
        for (size_t col = 1; col < row.size(); ++col) {
            const auto prior = row[col];
            row[col] = std::min({row[col] + 1, row[col - 1] + 1, diagonal + (token != rhs[col - 1])});
            diagonal = prior;
        }
    }
    return row.back();
}
}

int main(int argc, char **argv) {
    if (argc != 6) return 2;
    std::ifstream input(argv[2]);
    std::ofstream trace(argv[4]);
    if (!input || !trace) return 2;
    const int repetitions = std::stoi(argv[5]);
    if (repetitions < 1) return 2;
    std::vector<std::string> receipt;
    for (std::string row; std::getline(input, row);) {
        if (!row.empty()) receipt.push_back(row);
    }
    if (receipt.empty()) return 2;
    llama_log_set([](ggml_log_level level, const char *text, void *) {
        observe_cpu_context(text);
        if (level >= GGML_LOG_LEVEL_WARN && level != GGML_LOG_LEVEL_CONT) std::cerr << text;
    }, nullptr);
    llama_backend_init();
    Inference engine;
    engine.load(argv[1], true, nullptr, threads, LLAMA_LOAD_MODE_MMAP, true);
    std::cout << "case\tmode\trun\tn_seq\tprefilled\tcopied\treused\tgenerated\tprompt_by_line\tgenerated_by_line\tlimited_lines\t"
                 "prefill_tps\tdecode_tps\teffective_tps\tfirst_ms\twall_ms\tsetup_ms\tocr_ms\tprepared_ms\tprefill_ms\tdecode_ms\t"
                 "changed_lines\tedit_distance\n";
    int exactness_mismatches = 0;
    int failures = 0;
    for (int sample = 0; sample < 3; ++sample) {
        const auto &lines = sample == 2 ? receipt : seven;
        std::vector<Stats> sequential(repetitions + 1);
        Stats whole_reference;
        const int modes = sample == 0 ? 1 : sample == 1 && std::string(argv[3]) != "-" ? 6 : 4;
        for (int mode = 0; mode < modes; ++mode) {
            for (int run = 0; run <= repetitions; ++run) {
                Stats stats;
                double ocr_ms = 0;
                if (mode == 0 && sample != 0 && run != 0) {
                    Stats prime;
                    single(engine, prime, page(lines), "【背景信息】\n", 1, Inference::WarmMode::Default, Clock::now());
                }
                const auto started = Clock::now();
                if (mode == 0) {
                    single(engine, stats, sample == 0 ? benchmark : page(lines),
                        sample == 0 ? "" : "【背景信息】\n", 1024, Inference::WarmMode::Default, started);
                    if (run == 1) whole_reference = stats;
                } else if (mode == 1) {
                    for (const auto &line : lines) {
                        single(engine, stats, line, prefix, cap(line), Inference::WarmMode::NoPrefix, started);
                    }
                    sequential[run] = stats;
                } else {
                    if (mode == 4) {
                        ocr_ms = ocr(argv[3]);
                        engine.prepare_line_prefix(prefix, threads, tuning);
                    } else if (mode == 5) {
                        auto task = std::async(std::launch::async, ocr, argv[3]);
                        engine.prepare_line_prefix(prefix, threads, tuning);
                        ocr_ms = task.get();
                    }
                    for (size_t start = 0; start < lines.size(); start += 8) {
                        const std::vector<std::string> bodies(lines.begin() + start, lines.begin() + std::min(lines.size(), start + 8));
                        std::vector<int> caps;
                        for (const auto &line : bodies) caps.push_back(cap(line));
                        const auto offset = ms(started);
                        append(stats, engine.translate_lines(bodies, prefix, caps, threads, tuning, mode >= 3), offset);
                    }
                }
                const auto wall = ms(started);
                int generated = 0, changed = 0, edits = 0, limited = 0;
                std::string counts, prompt_counts;
                for (size_t seq = 0; seq < stats.results.size(); ++seq) {
                    const auto &line = stats.results[seq];
                    if (!counts.empty()) counts += ',';
                    counts += std::to_string(line.tokens.size());
                    if (!prompt_counts.empty()) prompt_counts += ',';
                    prompt_counts += std::to_string(line.prompt_tokens);
                    generated += line.tokens.size();
                    limited += line.hit_limit;
                    const auto *reference = mode >= 2 ? &sequential[run] :
                        run > 1 ? (mode == 0 ? &whole_reference : &sequential[1]) : nullptr;
                    if (reference) {
                        const auto &expected = reference->results[seq];
                        const auto delta = distance(line, expected);
                        changed += delta != 0 || line.hit_limit != expected.hit_limit;
                        edits += delta;
                    }
                    trace << sample << '\t' << mode << '\t' << run << '\t' << seq;
                    for (auto id : line.tokens) trace << '\t' << id;
                    trace << '\t' << line.stop << '\n';
                    if (run == 1 && sample == 1 && mode <= 3) {
                        std::cerr << "public sample mode=" << mode << " seq=" << seq << ": " << line.text << '\n';
                    }
                }
                if (mode >= 2) exactness_mismatches += changed;
                failures += mode >= 4 && stats.prepared_ms <= 0;
                const auto rate = [](int tokens, double duration) { return duration > 0 ? tokens * 1000 / duration : 0; };
                const auto reused = mode == 0 ? stats.copied_tokens : 0;
                std::cout << sample << '\t' << mode << '\t' << run << '\t'
                          << (mode < 2 ? 1 : std::min<size_t>(lines.size(), 8)) << '\t'
                          << stats.prefill_tokens << '\t' << stats.copied_tokens - reused << '\t' << reused << '\t'
                          << generated << '\t' << prompt_counts << '\t' << counts << '\t' << limited << '\t'
                          << rate(stats.prefill_tokens, stats.prefill_ms) << '\t' << rate(generated, stats.decode_ms) << '\t'
                          << rate(generated, wall) << '\t' << stats.first_ms << '\t' << wall << '\t' << stats.setup_ms << '\t'
                          << ocr_ms << '\t' << stats.prepared_ms << '\t' << stats.prefill_ms << '\t' << stats.decode_ms
                          << '\t' << changed << '\t' << edits << std::endl;
            }
        }
    }
    for (const bool copy : {false, true}) {
        const auto reference = engine.translate_lines({seven[0], seven[1]}, prefix, {1, 24}, threads, tuning, copy);
        const auto neighbour = engine.translate_lines({seven[6], seven[1]}, prefix, {16, 24}, threads, tuning, copy);
        const auto reordered = engine.translate_lines({seven[1], seven[0]}, prefix, {24, 1}, threads, tuning, copy);
        failures += !reference.results[0].hit_limit || distance(reference.results[1], neighbour.results[1]) != 0 ||
            distance(reference.results[1], reordered.results[0]) != 0;
    }
    engine.prepare_line_prefix(prefix, threads, tuning);
    const auto fallback = engine.translate_lines({seven[0]}, "Translate to English:\n\n", {16}, threads, tuning, true);
    const auto clean = engine.translate_lines({seven[0]}, "Translate to English:\n\n", {16}, threads, tuning, true);
    failures += fallback.prepared_ms != 0 || distance(fallback.results[0], clean.results[0]) != 0;
    std::cerr << "Exactness mismatching line instances: " << exactness_mismatches << '\n'
              << "Isolation, cap, or prefix lifecycle failures: " << failures << '\n';
    return failures != 0 ? 1 : exactness_mismatches != 0 ? 3 : 0;
}
