package app.migaku.bridge.core

import java.text.Normalizer
import java.util.Locale

/** Dependency-free shared-core spike ported from bridge/core.py. */
class TargetLanguageFilter(private val target: LearningLanguage) {
    fun process(event: CaptureEvent) = FilterResult(event.eventId, target, processText(event.rawText))

    fun processText(text: String): List<TextDecision> = splitSentences(text).flatMap { sentence ->
        val spans = when {
            target == LearningLanguage.FRENCH && hasEnglishMarker(sentence) -> splitFrenchMixed(sentence)
            target != LearningLanguage.FRENCH && hasEnglishMarker(sentence) &&
                (HAN.containsMatchIn(sentence) || target == LearningLanguage.JAPANESE && KANA.containsMatchIn(sentence)) ->
                splitCjkMixed(sentence)
            else -> listOf(sentence)
        }
        spans.map(::classify)
    }

    private fun classify(raw: String): TextDecision {
        val text = normalize(raw)
        if (text.isEmpty()) return reject(text, null, 0.0, "empty")
        val han = HAN.findAll(text).count()
        val kana = KANA.findAll(text).count()
        when (target) {
            LearningLanguage.JAPANESE -> {
                if (kana > 0 && han + kana >= 2) return accept(text, "ja", minOf(.99, .78 + kana.toDouble() / (han + kana) * .2), "kana-script")
                if (han >= 8) return accept(text, "ja", .57, "han-only-selected-target-prior")
                if (han >= 2) return reject(text, null, .35, "ambiguous-han-only")
                return reject(text, null, .08, "no-japanese-script")
            }
            LearningLanguage.CHINESE -> {
                if (kana > 0) return reject(text, "ja", .99, "japanese-kana-present")
                if (han < 2) return reject(text, null, .2, "insufficient-han-context")
                val context = chineseCues.sumOf { cue -> text.countSubstring(cue) }
                val distinctive = text.count { it in traditionalOnly || it in simplifiedOnly }
                if (context >= 2) return accept(text, "zh", .78, "chinese-lexical-context")
                if ((distinctive == 0 || han < 4 && distinctive < 2) && han >= 8)
                    return accept(text, "zh", .57, "han-only-selected-target-prior")
                if (distinctive == 0 || han < 4 && distinctive < 2) return reject(text, null, .45, "ambiguous-han-only")
                return accept(text, "zh", minOf(.97, .62 + .08 * distinctive + .02 * (han - 2)), "han-script")
            }
            LearningLanguage.FRENCH -> return classifyFrench(text, han, kana)
        }
    }

    /** True only for unresolved text that can safely borrow evidence from its own semantic group. */
    fun isContextuallyAmbiguous(text: String): Boolean {
        val decisions = processText(text)
        if (decisions.isEmpty() || decisions.any { it.accepted }) return false
        val allowedReason = when (target) {
            LearningLanguage.CHINESE -> "rejected:ambiguous-han-only"
            LearningLanguage.JAPANESE -> "rejected:ambiguous-han-only"
            LearningLanguage.FRENCH -> "rejected:ambiguous-latin-text"
        }
        if (decisions.any { it.reason != allowedReason }) return false
        return when (target) {
            LearningLanguage.CHINESE -> HAN.containsMatchIn(text) && !KANA.containsMatchIn(text)
            LearningLanguage.JAPANESE -> HAN.containsMatchIn(text) || KANA.containsMatchIn(text)
            LearningLanguage.FRENCH -> LATIN.containsMatchIn(text)
        }
    }

    /**
     * Returns the filter reason when statistical language evidence can safely
     * resolve this text. Includes long Han-only text accepted only by the
     * selected-target prior, whose score is intentionally below the unattended
     * delivery threshold.
     */
    fun languageEvidenceReason(text: String): String? {
        val decisions = processText(text)
        if (decisions.isEmpty()) return null
        val allowed = when (target) {
            LearningLanguage.CHINESE, LearningLanguage.JAPANESE -> setOf(
                "rejected:ambiguous-han-only",
                "han-only-selected-target-prior",
            )
            LearningLanguage.FRENCH -> setOf("rejected:ambiguous-latin-text")
        }
        if (decisions.any { decision ->
                decision.reason !in allowed ||
                    decision.reason == "han-only-selected-target-prior" &&
                    decision.confidence >= StableTextCaptureGate.DEFAULT_MINIMUM_CONFIDENCE
            }
        ) return null
        return decisions.first().reason
    }

