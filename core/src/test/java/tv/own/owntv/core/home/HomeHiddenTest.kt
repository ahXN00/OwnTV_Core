package tv.own.owntv.core.home

import org.junit.Assert.assertEquals
import org.junit.Test

class HomeHiddenTest {
    private val hidden = mapOf("1:5" to 1_000L, "1:6" to 1_000L)

    @Test
    fun `only what was watched after it was hidden comes back`() {
        assertEquals(setOf("1:5"), watchedAgain(hidden, listOf("1:5" to 1_001L, "1:6" to 999L, "1:7" to 5_000L)))
    }

    @Test
    fun `being hidden in the moment it was last watched is not watching it again`() {
        assertEquals(emptySet<String>(), watchedAgain(hidden, listOf("1:5" to 1_000L)))
    }
}
