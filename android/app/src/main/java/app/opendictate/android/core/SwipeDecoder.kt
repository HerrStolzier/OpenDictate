package app.opendictate.android.core

import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min

/**
 * Pure-Kotlin offline German QWERTZ Swipe/Glide Typing decoder.
 *
 * Converts a finger trace `(x, y)` in normalized key-grid coordinates (`0..11`, `0..3`)
 * into ranked German words from `WordFrequency` in < 5 ms with zero network calls.
 */
class SwipeDecoder(
    private val frequency: WordFrequency = WordFrequency()
) {
    data class TracePoint(val col: Double, val row: Double)

    /**
     * Decodes a swipe path into up to [maxResults] ranked German candidate words.
     * [points] are expressed in QWERTZ grid coordinates (`col in 0..10.5`, `row in 0..2.5`).
     */
    fun decode(
        points: List<TracePoint>,
        previousWord: String? = null,
        maxResults: Int = 3
    ): List<String> {
        if (points.size < 4 || frequency.isEmpty) return emptyList()
        val resampled = resample(points, TARGET_SAMPLES)
        val pathLength = polylineLength(resampled)
        if (pathLength < 0.75) return emptyList()

        val startKeys = nearestKeys(resampled.first(), count = 3)
        val endKeys = nearestKeys(resampled.last(), count = 3)
        if (startKeys.isEmpty() || endKeys.isEmpty()) return emptyList()

        val minLen = max(2, (pathLength / 5.5).toInt())
        val maxLen = min(22, max(6, (pathLength * 2.4).toInt() + 4))
        val candidates = frequency.swipeCandidates(startKeys, endKeys, minLen, maxLen, maxResults = 180)
        if (candidates.isEmpty()) return emptyList()

        val scored = ArrayList<Pair<String, Double>>(candidates.size)
        for (word in candidates) {
            val shapeErr = shapeError(resampled, word)
            if (shapeErr > MAX_SHAPE_ERROR) continue
            val count = frequency.count(word)
            val pair = if (!previousWord.isNullOrBlank()) frequency.pairCount(word, previousWord) else 0
            val score = shapeErr -
                0.12 * log10(1.0 + count.toDouble()) -
                0.18 * log10(1.0 + pair.toDouble())
            scored.add(word to score)
        }
        scored.sortBy { it.second }
        return scored.take(maxResults).map { it.first }
    }

    /**
     * Computes average bidirectional spatial distance between the user's swipe path
     * and the ideal polyline connecting the centers of `word`'s letters on QWERTZ.
     */
    private fun shapeError(userPath: List<TracePoint>, word: String): Double {
        val idealRaw = ArrayList<TracePoint>(word.length)
        for (ch in word) {
            val pos = AutocorrectEngine.keyPosition(ch) ?: continue
            val pt = TracePoint(pos.first, pos.second)
            if (idealRaw.isEmpty() || idealRaw.last() != pt) {
                idealRaw.add(pt)
            }
        }
        if (idealRaw.size < 2) return Double.POSITIVE_INFINITY
        val idealPath = resample(idealRaw, userPath.size)

        var sumDist = 0.0
        for (i in userPath.indices) {
            val a = userPath[i]
            val b = idealPath[i]
            val dx = a.col - b.col
            val dy = (a.row - b.row) * 1.15
            sumDist += hypot(dx, dy)
        }
        val startPenalty = hypot(
            userPath.first().col - idealPath.first().col,
            (userPath.first().row - idealPath.first().row) * 1.2
        )
        val endPenalty = hypot(
            userPath.last().col - idealPath.last().col,
            (userPath.last().row - idealPath.last().row) * 1.2
        )
        return (sumDist / userPath.size) + 0.35 * (startPenalty + endPenalty)
    }

    private fun nearestKeys(pt: TracePoint, count: Int): List<Char> =
        ALL_KEYS.mapNotNull { ch ->
            val pos = AutocorrectEngine.keyPosition(ch) ?: return@mapNotNull null
            ch to hypot(pt.col - pos.first, (pt.row - pos.second) * 1.15)
        }
            .sortedBy { it.second }
            .take(count)
            .map { it.first }

    private fun polylineLength(pts: List<TracePoint>): Double {
        var total = 0.0
        for (i in 1 until pts.size) {
            total += hypot(pts[i].col - pts[i - 1].col, pts[i].row - pts[i - 1].row)
        }
        return total
    }

    private fun resample(pts: List<TracePoint>, n: Int): List<TracePoint> {
        if (pts.size <= 1) return List(n) { pts.firstOrNull() ?: TracePoint(0.0, 0.0) }
        val totalLen = polylineLength(pts)
        if (totalLen <= 1e-6) return List(n) { pts.first() }
        val step = totalLen / (n - 1)
        val out = ArrayList<TracePoint>(n)
        out.add(pts.first())

        var accum = 0.0
        var i = 1
        var prev = pts[0]
        while (i < pts.size && out.size < n - 1) {
            val curr = pts[i]
            val seg = hypot(curr.col - prev.col, curr.row - prev.row)
            if (accum + seg >= step && seg > 1e-6) {
                val t = (step - accum) / seg
                val interp = TracePoint(
                    prev.col + t * (curr.col - prev.col),
                    prev.row + t * (curr.row - prev.row)
                )
                out.add(interp)
                prev = interp
                accum = 0.0
            } else {
                accum += seg
                prev = curr
                i++
            }
        }
        while (out.size < n) out.add(pts.last())
        return out
    }

    companion object {
        private const val TARGET_SAMPLES = 24
        private const val MAX_SHAPE_ERROR = 2.65
        private val ALL_KEYS: List<Char> = "qwertzuiopüasdfghjklöäyxcvbnmß".toList()
    }
}
