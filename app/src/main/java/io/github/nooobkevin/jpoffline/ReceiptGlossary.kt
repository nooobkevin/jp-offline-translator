package io.github.nooobkevin.jpoffline

internal data class GlossaryMatch(val source: String, val translation: String, val receiptLabel: Boolean)

private data class ReceiptTerm(
    val source: String,
    val english: String,
    val simplified: String,
    val traditional: String,
    val label: Boolean = false,
) {
    fun forLanguage(target: Language): GlossaryMatch = GlossaryMatch(source, when (target) {
        Language.English -> english
        Language.SimplifiedChinese -> simplified
        Language.TraditionalChinese -> traditional
        Language.Japanese -> source
    }, label)
}

private val receiptTerms = listOf(
    ReceiptTerm("お預り", "Amount received", "实收", "實收", true),
    ReceiptTerm("お預かり", "Amount received", "实收", "實收", true),
    ReceiptTerm("お釣り", "Change", "找零", "找零", true),
    ReceiptTerm("小計", "Subtotal", "小计", "小計", true),
    ReceiptTerm("合計", "Total", "合计", "合計", true),
    ReceiptTerm("税込", "Tax included", "含税", "含稅", true),
    ReceiptTerm("内税", "Included tax", "内含税", "內含稅", true),
    ReceiptTerm("値引き", "Discount", "折扣", "折扣", true),
    ReceiptTerm("領収書", "Receipt", "收据", "收據", true),
    ReceiptTerm("ココカラファイン", "Cocokara Fine", "可开嘉来", "可開嘉來"),
    ReceiptTerm("キャンメイク", "CANMAKE", "CANMAKE", "CANMAKE"),
    ReceiptTerm("ビオレ", "Bioré", "碧柔", "碧柔"),
    ReceiptTerm("肌ラボ", "Hada Labo", "肌研", "肌研"),
    ReceiptTerm("ハダラボ", "Hada Labo", "肌研", "肌研"),
    ReceiptTerm("ロート", "Rohto", "乐敦", "樂敦"),
    ReceiptTerm("キュレル", "Curél", "珂润", "珂潤"),
    ReceiptTerm("ヒロインメイク", "Heroine Make", "Heroine Make", "Heroine Make"),
    ReceiptTerm("メラノCC", "Melano CC", "Melano CC", "Melano CC"),
    ReceiptTerm("マツモトキヨシ", "Matsumoto Kiyoshi", "松本清", "松本清"),
)

internal fun glossaryMatches(sources: List<String>, target: Language): List<GlossaryMatch> =
    receiptTerms.filter { term -> sources.any { it.contains(term.source) } }.map { it.forLanguage(target) }

internal fun terminologyBlock(matches: List<GlossaryMatch>, target: Language): String {
    if (matches.isEmpty()) return ""
    val heading = if (target.chineseName != null) "参考下面的翻译：" else "Reference the following translations:"
    val cue = if (target.chineseName != null) " 翻译成 " else " translates to "
    return matches.joinToString("\n", prefix = "$heading\n", postfix = "\n") { it.source + cue + it.translation }
}

internal fun exactGlossaryTranslation(source: String, target: Language, receipt: Boolean): String? =
    receiptTerms.firstOrNull { it.source == source && (receipt || !it.label) }?.forLanguage(target)?.translation
