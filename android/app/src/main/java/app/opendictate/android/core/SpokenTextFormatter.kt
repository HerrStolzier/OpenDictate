package app.opendictate.android.core

/**
 * Local German post-processor for dictated speech:
 * - Converts spoken German punctuation ("Komma", "Punkt", "Fragezeichen", "Ausrufezeichen",
 *   "Doppelpunkt", "neue Zeile", "neuer Absatz")
 * - Optionally removes German filler hesitations ("äh", "ähm", "hm")
 * - Normalizes German spoken numbers via `GermanNumberNormalizer`
 */
object SpokenTextFormatter {

    private val FILLER_RE = Regex(
        pattern = "(^|\\s)(ähm+|äh+|hm+|öhm+)(?=[\\s,.!?;:]|$)",
        option = RegexOption.IGNORE_CASE
    )
    private val MULTI_SPACE_RE = Regex(" {2,}")
    private val SPACE_BEFORE_PUNCT_RE = Regex(" +([,.!?:;])")
    private val NEWLINE_SPACE_RE = Regex(" *\\n *")

    private val SPOKEN_PUNCTUATION: List<Pair<Regex, String>> = listOf(
        Regex("\\bneuer\\s+absatz\\b", RegexOption.IGNORE_CASE) to "\n\n",
        Regex("\\bneue\\s+zeile\\b", RegexOption.IGNORE_CASE) to "\n",
        Regex("\\bausrufezeichen\\b", RegexOption.IGNORE_CASE) to "!",
        Regex("\\bfragezeichen\\b", RegexOption.IGNORE_CASE) to "?",
        Regex("\\bdoppelpunkt\\b", RegexOption.IGNORE_CASE) to ":",
        Regex("\\bsemikolon\\b", RegexOption.IGNORE_CASE) to ";",
        Regex("\\bkomma\\b", RegexOption.IGNORE_CASE) to ",",
        Regex("\\bpunkt\\b", RegexOption.IGNORE_CASE) to "."
    )

    fun format(
        raw: String,
        spokenPunctuation: Boolean = true,
        removeFillers: Boolean = true
    ): String {
        var text = raw.trim()
        if (text.isEmpty()) return ""

        if (removeFillers) {
            text = FILLER_RE.replace(text, " ")
        }

        if (spokenPunctuation) {
            for ((regex, mark) in SPOKEN_PUNCTUATION) {
                text = regex.replace(text, mark)
            }
        }

        text = GermanNumberNormalizer.normalize(text)
        text = SPACE_BEFORE_PUNCT_RE.replace(text, "$1")
        text = NEWLINE_SPACE_RE.replace(text, "\n")
        text = MULTI_SPACE_RE.replace(text, " ").trim()

        // Capitalize the first letter after sentence-ending punctuation or newline.
        return capitalizeSentenceStarts(text)
    }

    private fun capitalizeSentenceStarts(text: String): String {
        if (text.isEmpty()) return text
        val out = StringBuilder(text.length)
        var capNext = false
        for (ch in text) {
            val mapped = if (capNext && ch.isLetter()) {
                capNext = false
                ch.uppercaseChar()
            } else {
                if (ch in ".!?\n") {
                    capNext = true
                } else if (!ch.isWhitespace()) {
                    capNext = false
                }
                ch
            }
            out.append(mapped)
        }
        return out.toString()
    }
}
