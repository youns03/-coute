package com.example.domain

import java.text.Normalizer
import kotlin.math.abs

/**
 * Resolution of the active & cumulative word frontier at a playback instant inside a sentence.
 */
data class WordHighlightResolution(
    val wordIndex: Int,
    val activeWordStartChar: Int,
    val activeWordEndChar: Int,
    val reachedWordEndChar: Int
)

/**
 * Precomputed sentence timeline binding audio timestamps to unchanged [originalText] ranges.
 * Queried without re-tokenizing or re-aligning on every audio tick.
 */
data class SentenceSyncTimeline(
    val originalText: String,
    val alignedWords: List<WordTimestampRange>,
    val timingSource: WordTimingSource
) {
    fun resolveAt(playbackSeconds: Float, minWordIndex: Int = 0): WordHighlightResolution {
        if (alignedWords.isEmpty() || !playbackSeconds.isFinite()) {
            return WordHighlightResolution(-1, -1, -1, 0)
        }
        val safeMin = minWordIndex.coerceIn(0, alignedWords.lastIndex)
        val firstCandidate = alignedWords[safeMin]

        if (playbackSeconds < firstCandidate.startSec) {
            return if (safeMin == 0 && (firstCandidate.startSec - playbackSeconds) <= PRE_ROLL_LEAD_SEC) {
                WordHighlightResolution(
                    wordIndex = 0,
                    activeWordStartChar = firstCandidate.startChar,
                    activeWordEndChar = firstCandidate.endChar,
                    reachedWordEndChar = firstCandidate.endChar
                )
            } else if (safeMin > 0) {
                WordHighlightResolution(
                    wordIndex = safeMin,
                    activeWordStartChar = firstCandidate.startChar,
                    activeWordEndChar = firstCandidate.endChar,
                    reachedWordEndChar = firstCandidate.endChar
                )
            } else {
                WordHighlightResolution(-1, -1, -1, 0)
            }
        }

        // Prefer the latest-starting word span that contains playbackSeconds (with tiny 10ms tolerance)
        var activeHit = -1
        for (i in safeMin..alignedWords.lastIndex) {
            val w = alignedWords[i]
            if (w.startSec > playbackSeconds) break
            if (playbackSeconds <= w.endSec + END_TOLERANCE_SEC) {
                activeHit = i
            }
        }
        if (activeHit >= 0) {
            val w = alignedWords[activeHit]
            return WordHighlightResolution(
                wordIndex = activeHit,
                activeWordStartChar = w.startChar,
                activeWordEndChar = w.endChar,
                reachedWordEndChar = w.endChar
            )
        }

        // playbackSeconds lies in an inter-word gap or trailing tail after prev.endSec
        var prevIdx = safeMin
        for (i in (safeMin + 1)..alignedWords.lastIndex) {
            if (alignedWords[i].startSec <= playbackSeconds) {
                prevIdx = i
            } else {
                break
            }
        }
        val prevWord = alignedWords[prevIdx]
        val gapSincePrevEnd = (playbackSeconds - prevWord.endSec).coerceAtLeast(0f)

        return if (prevIdx < alignedWords.lastIndex) {
            if (gapSincePrevEnd <= MAX_INTER_WORD_HOLD_SEC) {
                WordHighlightResolution(
                    wordIndex = prevIdx,
                    activeWordStartChar = prevWord.startChar,
                    activeWordEndChar = prevWord.endChar,
                    reachedWordEndChar = prevWord.endChar
                )
            } else {
                // During longer breath/punctuation pauses keep all prior words highlighted as read
                WordHighlightResolution(
                    wordIndex = prevIdx,
                    activeWordStartChar = -1,
                    activeWordEndChar = -1,
                    reachedWordEndChar = prevWord.endChar
                )
            }
        } else {
            if (gapSincePrevEnd <= TAIL_HOLD_SEC) {
                WordHighlightResolution(
                    wordIndex = prevIdx,
                    activeWordStartChar = prevWord.startChar,
                    activeWordEndChar = prevWord.endChar,
                    reachedWordEndChar = prevWord.endChar
                )
            } else {
                WordHighlightResolution(
                    wordIndex = prevIdx,
                    activeWordStartChar = -1,
                    activeWordEndChar = -1,
                    reachedWordEndChar = prevWord.endChar
                )
            }
        }
    }

    companion object {
        private const val PRE_ROLL_LEAD_SEC = 0.14f
        private const val END_TOLERANCE_SEC = 0.01f
        private const val MAX_INTER_WORD_HOLD_SEC = 0.42f
        private const val TAIL_HOLD_SEC = 0.28f

        val EMPTY = SentenceSyncTimeline("", emptyList(), WordTimingSource.NONE)
    }
}

