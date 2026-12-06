package app.migaku.bridge.probe

import app.migaku.bridge.core.LearningLanguage
import app.migaku.bridge.core.StableTextCaptureGate
import app.migaku.bridge.core.TargetLanguageFilter
import java.text.Normalizer
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/** Joins native accessibility text and screen OCR without letting OCR replace the better source. */
internal object CaptureSourceFusion {
    fun hasConfidentTargetText(blocks: List<TextBlock>, language: LearningLanguage): Boolean {
        if (blocks.isEmpty()) return false
        val text = blocks.joinToString("\n") { it.text }
        return TargetLanguageFilter(language).processText(text).any { decision ->
            decision.accepted && decision.confidence >= StableTextCaptureGate.DEFAULT_MINIMUM_CONFIDENCE
        }
    }

    fun merge(accessibility: List<TextBlock>, ocr: List<TextBlock>): List<TextBlock> {
        if (accessibility.isEmpty()) return ocr.sortedInReadingOrder()
        if (ocr.isEmpty()) return accessibility.sortedInReadingOrder()
        val uniqueOcr = ocr.filterNot { ocrBlock ->
            accessibility.any { nativeBlock -> duplicatesSameVisibleText(nativeBlock, ocrBlock) }
        }
        return (accessibility + uniqueOcr).sortedInReadingOrder()
    }

    private fun duplicatesSameVisibleText(native: TextBlock, ocr: TextBlock): Boolean {
        val nativeText = comparisonText(native.text)
        val ocrText = comparisonText(ocr.text)
        if (nativeText.isEmpty() || ocrText.isEmpty()) return false
        if (nativeText == ocrText) return true
        if (overlapOfSmallerBounds(native, ocr) < MINIMUM_OVERLAP) return false
        if (nativeText.length >= MIN_SUBSTRING_LENGTH && ocrText.length >= MIN_SUBSTRING_LENGTH &&
            (nativeText.contains(ocrText) || ocrText.contains(nativeText))) return true
        return min(nativeText.length, ocrText.length) >= MIN_FUZZY_LENGTH &&
            editDistanceAtMost(nativeText, ocrText, maxEdits = 1)
    }

    /** Normalize OCR punctuation variants for comparison only; emitted native text stays untouched. */
    private fun comparisonText(text: String): String = Normalizer.normalize(
        TextSnapshotBuilder.normalize(text)
            .lowercase(Locale.ROOT)
            .replace('？', '?')
            .replace('！', '!')
            .replace('，', ',')
            .replace('。', '.')
            .replace('’', '\'')
            .replace('‘', '\''),
        Normalizer.Form.NFC,
    ).replace(Regex("\\s+"), "")

    private fun overlapOfSmallerBounds(first: TextBlock, second: TextBlock): Double {
        val left = max(first.left, second.left)
        val top = max(first.top, second.top)
        val right = min(first.right, second.right)
        val bottom = min(first.bottom, second.bottom)
        if (right <= left || bottom <= top) return 0.0
        val intersection = (right - left).toLong() * (bottom - top).toLong()
        val firstArea = (first.right - first.left).coerceAtLeast(0).toLong() *
            (first.bottom - first.top).coerceAtLeast(0).toLong()
        val secondArea = (second.right - second.left).coerceAtLeast(0).toLong() *
            (second.bottom - second.top).coerceAtLeast(0).toLong()
        val smallerArea = min(firstArea, secondArea)
        return if (smallerArea == 0L) 0.0 else intersection.toDouble() / smallerArea
    }

    private fun editDistanceAtMost(first: String, second: String, maxEdits: Int): Boolean {
        if (kotlin.math.abs(first.length - second.length) > maxEdits) return false
        var previous = IntArray(second.length + 1) { it }
        for (firstIndex in first.indices) {
            val current = IntArray(second.length + 1)
            current[0] = firstIndex + 1
            var rowMinimum = current[0]
            for (secondIndex in second.indices) {
                current[secondIndex + 1] = minOf(
                    current[secondIndex] + 1,
                    previous[secondIndex + 1] + 1,
                    previous[secondIndex] + if (first[firstIndex] == second[secondIndex]) 0 else 1,
                )
                rowMinimum = min(rowMinimum, current[secondIndex + 1])
            }
            if (rowMinimum > maxEdits) return false
            previous = current
        }
        return previous[second.length] <= maxEdits
    }

    private fun List<TextBlock>.sortedInReadingOrder(): List<TextBlock> =
        sortedWith(compareBy<TextBlock> { it.top }.thenBy { it.left }.thenBy { it.bottom })

    private const val MINIMUM_OVERLAP = 0.55
    private const val MIN_SUBSTRING_LENGTH = 4
    private const val MIN_FUZZY_LENGTH = 8
}
