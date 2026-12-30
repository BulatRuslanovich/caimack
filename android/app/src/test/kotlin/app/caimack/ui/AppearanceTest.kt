// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppearanceTest {
    @Test
    fun `saved theme choices override only the system default`() {
        assertTrue(Appearance.isDark(Appearance.SYSTEM, systemDark = true))
        assertFalse(Appearance.isDark(Appearance.SYSTEM, systemDark = false))
        assertTrue(Appearance.isDark(Appearance.DARK, systemDark = false))
        assertFalse(Appearance.isDark(Appearance.LIGHT, systemDark = true))
        assertTrue(Appearance.isDark("unknown", systemDark = true))
    }
}