/**
 * Converts TTS character ranges (which refer to spokenText) into monotonic, coalesced
 * ranges in the unchanged [originalText] shown by the reader, and builds weighted prosodic
 * fallback timelines when an engine does not emit native word timestamps.
 */
object SpeechTimestampAligner {

    private data class Token(
        val start: Int,
        val end: Int,
        val raw: String,
        val key: String,
        val isExpandable: Boolean,
        val isExpansionWord: Boolean
    )

    private val tokenRegex = Regex("""[\p{L}\p{N}]+(?:['’\-][\p{L}\p{N}]+)*""")

    fun align(
        originalText: String,
        spokenText: String,
        timestamps: List<WordTimestampRange>
    ): List<WordTimestampRange> {
        if (timestamps.isEmpty()) return emptyList()
        if (originalText.isBlank() || spokenText.isBlank()) return emptyList()

        val originalTokens = tokens(originalText)
        val spokenTokens = tokens(spokenText)
        if (originalTokens.isEmpty() || spokenTokens.isEmpty()) return emptyList()

        val spokenToOriginal = buildTokenAlignment(originalTokens, spokenTokens)
        val rawMapped = timestamps.mapNotNull { timestamp ->
            if (!timestamp.startSec.isFinite() || !timestamp.endSec.isFinite()) return@mapNotNull null
            if (timestamp.startSec < 0f || timestamp.endSec < timestamp.startSec) return@mapNotNull null

            val spokenStart = timestamp.startChar.coerceIn(0, spokenText.length)
            val spokenEnd = timestamp.endChar.coerceIn(spokenStart, spokenText.length)
            if (spokenEnd <= spokenStart) return@mapNotNull null

            val covered = spokenTokens.indices.filter { index ->
                spokenTokens[index].end > spokenStart && spokenTokens[index].start < spokenEnd
            }
            val tokenIndices = if (covered.isNotEmpty()) {
                covered
            } else {
                listOf(nearestTokenIndex(spokenTokens, spokenStart, spokenEnd))
            }
            val originalIndices = tokenIndices.map { spokenToOriginal[it] }.distinct()
            if (originalIndices.isEmpty()) return@mapNotNull null

            val startToken = originalTokens[originalIndices.minOrNull()!!]
            val endToken = originalTokens[originalIndices.maxOrNull()!!]
            val safeEnd = endToken.end.coerceAtLeast(startToken.start + 1).coerceAtMost(originalText.length)
            WordTimestampRange(
                word = originalText.substring(startToken.start, safeEnd),
                startChar = startToken.start,
                endChar = safeEnd,
                startSec = timestamp.startSec,
                endSec = timestamp.endSec
            )
        }

        return coalesceAndStabilize(rawMapped)
    }

    fun buildTimeline(
        originalText: String,
        spokenText: String,
        timestamps: List<WordTimestampRange>,
        timingSource: WordTimingSource = WordTimingSource.ENGINE_NATIVE
    ): SentenceSyncTimeline {
        val aligned = align(originalText, spokenText, timestamps)
        if (aligned.isEmpty()) return SentenceSyncTimeline.EMPTY
        return SentenceSyncTimeline(
            originalText = originalText,
            alignedWords = aligned,
            timingSource = timingSource
        )
    }

