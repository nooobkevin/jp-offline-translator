#include "inference.h"

#include <fcntl.h>
#include <cmath>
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

struct Logits {
    std::vector<float> adjusted;
    llama_token best = LLAMA_TOKEN_NULL;
    llama_token second = LLAMA_TOKEN_NULL;
    float margin() const { return adjusted[best] - adjusted[second]; }
};

struct MarginTrace {
    std::vector<std::vector<Logits>> rows;
    std::vector<llama_token_data> candidates;

    explicit MarginTrace(size_t width) : rows(width) {}

    static void take(void *opaque, size_t seq, llama_sampler *chain, const float *raw, int count) {
        auto &trace = *static_cast<MarginTrace *>(opaque);
        trace.candidates.resize(count);
        for (int id = 0; id < count; ++id) trace.candidates[id] = {id, raw[id], 0};
        llama_token_data_array data{trace.candidates.data(), trace.candidates.size(), -1, false};
        llama_sampler_apply(llama_sampler_chain_get(chain, 0), &data);
        Logits snapshot;
        snapshot.adjusted.resize(count);
        for (const auto &candidate : trace.candidates) {
            const auto id = candidate.id;
            snapshot.adjusted[id] = candidate.logit;
            if (snapshot.best < 0 || candidate.logit > snapshot.adjusted[snapshot.best]) {
                snapshot.second = snapshot.best;
                snapshot.best = id;
            } else if (snapshot.second < 0 || candidate.logit > snapshot.adjusted[snapshot.second]) {
                snapshot.second = id;
            }
        }
        trace.rows[seq].push_back(std::move(snapshot));
    }
};

std::vector<llama_token> choices(const Result &result) {
    auto ids = result.tokens;
    if (result.stop != LLAMA_TOKEN_NULL) ids.push_back(result.stop);
    return ids;
}

int margins(Inference &engine, const std::vector<std::string> &lines, const std::string &directory) {
    constexpr int repetitions = 3;
    std::ofstream table(directory + "/margins.tsv");
    std::ofstream reference(directory + "/reference-margins.tsv");
    std::ofstream quality(directory + "/public-differences.tsv");
    if (!table || !reference || !quality) return 2;
    table << "shape\trun\tline\tstep\tseq_top1\tseq_top2\tshape_top1\tseq_margin\tabs_delta_seq_top1\t"
             "abs_delta_seq_top2\tabs_delta_shape_top1\tmax_abs_delta\tpair_swing\n";
    reference << "shape\tline\tstep\tseq_margin\n";
    quality << "shape\tline\tpublic_source\tsequential\tvariant\n";
    std::vector<MarginTrace> baseline;
    std::vector<Result> expected;
    bool stable = true;
    for (int run = 0; run < repetitions; ++run) {
        auto &baseline_run = baseline.emplace_back(lines.size());
        for (size_t index = 0; index < lines.size(); ++index) {
            Result result;
            MarginTrace trace(1);
            engine.translate(lines[index], threads, [&](const char *bytes, int size) { result.text.append(bytes, size); },
                cap(lines[index]), prefix, Inference::Sampling::Greedy, LLAMA_DEFAULT_SEED, tuning, false,
                &result.tokens, Inference::WarmMode::NoPrefix, &result.stop,
                MarginTrace::take, &trace);
            baseline_run.rows[index] = std::move(trace.rows[0]);
            if (run == 0) {
                expected.push_back(std::move(result));
            } else {
                stable &= choices(expected[index]) == choices(result);
            }
        }
        std::cout << "sequential repeat " << run + 1 << " stable=" << stable << std::endl;
    }
    if (!stable) return 1;
    for (const bool copy : {false, true}) {
        const char *shape = copy ? "copy" : "batch";
        std::vector<Result> first;
        for (int run = 0; run < repetitions; ++run) {
            int differences = 0;
            for (size_t start = 0; start < lines.size(); start += 8) {
                const std::vector<std::string> group(lines.begin() + start, lines.begin() + std::min(lines.size(), start + 8));
                std::vector<int> caps;
                for (const auto &line : group) caps.push_back(cap(line));
                MarginTrace trace(group.size());
                const auto stats = engine.translate_lines(group, prefix, caps, threads, tuning, copy,
                    MarginTrace::take, &trace);
                for (size_t seq = 0; seq < group.size(); ++seq) {
                    const auto index = start + seq;
                    const auto &result = stats.results[seq];
                    const auto actual = choices(result);
                    if (run == 0) first.push_back(result);
                    else stable &= choices(first[index]) == actual;
                    const auto ids = choices(expected[index]);
                    const auto step = std::mismatch(ids.begin(), ids.end(), actual.begin(), actual.end()).first - ids.begin();
                    const auto &before = baseline[run].rows[index];
                    const auto &after = trace.rows[seq];
                    if (before.size() != ids.size() || after.size() != actual.size()) return 1;
                    if (run == 0) {
                        for (size_t pos = 0; pos < static_cast<size_t>(step); ++pos) {
                            reference << shape << '\t' << index + 1 << '\t' << pos + 1 << '\t' << before[pos].margin() << '\n';
                        }
                    }
                    if (ids == actual) continue;
                    if (static_cast<size_t>(step) >= std::min(ids.size(), actual.size())) return 1;
                    ++differences;
                    const auto &left = before[step];
                    const auto &right = after[step];
                    const auto winner = actual[step];
                    if (left.best != ids[step] || right.best != winner) return 1;
                    const auto delta = [&](llama_token id) { return right.adjusted[id] - left.adjusted[id]; };
                    float peak = 0;
                    for (size_t id = 0; id < left.adjusted.size(); ++id) peak = std::max(peak, std::abs(delta(id)));
                    table << shape << '\t' << run + 1 << '\t' << index + 1 << '\t' << step + 1 << '\t' << left.best << '\t' << left.second
                          << '\t' << winner << '\t' << left.margin() << '\t' << std::abs(delta(left.best)) << '\t'
                          << std::abs(delta(left.second)) << '\t' << std::abs(delta(winner)) << '\t' << peak
                          << '\t' << delta(winner) - delta(left.best) << '\n';
                    const auto single_line = [](std::string value) {
                        for (auto &ch : value) if (ch == '\t' || ch == '\r' || ch == '\n') ch = ' ';
                        return value;
                    };
                    if (run == 0) {
                        quality << shape << '\t' << index + 1 << '\t' << group[seq] << '\t'
                                << single_line(expected[index].text) << '\t' << single_line(result.text) << '\n';
                    }
                }
            }
            std::cout << shape << " repeat " << run + 1 << " stable=" << stable
                      << " unique differing lines=" << differences << std::endl;
        }
    }
    return stable ? 0 : 1;
}

