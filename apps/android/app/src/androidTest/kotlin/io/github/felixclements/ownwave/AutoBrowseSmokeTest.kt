package io.github.felixclements.ownwave

import android.content.ComponentName
import android.media.MediaMetadata
import android.media.browse.MediaBrowser
import android.media.session.MediaController
import android.media.session.PlaybackState
import android.os.Bundle
import androidx.media3.session.MediaConstants
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.felixclements.ownwave.artwork.ArtworkUris
import io.github.felixclements.ownwave.playback.Commands
import io.github.felixclements.ownwave.playback.MediaIds
import io.github.felixclements.ownwave.playback.PlaybackService
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Talks to [PlaybackService] the way Android Auto does: through the platform [MediaBrowser]
 * (`android.media.browse.MediaBrowserService`), against the real server.
 *
 * Manual only, on a device where the app is signed in (it is skipped when signed out). Do not use
 * `connectedDebugAndroidTest`: it uninstalls the app afterwards, which deletes the sign-in. Instead:
 *
 * ```
 * ./gradlew :app:installDebug :app:installDebugAndroidTest
 * adb shell am instrument -w io.github.felixclements.ownwave.test/androidx.test.runner.AndroidJUnitRunner
 * ```
 *
 * The voice test and the lists test play for a few seconds and pause before a play is recorded (30 s).
 * What the user has none of (playlists, saved releases, daily stations) is passed over.
 * Wait a minute before the next run: the server sends an address 60 songs a minute, and then says 429.
 */
