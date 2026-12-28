package io.github.felixclements.ownwave.playback

import androidx.annotation.OptIn
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi

/**
 * Which media controllers get the full session. The service is exported (it has to be, for the
 * notification, Bluetooth, Android Auto and the system), so any app on the phone can connect.
 * Only trusted controllers may browse the library, change the queue, or send like and ban; every
 * other app gets transport controls and the current track, like a lock screen.
 */
internal object ControllerAccess {

    /** Car hosts that browse: Android Auto on the phone, and Android Automotive's media center. */
    val CAR_PACKAGES = setOf(
        "com.google.android.projection.gearhead",
        "com.android.car.media",
    )

    /**
     * @param systemTrusted Media3's `ControllerInfo.isTrusted`: the controller holds
     *   MEDIA_CONTENT_CONTROL or is an enabled notification listener (System UI, Bluetooth, Assistant).
     * @param carHost Media3 recognised the controller as Android Auto or Automotive.
     */
    fun isTrusted(packageName: String, ownPackage: String, systemTrusted: Boolean, carHost: Boolean): Boolean =
        systemTrusted || carHost || packageName == ownPackage || packageName in CAR_PACKAGES

    /**
     * Who may start any list, change the queue or say that a song was banned: the app's own pages. Everyone else that is
     * trusted (car hosts, the system, notification listeners) has stations and the controls, and car hosts
     * also what [seesYourMusic] is about.
     *
     * @param nameVerified Media3 checked that the controller's process has that package.
     */
    fun isOwnApp(packageName: String, ownPackage: String, nameVerified: Boolean): Boolean =
        nameVerified && packageName == ownPackage

    /**
     * Who may browse and start what is the user's own: liked songs, their playlists and saved releases.
     * Car hosts ask through Android Auto. The others that are trusted have the stations, as ever.
     *
     * @param nameVerified the controller's process has that package.
     */
    fun seesYourMusic(packageName: String, ownPackage: String, nameVerified: Boolean): Boolean =
        nameVerified && (packageName == ownPackage || packageName in CAR_PACKAGES)

    /** Play, pause, skip and seek, plus the current track's metadata. No queue, no library, no item changes. */
    val TRANSPORT_COMMANDS: List<Int> = listOf(
        Player.COMMAND_PLAY_PAUSE,
        Player.COMMAND_PREPARE,
        Player.COMMAND_STOP,
        Player.COMMAND_SEEK_TO_DEFAULT_POSITION,
        Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
        Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
        Player.COMMAND_SEEK_TO_PREVIOUS,
        Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
        Player.COMMAND_SEEK_TO_NEXT,
        Player.COMMAND_SEEK_BACK,
        Player.COMMAND_SEEK_FORWARD,
        Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
        Player.COMMAND_GET_METADATA,
    )

    /**
     * What a trusted controller does not get of the player. Nobody may set the player's own shuffle and
     * repeat: it holds only a part of a list, so the app has commands for these ([Commands.SHUFFLE]). Only
     * the app itself changes the queue. The others can still start a station.
     */
    fun refusedCommands(ownApp: Boolean): List<Int> =
        listOf(Player.COMMAND_SET_SHUFFLE_MODE, Player.COMMAND_SET_REPEAT_MODE) + if (ownApp) emptyList() else listOf(Player.COMMAND_CHANGE_MEDIA_ITEMS)

    /** [TRANSPORT_COMMANDS] as Media3 player commands (needs the Android runtime). */
    @OptIn(UnstableApi::class)
    fun transportPlayerCommands(): Player.Commands =
        Player.Commands.Builder().addAll(*TRANSPORT_COMMANDS.toIntArray()).build()
}
