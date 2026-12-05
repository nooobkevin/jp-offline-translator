package io.github.nooobkevin.jpoffline

private val signageChinese = mapOf(
    "号室" to "房间",
    "お名前" to "姓名",
    "清掃" to "清洁",
    "営業時間" to "营业时间",
    "フロント" to "前台",
    "チェックイン" to "入住登记",
    "チェックアウト" to "退房",
    "禁煙" to "禁止吸烟",
    "定休日" to "固定休息日",
    "受付" to "接待处",
    "受付時間" to "接待时间",
    "注意" to "注意",
)

private val roomLabel = Regex("""^([0-9]{1,6})\s*号室$""")
private val numericLabel = Regex("""^([^:：]+)([:：]\s*[0-9][0-9:.,~% /–—-]*)$""")

internal fun chineseSignage(text: String): String? {
    fun term(source: String) = signageChinese[source.filterNot(Char::isWhitespace)]
    numericLabel.matchEntire(text)?.let { match ->
        term(match.groupValues[1])?.let { return it + match.groupValues[2] }
    }
    val label = text.trimEnd(':', '：')
    val punctuation = text.substring(label.length)
    term(label)?.let { return it + punctuation }
    return roomLabel.matchEntire(label)?.let { "${it.groupValues[1]}号房$punctuation" }
}
