package io.github.nooobkevin.jpoffline

import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale

private data class Sample(val id: String, val file: File, val synthetic: Boolean)

private fun sampleLayout(sample: Sample): Pair<List<OcrLine>, ImageSize?> {
    val text = sample.file.readLines().filter(String::isNotBlank)
    val plain = text.mapIndexed { row, value -> OcrLine(value, 0, row, row + 1) }
    val tsv = sample.file.resolveSibling(sample.file.nameWithoutExtension + ".tsv")
    if (!tsv.isFile) return plain to null
    val rows = tsv.useLines { it.drop(1).map { row -> row.split('\t', limit = 12) }
        .filter { it.size == 12 && it[0] in listOf("1", "4") }.toList() }
    val page = rows.firstOrNull { it[0] == "1" } ?: return plain to null
    val boxes = rows.filter { it[0] == "4" }
    if (boxes.size != text.size) return plain to null
    val lines = boxes.mapIndexed { index, box ->
        val (left, top, width, height) = box.subList(6, 10).map(String::toInt)
        val bounds = ImageRect(left.toFloat(), top.toFloat(), (left + width).toFloat(), (top + height).toFloat())
        OcrLine(text[index], left, top, top + height, bounds.quad(), box[2].toInt())
    }
    return lines to ImageSize(page[8].toFloat(), page[9].toFloat())
}

private class RegressionEngine(executable: String, model: String, sampling: String, seed: String) : AutoCloseable {
    private val process = ProcessBuilder(executable, model, sampling, seed).redirectError(ProcessBuilder.Redirect.INHERIT).start()
    private val input = process.inputStream.buffered()
    private val requests = process.outputStream.buffered()

    val loadMs = response().toDouble()

    private fun response(): String {
        val bytes = ByteArrayOutputStream()
        while (true) {
            val value = input.read()
            check(value != -1) { "Host engine stopped unexpectedly." }
            if (value == 0) return bytes.toString(Charsets.UTF_8.name())
            bytes.write(value)
        }
    }

    private fun send(prompt: ImagePrompt, operation: String) {
        requests.write(operation.encodeToByteArray())
        requests.write(0)
        for (field in listOf(prompt.prefix, prompt.body, prompt.cap.toString())) {
            requests.write(field.replace('\u0000', ' ').encodeToByteArray())
            requests.write(0)
        }
        requests.flush()
    }

    fun fits(prompt: ImagePrompt): Boolean {
        send(prompt, "fit")
        return response() == "1"
    }

    fun translate(prompt: ImagePrompt): Pair<List<Int>, ByteArray> {
        send(prompt, "translate")
        return response().split('\t').map(String::toInt) to response().encodeToByteArray()
    }

    override fun close() {
        requests.close()
        check(process.waitFor() == 0)
    }
}

private fun Double.seconds(): String = String.format(Locale.US, "%.3f", this)

