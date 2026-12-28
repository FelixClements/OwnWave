package io.github.felixclements.ownwave.playback

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.FileDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import io.github.felixclements.ownwave.downloads.Downloads.Local
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/**
 * A downloaded song could not be read. [streamFailed]: it could not be streamed in its place either, so
 * there is no way to play it now.
 */
class DownloadLost(val trackId: String, val streamFailed: Boolean, cause: IOException) : IOException("Downloaded song lost", cause)

/** Where a song is read from. It is decided once, and the player keeps one of these for each time it plays a song. */
class FileOrStream(private val downloads: DownloadedFiles) {
    private var isDecided = false
    private var file: Local? = null

    /** Its file was damaged, so it is streamed. */
    private var damaged: Local? = null

    /** The file, or null for the stream. */
    fun of(trackId: String?): Local? {
        if (!isDecided) {
            val found = trackId?.let(downloads::of)
            if (found != null && downloads.isWhole(found)) {
                file = found
            } else if (found != null) {
                downloads.broken(found)
                damaged = found
            }
            isDecided = true
        }
        return file
    }

    /** What the player hears when [local] could not be read. */
    fun lost(local: Local, e: IOException): IOException {
        downloads.broken(local)
        return DownloadLost(local.trackId, streamFailed = false, e)
    }

    /** What it hears when there is no connection for the stream. */
    fun noStream(e: IOException): IOException = damaged?.let { DownloadLost(it.trackId, streamFailed = true, e) } ?: e
}

/** The downloads as the player sees them. Asked on a loading thread, which may wait. */
interface DownloadedFiles {
    fun of(trackId: String): Local?
    fun isWhole(local: Local): Boolean
    fun broken(local: Local)
}

/**
 * Plays a song from its file when it was downloaded, and streams it otherwise.
 *
 * The player has one of these for each time it plays a song, and opens it again after a jump, at a place
 * in the bytes. So what it was opened with first stays: the bytes of a stream are not those of a download,
 * which may be done meanwhile.
 */
@OptIn(UnstableApi::class)
class DownloadsFirst(private val stream: DataSource, private val choice: FileOrStream, private val streams: AtomicInteger) : DataSource {
    /** [streams]: how many are open now. */
    class Factory(private val stream: DataSource.Factory, private val downloads: DownloadedFiles, private val streams: AtomicInteger) : DataSource.Factory {
        override fun createDataSource() = DownloadsFirst(stream.createDataSource(), FileOrStream(downloads), streams)
    }

    private val file = FileDataSource()
    private var local: Local? = null
    private var current: DataSource? = null

    override fun open(spec: DataSpec): Long {
        val local = choice.of(MediaIds.trackIdFromUri(spec.uri.toString())).also { local = it }
        if (local != null) {
            current = file
            return orLost(local) { file.open(spec.withUri(Uri.fromFile(local.file))) }
        }
        current = stream
        streams.incrementAndGet()
        return try {
            stream.open(spec)
        } catch (e: HttpDataSource.InvalidResponseCodeException) {
            // The server has its own word on it.
            throw e
        } catch (e: IOException) {
            throw choice.noStream(e)
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val local = local ?: return stream.read(buffer, offset, length)
        return orLost(local) { file.read(buffer, offset, length) }
    }

    private fun <T> orLost(local: Local, block: () -> T): T = try {
        block()
    } catch (e: IOException) {
        throw choice.lost(local, e)
    }

    override fun getUri(): Uri? = current?.uri
    override fun getResponseHeaders(): Map<String, List<String>> = current?.responseHeaders.orEmpty()

    override fun close() {
        val was = current ?: return
        current = null
        if (was === stream) streams.decrementAndGet()
        was.close()
    }

    override fun addTransferListener(listener: TransferListener) {
        stream.addTransferListener(listener)
        file.addTransferListener(listener)
    }
}
