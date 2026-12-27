package io.github.felixclements.ownwave.playback

import androidx.media3.common.Player
import io.github.felixclements.ownwave.api.models.Listen
import io.github.felixclements.ownwave.api.models.Listen.EndReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** The listens [PlayReporter] makes of what the player does. */
class ListensTest {
    private var ms = 5_000L
    private val start = OffsetDateTime.of(2026, 12, 27, 10, 0, 0, 0, ZoneOffset.UTC)
    private val reporter = PlayReporter(clock = { ms }, now = { start.toInstant().toEpochMilli() + ms - 5_000 })
    private val station = PlayedFrom("station", "s1")

    private fun wait(seconds: Double) {
        ms += (seconds * 1000).toLong()
    }

    /** What the service does when the player goes to another item, by Media3's reason. */
    private fun goTo(trackId: String?, transition: Int, wentBack: Boolean = false, playing: Boolean = true): Listen? {
        val ended = reporter.end(endReason(transition, wentBack))
        reporter.song(trackId, station)
        reporter.sound(playing)
        return ended
    }

    private fun play(trackId: String) = goTo(trackId, Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED)

    @Test fun `a song heard to its end is finished, and the next one counts from there`() {
        play("t1")
        wait(200.0)
        val first = goTo("t2", Player.MEDIA_ITEM_TRANSITION_REASON_AUTO)!!
        wait(30.5)
        val second = goTo("t3", Player.MEDIA_ITEM_TRANSITION_REASON_SEEK)!!
        UUID.fromString(first.id)
        assertEquals(
            Listen(first.id, "t1", start, 200.0, EndReason.FINISHED, fromType = "station", fromId = "s1"),
            first,
        )
        assertEquals("t2", second.trackId)
        assertEquals(30.5, second.secondsHeard, 0.0)
        assertEquals(EndReason.NEXT, second.endReason)
        assertEquals(start.plusSeconds(200), second.startedAt)
        assertNotEquals(first.id, second.id)
    }

    @Test fun `going back ends the song with previous`() {
        play("t2")
        wait(2.0)
        val ended = goTo("t1", Player.MEDIA_ITEM_TRANSITION_REASON_SEEK, wentBack = true)!!
        assertEquals(EndReason.PREVIOUS, ended.endReason)
        assertEquals(2.0, ended.secondsHeard, 0.0)
    }

    @Test fun `starting something else replaces the song`() {
        play("t1")
        wait(9.0)
        assertEquals(EndReason.REPLACED, play("t9")!!.endReason)
    }

    @Test fun `a repeated song is a new listen each time`() {
        play("t1")
        wait(100.0)
        val first = goTo("t1", Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT)!!
        wait(50.0)
        val second = reporter.end(EndReason.STOPPED)!!
        assertEquals(EndReason.FINISHED, first.endReason)
        assertEquals(100.0, first.secondsHeard, 0.0)
        assertEquals(50.0, second.secondsHeard, 0.0)
        assertNotEquals(first.id, second.id)
    }

    @Test fun `pauses, buffering and jumps add nothing`() {
        play("t1")
        wait(10.0)
        reporter.sound(false) // pause, or another app took the audio focus
        wait(3600.0)
        reporter.sound(true)
        wait(5.0)
        reporter.sound(false) // a jump: the player buffers at the new position
        wait(2.0)
        reporter.sound(true)
        reporter.sound(true)
        wait(20.0)
        reporter.sound(false)
        wait(60.0)
        assertEquals(35.0, reporter.end(EndReason.STOPPED)!!.secondsHeard, 0.0)
    }

    @Test fun `the listen starts with the first sound`() {
        goTo("t1", Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED, playing = false)
        wait(7.0)
        reporter.sound(true)
        wait(1.0)
        assertEquals(start.plusSeconds(7), reporter.end(EndReason.NEXT)!!.startedAt)
    }

    @Test fun `a song that was never heard is not a listen`() {
        assertNull(reporter.end(EndReason.STOPPED))
        goTo("t1", Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED, playing = false)
        wait(5.0)
        assertNull(goTo("t2", Player.MEDIA_ITEM_TRANSITION_REASON_SEEK))
    }

    @Test fun `the first end wins, so a ban is not also a replacement`() {
        play("t1")
        wait(8.0)
        assertEquals(EndReason.REMOVED, reporter.end(EndReason.REMOVED)!!.endReason)
        assertNull(goTo("t2", Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED))
        wait(3.0)
        assertEquals("t2", reporter.end(EndReason.STOPPED)!!.trackId)
    }

    @Test fun `playing the last song again after its end is a new listen`() {
        play("t1")
        wait(100.0)
        reporter.end(EndReason.FINISHED)
        reporter.sound(false)
        wait(50.0)
        assertNull(reporter.end(EndReason.STOPPED))
        reporter.sound(true)
        wait(4.0)
        assertEquals(4.0, reporter.end(EndReason.STOPPED)!!.secondsHeard, 0.0)
    }

    @Test fun `nothing playing is not a listen`() {
        play("t1")
        wait(5.0)
        goTo(null, Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED)
        wait(5.0)
        assertNull(reporter.end(EndReason.STOPPED))
    }

    @Test fun `a source without an id`() {
        reporter.song("t1", PlayedFrom("liked"))
        reporter.sound(true)
        val listen = reporter.end(EndReason.NEXT)!!
        assertEquals("liked", listen.fromType)
        assertNull(listen.fromId)
    }
}
