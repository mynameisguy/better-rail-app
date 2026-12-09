package com.betterrail.data.stations

import java.util.Locale
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

// Standard Hebrew keyboard (SI-1452): each Hebrew character → the Latin key it sits on.
private val hebrewToLatinKey = mapOf(
    'ק' to 'e', 'ר' to 'r', 'א' to 't', 'ט' to 'y', 'ו' to 'u', 'ן' to 'i', 'ם' to 'o', 'פ' to 'p',
    'ש' to 'a', 'ד' to 's', 'ג' to 'd', 'כ' to 'f', 'ע' to 'g', 'י' to 'h', 'ח' to 'j', 'ל' to 'k',
    'ך' to 'l', 'ף' to ';', 'ז' to 'z', 'ס' to 'x', 'ב' to 'c', 'ה' to 'v', 'נ' to 'b', 'מ' to 'n',
    'צ' to 'm', 'ת' to ',', 'ץ' to '.', '\'' to 'w', '.' to '/',
)

/** What typing `text` with the keyboard left on English produces, e.g. "השלום" → "vakuo". */
fun hebrewToQwerty(text: String): String {
    val out = CharArray(text.length)
    for (i in text.indices) {
        val c = text[i]
        out[i] = hebrewToLatinKey[c] ?: c
    }
    return String(out)
}

private fun hasHebrew(text: String): Boolean {
    for (i in text.indices) {
        val code = text[i].code
        if (code in 0x0590..0x05FF) return true
    }
    return false
}

/**
 * Fuzzy station search — a port of the Fuse.js 7.5 configuration in `packages/stations/src/search.ts`
 * (Bitap with `threshold: 0.32`, `ignoreLocation: true`, weighted keys and field-length norm), so results rank the same.
 */
class StationSearch(private val stations: List<Station>) {

    // Flattened per-station fields: pre-lowercased text + pre-multiplied exponent (weight * fieldNorm)
    private class StationField(val lowerText: String, val exponent: Double)

    private val stationFields: Array<Array<StationField>>
    private val maxFieldLen: Int

    init {
        val weights = doubleArrayOf(2.0, 2.0, 1.0, 1.0, 1.0, 1.0)
        val totalWeight = weights.sum()
        for (i in weights.indices) weights[i] /= totalWeight

        var maxLen = 0
        stationFields = Array(stations.size) { idx ->
            val s = stations[idx]
            val list = ArrayList<StationField>(10)
            fun addField(raw: String, keyIdx: Int) {
                if (raw.isBlank()) return
                val lower = raw.lowercase(Locale.ROOT)
                if (lower.length > maxLen) maxLen = lower.length
                list.add(StationField(lower, weights[keyIdx] * fieldNorm(raw)))
            }
            addField(s.hebrew, 0)
            addField(s.english, 1)
            for (alias in s.alias) addField(alias, 2)
            addField(s.russian, 3)
            addField(s.arabic, 4)
            addField(hebrewToQwerty(s.hebrew), 5)
            for (alias in s.alias) {
                if (hasHebrew(alias)) addField(hebrewToQwerty(alias), 5)
            }
            list.toTypedArray()
        }
        maxFieldLen = maxLen
    }

    fun search(query: String): List<Station> {
        if (query.isBlank()) return stations
        val lowerQuery = query.lowercase(Locale.ROOT)
        val searcher = BitapSearcher(lowerQuery, maxFieldLen)
        val n = stations.size
        val matchedIndices = IntArray(n)
        val matchedScores = DoubleArray(n)
        var matchCount = 0

        for (index in 0 until n) {
            val fields = stationFields[index]
            var total = 1.0
            var matched = false
            for (f in 0 until fields.size) {
                val field = fields[f]
                val result = searcher.searchIn(field.lowerText)
                if (result < 0.0) continue
                matched = true
                val score = if (result == 0.0) Math.ulp(1.0) else result
                total *= score.pow(field.exponent)
            }
            if (matched) {
                matchedIndices[matchCount] = index
                matchedScores[matchCount] = total
                matchCount++
            }
        }
        if (matchCount == 0) return emptyList()

        // Insertion sort (matchCount <= 69 stations): zero boxing, preserves original index tie-break
        for (i in 1 until matchCount) {
            val idx = matchedIndices[i]
            val sc = matchedScores[i]
            var j = i - 1
            while (j >= 0 && (matchedScores[j] > sc || (matchedScores[j] == sc && matchedIndices[j] > idx))) {
                matchedIndices[j + 1] = matchedIndices[j]
                matchedScores[j + 1] = matchedScores[j]
                j--
            }
            matchedIndices[j + 1] = idx
            matchedScores[j + 1] = sc
        }
        return List(matchCount) { stations[matchedIndices[it]] }
    }