    /**
     * Generates an honest weighted prosodic fallback timeline when a TTS engine (such as Piper)
     * or cached chunk provides no word-level timestamps. Durations scale with spoken phonetic length
     * and inter-word punctuation pauses, mapped cleanly back to [originalText] tokens.
     */
    fun buildProsodicFallbackTimeline(
        originalText: String,
        spokenText: String,
        totalDurationSec: Float
    ): SentenceSyncTimeline {
        if (originalText.isBlank() || !totalDurationSec.isFinite() || totalDurationSec <= 0.02f) {
            return SentenceSyncTimeline.EMPTY
        }
        val effectiveSpoken = spokenText.ifBlank { originalText }
        val originalTokens = tokens(originalText)
        val spokenTokens = tokens(effectiveSpoken)
        if (originalTokens.isEmpty() || spokenTokens.isEmpty()) {
            return SentenceSyncTimeline.EMPTY
        }

        val spokenToOriginal = buildTokenAlignment(originalTokens, spokenTokens)

        val tokenSpeakWeights = FloatArray(spokenTokens.size)
        val tokenPauseWeights = FloatArray(spokenTokens.size)

        for (j in spokenTokens.indices) {
            val tok = spokenTokens[j]
            val letterCount = tok.key.length.coerceIn(1, 14)
            tokenSpeakWeights[j] = 1.0f + 0.34f * letterCount

            val gapStart = tok.end
            val gapEnd = if (j < spokenTokens.lastIndex) spokenTokens[j + 1].start else effectiveSpoken.length
            val between = if (gapEnd > gapStart) effectiveSpoken.substring(gapStart, gapEnd) else ""
            tokenPauseWeights[j] = when {
                between.contains(';') || between.contains(':') -> 1.15f
                between.contains(',') || between.contains('—') || between.contains('–') -> 0.85f
                between.contains('.') || between.contains('!') || between.contains('?') || between.contains('…') -> {
                    if (j == spokenTokens.lastIndex) 1.10f else 1.25f
                }
                else -> 0.08f
            }
        }

        data class GroupedSpan(
            val origStart: Int,
            val origEnd: Int,
            var speakWeight: Float,
            var pauseWeight: Float
        )

        val grouped = mutableListOf<GroupedSpan>()
        var currentOrigIdx = -1
        for (j in spokenTokens.indices) {
            val mappedIdx = spokenToOriginal[j]
            val resolvedOrig = if (mappedIdx < currentOrigIdx && currentOrigIdx in originalTokens.indices) {
                currentOrigIdx
            } else {
                mappedIdx
            }
            val resolvedTok = originalTokens[resolvedOrig]
            if (grouped.isNotEmpty() && resolvedOrig == currentOrigIdx) {
                grouped.last().speakWeight += tokenSpeakWeights[j]
                grouped.last().pauseWeight = tokenPauseWeights[j]
            } else {
                grouped.add(
                    GroupedSpan(
                        origStart = resolvedTok.start,
                        origEnd = resolvedTok.end,
                        speakWeight = tokenSpeakWeights[j],
                        pauseWeight = tokenPauseWeights[j]
                    )
                )
                currentOrigIdx = resolvedOrig
            }
        }

        val totalWeight = grouped.sumOf { (it.speakWeight + it.pauseWeight).toDouble() }.toFloat().coerceAtLeast(1f)
        val leadInSec = (totalDurationSec * 0.03f).coerceAtMost(0.06f)
        val activeWindowSec = (totalDurationSec - leadInSec).coerceAtLeast(0.02f)

        val aligned = ArrayList<WordTimestampRange>(grouped.size)
        var cursorSec = leadInSec
        grouped.forEachIndexed { idx, g ->
            val wordDur = activeWindowSec * (g.speakWeight / totalWeight)
            val pauseDur = activeWindowSec * (g.pauseWeight / totalWeight)
            val start = cursorSec
            val end = if (idx == grouped.lastIndex) {
                (start + wordDur).coerceAtMost(totalDurationSec)
            } else {
                (start + wordDur).coerceAtLeast(start + 0.01f)
            }
            aligned.add(
                WordTimestampRange(
                    word = originalText.substring(g.origStart, g.origEnd),
                    startChar = g.origStart,
                    endChar = g.origEnd,
                    startSec = start,
                    endSec = end
                )
            )
            cursorSec = (end + pauseDur).coerceAtMost(totalDurationSec)
        }

        return SentenceSyncTimeline(
            originalText = originalText,
            alignedWords = aligned,
            timingSource = WordTimingSource.PROSODIC_FALLBACK
        )
    }