    private fun classifyFrench(text: String, han: Int, kana: Int): TextDecision {
        if (han + kana > 0) return reject(text, null, .98, "non-latin-script")
        val form = text.lowercase(Locale.ROOT).trim(*" \t\r\n.,;:!?…—–-()[]{}\"“”'’".toCharArray())
        if (form in frenchShortItems) return accept(text, "fr", .92, "distinctive-french-short-form")
        val words = WORD.findAll(text).map { it.value.lowercase(Locale.ROOT).trim(' ', '\'', '’', '-', '_') }.toSet()
        val french = words.count { it in frenchWords }
        val english = words.count { it in englishMarkers }
        val competingLanguageWordCount = words.count { it in otherLatinLanguageMarkers }
        val hasCompetingLanguageMarker = competingLanguageWordCount > 0 ||
            text.any { it in nonFrenchLatinMarkers }
        // A shared French word such as "que" or "non" is not enough to
        // override explicit evidence for Spanish, Italian, Portuguese or
        // German. Keep ordinary mixed text eligible when it has multiple
        // French lexical anchors; statistical language ID can resolve
        // unmarked/short spans that remain ambiguous below.
        if ((competingLanguageWordCount > 0 && competingLanguageWordCount >= french) ||
            (hasCompetingLanguageMarker && french < 2)
        ) {
            return reject(text, null, .96, "other-latin-language-marker")
        }
        val accents = text.count { it in frenchMarks }
        val latin = LATIN.containsMatchIn(text)
        if (!latin) return reject(text, null, .05, "no-latin-text")
        if (accents > 0) {
            if (english > 0 && english >= french) return reject(text, null, .8, "english-context")
            if (french > 0) return accept(text, "fr", .82, "french-diacritic-and-lexical-context")
            // Accents overlap across French, German, Italian and other languages.
            // Unknown accented text stays ambiguous until there is lexical or
            // statistical evidence, rather than being accepted from punctuation alone.
            return reject(text, null, .44, "ambiguous-latin-text")
        }
        if (french >= 1 && french > english) return accept(text, "fr", minOf(.88, .66 + .08 * french), "french-lexical-cues")
        if (english > 0 && english >= french) return reject(text, null, minOf(.95, .72 + .04 * english), "english-context")
        return reject(text, null, .32, "ambiguous-latin-text")
    }

    private fun splitFrenchMixed(sentence: String): List<String> {
        val markers = (WORD.findAll(sentence).filter { it.value.lowercase(Locale.ROOT) in englishMarkers }.toList() +
            FRENCH_SHORT.findAll(sentence).toList()).sortedWith(compareBy<MatchResult> { it.range.first }.thenByDescending { it.value.length })
        val nonOverlapping = mutableListOf<MatchResult>()
        for (match in markers) if (nonOverlapping.isEmpty() || match.range.first > nonOverlapping.last().range.last) nonOverlapping += match
        if (nonOverlapping.isEmpty()) return listOf(sentence)
        val spans = mutableListOf<String>()
        var cursor = 0
        for (match in nonOverlapping) {
            normalize(sentence.substring(cursor, match.range.first)).trim(*MIXED_TRIM.toCharArray()).takeIf(String::isNotEmpty)?.let(spans::add)
            spans += match.value
            cursor = match.range.last + 1
        }
        normalize(sentence.substring(cursor)).trim(*MIXED_TRIM.toCharArray()).takeIf(String::isNotEmpty)?.let(spans::add)
        return spans
    }