fun main(args: Array<String>) {
    val (executable, model, output, receipt, list) = args
    val mode = when (val choice = args.getOrNull(5).orEmpty()) {
        "" -> null
        "production" -> defaultImagePromptMode
        else -> ImagePromptMode.valueOf(choice)
    }
    val abFormat = args.getOrNull(7)?.takeIf(String::isNotEmpty)?.let(ImagePromptMode::valueOf)
    val samples = listOf(Sample("synthetic", File(receipt), true)).filter { it.file.isFile } +
        File(list).readLines().map { Sample(File(it).nameWithoutExtension, File(it), false) }
    val selected = args.getOrNull(6)?.toIntOrNull()?.let { samples.take(it + 1) } ?: samples
    check(selected.isNotEmpty())
    File(output).printWriter().use { metrics ->
        metrics.println("image\tmode\tsampler\tseed\tocr_lines\ttranslated_lines\tunique_chunks\tprimary_requests\tprefill\tdecode\tcached\trequests\tfallback_requests\tfallback_rows\tkept_original_chunks\tunchanged_lines\tglossary_hits\tglossary_expected\thost_wall_s\thost_load_ms\tvivo_cpu_cold_est_s\tvivo_cpu_warm_est_s\tmissing_rows\tamounts_preserved\tamounts_expected\tgeometry\tkept_rows\tunits")
        val experiments = if (mode == null) {
            val formats = abFormat?.let(::listOf) ?: ImagePromptMode.entries
            formats.map { Triple(it, "greedy", "0") } +
                formats.flatMap { variant -> listOf("7", "29", "71").map { Triple(variant, "card", it) } }
        } else listOf(Triple(mode, "greedy", "0"))
        for ((variant, sampler, seed) in experiments) {
            RegressionEngine(executable, model, sampler, seed).use { engine ->
                selected.forEachIndexed { index, sample ->
                    val start = System.nanoTime()
                    val (rawLines, size) = sampleLayout(sample)
                    val layout = size?.let { layoutOcr(rawLines, it) }
                    val lines = layout?.map(OcrUnit::line) ?: rawLines
                    val plan = imageBatchPlan(lines, null)
                    val translations = sortedMapOf<Int, String>()
                    var prefill = 0
                    var decode = 0
                    var cached = 0
                    val target = Language.SimplifiedChinese
                    val custom = System.getenv("JP_IMAGE_TERMS")?.let(::File)?.takeIf { it.isFile && it.length() <= 8192 }
                        ?.readText()?.let { imageTerminology(it, target) }.orEmpty()
                    val results = runImageBatches(plan, target, {}, translate = { prompt, sink ->
                        val (stats, text) = engine.translate(prompt)
                        prefill += stats[0]
                        decode += stats[1]
                        cached += stats[2]
                        sink(text)
                        stats[3] != 0
                    }, mode = variant, fits = engine::fits, customTerms = custom) { row, value -> translations[row] = value }
                    val elapsed = (System.nanoTime() - start) / 1e9
                    val warm = prefill / 160.5 + decode / 18.24
                    val unchanged = plan.parts.keys.count { plan.originals[it] == translations[it] }
                    val terms = pageGlossary(plan.parts.keys.map(plan.originals::getValue), target, custom)
                    val matches = plan.parts.keys.flatMap { row ->
                        terms.filter { it.source in plan.originals.getValue(row) }
                            .map { it to translations[row].orEmpty() }
                    }
                    val hits = matches.count { (match, translation) -> translation.contains(match.translation, ignoreCase = true) }
                    val missing = plan.originals.keys.filter { translations[it].isNullOrBlank() }
                        .sumOf { lines[it].sourceRows }
                    val retainedAmounts = plan.amounts + plan.untouched.mapNotNull { (row, source) ->
                        imageTrailingAmount(source)?.takeIf { source.removeSuffix(it).any(Char::isLetter) }
                            ?.let { row to it }
                    }
                    val amounts = retainedAmounts.count { (row, value) -> translations[row]?.endsWith(value) == true }
                    metrics.println(listOf(sample.id, variant, sampler, seed, rawLines.size, plan.parts.size,
                        plan.copies.size, results.initialRequests, prefill, decode, cached,
                        results.initialRequests + results.fallbackRequests, results.fallbackRequests, results.fallbackRows,
                        results.keptOriginal, unchanged, hits, matches.size,
                        (elapsed + if (index == 0) engine.loadMs / 1000 else 0.0).seconds(),
                        if (index == 0) engine.loadMs else 0.0, (6.31 + warm).seconds(), warm.seconds(),
                        missing, amounts, retainedAmounts.size, size != null, lines.sumOf(OcrLine::sourceRows),
                        lines.size).joinToString("\t"))
                    metrics.flush()
                    if (sample.synthetic) {
                        val synthetic = File(File(output).parentFile, "synthetic-$variant-$sampler-$seed.local.tsv")
                        synthetic.printWriter().use { writer ->
                            translations.forEach { (row, value) ->
                                writer.println("${row + 1}\t${lines[row].text}\t${value.replace('\n', ' ')}")
                            }
                        }
                    }
                }
            }
        }
    }
}
