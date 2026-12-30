package app.opendictate.android.core

import kotlin.math.abs

/**
 * On-device adaptive thumb-offset model (Android counterpart to iOS `TypingModel`).
 *
 * Keeps only a running average `(dx, dy)` offset per individual letter key (in units
 * of key width/height, clamped to +/-0.30). Never records key sequences, words, or
 * messages, and never updates in password/OTP fields.
 */
class AdaptiveTouchModel {
    data class KeyOffset(var dx: Float = 0f, var dy: Float = 0f, var samples: Int = 0)

    private val offsets = HashMap<Char, KeyOffset>(32)

    /**
     * Records where a confirmed tap landed relative to [key]'s center (`dx`, `dy` normalized
     * to key width/height).
     */
    fun record(key: Char, dx: Float, dy: Float) {
        val lc = key.lowercaseChar()
        if (!lc.isLetter()) return
        if (abs(dx) > 0.75f || abs(dy) > 0.75f) return
        val entry = offsets.getOrPut(lc) { KeyOffset() }
        val alpha = if (entry.samples < 10) 0.20f else 0.08f
        entry.dx = (entry.dx * (1f - alpha) + dx * alpha).coerceIn(-MAX_SHIFT, MAX_SHIFT)
        entry.dy = (entry.dy * (1f - alpha) + dy * alpha).coerceIn(-MAX_SHIFT, MAX_SHIFT)
        entry.samples++
    }

    /** Returns learned `(dx, dy)` bias for [key] once enough samples exist, else `(0, 0)`. */
    fun biasFor(key: Char): Pair<Float, Float> {
        val entry = offsets[key.lowercaseChar()] ?: return 0f to 0f
        if (entry.samples < MIN_SAMPLES) return 0f to 0f
        return entry.dx to entry.dy
    }

    fun clear() {
        offsets.clear()
    }

    fun serialize(): String = buildString {
        for ((ch, entry) in offsets) {
            if (entry.samples > 0) {
                append(ch).append('\t')
                    .append(entry.dx).append('\t')
                    .append(entry.dy).append('\t')
                    .append(entry.samples).append('\n')
            }
        }
    }

    fun load(raw: String?) {
        offsets.clear()
        if (raw.isNullOrBlank()) return
        for (line in raw.lineSequence()) {
            val parts = line.split('\t')
            if (parts.size != 4 || parts[0].length != 1) continue
            val ch = parts[0][0]
            val dx = parts[1].toFloatOrNull()?.coerceIn(-MAX_SHIFT, MAX_SHIFT) ?: continue
            val dy = parts[2].toFloatOrNull()?.coerceIn(-MAX_SHIFT, MAX_SHIFT) ?: continue
            val samples = parts[3].toIntOrNull()?.coerceAtLeast(0) ?: continue
            offsets[ch] = KeyOffset(dx, dy, samples)
        }
    }

    companion object {
        const val MIN_SAMPLES = 5
        const val MAX_SHIFT = 0.28f
    }
}
