package app.migaku.bridge.core

/**
 * Optional durable backing for successful delivery deduplication.
 *
 * Implementations return a delivery time expressed in the caller's elapsed
 * time domain. Returning null means the canonical text has not been delivered.
 */
interface DuplicateHistoryStore {
    fun findDeliveredAt(language: LearningLanguage, canonicalText: String, nowElapsedMillis: Long): Long?
    fun recordDelivered(language: LearningLanguage, canonicalText: String, deliveredAtElapsedMillis: Long)
    fun clear(language: LearningLanguage)
}

/** Default for adapters that do not provide durable duplicate history. */
object NoopDuplicateHistoryStore : DuplicateHistoryStore {
    override fun findDeliveredAt(language: LearningLanguage, canonicalText: String, nowElapsedMillis: Long): Long? = null
    override fun recordDelivered(language: LearningLanguage, canonicalText: String, deliveredAtElapsedMillis: Long) = Unit
    override fun clear(language: LearningLanguage) = Unit
}