int leaflet(Inference &engine, const std::vector<std::string> &lines, int repeats, const char *image, bool single_group) {
    struct Profile {
        const char *name;
        int width, decode, prefill, ubatch;
        bool run_ocr = false;
        bool overlap = false;
        bool exact_fit = false;
    };
    const Profile profiles[]{
        {"page", 1, 3, 4, 256},
        {"copy8", 8, 3, 4, 256},
        {"copy16", 16, 3, 4, 256},
        {"copy16_512", 16, 3, 4, 512},
        {"copy16_2d4p", 16, 2, 4, 512},
        {"copy16_4d6p", 16, 4, 6, 512},
        {"copy32_4d6p", 32, 4, 6, 512},
        {"copy32_exact_3d4p", 32, 3, 4, 512, false, false, true},
        {"copy32_exact_4d6p", 32, 4, 6, 512, false, false, true},
        {"copy8_ocr_serial", 8, 3, 4, 256, true, false},
        {"copy8_ocr_overlap", 8, 3, 4, 256, true, true},
    };
    std::vector<Result> copy_reference;
    bool stable = true;
    std::cout << "profile\trun\tgroups\tmax_width\tdecode_threads\tprefill_threads\tubatch\t"
                 "prefilled\tcopied_or_reused\tgenerated\tlimited\tprefill_ms\tdecode_ms\tfirst_ms\twall_ms\t"
                 "changed_vs_copy8\tocr_ms\tprepared_ms\tsetup_ms\n" << std::flush;
    for (const auto &profile : profiles) {
        if (single_group && !profile.exact_fit && std::string(profile.name) != "copy8") continue;
        if (!single_group && profile.exact_fit) continue;
        if (profile.run_ocr && !image) continue;
        std::vector<Result> profile_reference;
        engine.release_lines();
        for (int run = 0; run <= repeats; ++run) {
            Stats stats;
            size_t groups = 0, max_width = 0;
            double ocr_ms = 0;
            const CpuTuning config{profile.prefill, profile.ubatch, false, false, true};
            const auto start = Clock::now();
            if (profile.width == 1) {
                single(engine, stats, page(lines), "【背景信息】\n", 1024, Inference::WarmMode::Default, start);
                groups = max_width = 1;
            } else {
                if (profile.overlap) {
                    auto task = std::async(std::launch::async, ocr, image);
                    engine.prepare_line_prefix(prefix, profile.decode, config, profile.width);
                    ocr_ms = task.get();
                } else if (profile.run_ocr) {
                    ocr_ms = ocr(image);
                    engine.prepare_line_prefix(prefix, profile.decode, config, profile.width);
                }
                for (size_t offset = 0; offset < lines.size();) {
                    std::vector<std::string> group;
                    std::vector<int> caps;
                    size_t cost = prefix.size() + 8;
                    for (; offset < lines.size() && group.size() < static_cast<size_t>(profile.width); ++offset) {
                        const auto &line = lines[offset];
                        const auto estimate = line.size() + cap(line) + 8;
                        if (!profile.exact_fit && !group.empty() && cost + estimate > 4096) break;
                        cost += estimate;
                        group.push_back(line);
                        caps.push_back(cap(line));
                    }
                    ++groups;
                    max_width = std::max(max_width, group.size());
                    const auto elapsed = ms(start);
                    append(stats, engine.translate_lines(group, prefix, caps, profile.decode,
                        config, true, nullptr, nullptr, profile.width), elapsed);
                }
            }
            const auto wall = ms(start);
            int generated = 0, limited = 0, changed = 0;
            for (size_t index = 0; index < stats.results.size(); ++index) {
                const auto &result = stats.results[index];
                generated += result.tokens.size();
                limited += result.hit_limit;
                if (run > 1) stable &= distance(profile_reference[index], result) == 0;
                if ((profile.width > 8 || profile.run_ocr) && distance(copy_reference[index], result) != 0) {
                    ++changed;
                    if (run == 1) std::cerr << profile.name << '\t' << index + 1 << '\t' << lines[index]
                        << '\t' << copy_reference[index].text << '\t' << result.text << '\n';
                }
            }
            if (run == 1) {
                profile_reference = stats.results;
                if (profile.width == 8 && !profile.run_ocr) copy_reference = stats.results;
            }
            std::cout << profile.name << '\t' << run << '\t' << groups << '\t' << max_width << '\t'
                      << profile.decode << '\t' << profile.prefill << '\t' << profile.ubatch << '\t'
                      << stats.prefill_tokens << '\t' << stats.copied_tokens << '\t' << generated << '\t' << limited << '\t'
                      << stats.prefill_ms << '\t' << stats.decode_ms << '\t' << stats.first_ms << '\t' << wall << '\t'
                      << changed << '\t' << ocr_ms << '\t' << stats.prepared_ms << '\t' << stats.setup_ms << std::endl;
        }
    }
    engine.release_lines();
    return stable ? 0 : 1;
}

