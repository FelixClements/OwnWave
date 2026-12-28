package io.github.felixclements.ownwave.playback

import androidx.media3.common.Player
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ControllerAccessTest {
    private val own = "io.github.felixclements.ownwave"

    private fun trusted(pkg: String, systemTrusted: Boolean = false, carHost: Boolean = false) =
        ControllerAccess.isTrusted(pkg, own, systemTrusted, carHost)

    @Test fun `own app and car hosts are trusted`() {
        assertTrue(trusted(own))
        assertTrue(trusted("com.google.android.projection.gearhead"))
        assertTrue(trusted("com.android.car.media"))
        assertTrue(trusted("com.example.anything", carHost = true))
    }

    @Test fun `system trusted controllers are trusted`() {
        assertTrue(trusted("com.android.systemui", systemTrusted = true))
        assertTrue(trusted("com.android.bluetooth", systemTrusted = true))
    }

    @Test fun `other apps are not trusted`() {
        assertFalse(trusted("com.evil.app"))
        assertFalse(trusted("$own.evil"))
        assertFalse(trusted("android.media.session.MediaController"))
    }

    @Test fun `only this app itself may start a list, also when others are trusted`() {
        fun own(pkg: String, verified: Boolean = true) = ControllerAccess.isOwnApp(pkg, own, verified)
        assertTrue(own(own))
        assertFalse(own(own, verified = false)) // says it is this app
        for (pkg in ControllerAccess.CAR_PACKAGES + listOf("com.android.systemui", "$own.evil", "com.evil.app")) assertFalse(pkg, own(pkg))
    }

    @Test fun `untrusted controllers get transport only`() {
        val commands = ControllerAccess.TRANSPORT_COMMANDS
        for (allowed in listOf(Player.COMMAND_PLAY_PAUSE, Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_GET_METADATA)) {
            assertTrue("missing $allowed", allowed in commands)
        }
        for (denied in listOf(
            Player.COMMAND_GET_TIMELINE,
            Player.COMMAND_SET_MEDIA_ITEM,
            Player.COMMAND_CHANGE_MEDIA_ITEMS,
            Player.COMMAND_SET_PLAYLIST_METADATA,
        )) {
            assertFalse("should not allow $denied", denied in commands)
        }
    }

    @Test fun `only this app itself may change the queue, and nobody the player's own shuffle and repeat`() {
        for (own in listOf(true, false)) {
            val refused = ControllerAccess.refusedCommands(own)
            assertTrue(Player.COMMAND_SET_SHUFFLE_MODE in refused)
            assertTrue(Player.COMMAND_SET_REPEAT_MODE in refused)
            assertEquals(!own, Player.COMMAND_CHANGE_MEDIA_ITEMS in refused)
            // They still start a station and see the queue.
            assertFalse(Player.COMMAND_SET_MEDIA_ITEM in refused)
            assertFalse(Player.COMMAND_GET_TIMELINE in refused)
        }
        for (denied in listOf(Player.COMMAND_SET_SHUFFLE_MODE, Player.COMMAND_SET_REPEAT_MODE)) assertFalse(denied in ControllerAccess.TRANSPORT_COMMANDS)
    }

    @Test fun `only this app and a real car see the user's own music`() {
        fun sees(pkg: String, verified: Boolean = true) = ControllerAccess.seesYourMusic(pkg, own, verified)
        for (pkg in ControllerAccess.CAR_PACKAGES + own) {
            assertTrue(pkg, sees(pkg))
            assertFalse(pkg, sees(pkg, verified = false)) // says it is that app
        }
        // Trusted, but they had stations only.
        for (pkg in listOf("com.android.systemui", "com.android.bluetooth", "com.example.listener", "$own.evil")) assertFalse(pkg, sees(pkg))
    }
}
