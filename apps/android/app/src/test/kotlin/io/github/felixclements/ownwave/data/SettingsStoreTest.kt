package io.github.felixclements.ownwave.data

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import io.github.felixclements.ownwave.api.models.Quality
import io.github.felixclements.ownwave.downloads.DownloadSettings
import io.github.felixclements.ownwave.ui.LibraryTab
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SettingsStoreTest {
    @get:Rule val folder = TemporaryFolder()

    /** An app that ends after [block]. */
    private suspend fun <T> app(file: File, block: suspend (SettingsStore) -> T): T {
        val scope = CoroutineScope(Dispatchers.IO + Job())
        return try {
            block(SettingsStore(PreferenceDataStoreFactory.create(scope = scope) { file }, scope))
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test fun `similar songs follow a list until the user switches that off, also after the app was ended`() = runBlocking {
        val file = File(folder.root, "settings.preferences_pb")
        app(file) {
            assertEquals(true, it.playOn.filterNotNull().first())
            it.setPlayOn(false)
        }
        app(file) {
            assertEquals(false, it.playOn.filterNotNull().first())
            it.setPlayOn(true)
            assertEquals(true, it.playOn.first { on -> on == true })
        }
    }

    @Test fun `downloads are Opus 160 on Wi-Fi until the user changes that, also after the app was ended`() = runBlocking {
        val file = File(folder.root, "settings.preferences_pb")
        app(file) {
            assertEquals(DownloadSettings(wifiOnly = true, quality = Quality.HIGH), it.downloads.filterNotNull().first())
            it.setDownloadWifiOnly(false)
            it.setDownloadQuality(Quality.ORIGINAL)
        }
        app(file) { assertEquals(DownloadSettings(wifiOnly = false, quality = Quality.ORIGINAL), it.downloads.filterNotNull().first()) }
    }

    @Test fun `each tab of the library keeps its order, also after the app was ended`() = runBlocking {
        val file = File(folder.root, "settings.preferences_pb")
        app(file) {
            assertEquals(LibrarySort.ADDED, it.sorts.filterNotNull().first().of(LibraryTab.Releases))
            it.setSort(LibraryTab.Releases, LibrarySort.NAME)
        }
        app(file) {
            assertEquals(listOf(LibrarySort.ADDED, LibrarySort.NAME, LibrarySort.ADDED), it.sorts.filterNotNull().first().let { s -> listOf(LibraryTab.Playlists, LibraryTab.Releases, LibraryTab.Artists).map(s::of) })
            it.setSort(LibraryTab.Releases, LibrarySort.ADDED)
            assertEquals(LibrarySort.ADDED, it.sorts.filterNotNull().first { s -> s.of(LibraryTab.Releases) == LibrarySort.ADDED }.of(LibraryTab.Releases))
        }
    }

    @Test fun `only downloads is off until the user switches it on, also after the app was ended`() = runBlocking {
        val file = File(folder.root, "settings.preferences_pb")
        app(file) {
            assertEquals(false, it.onlyDownloads.filterNotNull().first())
            it.setOnlyDownloads(true)
        }
        app(file) { assertEquals(true, it.onlyDownloads.filterNotNull().first()) }
    }

    @Test fun `it asks for the home network by itself once, also after the app was ended`() = runBlocking {
        val file = File(folder.root, "settings.preferences_pb")
        app(file) {
            assertEquals(false, it.askedForLocalNetwork.filterNotNull().first())
            it.setAskedForLocalNetwork()
        }
        app(file) { assertEquals(true, it.askedForLocalNetwork.filterNotNull().first()) }
    }
}
