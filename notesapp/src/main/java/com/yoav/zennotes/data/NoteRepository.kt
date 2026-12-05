package com.yoav.zennotes.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

data class Note(
    val id: String,
    var title: String,
    var body: String,
    var updatedAt: Long
)

object NoteRepository {
    private const val FILE_NAME = "zen_notes_v1.json"
    private const val BACKUP_FILE_NAME = "zen_notes_v1.json.bak"

    private var cachedNotes: MutableList<Note>? = null
    private val diskExecutor = Executors.newSingleThreadExecutor()
    private val pendingSnapshot = AtomicReference<List<Note>?>(null)
    @Volatile
    private var lastWriteFuture: Future<*>? = null

    private fun notesFile(context: Context): File = File(context.applicationContext.filesDir, FILE_NAME)
    private fun backupFile(context: Context): File = File(context.applicationContext.filesDir, BACKUP_FILE_NAME)

    private fun parseFile(file: File): MutableList<Note>? {
        if (!file.exists()) return null
        return try {
            val raw = file.readText(Charsets.UTF_8)
            val arr = JSONArray(raw)
            val list = mutableListOf<Note>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val id = o.optString("id", "").ifBlank { UUID.randomUUID().toString() }
                list.add(
                    Note(
                        id = id,
                        title = o.optString("title", ""),
                        body = o.optString("body", ""),
                        updatedAt = o.optLong("updatedAt", System.currentTimeMillis())
                    )
                )
            }
            list.sortByDescending { it.updatedAt }
            list
        } catch (_: Exception) {
            null
        }
    }

    @Synchronized
    private fun ensureLoaded(context: Context): MutableList<Note> {
        cachedNotes?.let { return it }
        val primary = parseFile(notesFile(context))
        val loaded = primary ?: parseFile(backupFile(context)) ?: mutableListOf()
        cachedNotes = loaded
        return loaded
    }

    @Synchronized
    fun getAllNotes(context: Context): MutableList<Note> {
        return ensureLoaded(context).map { it.copy() }.toMutableList()
    }

    @Synchronized
    fun getNoteById(context: Context, id: String): Note? {
        return ensureLoaded(context).firstOrNull { it.id == id }?.copy()
    }

    @Synchronized
    fun saveNote(context: Context, note: Note) {
        val notes = ensureLoaded(context)
        val idx = notes.indexOfFirst { it.id == note.id }
        if (idx >= 0) {
            notes[idx] = note.copy()
        } else {
            notes.add(0, note.copy())
        }
        notes.sortByDescending { it.updatedAt }
        enqueuePersist(context.applicationContext, notes.map { it.copy() })
    }

    @Synchronized
    fun deleteNote(context: Context, id: String) {
        val notes = ensureLoaded(context)
        val changed = notes.removeAll { it.id == id }
        if (changed) {
            enqueuePersist(context.applicationContext, notes.map { it.copy() })
        }
    }

    /**
     * Waits briefly for any queued background write to hit disk (called from onPause so
     * swiping the app away immediately after editing can never lose the latest note).
     */
    fun flushPendingWrites() {
        try {
            lastWriteFuture?.get(1500L, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
        }
    }

    private fun enqueuePersist(appContext: Context, snapshot: List<Note>) {
        // Coalesce rapid updates: always keep only the freshest snapshot for disk writer
        pendingSnapshot.set(snapshot)
        lastWriteFuture = diskExecutor.submit {
            val latest = pendingSnapshot.getAndSet(null) ?: return@submit
            persistAtomically(appContext, latest)
        }
    }

    private fun persistAtomically(appContext: Context, notes: List<Note>) {
        val arr = JSONArray()
        for (n in notes) {
            val o = JSONObject()
            o.put("id", n.id)
            o.put("title", n.title)
            o.put("body", n.body)
            o.put("updatedAt", n.updatedAt)
            arr.put(o)
        }
        val bytes = arr.toString().toByteArray(Charsets.UTF_8)
        val dir = appContext.filesDir
        val target = notesFile(appContext)
        val backup = backupFile(appContext)
        val tmp = File(dir, "$FILE_NAME.tmp")

        try {
            FileOutputStream(tmp).use { fos ->
                fos.write(bytes)
                fos.fd.sync()
            }
            if (target.exists()) {
                try {
                    target.copyTo(backup, overwrite = true)
                } catch (_: Exception) {
                }
            }
            if (!tmp.renameTo(target)) {
                FileOutputStream(target).use { fos ->
                    fos.write(bytes)
                    fos.fd.sync()
                }
                tmp.delete()
            }
        } catch (_: Exception) {
            tmp.delete()
        }
    }
}
