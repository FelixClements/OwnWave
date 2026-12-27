package io.github.felixclements.ownwave.playback

import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class ListStartsTest {
    private fun start() = ListStart(SongList.whole(Source.Liked, listOf(Song("t", "T"))))

    @Test fun `the service gets the list that was put last, once`() {
        val old = ListStarts.put(start())
        val list = start()
        val token = ListStarts.put(list)
        assertNull(ListStarts.take(old))
        assertSame(list, ListStarts.take(token))
        assertNull(ListStarts.take(token))
    }
}
