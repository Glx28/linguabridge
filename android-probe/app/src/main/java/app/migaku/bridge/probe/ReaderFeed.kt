package app.migaku.bridge.probe

/** Bounded in-memory feed shared by the Android host and loopback Web reader. */
class ReaderFeed(
    private val maxEvents: Int = 500,
    private val maxVisibleItems: Int = 30,
    private val maxTextCharacters: Int = 10_000,
    private val maxRememberedOperations: Int = 1_000,
) {
    companion object {
        val languages = setOf("zh", "ja", "fr")
        val actions = setOf("append", "replace", "remove", "clear")
    }

    data class Event(
        val sequence: Long,
        val eventId: String,
        val language: String,
        val action: String,
        val text: String,
        val createdAt: Long,
    )

    data class Snapshot(
        val language: String,
        val sequence: Long,
        val revision: Long,
        val reset: Boolean,
        val events: List<Event>,
    )

    private val lock = Any()
    private var nextSequence = 0L
    private var revision = 0L
    private val history = ArrayDeque<Event>()
    private val visibleByLanguage = mutableMapOf<String, MutableList<Event>>()
    private val rememberedOperations = LinkedHashMap<OperationKey, Event>(16, .75f, true)

    init {
        require(maxEvents > 0) { "maxEvents must be positive" }
        require(maxVisibleItems > 0) { "maxVisibleItems must be positive" }
        require(maxTextCharacters > 0) { "maxTextCharacters must be positive" }
        require(maxRememberedOperations > 0) { "maxRememberedOperations must be positive" }
    }

    /** Validate and atomically publish. The returned event is the caller's event even if trim metadata was added. */
    fun publish(language: String, action: String, eventId: String, text: String): Event = synchronized(lock) {
        require(language in languages) { "language must be zh, ja, or fr" }
        require(action in actions) { "action must be append, replace, or remove" }
        require(eventId.isNotBlank() && eventId.length <= 128) { "event_id must be 1..128 characters" }
        require(text.length <= maxTextCharacters) { "text exceeds $maxTextCharacters characters" }
        require(action in setOf("remove", "clear") || text.isNotBlank()) { "append/replace text cannot be blank" }

        // HTTP clients may retry after losing the response even though the feed
        // already committed the operation. A bounded, in-process operation
        // ledger makes those retries idempotent while preserving fresh event IDs.
        val operationKey = OperationKey(language, action, eventId)
        rememberedOperations[operationKey]?.let { previous ->
            require(previous.text == text) { "event_id was reused with different text" }
            return@synchronized previous
        }

        val visible = visibleByLanguage.getOrPut(language) { mutableListOf() }
        if (action == "replace" || action == "clear") {
            visible.clear()
        } else if (action == "remove") {
            visible.removeAll { it.eventId == eventId }
        } else if (action == "append" && visible.size >= maxVisibleItems) {
            val dropped = visible.removeAt(0)
            record(Event(++nextSequence, dropped.eventId, language, "remove", "", System.currentTimeMillis()))
        }

        if (action == "clear") {
            // Erase retained captured text for this language while keeping a new clear marker so
            // already-open readers can clear their DOM and stale clients receive a reset.
            history.removeAll { it.language == language }
            rememberedOperations.keys.removeAll { it.language == language }
        }

        val event = Event(++nextSequence, eventId, language, action, text, System.currentTimeMillis())
        if (action in setOf("append", "replace")) visible.add(event)
        record(event)
        event
    }

    /** Clears visible content and retained text history for one language or all languages. */
    fun clear(language: String? = null): Int = synchronized(lock) {
        val targets = if (language == null) languages else setOf(language)
        require(targets.all { it in languages }) { "language must be zh, ja, or fr" }
        val cleared = targets.sumOf { code ->
            val count = visibleByLanguage[code].orEmpty().size
            publish(code, "clear", "clear-${code}-${System.nanoTime()}", "")
            count
        }
        cleared
    }

    fun snapshot(language: String, after: Long = 0): Snapshot = synchronized(lock) {
        require(language in languages) { "language must be zh, ja, or fr" }
        require(after >= 0) { "after must be non-negative" }
        val firstRetainedSequence = history.firstOrNull()?.sequence ?: (nextSequence + 1)
        val reset = after > 0 && after < firstRetainedSequence - 1
        val events = when {
            after == 0L || reset -> visibleByLanguage[language].orEmpty().toList()
            else -> history.filter { it.language == language && it.sequence > after }
        }
        Snapshot(language, nextSequence, revision, reset, events)
    }

    private fun record(event: Event) {
        history.addLast(event)
        while (history.size > maxEvents) history.removeFirst()
        rememberedOperations[OperationKey(event.language, event.action, event.eventId)] = event
        while (rememberedOperations.size > maxRememberedOperations) {
            val oldest = rememberedOperations.keys.firstOrNull() ?: break
            rememberedOperations.remove(oldest)
        }
        revision++
    }

    private data class OperationKey(val language: String, val action: String, val eventId: String)
}