int page_sweep(const char *model, const std::vector<std::string> &lines, int repeats, const char *cache) {
    struct Profile {
        const char *name;
        int decode;
        CpuTuning tuning;
        Inference::WarmMode mode = Inference::WarmMode::Default;
    };
    const Profile profiles[]{
        {"page", 3, {4, 256, true, true, true}},
        {"page_4d6p", 4, {6, 256, true, false, true}},
        {"page_4d6p_512", 4, {6, 512, true, false, true}},
        {"page_draft", 3, {4, 256, true, true, true}, Inference::WarmMode::Draft},
    };
    const auto body = page(lines);
    std::vector<llama_token> baseline;
    bool stable = true;
    std::cout << "profile\trun\tprefilled\treused\tgenerated\tlimited\tprefill_ms\tdecode_ms\tfirst_ms\t"
                 "wall_ms\tsetup_ms\tproposed\taccepted\tmatches_page\tmatches_first\ttoken_hash\tsettings\n";
    for (const auto &profile : profiles) {
        Inference engine;
        engine.load(model, true, nullptr, threads, LLAMA_LOAD_MODE_MMAP, true, cache);
        std::vector<llama_token> first;
        for (int run = 0; run <= repeats; ++run) {
            std::vector<llama_token> tokens;
            llama_token stop = LLAMA_TOKEN_NULL;
            const auto start = Clock::now();
            const auto stats = engine.translate(body, profile.decode, [](const char *, int) {}, 1024, "【背景信息】\n",
                Inference::Sampling::Greedy, LLAMA_DEFAULT_SEED, profile.tuning, true, &tokens, profile.mode, &stop);
            const auto wall = ms(start);
            tokens.push_back(stop);
            if (run == 1) {
                first = tokens;
                if (std::string(profile.name) == "page") baseline = tokens;
            }
            if (std::string(profile.name) == "page" && run > 0) stable &= tokens == baseline;
            stable &= !stats.hit_limit && stop != LLAMA_TOKEN_NULL && stats.decode_tokens > 0;
            std::cout << profile.name << '\t' << run << '\t' << stats.prefill_tokens << '\t' << stats.reused_tokens
                      << '\t' << stats.decode_tokens << '\t' << stats.hit_limit << '\t' << stats.prefill_ms
                      << '\t' << stats.decode_ms << '\t' << stats.first_token_ms << '\t' << wall << '\t' << stats.context_ms
                      << '\t' << stats.draft_proposed << '\t' << stats.draft_accepted
                      << '\t' << (tokens == baseline) << '\t' << (tokens == first)
                      << '\t' << XXH3_64bits(tokens.data(), tokens.size() * sizeof(llama_token))
                      << '\t' << engine.cpu_settings() << std::endl;
        }
    }
    return stable ? 0 : 1;
}
}