@RunWith(AndroidJUnit4::class)
class AutoBrowseSmokeTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private lateinit var browser: MediaBrowser

    @Before fun signedIn() {
        val deadline = System.currentTimeMillis() + 5_000
        while (context.container.sessionStore.current == null && System.currentTimeMillis() < deadline) Thread.sleep(100)
        assumeTrue("Sign in on the device first", context.container.sessionStore.current != null)
        browser = connect(null)
    }

    /** With the [hints] that a car gives about itself. */
    private fun connect(hints: Bundle?): MediaBrowser {
        lateinit var browser: MediaBrowser
        val connected = CompletableFuture<Unit>()
        instrumentation.runOnMainSync {
            browser = MediaBrowser(
                context,
                ComponentName(context, PlaybackService::class.java),
                object : MediaBrowser.ConnectionCallback() {
                    override fun onConnected() { connected.complete(Unit) }
                    override fun onConnectionFailed() { connected.completeExceptionally(IllegalStateException("refused")) }
                },
                hints,
            )
            browser.connect()
        }
        connected.get(10, TimeUnit.SECONDS)
        return browser
    }

    @After fun disconnect() {
        if (::browser.isInitialized) instrumentation.runOnMainSync { browser.disconnect() }
    }

    private fun children(parentId: String, options: Bundle = Bundle.EMPTY, browser: MediaBrowser = this.browser): List<MediaBrowser.MediaItem> {
        val result = CompletableFuture<List<MediaBrowser.MediaItem>>()
        instrumentation.runOnMainSync {
            browser.subscribe(
                parentId,
                options,
                object : MediaBrowser.SubscriptionCallback() {
                    override fun onChildrenLoaded(parentId: String, children: MutableList<MediaBrowser.MediaItem>, options: Bundle) {
                        result.complete(children)
                    }
                    override fun onError(parentId: String, options: Bundle) = onError(parentId)
                    override fun onError(parentId: String) {
                        result.completeExceptionally(IllegalStateException("No children for $parentId"))
                    }
                },
            )
        }
        return result.get(15, TimeUnit.SECONDS).also { instrumentation.runOnMainSync { browser.unsubscribe(parentId) } }
    }

    @Test fun rootHasFourTabsAndAutoHints() {
        val extras = checkNotNull(browser.extras) { "root has no extras" }
        assertTrue(extras.getBoolean("android.media.browse.SEARCH_SUPPORTED"))
        assertEquals(2, extras.getInt("android.media.browse.CONTENT_STYLE_PLAYABLE_HINT"))

        val tabs = children(browser.root)
        // Genres have the place of Made for you when there is no daily station.
        assertEquals(listOf("stations", "recent", "your-music", if (hasDaily()) "made-for-you" else "genres"), tabs.map { it.mediaId })
        assertTrue(tabs.all { it.isBrowsable })
    }

    private fun hasDaily() = children("made-for-you").isNotEmpty()

    /** A folder that does not fit in the root is in Your music. */
    @Test fun aCarThatShowsMoreOrFewerFoldersHasAllOfThem() {
        val folders = setOf("stations", "recent", "your-music", "genres") + if (hasDaily()) setOf("made-for-you") else emptySet()
        for (most in listOf(2, 4, 8)) {
            val car = connect(Bundle().apply { putInt(MediaConstants.EXTRAS_KEY_ROOT_CHILDREN_LIMIT, most) })
            try {
                val tabs = children(car.root, browser = car).map { it.mediaId!! }
                assertEquals("$most", minOf(most, folders.size), tabs.size)
                assertTrue("$most: $tabs", "your-music" in tabs)
                assertEquals("$most", folders, folders.intersect(tabs.toSet() + children("your-music", browser = car).map { it.mediaId!! }))
            } finally {
                instrumentation.runOnMainSync { car.disconnect() }
            }
        }
    }

    @Test fun dailyStationsHaveCoversAndPlay() {
        val daily = children("made-for-you")
        assumeTrue("No daily stations", daily.isNotEmpty())
        assertTrue(daily.all { it.isPlayable && !it.isBrowsable && it.mediaId!!.startsWith("station:") && !it.description.title.isNullOrEmpty() })
        daily.forEach(::assertCover)
        // An installed app has them under the same ids in Stations.
        assertTrue(children("stations").map { it.mediaId }.containsAll(daily.map { it.mediaId }))

        val controller = controller()
        try {
            for (mix in setOf(daily.first(), daily.last())) {
                instrumentation.runOnMainSync { controller.transportControls.playFromMediaId(mix.mediaId, Bundle.EMPTY) }
                assertTrue("${mix.description.title} did not load and play", controller.playsFrom(mix.mediaId!!))
            }
        } finally {
            instrumentation.runOnMainSync { controller.transportControls.pause() }
        }
    }

    @Test fun voicePlaysTheFirstDailyMixAndRediscover() {
        val daily = children("made-for-you")
        val mix = daily.firstOrNull { it.description.title.toString().endsWith("daily mix") }
        assumeTrue("No daily mix", mix != null)
        val last = daily.last { it.description.title.toString().endsWith("daily mix") }
        val asked = listOfNotNull(
            "play my daily mix" to mix!!,
            "DAILY MIX ${last.description.title.toString().removeSuffix(" daily mix")}" to last,
            "Play my mix" to mix,
            daily.find { it.description.title == "Rediscover" }?.let { "play rediscover" to it },
        )
        val controller = controller()
        try {
            for ((query, expected) in asked) {
                instrumentation.runOnMainSync { controller.transportControls.playFromSearch(query, Bundle.EMPTY) }
                assertTrue("“$query” did not play ${expected.description.title}", controller.playsFrom(expected.mediaId!!))
            }
        } finally {
            instrumentation.runOnMainSync { controller.transportControls.pause() }
        }
    }

    @Test fun voiceSaysThatThereIsNoDailyMix() {
        assumeTrue("There are daily stations", !hasDaily())
        val controller = controller()
        instrumentation.runOnMainSync { controller.transportControls.pause() }
        // The error passes: the session has it for a moment.
        val said = CompletableFuture<String>()
        val listener = object : MediaController.Callback() {
            override fun onPlaybackStateChanged(state: PlaybackState?) {
                state?.errorMessage?.let { said.complete(it.toString()) }
            }
        }
        instrumentation.runOnMainSync {
            controller.registerCallback(listener)
            controller.transportControls.playFromSearch("play my daily mix", Bundle.EMPTY)
        }
        assertEquals(context.getString(R.string.auto_no_daily_mix), said.get(15, TimeUnit.SECONDS))
        Thread.sleep(2_000)
        assertFalse("something else was started", controller.playbackState?.state == PlaybackState.STATE_PLAYING)
    }

    private fun controller(): MediaController {
        lateinit var controller: MediaController
        instrumentation.runOnMainSync { controller = MediaController(context, browser.sessionToken) }
        return controller
    }

    /** What the service says the queue is from. */
    private fun MediaController.playsFrom(mediaId: String): Boolean {
        val deadline = System.currentTimeMillis() + 20_000
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(250)
            if (playbackState?.state == PlaybackState.STATE_PLAYING && extras?.let(Commands::source)?.let { MediaIds.station(it.id.orEmpty()) } == mediaId) return true
        }
        return false
    }

    @Test fun stationsArePlayableWithReadableCovers() {
        val stations = children("stations")
        assertTrue("no stations", stations.isNotEmpty())
        assertTrue(stations.all { it.isPlayable && it.mediaId!!.startsWith("station:") })

        assertCover(stations.first())
    }

    private fun assertCover(item: MediaBrowser.MediaItem) {
        val icon = item.description.iconUri!!
        assertEquals(ArtworkUris.AUTHORITY, icon.authority)
        val head = context.contentResolver.openInputStream(icon)!!.use { it.readNBytes(12) }
        assertTrue("cover is not an image: ${head.toList()}", head.isImage())
    }

    @Test fun genresAndPlaylistsOpen() {
        val genre = children("genres").firstOrNull() ?: return
        assertTrue(children(genre.mediaId!!).all { it.isPlayable })
        val playlist = children("playlists").firstOrNull() ?: return
        assertTrue(children(playlist.mediaId!!).all { it.isPlayable })
    }

    @Test fun yourMusicHasTheListsOfTheUser() {
        val kinds = children("your-music")
        val genres = if (hasDaily()) listOf("genres") else emptyList()
        assertEquals(listOf("list:liked", "your-music:playlists", "your-music:releases") + genres + "playlists", kinds.map { it.mediaId })
        assertEquals(listOf("list:liked"), kinds.filter { it.isPlayable }.map { it.mediaId })

        for (folder in listOf("your-music:playlists", "your-music:releases")) {
            val lists = children(folder)
            assertTrue(lists.all { it.isPlayable && it.mediaId!!.startsWith("list:") })
            lists.firstOrNull()?.let(::assertCover)
        }
    }

    @Test fun pagesOfReleasesFollowEachOther() {
        val all = children("your-music:releases").map { it.mediaId }
        val pages = (0..4).flatMap { page ->
            children(
                "your-music:releases",
                Bundle().apply {
                    putInt(MediaBrowser.EXTRA_PAGE, page)
                    putInt(MediaBrowser.EXTRA_PAGE_SIZE, 7)
                },
            ).map { it.mediaId }
        }
        assertEquals(all.take(35), pages)
    }

    @Test fun listsOfYourMusicPlay() {
        lateinit var controller: MediaController
        instrumentation.runOnMainSync { controller = MediaController(context, browser.sessionToken) }
        val lists = listOfNotNull(
            "list:liked",
            children("your-music:playlists").firstOrNull()?.mediaId,
            children("your-music:releases").firstOrNull()?.mediaId,
        )
        try {
            for (list in lists) {
                val before = controller.queue.orEmpty().map { it.description.mediaId }
                instrumentation.runOnMainSync { controller.transportControls.playFromMediaId(list, Bundle.EMPTY) }
                assertTrue("$list did not load and play", controller.playsOtherThan(before))
            }
        } finally {
            instrumentation.runOnMainSync { controller.transportControls.pause() }
        }
    }

    /** The platform browser has no search, so this one uses Media3's (same onSearch / onGetSearchResult). */
    @Test fun searchFindsStations() {
        lateinit var future: com.google.common.util.concurrent.ListenableFuture<androidx.media3.session.MediaBrowser>
        instrumentation.runOnMainSync {
            future = androidx.media3.session.MediaBrowser.Builder(
                context,
                androidx.media3.session.SessionToken(context, ComponentName(context, PlaybackService::class.java)),
            ).buildAsync()
        }
        val media3 = future.get(10, TimeUnit.SECONDS)
        try {
            lateinit var search: com.google.common.util.concurrent.ListenableFuture<*>
            instrumentation.runOnMainSync { search = media3.search(QUERY, null) }
            search.get(15, TimeUnit.SECONDS)
            lateinit var results: com.google.common.util.concurrent.ListenableFuture<
                androidx.media3.session.LibraryResult<com.google.common.collect.ImmutableList<androidx.media3.common.MediaItem>>>
            instrumentation.runOnMainSync { results = media3.getSearchResult(QUERY, 0, 50, null) }
            val items = checkNotNull(results.get(15, TimeUnit.SECONDS).value) { "search failed" }
            assertTrue("no hits for $QUERY", items.isNotEmpty())
            assertTrue(items.all { it.mediaMetadata.isPlayable == true && it.mediaId.startsWith("station:") })
        } finally {
            instrumentation.runOnMainSync { media3.release() }
        }
    }

    /** The queue must be replaced (a fresh station load), not just keep playing what was playing before. */
    @Test fun voiceSearchPlaysAStation() {
        lateinit var controller: MediaController
        lateinit var before: List<String?>
        instrumentation.runOnMainSync {
            controller = MediaController(context, browser.sessionToken)
            before = controller.queue.orEmpty().map { it.description.mediaId }
            controller.transportControls.playFromSearch(QUERY, Bundle.EMPTY)
        }
        val started = controller.playsOtherThan(before)
        instrumentation.runOnMainSync { controller.transportControls.pause() }
        assertTrue("voice search did not load and play a station", started)
    }

    private fun MediaController.playsOtherThan(before: List<String?>): Boolean {
        val deadline = System.currentTimeMillis() + 20_000
        var started = false
        while (System.currentTimeMillis() < deadline && !started) {
            Thread.sleep(250)
            val queue = queue.orEmpty().map { it.description.mediaId }
            started = playbackState?.state == PlaybackState.STATE_PLAYING &&
                metadata?.getString(MediaMetadata.METADATA_KEY_TITLE) != null &&
                queue.isNotEmpty() && queue != before
        }
        return started
    }

    private fun ByteArray.isImage(): Boolean {
        fun at(i: Int, vararg b: Int) = b.withIndex().all { (k, v) -> this.getOrNull(i + k)?.toInt()?.and(0xFF) == v }
        return at(0, 0x89, 0x50, 0x4E, 0x47) || // PNG
            at(0, 0xFF, 0xD8, 0xFF) || // JPEG
            (at(0, 0x52, 0x49, 0x46, 0x46) && at(8, 0x57, 0x45, 0x42, 0x50)) // WebP
    }

    private companion object {
        const val QUERY = "techno"
    }
}
