package io.github.felixclements.ownwave.data

import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Cache
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CachedAnswersTest {
    @get:Rule val folder = TemporaryFolder()

    private fun onDisk(text: String) = folder.root.walk().filter { it.isFile }.count { text in it.readText() }

    @Test fun `nothing of a playlist that was read stays on the disk`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val cache = Cache(folder.root, 1024 * 1024)
            val requests = ApiFactory(OkHttpClient.Builder().cache(cache).build()).forServer(server.url("/")).personalPlaylistRequests()
            server.enqueue(MockResponse.Builder().body("""{"playlists":[],"note":"Road trip"}""").addHeader("Content-Type", "application/json").build())
            requests.list()
            assertEquals("OkHttp keeps every answer", 1, onDisk("Road trip"))
            cache.forget()
            assertEquals(0, onDisk("Road trip"))
            assertEquals(0, onDisk("personal-playlists/"))
        }
    }

    @Test fun `a cache that cannot be emptied does not stop signing out`() = runBlocking {
        val notAFolder = folder.newFile()
        Cache(notAFolder, 1024).forget()
        assertTrue(notAFolder.exists())
    }
}
