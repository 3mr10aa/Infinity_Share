package app.continuum.share

/** التبويبات بمفاتيح ثابتة، عشان الفتحة الجديدة ميزحلقش الاختيار المحفوظ. */
enum class Tab(val key: String, val glyph: String) {
    SEND("send", "\u21e7"),
    RECEIVE("receive", "\u21e9"),
    CAMERA("camera", "\u25a3"),
    DEVICES("devices", "\u25c9"),
    SETTINGS("settings", "\u2699");

    companion object {
        fun from(key: String?): Tab = entries.firstOrNull { it.key == key } ?: SEND
        val bar: List<Tab> = listOf(SEND, RECEIVE, CAMERA, DEVICES, SETTINGS)
    }
}