    private companion object {
        const val THRESHOLD = 0.32

        fun isWordSeparator(c: Char) = c.code in 9..13 || c.code == 32 || c.code == 160

        /** 1/√tokens rounded to 3 decimals, as Fuse's field norm. */
        fun fieldNorm(text: String): Double {
            var tokens = 0
            var inWord = false
            for (i in text.indices) {
                if (!isWordSeparator(text[i])) {
                    if (!inWord) tokens++
                    inWord = true
                } else {
                    inWord = false
                }
            }
            if (tokens == 0) tokens = 1
            return jsRound(1000 / sqrt(tokens.toDouble())) / 1000
        }

        fun jsRound(x: Double) = floor(x + 0.5)
    }

    /**
     * Zero-boxing character-to-bitmask lookup table for Bitap.
     * Covers ASCII (0..127) and Hebrew (0x0590..0x05FF) in direct arrays, plus a tiny linear scan for any other scripts.
     */
    private class CharMask(pattern: String) {
        private val ascii = IntArray(128)
        private val hebrew = IntArray(112) // 0x0590..0x05FF
        private var otherChars: CharArray? = null
        private var otherMasks: IntArray? = null
        private var otherCount = 0

        init {
            val len = pattern.length
            for (i in 0 until len) {
                val c = pattern[i]
                val bit = 1 shl (len - i - 1)
                val code = c.code
                when {
                    code < 128 -> ascii[code] = ascii[code] or bit
                    code in 0x0590..0x05FF -> {
                        val slot = code - 0x0590
                        hebrew[slot] = hebrew[slot] or bit
                    }
                    else -> addOther(c, bit)
                }
            }
        }

        private fun addOther(c: Char, bit: Int) {
            var chars = otherChars
            var masks = otherMasks
            if (chars == null || masks == null) {
                chars = CharArray(8)
                masks = IntArray(8)
                otherChars = chars
                otherMasks = masks
            }
            for (i in 0 until otherCount) {
                if (chars[i] == c) {
                    masks[i] = masks[i] or bit
                    return
                }
            }
            if (otherCount == chars.size) {
                chars = chars.copyOf(chars.size * 2)
                masks = masks.copyOf(masks.size * 2)
                otherChars = chars
                otherMasks = masks
            }
            chars[otherCount] = c
            masks[otherCount] = bit
            otherCount++
        }

        fun get(c: Char): Int {
            val code = c.code
            if (code < 128) return ascii[code]
            if (code in 0x0590..0x05FF) return hebrew[code - 0x0590]
            val chars = otherChars ?: return 0
            val masks = otherMasks!!
            for (i in 0 until otherCount) {
                if (chars[i] == c) return masks[i]
            }
            return 0
        }
    }

    private class Chunk(val pattern: String, val alphabet: CharMask)

    private class BitapSearcher(val pattern: String, maxFieldLen: Int) {
        private val chunks: Array<Chunk> = run {
            if (pattern.length > 32) {
                val list = ArrayList<Chunk>((pattern.length + 31) / 32)
                val remainder = pattern.length % 32
                val end = pattern.length - remainder
                var i = 0
                while (i < end) {
                    val sub = pattern.substring(i, i + 32)
                    list.add(Chunk(sub, CharMask(sub)))
                    i += 32
                }
                if (remainder > 0) {
                    val sub = pattern.substring(pattern.length - 32)
                    list.add(Chunk(sub, CharMask(sub)))
                }
                list.toTypedArray()
            } else {
                arrayOf(Chunk(pattern, CharMask(pattern)))
            }
        }

