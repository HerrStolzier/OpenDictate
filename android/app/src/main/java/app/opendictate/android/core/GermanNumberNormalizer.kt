package app.opendictate.android.core

/**
 * Formats spoken German clock times and numbers >= 13 as digits
 * (matching OpenDictate on macOS, iOS, and Linux).
 * Leaves numbers 0..12 as words except before "Uhr" ("acht Uhr" -> "8 Uhr").
 */
object GermanNumberNormalizer {
    private val smallWords = mapOf(
        "null" to 0, "eins" to 1, "ein" to 1, "zwei" to 2, "zwo" to 2, "drei" to 3,
        "vier" to 4, "fünf" to 5, "sechs" to 6, "sieben" to 7, "acht" to 8,
        "neun" to 9, "zehn" to 10, "elf" to 11, "zwölf" to 12
    )

    private val numbers13To99: Map<String, Int> = buildMap {
        put("dreizehn", 13)
        put("vierzehn", 14)
        put("fünfzehn", 15)
        put("sechzehn", 16)
        put("siebzehn", 17)
        put("achtzehn", 18)
        put("neunzehn", 19)
        val tens = listOf(
            20 to "zwanzig", 30 to "dreißig", 40 to "vierzig", 50 to "fünfzig",
            60 to "sechzig", 70 to "siebzig", 80 to "achtzig", 90 to "neunzig"
        )
        val units = listOf(
            1 to "ein", 2 to "zwei", 3 to "drei", 4 to "vier", 5 to "fünf",
            6 to "sechs", 7 to "sieben", 8 to "acht", 9 to "neun"
        )
        for ((tenVal, tenWord) in tens) {
            put(tenWord, tenVal)
            for ((uVal, uWord) in units) {
                put("${uWord}und$tenWord", tenVal + uVal)
            }
        }
    }

    private val clockRegex = Regex(
        "\\b([A-Za-zÄÖÜäöüß]+)(\\s+Uhr)\\b",
        setOf(RegexOption.IGNORE_CASE)
    )
    private val wordRegex = Regex("\\b[A-Za-zÄÖÜäöüß]+\\b")

    fun normalize(text: String): String {
        if (text.isEmpty()) return text
        // First normalize German clock times ("acht Uhr" -> "8 Uhr", "vierzehn Uhr" -> "14 Uhr").
        val withTimes = clockRegex.replace(text) { m ->
            val word = m.groupValues[1].lowercase()
            val num = smallWords[word] ?: numbers13To99[word]
            if (num != null && num in 0..24) {
                "$num${m.groupValues[2]}"
            } else {
                m.value
            }
        }
        // Then convert standalone German numbers >= 13 (13..99) to digits.
        return wordRegex.replace(withTimes) { m ->
            val num = numbers13To99[m.value.lowercase()]
            num?.toString() ?: m.value
        }
    }
}