    /**
     * Merges incoming streaming chunk timestamps safely whether the TTS backend emits
     * stream-cumulative timestamps, chunk-relative timestamps, or a final full summary list.
     */
    fun mergeStreamChunkTimestamps(
        existing: List<WordTimestampRange>,
        incoming: List<WordTimestampRange>,
        priorAudioDurationSec: Float,
        spokenText: String
    ): List<WordTimestampRange> {
        val validIncoming = incoming.filter {
            it.startSec.isFinite() && it.endSec.isFinite() && it.startSec >= 0f && it.endSec >= it.startSec
        }
        if (validIncoming.isEmpty()) return existing
        if (existing.isEmpty()) return validIncoming

        val prevMaxEnd = existing.maxOf { it.endSec }
        val prevLastEndChar = existing.maxOf { it.endChar }
        val inMinStart = validIncoming.minOf { it.startSec }

        val firstExisting = existing.first()
        val firstIncoming = validIncoming.first()
        val looksCumulativeReplacement = validIncoming.size >= existing.size &&
            inMinStart <= firstExisting.startSec + 0.08f &&
            firstIncoming.startChar == firstExisting.startChar &&
            firstIncoming.word.equals(firstExisting.word, ignoreCase = true)
        if (looksCumulativeReplacement) {
            return validIncoming
        }

        val looksChunkRelative = priorAudioDurationSec > 0.15f &&
            prevMaxEnd > 0.15f &&
            inMinStart < prevMaxEnd - 0.12f

        val adjusted = if (!looksChunkRelative) {
            validIncoming
        } else {
            var charCursor = prevLastEndChar.coerceIn(0, spokenText.length)
            validIncoming.map { wt ->
                var startC = wt.startChar
                var endC = wt.endChar
                val needCharRemap = startC < charCursor && wt.word.isNotBlank() && spokenText.isNotEmpty()
                if (needCharRemap) {
                    val foundAt = spokenText.indexOf(wt.word, startIndex = charCursor, ignoreCase = true)
                    if (foundAt >= 0) {
                        startC = foundAt
                        endC = foundAt + wt.word.length
                        charCursor = endC
                    }
                } else {
                    charCursor = maxOf(charCursor, endC.coerceAtMost(spokenText.length))
                }
                wt.copy(
                    startChar = startC,
                    endChar = endC,
                    startSec = wt.startSec + priorAudioDurationSec,
                    endSec = wt.endSec + priorAudioDurationSec
                )
            }
        }
        return existing + adjusted
    }

    private fun coalesceAndStabilize(items: List<WordTimestampRange>): List<WordTimestampRange> {
        if (items.isEmpty()) return emptyList()
        val sorted = items.sortedWith(compareBy<WordTimestampRange> { it.startSec }.thenBy { it.startChar }.thenBy { it.endChar })
        val merged = ArrayList<WordTimestampRange>(sorted.size)
        for (item in sorted) {
            val prev = merged.lastOrNull()
            if (prev != null && prev.startChar == item.startChar && prev.endChar == item.endChar) {
                merged[merged.lastIndex] = prev.copy(
                    startSec = minOf(prev.startSec, item.startSec),
                    endSec = maxOf(prev.endSec, item.endSec)
                )
            } else {
                val safeStart = if (prev != null && item.startSec < prev.startSec) prev.startSec else item.startSec
                val safeEnd = maxOf(safeStart, item.endSec)
                merged.add(item.copy(startSec = safeStart, endSec = safeEnd))
            }
        }
        return merged
    }

    private fun tokens(text: String): List<Token> = tokenRegex.findAll(text).map { match ->
        val raw = match.value
        val key = normalize(raw)
        val after = text.getOrNull(match.range.last + 1)
        val expandable = raw.any { it.isDigit() } ||
            key in expandableAbbreviations ||
            raw in romanNumerals ||
            after == '%' || after == '€' || after == '$' || after == '£'
        Token(
            start = match.range.first,
            end = match.range.last + 1,
            raw = raw,
            key = key,
            isExpandable = expandable,
            isExpansionWord = key in expansionVocabWords
        )
    }.toList()

    private val romanNumerals = setOf(
        "I", "II", "III", "IV", "V", "VI", "VII", "VIII", "IX", "X",
        "XI", "XII", "XIII", "XIV", "XV"
    )

    private val expandableAbbreviations = setOf(
        "dr", "mr", "mrs", "ms", "prof", "m", "mm", "mme", "mmes", "mlle", "mlles",
        "mgr", "st", "ste", "ave", "rd", "blvd", "fig", "vol", "ch", "chap",
        "art", "vs", "no", "n", "etc", "ex", "eg", "ie", "env", "cf", "al",
        "tel", "km", "kg", "cm", "mm", "mph", "c", "h"
    )

