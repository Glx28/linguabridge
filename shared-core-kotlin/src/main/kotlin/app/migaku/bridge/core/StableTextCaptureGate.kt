package app.migaku.bridge.core

import java.util.LinkedHashMap
import java.util.Locale

/**
 * Stateful front gate for live capture adapters. It waits for a repeated,
 * unchanged target-language observation, then reserves exact text for delivery.
 * Callers must acknowledge a successful handoff with [markDelivered] or release
 * a failed handoff with [markFailed]. Callers provide a monotonic clock.
 *
 * Only decisions with confidence >= 0.65 are eligible for unattended delivery;
 * this intentionally rejects the filter's low-confidence Han-only target
 * prior, which cannot distinguish Chinese from kanji-only Japanese.
 */
class StableTextCaptureGate(
    target: LearningLanguage,
    private val stabilityWindowMillis: Long = DEFAULT_STABILITY_WINDOW_MILLIS,
    private val minimumConfidence: Double = DEFAULT_MINIMUM_CONFIDENCE,
    duplicateTtlMillis: Long? = DEFAULT_DUPLICATE_TTL_MILLIS,
    private val absenceGraceMillis: Long = DEFAULT_ABSENCE_GRACE_MILLIS,
    private val requireReappearanceAfterTtl: Boolean = true,
    private val maxPending: Int = DEFAULT_MAX_PENDING,
    private val maxRememberedDuplicates: Int = DEFAULT_MAX_REMEMBERED_DUPLICATES,
    private val duplicateHistoryStore: DuplicateHistoryStore = NoopDuplicateHistoryStore,
) {
    private var target = target
    private var duplicateTtlMillis = duplicateTtlMillis
    private var filter = TargetLanguageFilter(target)
    private val pending = LinkedHashMap<String, Candidate>()
    private val inFlight = HashMap<String, Candidate>()
    private val delivered = object : LinkedHashMap<String, Long>(16, .75f, true) {}
    private val visibleBySurface = HashMap<String, Set<String>>()
    private val visibleSurfacesByText = HashMap<String, MutableSet<String>>()
    private val absentSince = HashMap<String, Long>()

    init {
        require(stabilityWindowMillis >= 700) { "automatic delivery stability must be at least 700 ms" }
        require(minimumConfidence.isFinite() && minimumConfidence in 0.0..1.0) {
            "minimum confidence must be finite and within 0..1"
        }
        require(duplicateTtlMillis == null || duplicateTtlMillis >= 0) {
            "duplicate TTL must be non-negative or null for permanent suppression"
        }
        require(absenceGraceMillis >= 0) { "absence grace must be non-negative" }
        require(maxPending > 0) { "maxPending must be positive" }
        require(maxRememberedDuplicates > 0) { "maxRememberedDuplicates must be positive" }
    }

    @Synchronized
    fun setTarget(language: LearningLanguage) {
        if (language == target) return
        target = language
        filter = TargetLanguageFilter(language)
        pending.clear()
        inFlight.clear()
        delivered.clear()
        visibleBySurface.clear()
        visibleSurfacesByText.clear()
        absentSince.clear()
    }

    /** Update the re-encounter window without discarding the delivered-text history. */
    @Synchronized
    fun setDuplicateTtl(ttlMillis: Long?) {
        require(ttlMillis == null || ttlMillis >= 0) {
            "duplicate TTL must be non-negative or null for suppression during this run"
        }
        duplicateTtlMillis = ttlMillis
    }

    /** Returns newly eligible text only. No rejected or still-changing text is returned. */
    @Synchronized
    fun process(event: CaptureEvent, nowElapsedMillis: Long): List<String> {
        require(nowElapsedMillis >= 0) { "monotonic time must be non-negative" }
        val decisions = filter.processText(event.rawText)
        val accepted = LinkedHashMap<String, String>()
        decisions.asSequence()
            .filter { it.accepted && it.confidence >= minimumConfidence }
            .forEach { decision ->
                val canonical = canonicalize(decision.text)
                if (canonical.isNotEmpty()) accepted.putIfAbsent(canonical, decision.text)
            }

        val surface = event.visibilityId ?: "${event.applicationId}\u0000${event.source}"
        val block = event.contentId ?: event.applicationId
        val scope = "$surface\u0000$block"
        val prefix = "$scope\u0000"
        if (event.isSnapshot) updateVisibility(surface, accepted.keys, nowElapsedMillis)
        if (event.isSnapshot) {
            val visibleKeys = accepted.keys.map { prefix + it }.toHashSet()
            val stale = pending.keys.filter { it.startsWith(prefix) && it !in visibleKeys }
            stale.forEach(pending::remove)
        }

        val ready = ArrayList<String>()
        for ((canonical, displayText) in accepted) {
            if (inFlight.containsKey(canonical)) continue
            val key = prefix + canonical
            if (isDuplicate(canonical, nowElapsedMillis)) {
                pending.remove(key)
                continue
            }
            val candidate = pending[key]
            if (candidate == null) {
                if (pending.size >= maxPending) {
                    val oldest = pending.keys.firstOrNull()
                    if (oldest != null) pending.remove(oldest)
                }
                pending[key] = Candidate(key, nowElapsedMillis, displayText)
                continue
            }
            if (nowElapsedMillis - candidate.firstSeenAtMillis >= stabilityWindowMillis) {
                pending.remove(key)
                inFlight[canonical] = candidate
                ready += candidate.displayText
            }
        }
        return ready
    }

    @Synchronized
    fun reset() {
        pending.clear()
        inFlight.clear()
        delivered.clear()
        visibleBySurface.clear()
        visibleSurfacesByText.clear()
        absentSince.clear()
        duplicateHistoryStore.clear(target)
    }

    /** Start duplicate suppression only after the receiver accepts the handoff. */
    @Synchronized
    fun markDelivered(text: String, nowElapsedMillis: Long): Boolean {
        require(nowElapsedMillis >= 0) { "monotonic time must be non-negative" }
        val canonical = canonicalize(text)
        val candidate = inFlight.remove(canonical) ?: return false
        rememberDelivered(canonical, nowElapsedMillis)
        absentSince.remove(canonical)
        return candidate.displayText.isNotEmpty()
    }

    /** Release failed delivery so the next stable observation can retry it. */
    @Synchronized
    fun markFailed(text: String, nowElapsedMillis: Long): Boolean {
        require(nowElapsedMillis >= 0) { "monotonic time must be non-negative" }
        val canonical = canonicalize(text)
        val candidate = inFlight.remove(canonical) ?: return false
        pending[candidate.key] = candidate.copy(
            firstSeenAtMillis = (nowElapsedMillis - stabilityWindowMillis).coerceAtLeast(0),
        )
        return true
    }

    private fun updateVisibility(surface: String, current: Set<String>, now: Long) {
        val previous = visibleBySurface[surface].orEmpty()
        for (canonical in previous - current) {
            val surfaces = visibleSurfacesByText[canonical] ?: continue
            surfaces.remove(surface)
            if (surfaces.isEmpty()) {
                visibleSurfacesByText.remove(canonical)
                absentSince.putIfAbsent(canonical, now)
            }
        }
        for (canonical in current - previous) {
            visibleSurfacesByText.getOrPut(canonical) { mutableSetOf() }.add(surface)
        }
        visibleBySurface[surface] = current
    }

    private fun isDuplicate(canonical: String, now: Long): Boolean {
        val deliveredAt = delivered[canonical]
            ?: duplicateHistoryStore.findDeliveredAt(target, canonical, now)?.also {
                rememberDeliveredInMemory(canonical, it)
            }
            ?: return false
        val ttl = duplicateTtlMillis ?: return true
        if (now - deliveredAt < ttl) {
            // A return before the TTL expires is the same encounter. Clear its
            // absence marker so it cannot become eligible merely by remaining
            // visible until the TTL later expires.
            absentSince.remove(canonical)
            return true
        }
        if (!requireReappearanceAfterTtl) return false
        val absentAt = absentSince[canonical] ?: return true
        return now - absentAt < absenceGraceMillis
    }

    private fun rememberDelivered(canonical: String, now: Long) {
        rememberDeliveredInMemory(canonical, now)
        duplicateHistoryStore.recordDelivered(target, canonical, now)
    }

    private fun rememberDeliveredInMemory(canonical: String, now: Long) {
        delivered[canonical] = now
        while (delivered.size > maxRememberedDuplicates) {
            val oldest = delivered.keys.firstOrNull() ?: break
            delivered.remove(oldest)
        }
    }

    private fun canonicalize(text: String): String = TargetLanguageFilter.normalize(text).lowercase(Locale.ROOT)

    private data class Candidate(
        val key: String,
        val firstSeenAtMillis: Long,
        val displayText: String,
    )

    companion object {
        const val DEFAULT_STABILITY_WINDOW_MILLIS = 750L
        const val DEFAULT_MINIMUM_CONFIDENCE = 0.65
        const val DEFAULT_DUPLICATE_TTL_MILLIS = 3_600_000L
        const val DEFAULT_ABSENCE_GRACE_MILLIS = 1_500L
        const val DEFAULT_MAX_PENDING = 1_024
        const val DEFAULT_MAX_REMEMBERED_DUPLICATES = 10_000
    }
}
