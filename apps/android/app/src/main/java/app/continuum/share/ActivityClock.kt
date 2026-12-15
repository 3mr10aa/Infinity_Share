package app.continuum.share

/** آخر لحظة فيها نشاط حقيقي: شاشة، إرسال، استقبال. */
object ActivityClock {
    @Volatile
    private var last = System.currentTimeMillis()

    fun touch() {
        last = System.currentTimeMillis()
    }

    fun idleMs(): Long = System.currentTimeMillis() - last
}