    private val expansionVocabWords = setOf(
        "zero", "un", "une", "deux", "trois", "quatre", "cinq", "six", "sept", "huit", "neuf",
        "dix", "onze", "douze", "treize", "quatorze", "quinze", "seize", "vingt", "vingts",
        "trente", "quarante", "cinquante", "soixante", "cent", "cents", "mille", "million", "millions",
        "et", "virgule", "moins", "premier", "premiere", "pour", "heure", "heures",
        "euro", "euros", "dollar", "dollars", "livre", "livres",
        "kilometre", "kilometres", "kilogramme", "kilogrammes", "centimetre", "centimetres",
        "millimetre", "millimetres", "par", "degres", "celsius",
        "janvier", "fevrier", "mars", "avril", "mai", "juin",
        "juillet", "aout", "septembre", "octobre", "novembre", "decembre",
        "one", "two", "three", "four", "five", "six", "seven", "eight", "nine",
        "ten", "eleven", "twelve", "thirteen", "fourteen", "fifteen", "sixteen",
        "seventeen", "eighteen", "nineteen", "twenty", "thirty", "forty", "fifty",
        "sixty", "seventy", "eighty", "ninety", "hundred", "thousand",
        "point", "minus", "oh", "oclock", "a", "m", "p", "percent",
        "pound", "pounds", "kilometers", "kilograms", "centimeters", "millimeters",
        "miles", "hour", "degrees",
        "january", "february", "march", "april", "may", "june",
        "july", "august", "september", "october", "november", "december",
        "for", "example", "that", "is", "caetera", "cetera"
    )

    private val spokenToAbbrevEquivalents: Map<String, Set<String>> = mapOf(
        "doctor" to setOf("dr"),
        "docteur" to setOf("dr"),
        "mister" to setOf("mr"),
        "missus" to setOf("mrs"),
        "miss" to setOf("ms"),
        "professor" to setOf("prof"),
        "professeur" to setOf("prof"),
        "monsieur" to setOf("m"),
        "madame" to setOf("mme"),
        "mesdames" to setOf("mmes"),
        "mademoiselle" to setOf("mlle"),
        "mesdemoiselles" to setOf("mlles"),
        "messieurs" to setOf("mm"),
        "monseigneur" to setOf("mgr"),
        "saint" to setOf("st"),
        "sainte" to setOf("ste"),
        "avenue" to setOf("ave"),
        "road" to setOf("rd"),
        "boulevard" to setOf("blvd"),
        "figure" to setOf("fig"),
        "volume" to setOf("vol"),
        "chapter" to setOf("ch", "chap"),
        "chapitre" to setOf("ch", "chap"),
        "article" to setOf("art"),
        "versus" to setOf("vs"),
        "number" to setOf("no", "n"),
        "numero" to setOf("no", "n"),
        "environ" to setOf("env"),
        "exemple" to setOf("ex"),
        "page" to setOf("p")
    )

    private fun tokensMatch(originalKey: String, spokenKey: String): Boolean {
        if (originalKey.isEmpty() || spokenKey.isEmpty()) return false
        if (originalKey == spokenKey) return true
        return spokenToAbbrevEquivalents[spokenKey]?.contains(originalKey) == true
    }

    private fun tokensSimilar(orig: Token, spoken: Token): Boolean {
        if (tokensMatch(orig.key, spoken.key)) return true
        if (orig.key.length >= 3 && spoken.key.length >= 3) {
            if (orig.key.startsWith(spoken.key) || spoken.key.startsWith(orig.key)) return true
        }
        return false
    }

    /**
     * Global monotonic Viterbi alignment pairing every spoken[j] to a non-decreasing original[i].
     * Prevents greedy lookahead traps where an expanded number word ("deux") steals a later literal "deux".
     */
    private fun buildTokenAlignment(
        original: List<Token>,
        spoken: List<Token>
    ): IntArray {
        val m = original.size
        val n = spoken.size
        if (m == 1) return IntArray(n) { 0 }
        if (n == 0) return IntArray(0)

        if (m.toLong() * n.toLong() > 40_000L) {
            return greedyFallbackAlignment(original, spoken)
        }

        val dpPrev = FloatArray(m)
        val dpCurr = FloatArray(m)
        val backPtr = IntArray(n * m)

        fun stepMatchCost(origIdx: Int, spokenIdx: Int): Float {
            val o = original[origIdx]
            val s = spoken[spokenIdx]
            val posBias = 0.05f * abs((origIdx.toFloat() / m) - (spokenIdx.toFloat() / n))
            val matchCost = when {
                tokensMatch(o.key, s.key) -> -10.0f
                tokensSimilar(o, s) -> -4.5f
                o.isExpandable && s.isExpansionWord -> -3.2f
                o.isExpandable -> -1.0f
                else -> 4.2f
            }
            return matchCost + posBias
        }

        for (i in 0 until m) {
            dpPrev[i] = (i * 5.0f) + stepMatchCost(i, 0)
            backPtr[i] = i
        }

        for (j in 1 until n) {
            val rowOffset = j * m
            var bestPrevIdx = 0
            var bestAdjusted = dpPrev[0]

            run {
                val stayCost = dpPrev[0] + stayPenalty(original[0], spoken[j])
                dpCurr[0] = stayCost
                backPtr[rowOffset] = 0
            }

            for (i in 1 until m) {
                val candidateFromPrev = dpPrev[i - 1] - 5.0f * (i - 1)
                if (candidateFromPrev < bestAdjusted) {
                    bestAdjusted = candidateFromPrev
                    bestPrevIdx = i - 1
                }
                val advanceCost = bestAdjusted + 5.0f * (i - 1) + stepMatchCost(i, j)
                val stayCost = dpPrev[i] + stayPenalty(original[i], spoken[j])

                if (stayCost <= advanceCost) {
                    dpCurr[i] = stayCost
                    backPtr[rowOffset + i] = i
                } else {
                    dpCurr[i] = advanceCost
                    backPtr[rowOffset + i] = bestPrevIdx
                }
            }
            dpCurr.copyInto(dpPrev)
        }

        var endOrig = m - 1
        var bestFinal = Float.POSITIVE_INFINITY
        for (i in 0 until m) {
            val total = dpPrev[i] + ((m - 1 - i) * 5.0f)
            if (total < bestFinal) {
                bestFinal = total
                endOrig = i
            }
        }

        val result = IntArray(n)
        var cur = endOrig
        for (j in (n - 1) downTo 0) {
            result[j] = cur
            if (j > 0) {
                cur = backPtr[j * m + cur]
            }
        }
        return result
    }

