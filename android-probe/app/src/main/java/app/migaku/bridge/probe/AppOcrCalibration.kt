package app.migaku.bridge.probe

/** User labels apply to a semantic OCR group, never to an individual line. */
enum class OcrGroupLabel { KEEP, SEE_LESS, SPLIT }

object OcrGroupMarkingPolicy {
    /** Tapping a group again with the same mode restores its unmarked appearance. */
    fun toggle(current: OcrGroupLabel?, tapped: OcrGroupLabel): OcrGroupLabel? =
        if (current == tapped) null else tapped
}

data class OcrPreviewGroup(
    val id: String,
    val lines: List<OcrPreviewLine>,
    val visibleTargetLines: List<OcrPreviewLine>,
    val languageFilteredLines: List<OcrPreviewLine> = emptyList(),
)

data class OcrPreviewPartition(
    val groups: List<OcrPreviewGroup>,
    val languageFilteredLines: List<OcrPreviewLine>,
    val languageFilteredGroups: List<OcrPreviewGroup> = emptyList(),
)

object OcrPreviewPartitionPolicy {
    fun partition(
        lines: List<OcrPreviewLine>,
        groupingPercent: Int = 0,
        suppressedTextRules: Set<String> = emptySet(),
    ): OcrPreviewPartition {
        val aggressivelySplit = groupingPercent >= TextSnapshotBuilder.FORCE_LINE_SPLIT_PERCENT
        val previewLines = lines.flatMap { line ->
            val fragments = if (aggressivelySplit || suppressedTextRules.isNotEmpty()) {
                OcrTextSegmentationPolicy.split(line.text)
            } else listOf(line.text)
            fragments.ifEmpty { listOf(line.text) }.map { fragment ->
                val suppressed = OcrTextSegmentationPolicy.isSuppressed(fragment, suppressedTextRules)
                line.copy(
                    text = fragment,
                    accepted = line.accepted && !suppressed,
                    reason = if (suppressed) "Hidden by this app's text filter" else line.reason,
                    suppressedByAppRule = suppressed,
                )
            }
        }
        val sourceGroups = previewLines.withIndex().groupBy { indexed -> indexed.value.groupId ?: "ungrouped-${indexed.index}" }
        val groups = sourceGroups.flatMap { (baseId, indexedLines) ->
            val ordered = indexedLines.sortedWith(compareBy<IndexedValue<OcrPreviewLine>> { it.value.top }.thenBy { it.value.left })
            val visualParts = mutableListOf<MutableList<IndexedValue<OcrPreviewLine>>>()
            val forceLineSplit = groupingPercent >= TextSnapshotBuilder.FORCE_LINE_SPLIT_PERCENT
            ordered.forEach { current ->
                val previous = visualParts.lastOrNull()?.lastOrNull()
                val previousLine = previous?.value
                val currentLine = current.value
                val hasGeometry = previousLine != null && previousLine.bottom > previousLine.top && currentLine.bottom > currentLine.top
                val shouldSplit = previous != null && (forceLineSplit || hasGeometry && TextSnapshotBuilder.separatesByVisualGap(
                    previousLine!!.asTextBlock(),
                    currentLine.asTextBlock(),
                    groupingPercent.coerceIn(0, 100) / 100f,
                ))
                if (visualParts.isEmpty() || shouldSplit) visualParts.add(mutableListOf())
                visualParts.last() += current
            }
            visualParts.mapIndexed { partIndex, part ->
                val members = part.map { it.value }
                val id = if (visualParts.size == 1) baseId else "$baseId:visual:$partIndex"
                OcrPreviewGroup(
                    id = id,
                    lines = members,
                    visibleTargetLines = members.filter(OcrPreviewLine::languageAccepted),
                    languageFilteredLines = members.filterNot(OcrPreviewLine::languageAccepted),
                )
            }
        }
        return OcrPreviewPartition(
            groups = groups.filter { it.visibleTargetLines.isNotEmpty() },
            languageFilteredLines = lines.filterNot(OcrPreviewLine::languageAccepted),
            languageFilteredGroups = groups.filter { it.languageFilteredLines.isNotEmpty() },
        )
    }

    private fun OcrPreviewLine.asTextBlock() = TextBlock(text, left, top, right, bottom, semanticGroupId = groupId)
}

data class LabeledOcrGroup(
    val key: String,
    val label: OcrGroupLabel,
    val lines: List<OcrPreviewLine>,
    val visualPart: Boolean = false,
)

