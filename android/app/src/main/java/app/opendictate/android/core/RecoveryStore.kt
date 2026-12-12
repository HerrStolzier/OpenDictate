package app.opendictate.android.core

import java.io.File
import java.io.IOException

/**
 * Bounded audio recovery store enforcing OpenDictate's privacy invariant:
 * - Retains failed/cancelled/empty/undelivered recordings up to MAX_RECORDINGS (5) newest.
 * - Enforces MAX_AGE_MS (24 hours) at access time, deleting expired items automatically.
 * - Never deletes the original file if creating the recovery copy fails.
 * - Never logs audio contents or transcripts.
 */
class RecoveryStore(
    private val directory: File,
    private val clockMs: () -> Long = System::currentTimeMillis
) {
    data class Entry(
        val file: File,
        val createdAtMs: Long,
        val sizeBytes: Long
    )

    fun saveCopy(sourceWav: File): Entry {
        if (!sourceWav.isFile) throw IOException("Source recording does not exist")
        if (!directory.exists() && !directory.mkdirs()) {
            throw IOException("Cannot create recovery directory")
        }
        val now = clockMs()
        val target = File(directory, "rec_${now}_${System.nanoTime()}.wav")
        val tmp = File(directory, ".tmp_${target.name}")
        try {
            sourceWav.inputStream().use { input ->
                tmp.outputStream().use { output -> input.copyTo(output) }
            }
            if (!tmp.renameTo(target)) {
                tmp.delete()
                throw IOException("Failed to commit recovery file")
            }
            target.setLastModified(now)
        } catch (exc: Exception) {
            tmp.delete()
            // Preserve sourceWav intact on any recovery failure.
            throw exc
        }
        prune(now)
        return Entry(target, now, target.length())
    }

    /** Returns valid (non-expired, <= 5 newest) recordings sorted newest first. */
    fun listValid(): List<Entry> {
        val now = clockMs()
        return prune(now)
    }

    fun delete(entry: Entry): Boolean = entry.file.delete()

    fun deleteAll() {
        directory.listFiles()?.forEach { it.delete() }
    }

    fun prune(nowMs: Long = clockMs()): List<Entry> {
        if (!directory.isDirectory) return emptyList()
        val cutoff = nowMs - MAX_AGE_MS
        val candidates = directory.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".wav") && !it.name.startsWith(".") }
            ?: return emptyList()

        val valid = ArrayList<Entry>()
        for (file in candidates) {
            val ts = parseTimestamp(file)
            if (ts < cutoff) {
                file.delete()
            } else {
                valid.add(Entry(file, ts, file.length()))
            }
        }
        valid.sortByDescending { it.createdAtMs }
        if (valid.size > MAX_RECORDINGS) {
            for (extra in valid.subList(MAX_RECORDINGS, valid.size)) {
                extra.file.delete()
            }
            return valid.subList(0, MAX_RECORDINGS).toList()
        }
        return valid
    }

    private fun parseTimestamp(file: File): Long {
        val match = NAME_TS_REGEX.matchEntire(file.name)
        return match?.groupValues?.get(1)?.toLongOrNull() ?: file.lastModified()
    }

    companion object {
        const val MAX_RECORDINGS = 5
        const val MAX_AGE_MS = 24L * 60L * 60L * 1_000L
        private val NAME_TS_REGEX = Regex("^rec_(\\d+)_\\d+\\.wav$")
    }
}
