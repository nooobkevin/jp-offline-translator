package io.github.nooobkevin.jpoffline

internal data class SyntheticQualityCase(
    val name: String,
    val lines: List<OcrLine>,
    val groups: List<List<Int>>,
    val requests: List<String>,
    val restored: List<String>,
)

internal fun qualityRow(text: String, left: Int, top: Int, width: Int, height: Int = 20, block: Int = 0): OcrLine =
    OcrLine(text, left, top, top + height,
        ImageRect(left.toFloat(), top.toFloat(), (left + width).toFloat(), (top + height).toFloat()).quad(), block)

internal val syntheticQualityCases = listOf(
    SyntheticQualityCase("bilingual_columns", listOf(
        qualityRow("植物温室は今週末まで", 12, 10, 178, block = 1),
        qualityRow("Weekend tour", 240, 13, 118),
        qualityRow("公開しています。", 13, 34, 157, block = 2),
        qualityRow("Meet by the fountain.", 240, 35, 177),
    ), listOf(listOf(0, 2), listOf(1), listOf(3)), listOf("植物温室は今週末まで公開しています。"),
        listOf("植物温室は今週末まで公開しています。", "Weekend tour", "Meet by the fountain.")),
    SyntheticQualityCase("sub_label", listOf(
        qualityRow("案内窓口", 20, 10, 100, height = 28),
        qualityRow("  Visitor Desk  ", 22, 42, 105, height = 12),
    ), listOf(listOf(0), listOf(1)), listOf("案内窓口"), listOf("案内窓口", "  Visitor Desk  ")),
    SyntheticQualityCase("mixed_room_card", listOf(
        qualityRow("２０９号室", 12, 10, 105),
        qualityRow("お名前: Zoë Park", 155, 10, 132),
        qualityRow("清掃  Room A 209 / North", 155, 34, 155),
    ), listOf(listOf(0), listOf(1), listOf(2)), emptyList(), listOf("209号房", "姓名: Zoë Park", "清洁  Room A 209 / North")),
    SyntheticQualityCase("checklist", listOf(
        qualityRow("受付", 12, 10, 90), qualityRow("Guest Services", 240, 10, 120),
        qualityRow("禁煙", 12, 34, 93), qualityRow("NO SMOKING", 240, 35, 132),
        qualityRow("定休日", 12, 58, 95), qualityRow("Monday", 240, 58, 120),
    ), listOf(listOf(0), listOf(1), listOf(2), listOf(3), listOf(4), listOf(5)), emptyList(),
        listOf("接待处", "Guest Services", "禁止吸烟", "NO SMOKING", "固定休息日", "Monday")),
    SyntheticQualityCase("ocr_repair", listOf(
        qualityRow("2 O 9号室", 12, 10, 165, block = 1),
        qualityRow("営業時間：１０：００～１８：００", 12, 60, 190, block = 2),
        qualityRow("ｶ 一 ドが２ ０ ９枚あります。", 12, 108, 192, block = 3),
    ), listOf(listOf(0), listOf(1), listOf(2)), listOf("カードが2 0 9枚あります。"),
        listOf("209号房", "营业时间:10:00~18:00", "カードが2 0 9枚あります。")),
    SyntheticQualityCase("receipt_columns", listOf(
        qualityRow("焼きいも", 12, 10, 110), qualityRow("¥300", 160, 10, 55),
        qualityRow("りんご茶", 12, 34, 110), qualityRow("¥420", 160, 34, 55),
    ), listOf(listOf(0), listOf(1), listOf(2), listOf(3)), listOf("焼きいも", "りんご茶"),
        listOf("焼きいも", "¥300", "りんご茶", "¥420")),
    SyntheticQualityCase("protected_spans", listOf(
        qualityRow("右は Café Étoile、左は ＲＯＯＭ A-12 です。", 12, 10, 325),
    ), listOf(listOf(0)), listOf("右は", "、左は", "です。"),
        listOf("右は Café Étoile、左は ＲＯＯＭ A-12 です。")),
)