    private fun stayPenalty(orig: Token, spoken: Token): Float {
        return when {
            orig.isExpandable && spoken.isExpansionWord -> 0.25f
            orig.isExpandable -> 0.75f
            spokenToAbbrevEquivalents[spoken.key]?.contains(orig.key) == true -> 0.30f
            orig.raw.contains('-') || orig.raw.contains('\'') || orig.raw.contains('’') -> 0.80f
            else -> 3.60f
        }
    }

    private fun greedyFallbackAlignment(
        original: List<Token>,
        spoken: List<Token>
    ): IntArray {
        val result = IntArray(spoken.size)
        var originalCursor = 0
        var lastAnchoredOrig = -1
        var lastAnchoredSpoken = -1
        var foundExactMatch = false

        spoken.forEachIndexed { spokenIndex, spokenToken ->
            val matchedOrig = (originalCursor until original.size)
                .take(10)
                .firstOrNull { tokensMatch(original[it].key, spokenToken.key) }
            if (matchedOrig != null) {
                if (spokenIndex > lastAnchoredSpoken + 1) {
                    val gapOrigStart = (lastAnchoredOrig + 1).coerceIn(0, original.lastIndex)
                    val gapOrigEnd = (matchedOrig - 1).coerceIn(gapOrigStart, original.lastIndex)
                    val gapSpokenLen = spokenIndex - lastAnchoredSpoken - 1
                    val gapOrigSpan = (gapOrigEnd - gapOrigStart + 1).coerceAtLeast(1)
                    for (offset in 0 until gapSpokenLen) {
                        val sIdx = lastAnchoredSpoken + 1 + offset
                        val mappedOrig = gapOrigStart + ((offset * gapOrigSpan) / gapSpokenLen)
                        result[sIdx] = mappedOrig.coerceIn(0, original.lastIndex)
                    }
                }
                result[spokenIndex] = matchedOrig
                lastAnchoredOrig = matchedOrig
                lastAnchoredSpoken = spokenIndex
                originalCursor = (matchedOrig + 1).coerceAtMost(original.lastIndex)
                foundExactMatch = true
            } else {
                result[spokenIndex] = originalCursor.coerceIn(0, original.lastIndex)
            }
        }

        if (!foundExactMatch) {
            spoken.indices.forEach { index ->
                result[index] = ((index * original.size) / spoken.size)
                    .coerceIn(0, original.lastIndex)
            }
        }
        return result
    }

    private fun nearestTokenIndex(tokens: List<Token>, start: Int, end: Int): Int {
        val center = (start + end) / 2
        return tokens.indices.minBy { index ->
            when {
                center < tokens[index].start -> tokens[index].start - center
                center > tokens[index].end -> center - tokens[index].end
                else -> 0
            }
        }
    }

    private fun normalize(value: String): String = Normalizer.normalize(value, Normalizer.Form.NFD)
        .replace("’", "'")
        .lowercase()
        .replace(Regex("\\p{M}+"), "")
        .replace(Regex("[^\\p{L}\\p{N}]"), "")
}
