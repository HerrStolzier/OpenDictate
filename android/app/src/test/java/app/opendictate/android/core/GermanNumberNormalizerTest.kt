package app.opendictate.android.core

import org.junit.Assert.assertEquals
import org.junit.Test

class GermanNumberNormalizerTest {
    @Test
    fun convertsClockTimesAndNumbersFromThirteenUpwards() {
        assertEquals("Wir treffen uns um 8 Uhr.", GermanNumberNormalizer.normalize("Wir treffen uns um acht Uhr."))
        assertEquals("Um 14 Uhr geht es los.", GermanNumberNormalizer.normalize("Um vierzehn Uhr geht es los."))
        assertEquals("Das kostet 15 Euro.", GermanNumberNormalizer.normalize("Das kostet fünfzehn Euro."))
        assertEquals("Ich bin 23 Minuten da.", GermanNumberNormalizer.normalize("Ich bin dreiundzwanzig Minuten da."))
    }

    @Test
    fun keepsZeroToTwelveAsWordsOutsideClockTimes() {
        assertEquals("In sieben Tagen bin ich zurück.", GermanNumberNormalizer.normalize("In sieben Tagen bin ich zurück."))
        assertEquals("Zwei Kaffee und drei Brötchen.", GermanNumberNormalizer.normalize("Zwei Kaffee und drei Brötchen."))
    }
}
