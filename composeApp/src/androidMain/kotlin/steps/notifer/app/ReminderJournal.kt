package steps.notifer.app

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

internal data class ReminderEvent(val timestamp: Long, val kind: String, val detail: String)

/** A bounded UTF-8 file, newest first. The caller serializes reads (which also prune) and writes. */
internal class ReminderJournal(private val file: File) {
    companion object {
        const val WINDOW = 7 * 24 * 60 * 60 * 1000L
        const val MAX_EVENTS = 120
        const val MAX_BYTES = 12 * 1024
    }

    fun append(now: Long, kind: String, detail: String) {
        update(now, ReminderEvent(now, clean(kind, 48).ifBlank { "event" }, clean(detail, 144)))
    }

    fun recent(now: Long): List<ReminderEvent> = update(now, null)

    private fun clean(text: String, limit: Int) = text.take(limit).map {
        if (it.isWhitespace() || it.isISOControl()) ' ' else it
    }.joinToString("").trim()

    private fun update(now: Long, added: ReminderEvent?): List<ReminderEvent> {
        // Fixed sibling name: even an interrupted replace cannot accumulate temp files.
        val temp = File(file.parentFile, "${file.name}.new")
        val old = when {
            !file.exists() -> ""
            file.length() > MAX_BYTES -> null // corrupted/foreign file: do not read unbounded input
            else -> file.readText()
        }
        val saved = old.orEmpty().lineSequence().mapNotNull { line ->
            val fields = line.split('\t', limit = 3)
            val ts = fields.first().toLongOrNull()
            if (fields.size != 3 || ts == null || ts !in (now - WINDOW)..now) null
            else ReminderEvent(ts, clean(fields[1], 48), clean(fields[2], 144))
        }
        val events = mutableListOf<ReminderEvent>()
        val text = StringBuilder()
        var bytes = 0
        for (event in (listOfNotNull(added).asSequence() + saved).take(MAX_EVENTS)) {
            val row = "${event.timestamp}\t${event.kind}\t${event.detail}\n"
            bytes += row.toByteArray(Charsets.UTF_8).size
            if (bytes > MAX_BYTES) break
            events += event
            text.append(row)
        }
        val next = text.toString()
        try {
            if (old != next) {
                temp.writeText(next)
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            temp.delete()
        }
        return events
    }
}