    private fun splitCjkMixed(sentence: String): List<String> {
        val script = if (target == LearningLanguage.JAPANESE) CJK else HAN
        val matches = script.findAll(sentence).toList()
        if (matches.isEmpty()) return listOf(sentence)
        var end = matches.last().range.last + 1
        while (end < sentence.length && sentence[end] in TRAILING_CJK_PUNCTUATION) end++
        val targetSpan = sentence.substring(matches.first().range.first, end)
        val markers = WORD.findAll(targetSpan).filter { it.value.lowercase(Locale.ROOT) in englishMarkers }.toList()
        if (markers.isEmpty()) return listOf(targetSpan)
        val spans = mutableListOf<String>()
        var cursor = 0
        for (match in markers) {
            normalize(targetSpan.substring(cursor, match.range.first)).trim(*MIXED_TRIM.toCharArray()).takeIf(String::isNotEmpty)?.let(spans::add)
            spans += match.value
            cursor = match.range.last + 1
        }
        normalize(targetSpan.substring(cursor)).trim(*MIXED_TRIM.toCharArray()).takeIf(String::isNotEmpty)?.let(spans::add)
        return spans
    }

    private fun splitSentences(text: String): List<String> = SENTENCE_SPLIT.split(text).map(::normalize).filter(String::isNotEmpty)
    private fun hasEnglishMarker(text: String): Boolean = WORD.findAll(text).any { it.value.lowercase(Locale.ROOT) in englishMarkers }

    private fun accept(text: String, language: String, confidence: Double, reason: String): TextDecision =
        if (confidence >= if (target == LearningLanguage.FRENCH) .65 else .55) TextDecision(text, true, language, confidence, reason)
        else reject(text, language, confidence, reason)

    private fun reject(text: String, language: String?, confidence: Double, reason: String) =
        TextDecision(text, false, language, confidence, "rejected:$reason")

