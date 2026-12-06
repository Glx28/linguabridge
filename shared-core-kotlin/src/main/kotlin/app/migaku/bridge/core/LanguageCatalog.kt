package app.migaku.bridge.core

import java.util.Locale

/** Accessibility text is available only when the foreground application exposes semantic text. */
enum class AccessibilityTextCapability {
    CONDITIONAL_ON_SOURCE_APP,
}

/** Language filtering is deliberately distinct from OCR script recognition. */
enum class TargetFilteringCapability {
    /** The existing target-specific filter can run, but it remains heuristic and confidence-gated. */
    HEURISTIC_WITH_LIMITATIONS,
    NOT_IMPLEMENTED,
}

/** A Migaku route is selectable only when the local reader and matching parser path were verified. */
enum class MigakuReaderRouteCapability {
    VERIFIED,
    NOT_IMPLEMENTED,
    UNKNOWN,
}

/**
 * A language's independent capture, OCR, filtering, and Migaku-reader capabilities.
 * [ocrScriptModelId] identifies a script recognizer, not a language classifier or installed model.
 */
data class LanguageProfile(
    val code: String,
    val englishName: String,
    val nativeName: String,
    val accessibilityText: AccessibilityTextCapability,
    val ocrScriptModelId: String?,
    val filtering: TargetFilteringCapability,
    val migakuReaderRoute: MigakuReaderRouteCapability,
    val limitation: String? = null,
) {
    /** Only languages with an implemented filter and verified reader route may auto-deliver. */
    val canSelectForAutomaticDelivery: Boolean
        get() = filtering == TargetFilteringCapability.HEURISTIC_WITH_LIMITATIONS &&
            migakuReaderRoute == MigakuReaderRouteCapability.VERIFIED
}

/**
 * Data-driven language/capability inventory for UI and adapters.
 *
 * The OCR identifier describes script recognition capability from the configured ML Kit
 * recognizers; it does not imply that the model is installed, that the language can be
 * distinguished from other languages using that script, or that Migaku accepts its route.
 */
object LanguageCatalog {
    private val entries = listOf(
        LanguageProfile(
            code = "zh", englishName = "Chinese", nativeName = "中文",
            accessibilityText = AccessibilityTextCapability.CONDITIONAL_ON_SOURCE_APP,
            ocrScriptModelId = "chinese",
            filtering = TargetFilteringCapability.HEURISTIC_WITH_LIMITATIONS,
            migakuReaderRoute = MigakuReaderRouteCapability.VERIFIED,
            limitation = "Han-only text can be ambiguous with Japanese.",
        ),
        LanguageProfile(
            code = "ja", englishName = "Japanese", nativeName = "日本語",
            accessibilityText = AccessibilityTextCapability.CONDITIONAL_ON_SOURCE_APP,
            ocrScriptModelId = "japanese",
            filtering = TargetFilteringCapability.HEURISTIC_WITH_LIMITATIONS,
            migakuReaderRoute = MigakuReaderRouteCapability.VERIFIED,
            limitation = "Kanji-only text can be ambiguous with Chinese.",
        ),
        LanguageProfile(
            code = "fr", englishName = "French", nativeName = "Français",
            accessibilityText = AccessibilityTextCapability.CONDITIONAL_ON_SOURCE_APP,
            ocrScriptModelId = "latin",
            filtering = TargetFilteringCapability.HEURISTIC_WITH_LIMITATIONS,
            migakuReaderRoute = MigakuReaderRouteCapability.VERIFIED,
            limitation = "Short French and English text can be ambiguous.",
        ),
        latin("en", "English", "English"),
        latin("de", "German", "Deutsch"),
        latin("es", "Spanish", "Español"),
        latin("it", "Italian", "Italiano"),
        latin("pt", "Portuguese", "Português"),
        latin("nl", "Dutch", "Nederlands"),
        latin("sv", "Swedish", "Svenska"),
        LanguageProfile(
            code = "ko", englishName = "Korean", nativeName = "한국어",
            accessibilityText = AccessibilityTextCapability.CONDITIONAL_ON_SOURCE_APP,
            ocrScriptModelId = "korean",
            filtering = TargetFilteringCapability.NOT_IMPLEMENTED,
            migakuReaderRoute = MigakuReaderRouteCapability.NOT_IMPLEMENTED,
            limitation = "OCR can recognize Hangul; target-language filtering and reader routing are not implemented.",
        ),
        LanguageProfile(
            code = "hi", englishName = "Hindi", nativeName = "हिन्दी",
            accessibilityText = AccessibilityTextCapability.CONDITIONAL_ON_SOURCE_APP,
            ocrScriptModelId = "devanagari",
            filtering = TargetFilteringCapability.NOT_IMPLEMENTED,
            migakuReaderRoute = MigakuReaderRouteCapability.NOT_IMPLEMENTED,
            limitation = "OCR can recognize Devanagari; target-language filtering and reader routing are not implemented.",
        ),
    )

    /** All catalog entries, including OCR-only/script-only entries that are not auto-deliverable. */
    val languages: List<LanguageProfile> = entries

    /** Safe choices for the current automatic capture → filter → Migaku-reader path. */
    val automaticTargets: List<LanguageProfile> = entries.filter(LanguageProfile::canSelectForAutomaticDelivery)

    fun find(code: String): LanguageProfile? = entries.firstOrNull { it.code.equals(code, ignoreCase = true) }

    /** Searches English names, native names, and ISO language codes. */
    fun search(query: String): List<LanguageProfile> {
        val term = query.trim().lowercase(Locale.ROOT)
        if (term.isEmpty()) return languages
        return entries.asSequence().filter { language ->
            language.code.lowercase(Locale.ROOT).contains(term) ||
                language.englishName.lowercase(Locale.ROOT).contains(term) ||
                language.nativeName.lowercase(Locale.ROOT).contains(term)
        }.sortedBy { language ->
            when (term) {
                language.code.lowercase(Locale.ROOT) -> 0
                language.englishName.lowercase(Locale.ROOT), language.nativeName.lowercase(Locale.ROOT) -> 1
                else -> 2
            }
        }.toList()
    }

    private fun latin(code: String, english: String, native: String) = LanguageProfile(
        code = code,
        englishName = english,
        nativeName = native,
        accessibilityText = AccessibilityTextCapability.CONDITIONAL_ON_SOURCE_APP,
        ocrScriptModelId = "latin",
        filtering = TargetFilteringCapability.NOT_IMPLEMENTED,
        migakuReaderRoute = MigakuReaderRouteCapability.NOT_IMPLEMENTED,
        limitation = "Latin-script OCR is available; target-language filtering and reader routing are not implemented.",
    )
}
