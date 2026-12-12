package app.opendictate.android.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TokenPolicyTest {
    @Test
    fun skipsStructuralTraps() {
        val traps = listOf(
            "https://opendictate.app",
            "http://example.com/test",
            "github.com/HerrStolzier/OpenDictate",
            "example.com",
            "basti@opendictate.app",
            "/usr/local/bin",
            "C:\\Windows\\System32",
            "README.md",
            "config.json",
            "camelCaseWord",
            "HTTPSConnection",
            "snake_case_name",
            "--verbose",
            "foo=bar",
            "@opendictate",
            "#android",
            "API",
            "PDF",
            "v1.0.6",
            "2.3.4-beta.1",
            "   "
        )
        for (token in traps) {
            assertTrue("Expected skip for '$token'", TokenPolicy.shouldSkipAutocorrect(token))
        }
    }

    @Test
    fun allowsNormalGermanAndEnglishWords() {
        val normalWords = listOf(
            "nciht",
            "undwas",
            "mude",
            "uber",
            "Stunde",
            "Haus",
            "gehen",
            "Österreich",
            "Straße",
            "from",
            "E-Mail"
        )
        for (word in normalWords) {
            assertFalse("Expected autocorrect allowed for '$word'", TokenPolicy.shouldSkipAutocorrect(word))
        }
    }
}