int main(int argc, char **argv) {
    if (argc != 4 && argc != 5 && argc != 6) return 2;
    std::ifstream input(argv[2]);
    if (!input) return 2;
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
    if (std::string(argv[3]) == "--page") {
        if (argc != 6 || std::stoi(argv[4]) < 3) return 2;
        return page_sweep(argv[1], receipt, std::stoi(argv[4]), argv[5]);
    }
    Inference engine;
    engine.load(argv[1], true, nullptr, threads, LLAMA_LOAD_MODE_MMAP, true);
    const std::string experiment = argv[3];
    if (experiment == "--check-wide-prefix" && argc == 4) {
        constexpr int width = 16;
        const CpuTuning wide_tuning{4, 512, false, false, true};
        engine.prepare_line_prefix(prefix, threads, wide_tuning, width);
        const auto prepared = engine.translate_lines({seven[0], seven[1]}, prefix, {1, 1}, threads, wide_tuning,
            true, nullptr, nullptr, width);
        if (prepared.setup_ms != 0 || prepared.prepared_ms <= 0 ||
            !prepared.results[0].hit_limit || !prepared.results[1].hit_limit) return 1;
        std::cout << "PASS: width-16 prefix reused without context rebuild; " << engine.cpu_settings(true) << '\n';
        return 0;
    }
    if (argc == 4) return margins(engine, receipt, argv[3]);
    if (argc >= 5 && (experiment == "--leaflet" || experiment == "--leaflet-one-group") && std::stoi(argv[4]) > 0) {
        return leaflet(engine, receipt, std::stoi(argv[4]), argc == 6 ? argv[5] : nullptr, experiment == "--leaflet-one-group");
    }
    if (argc != 6) return 2;
    std::ofstream trace(argv[4]);
    const int repetitions = std::stoi(argv[5]);
    if (!trace || repetitions < 1) return 2;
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
                        engine.prepare_line_prefix(prefix, threads, tuning, 8);
                    } else if (mode == 5) {
                        auto task = std::async(std::launch::async, ocr, argv[3]);
                        engine.prepare_line_prefix(prefix, threads, tuning, 8);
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
    engine.prepare_line_prefix(prefix, threads, tuning, 8);
    const auto fallback = engine.translate_lines({seven[0]}, "Translate to English:\n\n", {16}, threads, tuning, true);
    const auto clean = engine.translate_lines({seven[0]}, "Translate to English:\n\n", {16}, threads, tuning, true);
    failures += fallback.prepared_ms != 0 || distance(fallback.results[0], clean.results[0]) != 0;
    std::cerr << "Exactness mismatching line instances: " << exactness_mismatches << '\n'
              << "Isolation, cap, or prefix lifecycle failures: " << failures << '\n';
    return failures != 0 ? 1 : exactness_mismatches != 0 ? 3 : 0;
}
