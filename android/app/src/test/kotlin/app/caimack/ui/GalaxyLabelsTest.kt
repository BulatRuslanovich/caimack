// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.ui

import app.caimack.api.YearStar
import org.junit.Assert.assertEquals
import org.junit.Test

class GalaxyLabelsTest {
    @Test
    fun `anchors stay on distinct artists across months and favor separated stars`() {
        fun star(artist: String, y: Float, months: Int) = YearStar(listOf(.5f, y, .5f), 1, months, artist)
        val stars = listOf(
            star("A", .5f, 1), star("A", .8f, 2), star("B", .51f, 2),
            star("C", .8f, 1), star("D", .15f, 2), star("E", .4f, 4),
        )
        assertEquals(listOf(0, 3, 4), galaxyLabels(stars))
        assertEquals(listOf(0, 3, 2), galaxyLabels(stars.take(4)))
        assertEquals(listOf(0), galaxyLabels(stars.take(2)))
    }
}
