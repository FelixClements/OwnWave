package io.github.felixclements.ownwave.data

import coil3.ImageLoader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Cache

/** Removes every answer that was kept. A file that cannot be removed does not stop signing out. */
suspend fun Cache.forget() {
    withContext(Dispatchers.IO) { runCatching { evictAll() } }
}

/** The covers, in memory and on the disk. */
suspend fun ImageLoader.forget() {
    memoryCache?.clear()
    withContext(Dispatchers.IO) { runCatching { diskCache?.clear() } }
}
