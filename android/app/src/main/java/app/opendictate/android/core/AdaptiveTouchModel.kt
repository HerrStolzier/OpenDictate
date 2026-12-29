package app.opendictate.android.core

import kotlin.math.abs
import kotlin.math.hypot

/**
 * Bayesian Shrinkage-Regularized Adaptive Touch Model (v2).
 *
 * Addresses the HCI "co-adaptation feedback loop" discovered on live multi-day Pixel usage
 * where raw per-tap updates caused letter centers to drift up to +/-28% into neighboring keys:
 * 1. **Bayesian Shrinkage Prior (`PRIOR_STRENGTH = 40f`)**: Pulls all estimated offsets toward
 *    the physical key center `(0, 0)` unless backed by strong, consistent evidence; sparse keys
 *    (`ß`, `ä`, `x`) can never jump after a handful of taps.
 * 2. **Strict Ergonomic Cap (`MAX_SHIFT = 0.08f`)**: Prevents neighboring keys from ever
 *    crushing the boundary between them (e.g. `n` vs `m`, `s` vs `d`).
 * 3. **Confidence-Gated Word Buffer**: Taps are buffered during word composition and ONLY
 *    committed when the word completes cleanly on Space without any Backspace or heavy
 *    autocorrection. Cancelled/corrected words are discarded so typos never train the model.
 */
class AdaptiveTouchModel {
    data class KeyStats(
        var sumDx: Float = 0f,
        var sumDy: Float = 0f,
        var samples: Float = 0f
    )

    private data class PendingTap(val key: Char, val dx: Float, val dy: Float)

    private val stats = HashMap<Char, KeyStats>(32)
    private val pendingWordTaps = ArrayList<PendingTap>(24)
    private var currentWordTainted = false

    /** Buffers a tap during word entry; call [commitCleanWord] on clean Space or [discardCurrentWord] on Backspace/typo. */
    fun bufferTap(key: Char, dx: Float, dy: Float) {
        if (currentWordTainted) return
        val lc = key.lowercaseChar()
        if (!lc.isLetter()) return
        if (abs(dx) > MAX_ACCEPTED_TAP_RADIUS || abs(dy) > MAX_ACCEPTED_TAP_RADIUS) return
        if (pendingWordTaps.size < 32) {
            pendingWordTaps.add(PendingTap(lc, dx, dy))
        }
    }

    /** Marks the active word as edited/corrected so its taps will not shift key centers. */
    fun discardCurrentWord() {
        pendingWordTaps.clear()
        currentWordTainted = true
    }

    /** Resets word-level taint at word boundary without committing buffered taps. */
    fun resetWordBoundary() {
        pendingWordTaps.clear()
        currentWordTainted = false
    }

    /**
     * Commits buffered taps from a cleanly typed, un-corrected word into the Bayesian posterior.
     * Returns `true` if at least one key stat was updated.
     */
    fun commitCleanWord(): Boolean {
        val updated = !currentWordTainted && pendingWordTaps.isNotEmpty()
        if (updated) {
            for (tap in pendingWordTaps) {
                recordValidatedTap(tap.key, tap.dx, tap.dy)
            }
        }
        pendingWordTaps.clear()
        currentWordTainted = false
        return updated
    }

    /** Direct validated single-tap update (kept for deterministic unit testing). */
    fun record(key: Char, dx: Float, dy: Float) {
        val lc = key.lowercaseChar()
        if (!lc.isLetter()) return
        if (abs(dx) > MAX_ACCEPTED_TAP_RADIUS || abs(dy) > MAX_ACCEPTED_TAP_RADIUS) return
        recordValidatedTap(lc, dx, dy)
    }

