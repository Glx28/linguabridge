package app.migaku.bridge.core

/** Shared sentence boundary handling for CJK punctuation, Latin punctuation, and OCR line breaks. */
object CaptureSentenceBoundary {
    private val boundary = Regex("(?<=[。！？])\\s*|(?<=[.!?…])\\s+|[\\r\\n]+")

    fun split(text: String): List<String> = boundary.split(text)
        .map(String::trim)
        .filter(String::isNotEmpty)

    fun hasMultipleUnits(text: String): Boolean = split(text).size > 1
}
