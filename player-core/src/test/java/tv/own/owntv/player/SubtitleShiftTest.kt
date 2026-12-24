package tv.own.owntv.player

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SubtitleShiftTest {
    @get:Rule val dir = TemporaryFolder()

    private fun shift(name: String, text: String, ms: Int): String {
        val file = dir.newFile(name).apply { writeText(text) }
        return SubtitleShift.shiftedCopy(RuntimeEnvironment.getApplication(), file, ms).readText()
    }

    @Test
    fun webVttTimesWithoutHoursAreShifted() {
        assertEquals(
            "00:00:21.500 --> 00:00:25.900 align:start",
            shift("a.vtt", "00:20.000 --> 00:24.400 align:start", 1_500),
        )
    }

    @Test
    fun everyHourLengthIsShiftedWhole() {
        assertEquals("01:02:04.000 --> 01:02:05.000", shift("b.vtt", "1:02:03.000 --> 1:02:04.000", 1_000))
        assertEquals("100:00:01.000 --> 100:00:02.000", shift("c.vtt", "100:00:00.000 --> 100:00:01.000", 1_000))
    }

    @Test
    fun srtKeepsItsCommaAndNeverGoesBelowZero() {
        assertEquals("1\n00:00:00,000 --> 00:00:22,400\nAt 00:20", shift("d.srt", "1\n00:00:01,000 --> 00:00:24,400\nAt 00:20", -2_000))
    }
}