    private fun recordValidatedTap(lc: Char, dx: Float, dy: Float) {
        val entry = stats.getOrPut(lc) { KeyStats() }
        // Gentle exponential forgetting once effective count reaches MAX_EFFECTIVE_SAMPLES
        // so grip changes adapt smoothly without unbounded accumulation.
        if (entry.samples >= MAX_EFFECTIVE_SAMPLES) {
            val decay = (MAX_EFFECTIVE_SAMPLES - 1f) / MAX_EFFECTIVE_SAMPLES
            entry.sumDx *= decay
            entry.sumDy *= decay
            entry.samples = MAX_EFFECTIVE_SAMPLES - 1f
        }
        entry.sumDx += dx
        entry.sumDy += dy
        entry.samples += 1f
    }

    /**
     * Maximum A Posteriori (MAP) key-center bias under Gaussian N(0, sigma_0^2) prior:
     * `bias = sum / (samples + PRIOR_STRENGTH)`, clamped to `[-MAX_SHIFT, +MAX_SHIFT]`.
     */
    fun biasFor(key: Char): Pair<Float, Float> {
        val entry = stats[key.lowercaseChar()] ?: return 0f to 0f
        if (entry.samples < MIN_SAMPLES) return 0f to 0f
        val denom = entry.samples + PRIOR_STRENGTH
        val bx = (entry.sumDx / denom).coerceIn(-MAX_SHIFT, MAX_SHIFT)
        val by = (entry.sumDy / denom).coerceIn(-MAX_SHIFT, MAX_SHIFT)
        return bx to by
    }

    /** Maximum learned vector magnitude across all keys (in key-size units, 0..MAX_SHIFT*sqrt(2)). */
    fun maxBiasMagnitude(): Float {
        var maxMag = 0f
        for (ch in stats.keys) {
            val (bx, by) = biasFor(ch)
            val mag = hypot(bx.toDouble(), by.toDouble()).toFloat()
            if (mag > maxMag) maxMag = mag
        }
        return maxMag
    }

    fun clear() {
        stats.clear()
        pendingWordTaps.clear()
        currentWordTainted = false
    }

    fun serialize(): String = buildString {
        append(HEADER_V2).append('\n')
        for ((ch, entry) in stats) {
            if (entry.samples > 0f) {
                append(ch).append('\t')
                    .append(entry.sumDx).append('\t')
                    .append(entry.sumDy).append('\t')
                    .append(entry.samples).append('\n')
            }
        }
    }

    fun load(raw: String?) {
        clear()
        if (raw.isNullOrBlank()) return
        val lines = raw.lineSequence().filter { it.isNotBlank() }.toList()
        if (lines.isEmpty()) return
        // Reject legacy v1 drifted payloads lacking the v2 Bayesian header cleanly!
        if (lines.first().trim() != HEADER_V2) return

        for (line in lines.drop(1)) {
            val parts = line.split('\t')
            if (parts.size != 4 || parts[0].length != 1) continue
            val ch = parts[0][0].lowercaseChar()
            if (!ch.isLetter()) continue
            val sumDx = parts[1].toFloatOrNull() ?: continue
            val sumDy = parts[2].toFloatOrNull() ?: continue
            val samples = parts[3].toFloatOrNull()?.coerceIn(0f, MAX_EFFECTIVE_SAMPLES) ?: continue
            val maxAllowedSum = (samples + PRIOR_STRENGTH) * MAX_SHIFT * 1.5f
            stats[ch] = KeyStats(
                sumDx = sumDx.coerceIn(-maxAllowedSum, maxAllowedSum),
                sumDy = sumDy.coerceIn(-maxAllowedSum, maxAllowedSum),
                samples = samples
            )
        }
    }

    companion object {
        private const val HEADER_V2 = "#od_touch_v2"
        const val MIN_SAMPLES = 8f
        const val PRIOR_STRENGTH = 40f
        const val MAX_SHIFT = 0.08f
        private const val MAX_ACCEPTED_TAP_RADIUS = 0.55f
        private const val MAX_EFFECTIVE_SAMPLES = 200f
    }
}
