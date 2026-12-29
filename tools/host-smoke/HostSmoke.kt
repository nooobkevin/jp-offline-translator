import io.github.nooobkevin.jpoffline.Language
import io.github.nooobkevin.jpoffline.textRequest
import io.github.nooobkevin.jpoffline.translationChunks

private val kana = Regex("[\\p{IsHiragana}\\p{IsKatakana}]")
private val han = Regex("\\p{IsHan}")

private data class Case(val name: String, val input: String, val target: Language, val accepts: (String) -> Boolean)

fun main(args: Array<String>) {
    val station = "すみません、駅はどこですか？"
    val cases = listOf(
        Case("JA→EN", station, Language.English) {
            it.contains("station", ignoreCase = true) && !kana.containsMatchIn(it) && !han.containsMatchIn(it)
        },
        Case("JA→zh-Hant", station, Language.TraditionalChinese) {
            han.containsMatchIn(it) && !kana.containsMatchIn(it) && "車站" in it
        },
        Case("JA→zh-Hans", "切符売り場はどこですか？", Language.SimplifiedChinese) {
            !kana.containsMatchIn(it) && "票" in it && "哪" in it && it.none { char -> char in "買賣處裡" }
        },
        Case("EN→JA polite", "How do I say 'where is the station' politely in Japanese?", Language.English) {
            "駅" in it && listOf("ですか", "ますか", "でしょうか").any(it::contains)
        },
    )
    val prompts = cases.map { case ->
        val request = textRequest(case.input, case.target)
        request.prompt(translationChunks(request.text).single())
    }
    println("CPU ${System.getProperty("os.arch")}: host tok/s, not vivo performance.")
    println("Sampler: temp=0.7 top_p=0.6 top_k=20 repeat=1.05 threads=4 (app settings)")
    val process = ProcessBuilder(args.toList() + prompts)
        .redirectError(ProcessBuilder.Redirect.INHERIT).start()
    val results = process.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }.split('\u0000')
    val status = process.waitFor()
    val failures = cases.mapIndexedNotNull { index, case ->
        val output = results.getOrElse(index) { "" }
        println("${case.name}: $output")
        case.name.takeUnless { case.accepts(output) }
    }
    check(status == 0 && results.size == cases.size + 1 && results.last().isEmpty()) {
        "Native smoke failed (exit $status)."
    }
    check(failures.isEmpty()) { "Unexpected translations: ${failures.joinToString()}" }
}