data class OcrCalibrationResult(
    val minimumTextHeightDp: Int,
    val confidencePercent: Int,
    val languageFilterPercent: Int,
    val groupingPercent: Int,
    val changed: Boolean,
    val keptGroupsPassing: Int,
    val seeLessGroupsFiltered: Int,
    val splitGroupsSeparated: Int,
    val keepGroupsUnmatched: Int,
    val seeLessGroupsUnmatched: Int,
    val splitGroupsUnmatched: Int,
    val satisfied: Boolean,
    val explanation: String,
) {
    val successful: Boolean get() = satisfied
}

/**
 * Finds app-scoped OCR and language thresholds, plus the grouping aggressiveness
 * needed to separate groups explicitly marked Split.
 */
object AppOcrCalibrationPolicy {
    fun calibrate(
        groups: List<LabeledOcrGroup>,
        current: AppOcrProfile,
    ): OcrCalibrationResult? {
        val usable = groups.filter { it.lines.isNotEmpty() }
        val keeps = usable.filter { it.label == OcrGroupLabel.KEEP }
        val hides = usable.filter { it.label == OcrGroupLabel.SEE_LESS }
        val splitGroups = usable.filter { it.label == OcrGroupLabel.SPLIT }
        if (keeps.isEmpty() && hides.isEmpty() && splitGroups.isEmpty()) return null
        var bestHeight = current.minimumTextHeightDp
        var bestConfidence = current.confidencePercent
        var bestLanguageFilter = current.languageFilterPercent
        var bestKept = -1
        var bestHidden = -1
        var bestCost = Int.MAX_VALUE
        // Precompute the first language-slider value at which each line passes.
        // Then explore actual decision boundaries for each height/confidence pair.
        // Keep retention is the primary objective; within that, hide as many See
        // less groups as possible, then prefer the smallest slider movement.
        val languageFloor = usable.flatMap(LabeledOcrGroup::lines).associateWith { line ->
            if (line.languageContextAccepted) 0 else {
                (0..100).firstOrNull { line.passesLanguageFilter(it) } ?: 101
            }
        }
        for (heightThreshold in 0..60) {
            for (confidenceThreshold in 0..100) {
                val keepFloors = keeps.map { group ->
                    group.lines.asSequence()
                        .filter { it.passesQuality(heightThreshold, confidenceThreshold) }
                        .minOfOrNull { languageFloor.getValue(it) } ?: 101
                }
                val hideFloors = hides.map { group ->
                    group.lines.asSequence()
                        .filter { it.passesQuality(heightThreshold, confidenceThreshold) }
                        .minOfOrNull { languageFloor.getValue(it) } ?: 101
                }
                val languageCandidates = buildSet {
                    add(current.languageFilterPercent.coerceIn(0, 100))
                    add(0)
                    add(100)
                    keepFloors.filterTo(this) { it in 0..100 }
                    hideFloors.filterTo(this) { it in 0..100 }
                    hideFloors.mapNotNullTo(this) { (it - 1).takeIf { value -> value in 0..100 } }
                }
                for (languageFilter in languageCandidates) {
                    val kept = keepFloors.count { it <= languageFilter }
                    val hidden = hideFloors.count { it > languageFilter }
                    val cost = kotlin.math.abs(heightThreshold - current.minimumTextHeightDp) * 10_201 +
                        kotlin.math.abs(confidenceThreshold - current.confidencePercent) * 101 +
                        kotlin.math.abs(languageFilter - current.languageFilterPercent)
                    if (kept > bestKept || kept == bestKept && hidden > bestHidden ||
                        kept == bestKept && hidden == bestHidden && cost < bestCost
                    ) {
                        bestHeight = heightThreshold
                        bestConfidence = confidenceThreshold
                        bestLanguageFilter = languageFilter
                        bestKept = kept
                        bestHidden = hidden
                        bestCost = cost
                    }
                }
            }
        }

        var bestGrouping = current.groupingPercent
        if (splitGroups.isNotEmpty()) {
            bestGrouping = (0..100).sortedBy { kotlin.math.abs(it - current.groupingPercent) }.firstOrNull { aggressiveness ->
                splitGroups.all { group -> group.formsSeparateGroups(aggressiveness) }
            } ?: -1
        }

        // Filtering and grouping are calibrated independently. Never sacrifice a
        // Keep group merely to remove more See less groups when an equally good
        // Keep-preserving configuration exists.
        val chosen = bestHeight to bestConfidence
        val chosenLanguageFilter = bestLanguageFilter
        val resultingGrouping = if (bestGrouping >= 0) bestGrouping else current.groupingPercent
        val currentKeep = keeps.count { group -> group.lines.any {
            it.passes(chosen.first, chosen.second, chosenLanguageFilter)
        } }
        val currentHide = hides.count { group -> group.lines.none {
            it.passes(chosen.first, chosen.second, chosenLanguageFilter)
        } }
        val separatedSplits = splitGroups.count { it.formsSeparateGroups(resultingGrouping) }
        val unmatchedKeeps = keeps.size - currentKeep
        val unmatchedHides = hides.size - currentHide
        val unmatchedSplits = splitGroups.size - separatedSplits
        val splittingSatisfied = unmatchedSplits == 0
        val satisfied = unmatchedKeeps == 0 && unmatchedHides == 0 && splittingSatisfied
        val changed = chosen.first != current.minimumTextHeightDp || chosen.second != current.confidencePercent ||
            chosenLanguageFilter != current.languageFilterPercent || resultingGrouping != current.groupingPercent
        return OcrCalibrationResult(
            minimumTextHeightDp = chosen.first,
            confidencePercent = chosen.second,
            languageFilterPercent = chosenLanguageFilter,
            groupingPercent = resultingGrouping,
            changed = changed,
            keptGroupsPassing = currentKeep,
            seeLessGroupsFiltered = currentHide,
            splitGroupsSeparated = separatedSplits,
            keepGroupsUnmatched = unmatchedKeeps,
            seeLessGroupsUnmatched = unmatchedHides,
            splitGroupsUnmatched = unmatchedSplits,
            satisfied = satisfied,
            explanation = when {
                satisfied && changed -> "Adjusted the sliders to keep the marked examples and remove the See less examples."
                satisfied -> "The current settings already match the marked examples."
                changed && unmatchedKeeps == 0 ->
                    "Applied the best slider fit while keeping every Keep example; some See less examples share the same OCR traits."
                changed -> "Applied the best available slider fit. Review the Keep examples that could not be retained."
                else -> "The current sliders already give the best separation measurable from this sample."
            },
        )
    }

