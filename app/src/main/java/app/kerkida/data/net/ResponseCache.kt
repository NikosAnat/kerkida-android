package app.kerkida.data.net

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest

/** Saves API answers in memory and in the app's private cache folder. */
class ResponseCache(
    private val directory: File,
    private val maxDiskBytes: Long = 16L * 1024 * 1024,
    private val maxMemoryChars: Long = 4L * 1024 * 1024,
) {
    data class Entry(val body: String, val savedAtMs: Long)

    /** Most recently used last. Bounded by the size of the answers, not their number: a day with
     *  every sport chosen needs well over a hundred small ones, and they should all stay in memory. */
    private val memory = LinkedHashMap<String, Entry>(256, 0.75f, true)
    private var memoryChars = 0L

    private fun remembered(key: String): Entry? = synchronized(memory) { memory[key] }

    private fun remember(key: String, entry: Entry) {
        synchronized(memory) {
            memory.put(key, entry)?.let { memoryChars -= it.body.length }
            memoryChars += entry.body.length
            val oldest = memory.entries.iterator()
            while (memoryChars > maxMemoryChars && memory.size > 1 && oldest.hasNext()) {
                val eldest = oldest.next()
                if (eldest.key == key) continue
                memoryChars -= eldest.value.body.length
                oldest.remove()
            }
        }
    }

    suspend fun get(key: String): Entry? {
        remembered(key)?.let { return it }
        return withContext(Dispatchers.IO) {
            val file = fileFor(key)
            if (!file.isFile) return@withContext null
            runCatching {
                val text = file.readText()
                val split = text.indexOf('\n')
                Entry(body = text.substring(split + 1), savedAtMs = text.substring(0, split).toLong())
            }.getOrNull()?.also { remember(key, it) }
        }
    }

    suspend fun put(key: String, body: String, savedAtMs: Long) {
        remember(key, Entry(body, savedAtMs))
        withContext(Dispatchers.IO) {
            runCatching {
                directory.mkdirs()
                val target = fileFor(key)
                val temp = File(directory, "${target.name}.tmp")
                temp.writeText("$savedAtMs\n$body")
                if (!temp.renameTo(target)) {
                    target.writeText("$savedAtMs\n$body")
                    temp.delete()
                }
                trim()
            }
        }
    }

    private fun trim() {
        val files = directory.listFiles()?.filter { it.isFile } ?: return
        var total = files.sumOf { it.length() }
        if (total <= maxDiskBytes) return
        for (file in files.sortedBy { it.lastModified() }) {
            if (total <= maxDiskBytes) break
            val size = file.length()
            if (file.delete()) total -= size
        }
    }

    private fun fileFor(key: String): File {
        val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray())
        return File(directory, digest.joinToString("") { "%02x".format(it) })
    }
}
