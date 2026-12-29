package io.github.felixclements.ownwave.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import io.github.felixclements.ownwave.api.models.Quality
import io.github.felixclements.ownwave.downloads.DownloadSettings
import io.github.felixclements.ownwave.playback.QualitySettings
import io.github.felixclements.ownwave.ui.LibraryTab
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/** The order of a tab of the Library: that of the server, with what was added or used last first, or by name. */
enum class LibrarySort { ADDED, NAME }

/** The order of each tab. */
class LibrarySorts(private val byName: Set<String>) {
    fun of(tab: LibraryTab): LibrarySort = if (tab.name in byName) LibrarySort.NAME else LibrarySort.ADDED
}

/**
 * App settings in DataStore. [settings] is a StateFlow, so the player's stream resolver can read the
 * current quality on its loader thread without suspending.
 */
class SettingsStore(private val dataStore: DataStore<Preferences>, scope: CoroutineScope) {

    val settings: StateFlow<QualitySettings> = dataStore.data
        .map { prefs ->
            val defaults = QualitySettings()
            QualitySettings(
                wifi = prefs[WIFI].toQuality() ?: defaults.wifi,
                mobile = prefs[MOBILE].toQuality() ?: defaults.mobile,
            )
        }
        .stateIn(scope, SharingStarted.Eagerly, QualitySettings())

    val current: QualitySettings get() = settings.value

    suspend fun setWifiQuality(quality: Quality) {
        dataStore.edit { it[WIFI] = quality.value }
    }

    suspend fun setMobileQuality(quality: Quality) {
        dataStore.edit { it[MOBILE] = quality.value }
    }

    /** Null until it was read: nothing is downloaded on a network that the user may not want it on. */
    val downloads: StateFlow<DownloadSettings?> = dataStore.data
        .map { prefs ->
            val defaults = DownloadSettings()
            DownloadSettings(
                wifiOnly = prefs[DOWNLOAD_WIFI_ONLY] ?: defaults.wifiOnly,
                quality = prefs[DOWNLOAD_QUALITY].toQuality() ?: defaults.quality,
            )
        }
        .stateIn(scope, SharingStarted.Eagerly, null)

    suspend fun setDownloadWifiOnly(on: Boolean) {
        dataStore.edit { it[DOWNLOAD_WIFI_ONLY] = on }
    }

    suspend fun setDownloadQuality(quality: Quality) {
        dataStore.edit { it[DOWNLOAD_QUALITY] = quality.value }
    }

    /** The user saves data: only what is downloaded is played and shown. Null until it was read, and until then nothing is asked for. */
    val onlyDownloads: StateFlow<Boolean?> = dataStore.data.map { it[ONLY_DOWNLOADS] ?: false }.stateIn(scope, SharingStarted.Eagerly, null)

    suspend fun setOnlyDownloads(on: Boolean) {
        dataStore.edit { it[ONLY_DOWNLOADS] = on }
    }

    /** Whether the app has asked to show notifications of downloads. It asks once. Null until it was read. */
    val askedToNotify: StateFlow<Boolean?> = dataStore.data.map { it[ASKED_TO_NOTIFY] ?: false }.stateIn(scope, SharingStarted.Eagerly, null)

    suspend fun setAskedToNotify() {
        dataStore.edit { it[ASKED_TO_NOTIFY] = true }
    }

    /** Whether the app has asked by itself to be let into the home network. After that only a button does. Null until it was read. */
    val askedForLocalNetwork: StateFlow<Boolean?> = dataStore.data.map { it[ASKED_FOR_LOCAL_NETWORK] ?: false }.stateIn(scope, SharingStarted.Eagerly, null)

    suspend fun setAskedForLocalNetwork() {
        dataStore.edit { it[ASKED_FOR_LOCAL_NETWORK] = true }
    }

    /** Whether songs that sound like it follow a list. Null until it was read: the player starts with what the user chose. */
    val playOn: StateFlow<Boolean?> = dataStore.data.map { it[PLAY_ON] ?: true }.stateIn(scope, SharingStarted.Eagerly, null)

    suspend fun setPlayOn(on: Boolean) {
        dataStore.edit { it[PLAY_ON] = on }
    }

    /** Null until it was read, so that no page shows one order and then another. For whoever uses the phone: it tells nothing about a user. */
    val sorts: StateFlow<LibrarySorts?> = dataStore.data.map { LibrarySorts(it[BY_NAME].orEmpty()) }.stateIn(scope, SharingStarted.Eagerly, null)

    suspend fun setSort(tab: LibraryTab, sort: LibrarySort) {
        dataStore.edit { it[BY_NAME] = if (sort == LibrarySort.NAME) it[BY_NAME].orEmpty() + tab.name else it[BY_NAME].orEmpty() - tab.name }
    }

    private fun String?.toQuality(): Quality? = Quality.entries.firstOrNull { it.value == this }

    private companion object {
        val WIFI = stringPreferencesKey("quality_wifi")
        val MOBILE = stringPreferencesKey("quality_mobile")
        val PLAY_ON = booleanPreferencesKey("play_on")
        val DOWNLOAD_WIFI_ONLY = booleanPreferencesKey("download_wifi_only")
        val DOWNLOAD_QUALITY = stringPreferencesKey("download_quality")
        val ONLY_DOWNLOADS = booleanPreferencesKey("only_downloads")
        val ASKED_TO_NOTIFY = booleanPreferencesKey("asked_to_notify")
        val ASKED_FOR_LOCAL_NETWORK = booleanPreferencesKey("asked_for_local_network")

        /** The tabs of the Library that are sorted by name. */
        val BY_NAME = stringSetPreferencesKey("library_by_name")
    }
}
