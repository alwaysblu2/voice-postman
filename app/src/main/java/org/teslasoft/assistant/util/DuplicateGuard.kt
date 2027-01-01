package org.teslasoft.assistant.util

/**
 * v5.2 duplicate-sentence guard.
 *
 * On device, a dictated sentence sometimes arrived twice glued together
 * (e.g. "자기한테 이거자기한테 이거"). The old v5 guard only compared the
 * previous segment for 4 seconds and only in the draft phase, and the input
 * insertion compared text exactly, so a re-delivered final result, a
 * cumulative re-recognition, or a paste fallback after a successful
 * ACTION_SET_TEXT could each slip a second copy through.
 *
 * This object holds the pure text comparisons shared by the floating voice
 * service (draft side) and the accessibility service (input-field side).
 * Normalization ignores whitespace and punctuation differences, so
 * "자기한테 이거." and "자기한테이거" count as the same sentence.
 */
object DuplicateGuard {

    private const val PUNCTUATION =
        ".!?~…。,，'\"“”‘’()[]{}<>《》「」『』、：:;/-*+=_^`|\\·•"

    /** Minimum normalized half-length before an exact in-segment double is collapsed. */
    private const val MIN_DOUBLE_HALF_LENGTH = 6

    /** Lowercase, with every whitespace and punctuation character removed. */
    fun normalize(text: String): String {
        val out = StringBuilder(text.length)
        for (ch in text) {
            if (ch.isWhitespace() || PUNCTUATION.indexOf(ch) >= 0) continue
            out.append(ch.lowercaseChar())
        }
        return out.toString()
    }

    /** True when [haystack] already contains [needle], ignoring spacing/punctuation. */
    fun containsNormalized(haystack: String, needle: String): Boolean {
        val needleNorm = normalize(needle)
        if (needleNorm.isEmpty()) return false
        return normalize(haystack).contains(needleNorm)
    }

    /**
     * Collapses a final result that is exactly the same sentence twice in one
     * chunk ("자기한테 이거자기한테 이거" -> "자기한테 이거"). Only long
     * exact halves are collapsed; short intentional repeats such as
     * "보내줘 보내줘" are left alone, and saying the same sentence again in a
     * later chunk is handled by the caller's time window, not here.
     */
    fun collapseExactDouble(text: String): String {
        var current = text.trim()
        repeat(3) {
            val collapsed = collapseOnce(current)
            if (collapsed == current) return current
            current = collapsed
        }
        return current
    }

    private fun collapseOnce(text: String): String {
        val (norm, indices) = normalizeWithIndices(text)
        if (norm.length < MIN_DOUBLE_HALF_LENGTH * 2 || norm.length % 2 != 0) return text
        val half = norm.length / 2
        if (norm.substring(0, half) != norm.substring(half)) return text
        val cut = indices[half]
        val result = text.substring(0, cut).trim()
            .trimEnd { it.isWhitespace() || PUNCTUATION.indexOf(it) >= 0 }
        return result.ifBlank { text }
    }

    /**
     * Longest overlap where the draft's normalized tail equals the segment's
     * normalized head. A recognizer that re-delivers cumulative text
     * (previous sentence + new words) shows up as a long overlap; only the
     * non-overlapping remainder should be appended.
     */
    fun overlapLength(draftNorm: String, segmentNorm: String): Int {
        val max = minOf(draftNorm.length, segmentNorm.length)
        for (len in max downTo 1) {
            if (draftNorm.endsWith(segmentNorm.substring(0, len))) return len
        }
        return 0
    }

    /**
     * The raw remainder of [text] after skipping [normalizedPrefixLength]
     * normalized characters, with leading spacing/punctuation trimmed.
     */
    fun remainderAfterNormalizedPrefix(text: String, normalizedPrefixLength: Int): String {
        val (norm, indices) = normalizeWithIndices(text)
        if (normalizedPrefixLength >= norm.length) return ""
        val start = indices[normalizedPrefixLength]
        return text.substring(start).trim()
            .trimStart { it.isWhitespace() || PUNCTUATION.indexOf(it) >= 0 }
    }

    /** Normalized text plus, for each normalized char, its index in the original. */
    private fun normalizeWithIndices(text: String): Pair<String, List<Int>> {
        val out = StringBuilder(text.length)
        val indices = ArrayList<Int>(text.length)
        for (i in text.indices) {
            val ch = text[i]
            if (ch.isWhitespace() || PUNCTUATION.indexOf(ch) >= 0) continue
            out.append(ch.lowercaseChar())
            indices.add(i)
        }
        return out.toString() to indices
    }
}
