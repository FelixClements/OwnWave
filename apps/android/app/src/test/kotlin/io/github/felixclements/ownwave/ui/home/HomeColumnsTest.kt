package io.github.felixclements.ownwave.ui.home

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Test

class HomeColumnsTest {
    @Test fun `cards are two beside each other on every phone, and never more than six`() {
        assertEquals(listOf(2, 2, 2, 4, 5, 6, 6), listOf(280, 360, 411, 800, 915, 1280, 2000).map { cardColumns(it.dp) })
    }

    @Test fun `low rows are two beside each other, but not with large text or on a very small phone`() {
        assertEquals(2, tileColumns(360.dp, 1f))
        assertEquals(1, tileColumns(300.dp, 1f))
        assertEquals(1, tileColumns(411.dp, 2f))
        assertEquals(2, tileColumns(700.dp, 2f))
        assertEquals(3, tileColumns(915.dp, 1f))
    }
}