    companion object {
        // Preserve language-significant compatibility forms such as full-width
        // Chinese/Japanese punctuation. NFC composes accents without folding
        // those characters to ASCII as NFKC does.
        fun normalize(value: String): String = Normalizer.normalize(value, Normalizer.Form.NFC)
            .replace("\u200b", "").replace("\ufeff", "").replace(URL, " ")
            .replace(Regex("[\\t\\u00a0 ]+"), " ")
            .replace(Regex("\\s+([,.;:!?，。；：！？、])"), "$1").trim()

        private val SENTENCE_SPLIT = Regex("(?<=[.!?。！？…])\\s+|[\\r\\n]+")
        private val URL = Regex("https?://\\S+|www\\.\\S+", RegexOption.IGNORE_CASE)
        private val HAN = Regex("[\\u3400-\\u4dbf\\u4e00-\\u9fff\\uf900-\\ufaff]")
        private val KANA = Regex("[\\u3040-\\u30ff\\u31f0-\\u31ff]")
        private val CJK = Regex("[\\u3040-\\u30ff\\u31f0-\\u31ff\\u3400-\\u4dbf\\u4e00-\\u9fff\\uf900-\\ufaff]")
        private val LATIN = Regex("[A-Za-zÀ-ÖØ-öø-ÿŒœÆæ]", RegexOption.IGNORE_CASE)
        private val WORD = Regex("[A-Za-zÀ-ÖØ-öø-ÿŒœÆæ]+(?:['’][A-Za-zÀ-ÖØ-öø-ÿŒœÆæ]+)*(?:-[A-Za-zÀ-ÖØ-öø-ÿŒœÆæ]+)*")
        private val frenchMarks = "àâçéèêëîïôùûüÿœæÀÂÇÉÈÊËÎÏÔÙÛÜŸŒÆ".toSet()
        private val frenchShortItems = setOf("bonjour", "merci", "oui", "non", "au revoir", "rendez-vous", "d'accord", "c'est", "c'est bon", "s'il vous plaît", "à bientôt", "j'aime", "j'adore", "mais", "café", "déjà", "école", "français", "très", "été", "ça", "où")
        private val FRENCH_SHORT = Regex("(?<![A-Za-zÀ-ÖØ-öø-ÿŒœÆæ])(?:${frenchShortItems.sortedByDescending(String::length).joinToString("|") { Regex.escape(it) }})(?:[,.!?…])?(?![A-Za-zÀ-ÖØ-öø-ÿŒœÆæ])", RegexOption.IGNORE_CASE)
        private val frenchWords = setOf("alors", "avec", "bonjour", "c'est", "dans", "des", "elle", "elles", "il", "ils", "est", "être", "fait", "je", "j'ai", "nous", "on", "sont", "pas", "pour", "que", "qui", "quoi", "suis", "vous", "une", "mais", "parce", "comment", "pourquoi", "merci", "oui", "non", "le", "la", "les", "un", "du", "au", "aux", "mon", "ma", "mes", "ton", "ça", "connais", "sais", "rendez-vous", "aujourd'hui", "d'accord", "bientôt", "voilà", "très", "où", "quand", "déjà")
        private val nonFrenchLatinMarkers = "ßãõñ¿¡äöåø".toSet()
        private val otherLatinLanguageMarkers = setOf(
            // German markers with a useful contrast against French.
            "aber", "auch", "das", "dass", "der", "die", "ein", "eine", "für", "ich", "ist", "nicht", "schön", "und",
            // Spanish words not shared with the French lexical cue list.
            "hacer", "hoy", "mañana", "pero", "qué", "quiero", "quieres", "vayas", "vamos", "muy", "sé", "estoy", "estás",
            // Portuguese forms whose spelling or common function words distinguish them.
            "amanhã", "estou", "estão", "muito", "obrigada", "obrigado", "você", "vocês",
            // Italian lexical markers; "non" alone remains potentially French.
            "cosa", "oggi", "sono", "voglio", "grazie", "perché", "perche", "questo", "questa", "della",
        )
        private val englishMarkers = setOf("the", "and", "this", "that", "with", "you", "your", "what", "when", "where", "is", "are", "for", "from", "but", "not", "i", "we", "they", "he", "she", "it", "my", "our", "their", "them", "these", "those", "there", "here", "then", "than", "to", "of", "by", "in", "at", "if", "because", "while", "although", "though", "would", "could", "should", "will", "can", "do", "does", "did", "have", "has", "had", "was", "were", "been", "being", "also", "just", "only", "very", "good", "bad", "test", "example", "article", "settings", "feature", "showed", "saw", "see", "like", "love", "think", "know", "want", "need", "make", "take", "get", "got", "said", "says", "tell", "told", "went", "go", "come", "came", "left", "use", "used", "open", "close", "right", "please", "hello", "thanks", "thank", "new", "old", "useful", "english", "sentence", "page", "screen", "button", "click", "check", "you'll", "you've", "you're", "you'd", "i'm", "i've", "i'll", "don't", "doesn't", "didn't", "it's", "we're", "they're", "he's", "she's", "can't", "won't")
        // Common simplified/traditional contrasts help short chat lines that contain
        // too little context for sentence-level language identification.
        private val traditionalOnly = "體國學會時發現說這為麼點門開關讀聽書車電腦臺裡與無經過".toSet()
        private val simplifiedOnly = "体国学会时发现说这为么点东门开关语读听书车电后里与无长经过".toSet()
        private val chineseCues = listOf(
            "今天", "明天", "公園", "公园", "晚上", "回家", "我們", "我们", "學校", "学校", "現在", "现在",
            "出發", "出发", "看到", "消息", "中文", "這是", "这是", "我在", "我們在", "我们在",
            "但是", "還是", "还是", "為什麼", "为什么", "怎麼", "怎么", "可以", "知道", "真的",
            "這個", "这个", "這裏", "这里", "功能", "很好", "沒有", "没有", "因為", "因为", "所以", "如果",
        )
        private const val MIXED_TRIM = " \t\r\n:;,-—–"
        private const val TRAILING_CJK_PUNCTUATION = "。！？!?…」』】）)]}”’\"'"

        private fun String.countSubstring(needle: String): Int {
            var found = 0
            var cursor = 0
            while (true) {
                val index = indexOf(needle, cursor)
                if (index < 0) return found
                found++
                cursor = index + needle.length
            }
        }
    }
}
