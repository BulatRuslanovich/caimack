// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.ui

import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NewYearModeTest {
    @Test
    fun `automatic decorations follow the local season across the year boundary`() {
        val automatic = NewYearMode.Auto
        assertFalse(automatic.isActive(LocalDate.of(2026, 11, 30)))
        assertTrue(automatic.isActive(LocalDate.of(2026, 12, 1)))
        assertTrue(automatic.isActive(LocalDate.of(2026, 12, 31)))
        assertTrue(automatic.isActive(LocalDate.of(2027, 1, 1)))
        assertTrue(automatic.isActive(LocalDate.of(2027, 1, 14)))
        assertFalse(automatic.isActive(LocalDate.of(2027, 1, 15)))
    }

    @Test
    fun `saved overrides work year round and old installs default to automatic`() {
        assertEquals(NewYearMode.Auto, NewYearMode.of(null))
        assertEquals(NewYearMode.Auto, NewYearMode.of("unknown"))
        assertTrue(NewYearMode.of("on").isActive(LocalDate.of(2026, 7, 1)))
        assertFalse(NewYearMode.of("off").isActive(LocalDate.of(2026, 12, 20)))
    }
}
