#include "inference.h"

#include <fstream>
#include <iostream>
#include <sstream>

int main(int argc, char **argv) {
    if (argc != 5) return 2;
    std::ifstream receipt(argv[2]);
    std::ofstream trace(argv[4]);
    if (!receipt || !trace) return 2;
    const int mode = std::stoi(argv[3]);
    llama_log_set([](ggml_log_level, const char *text, void *) { observe_cpu_context(text); }, nullptr);
    llama_backend_init();
    Inference engine;
    engine.load(argv[1], true, nullptr, 3, LLAMA_LOAD_MODE_MMAP, true);
    const std::string prefix = "【背景信息】\n";
    const auto image = [](std::istream &lines) {
        std::string prompt =
            "相邻编号行来自同一张图片。\n保留所有行号，逐行翻译，不要合并或添加行。 未知的品牌名请保留原文。\n"
            "\n请结合背景信息将以下文本翻译为简体中文。\n\n【待翻译文本】\n";
        int index = 0;
        for (std::string line; std::getline(lines, line);) {
            if (index) prompt += '\n';
            prompt += std::to_string(++index) + ". " + line;
        }
        return prompt;
    };
    std::istringstream seven(
        "新宿駅 南口\n営業時間 9:00〜20:00\n入場券 800円\n小学生 300円\n"
        "お支払いは現金のみ\n毎週火曜日は休館\nご来場ありがとうございます\n");
    const std::vector<std::string> prompts = {
        "Translate the following text into English. Note that you should only output the translated result"
        " without any additional explanation:\n\nすみません、駅はどこですか？",
        image(seven), image(receipt),
    };
    if (mode == 3) {
        const auto run = [&](const std::string &body, const std::string &instruction,
                             Inference::WarmMode variant, int microbatch = 256, int cap = 768) {
            std::vector<llama_token> ids;
            llama_token stop = LLAMA_TOKEN_NULL;
            const auto stats = engine.translate(body, 3, [](const char *, int) {}, cap, instruction,
                Inference::Sampling::Greedy, LLAMA_DEFAULT_SEED, {4, microbatch, true, true, true},
                false, &ids, variant, &stop);
            if (ids.empty() || ids.size() != static_cast<size_t>(stats.decode_tokens) ||
                ids.size() > static_cast<size_t>(cap) || stats.hit_limit != (stop == LLAMA_TOKEN_NULL) ||
                (cap == 768 && stats.hit_limit) || stats.draft_accepted < 0 ||
                stats.draft_proposed < stats.draft_accepted) {
                throw std::runtime_error("Warm probe generated invalid tokens or counters.");
            }
            ids.push_back(stop);
            return std::make_pair(std::move(ids), stats);
        };
        using Mode = Inference::WarmMode;
        const auto full = run(prompts[1], prefix, Mode::NoPrefix);
        int baseline_matches = 1;
        for (int trial = 0; trial < 2; ++trial) {
            baseline_matches += run(prompts[1], prefix, Mode::NoPrefix).first == full.first;
        }
        if (baseline_matches != 3) {
            std::cerr << "Full-length baseline was not repeatable: " << baseline_matches << "/3\n";
        }
        const auto reuse = run(prompts[1], prefix, Mode::Default);
        if (reuse.second.reused_tokens == 0) return 1;
        const auto first = run(prompts[1], prefix, Mode::Draft);
        const auto repeat = run(prompts[1], prefix, Mode::Draft);
        if (first.second.draft_proposed + repeat.second.draft_proposed <=
            first.second.draft_accepted + repeat.second.draft_accepted || repeat.second.draft_accepted == 0) return 1;
        std::cout << "Complete baseline matches: " << baseline_matches << "/3; generated: " << full.second.decode_tokens
                  << "; reuse/first/repeat match: " << (reuse.first == full.first) << '/' << (first.first == full.first)
                  << '/' << (repeat.first == full.first) << "; full first draft proposed/accepted/rejected: "
                  << first.second.draft_proposed << '/' << first.second.draft_accepted << '/'
                  << first.second.draft_proposed - first.second.draft_accepted << "; repeat draft proposed/accepted/rejected: "
                  << repeat.second.draft_proposed << '/' << repeat.second.draft_accepted << '/'
                  << repeat.second.draft_proposed - repeat.second.draft_accepted << '\n';
        const auto changed = run(prompts[1], "【背景信息】\n商业告示。\n", Mode::Draft, 256, 16);
        if (changed.second.reused_tokens != 0) return 1;
        const auto changed_full = run(prompts[1], "【背景信息】\n商业告示。\n", Mode::NoPrefix, 256, 16);
        const auto rebuilt = run(prompts[1], "【背景信息】\n商业告示。\n", Mode::Default, 128, 16);
        if (rebuilt.second.reused_tokens != 0 || rebuilt.second.context_ms <= 0) return 1;
        engine.load(argv[1], true, nullptr, 3, LLAMA_LOAD_MODE_MMAP, true);
        const auto reloaded = run(prompts[1], "【背景信息】\n商业告示。\n", Mode::Default, 256, 16);
        if (reloaded.second.reused_tokens != 0 || reloaded.second.context_ms <= 0) return 1;
        std::cout << "Changed prefix/rebuilt/reloaded match no-prefix control (diagnostic): "
                  << (changed.first == changed_full.first) << '/' << (rebuilt.first == changed_full.first)
                  << '/' << (reloaded.first == changed_full.first) << '\n';
        std::cout << "PASS: full-length draft rejection and EOG; prefix change, context rebuild and model reload\n";
        return 0;
    }
    std::cout << "case\tmode\trun\tprompt\tprefilled\tdecode\treused\tproposed\taccepted\tn_seq\t"
                 "prefill_tps\tdecode_tps\teffective_tps\tfirst_ms\twall_ms\n";
    for (size_t index = 0; index < prompts.size(); ++index) {
        for (int run = 0; run < 6; ++run) {
            if (mode == 4 && index != 0 && run > 0) {
                engine.translate(prompts[index], 3, [](const char *, int) {}, 1, prefix, Inference::Sampling::Greedy,
                    LLAMA_DEFAULT_SEED, {4, 256, true, true, true});
            }
            std::vector<llama_token> ids;
            const auto start = std::chrono::steady_clock::now();
            const auto stats = engine.translate(prompts[index], 3, [](const char *, int) {}, 768,
                index == 0 ? "" : prefix, Inference::Sampling::Greedy,
                LLAMA_DEFAULT_SEED, {4, 256, true, true, true}, false, &ids, static_cast<Inference::WarmMode>(mode == 4 ? 2 : mode));
            const auto wall = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - start).count();
            if (stats.hit_limit || ids.size() != stats.decode_tokens || ids.empty()) return 1;
            for (const auto token : ids) trace << token << '\t';
            trace << '\n';
            std::cout << index << '\t' << mode << '\t' << run << '\t'
                      << stats.prefill_tokens + stats.reused_tokens << '\t' << stats.prefill_tokens << '\t'
                      << stats.decode_tokens << '\t' << stats.reused_tokens << '\t'
                      << stats.draft_proposed << '\t' << stats.draft_accepted << '\t'
                      << "1\t" << stats.prefill_per_second << '\t' << stats.decode_per_second << '\t'
                      << stats.decode_tokens * 1000 / wall << '\t' << stats.first_token_ms << '\t' << wall << std::endl;
        }
    }
}
