package splice.observability.export

/** A fixed buffer checks the complete fragment before writing; no geometric growth or partial success. */
internal class PrometheusBuffer : Appendable {
    private val bytes = ByteArray(PerfScrapeLimits.MAX_SCRAPE_TEXT_BYTES)
    private var length = 0
    var exceeded: Boolean = false
        private set

    override fun append(value: CharSequence?): PrometheusBuffer {
        val text = value ?: "null"
        if (exceeded || text.length > bytes.size - length) { exceeded = true; return this }
        text.forEach { bytes[length++] = it.code.toByte() }
        return this
    }

    override fun append(value: CharSequence?, start: Int, end: Int): PrometheusBuffer =
        append((value ?: "null").subSequence(start, end))

    override fun append(value: Char): PrometheusBuffer = append(value.toString())

    fun text(): String? = if (exceeded) null else String(bytes, 0, length, Charsets.US_ASCII)
}