        // Reusable bitap scratch buffers: 2 arrays per search() instead of ~1,500 allocations per keystroke
        private var bufA = IntArray(maxFieldLen + 36)
        private var bufB = IntArray(maxFieldLen + 36)

        /** The match score (0 = exact), or -1.0 when the text doesn't match. */
        fun searchIn(text: String): Double {
            if (pattern == text) return 0.0
            if (chunks.size == 1) {
                return bitap(text, chunks[0].pattern, chunks[0].alphabet)
            }
            var total = 0.0
            var hasMatch = false
            for (c in 0 until chunks.size) {
                val chunk = chunks[c]
                val score = bitap(text, chunk.pattern, chunk.alphabet)
                if (score >= 0.0) {
                    hasMatch = true
                    total += score
                } else {
                    total += 1.0
                }
            }
            return if (hasMatch) total / chunks.size else -1.0
        }

        // Fuse's bitap with ignoreLocation, kept semantically identical (returns score >= 0.0 on match, -1.0 on miss)
        private fun bitap(text: String, pattern: String, alphabet: CharMask): Double {
            val patternLen = pattern.length
            val textLen = text.length
            val expectedLocation = 0
            var currentThreshold = THRESHOLD
            var bestLocation = expectedLocation
            val invPatternLen = 1.0 / patternLen

            var index = text.indexOf(pattern, bestLocation)
            while (index > -1) {
                currentThreshold = min(0.0, currentThreshold)
                bestLocation = index + patternLen
                index = if (bestLocation > textLen) -1 else text.indexOf(pattern, bestLocation)
            }

            bestLocation = -1
            var prevArr = bufA
            var curArr = bufB
            var prevLen = 0
            var finalScore = 1.0
            var binMax = patternLen + textLen
            val mask = 1 shl (patternLen - 1)

            for (i in 0 until patternLen) {
                val errScore = i.toDouble() / patternLen
                var binMin = 0
                var binMid = binMax
                while (binMin < binMid) {
                    if (errScore <= currentThreshold) binMin = binMid else binMax = binMid
                    binMid = floor((binMax - binMin) / 2.0 + binMin).toInt()
                }
                binMax = binMid
                var start = max(1, expectedLocation - binMid + 1)
                val finish = min(expectedLocation + binMid, textLen) + patternLen
                val needed = finish + 2
                if (curArr.size < needed) {
                    curArr = IntArray(needed)
                    if (prevArr === bufA) bufB = curArr else bufA = curArr
                }
                curArr[finish + 1] = (1 shl i) - 1
                var j = finish
                if (i == 0) {
                    while (j >= start) {
                        val currentLocation = j - 1
                        val charMatch = if (currentLocation < textLen) alphabet.get(text[currentLocation]) else 0
                        val v = ((curArr[j + 1] shl 1) or 1) and charMatch
                        curArr[j] = v
                        if (v and mask != 0) {
                            finalScore = 0.0
                            if (0.0 <= currentThreshold) {
                                currentThreshold = 0.0
                                bestLocation = currentLocation
                                if (bestLocation <= expectedLocation) break
                                start = max(1, 2 * expectedLocation - bestLocation)
                            }
                        }
                        j--
                    }
                } else {
                    while (j >= start) {
                        val currentLocation = j - 1
                        val charMatch = if (currentLocation < textLen) alphabet.get(text[currentLocation]) else 0
                        val l1 = if (j + 1 < prevLen) prevArr[j + 1] else 0
                        val l0 = if (j < prevLen) prevArr[j] else 0
                        val v = (((curArr[j + 1] shl 1) or 1) and charMatch) or (((l1 or l0) shl 1) or 1 or l1)
                        curArr[j] = v
                        if (v and mask != 0) {
                            finalScore = errScore
                            if (finalScore <= currentThreshold) {
                                currentThreshold = finalScore
                                bestLocation = currentLocation
                                if (bestLocation <= expectedLocation) break
                                start = max(1, 2 * expectedLocation - bestLocation)
                            }
                        }
                        j--
                    }
                }
                if ((i + 1).toDouble() / patternLen > currentThreshold) break
                val tmp = prevArr
                prevArr = curArr
                curArr = tmp
                prevLen = needed
            }
            return if (bestLocation >= 0) max(0.001, finalScore) else -1.0
        }
    }
}