    fun isSatisfied(groups: List<LabeledOcrGroup>, profile: AppOcrProfile): Boolean {
        val keeps = groups.filter { it.label == OcrGroupLabel.KEEP }
        val hides = groups.filter { it.label == OcrGroupLabel.SEE_LESS }
        val splits = groups.filter { it.label == OcrGroupLabel.SPLIT }
        val filtersSatisfied = keeps.all { group -> group.lines.any {
            it.passes(profile.minimumTextHeightDp, profile.confidencePercent, profile.languageFilterPercent)
        } } && hides.all { group -> group.lines.none {
            it.passes(profile.minimumTextHeightDp, profile.confidencePercent, profile.languageFilterPercent)
        } }
        return filtersSatisfied &&
            splits.all { it.formsSeparateGroups(profile.groupingPercent) }
    }

    private fun OcrPreviewLine.passes(heightThreshold: Int, confidenceThreshold: Int, languageFilterPercent: Int): Boolean =
        passesQuality(heightThreshold, confidenceThreshold) && passesLanguageFilter(languageFilterPercent)

    private fun OcrPreviewLine.passesQuality(heightThreshold: Int, confidenceThreshold: Int): Boolean =
        textHeightDp >= heightThreshold &&
            (confidence == null || !confidence.isFinite() || confidence * 100.0 >= confidenceThreshold)

    private fun OcrPreviewLine.passesLanguageFilter(languageFilterPercent: Int): Boolean =
        languageContextAccepted || (languageEvidence?.let {
            it >= AppOcrLanguageSensitivity.minimumEvidence(languageFilterPercent)
        } ?: languageAccepted)

    private fun LabeledOcrGroup.formsSeparateGroups(groupingPercent: Int): Boolean {
        if (visualPart && lines.size == 1) return true
        if (groupingPercent >= TextSnapshotBuilder.FORCE_LINE_SPLIT_PERCENT && lines.size > 1) return true
        if (app.migaku.bridge.core.CaptureDeliveryGrouper.separatesCandidateUnits(groupingPercent) &&
            lines.size == 1 && app.migaku.bridge.core.CaptureSentenceBoundary.hasMultipleUnits(lines.single().text)
        ) return true
        if (groupingPercent >= TextSnapshotBuilder.FORCE_LINE_SPLIT_PERCENT &&
            lines.size == 1 && OcrTextSegmentationPolicy.split(lines.single().text).size > 1
        ) return true
        if (lines.size < 2) return false
        val ordered = lines.sortedWith(compareBy<OcrPreviewLine> { it.top }.thenBy { it.left })
        return ordered.zipWithNext().any { (previous, current) ->
            previous.bottom > previous.top && current.bottom > current.top &&
                TextSnapshotBuilder.separatesByVisualGap(
                    previous.asTextBlock(), current.asTextBlock(), groupingPercent.coerceIn(0, 100) / 100f,
                )
        }
    }

    private fun OcrPreviewLine.asTextBlock() = TextBlock(text, left, top, right, bottom, semanticGroupId = groupId)
}
