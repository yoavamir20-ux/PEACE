package com.yoav.zennotes.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.yoav.zennotes.R
import com.yoav.zennotes.data.Note
import com.yoav.zennotes.data.NoteRepository
import java.util.UUID

class NoteEditorActivity : AppCompatActivity() {

    private lateinit var etTitle: EditText
    private lateinit var etBody: EditText
    private var noteId: String = ""
    private var existsInRepo = false
    private var isDirty = false
    private var isDeleted = false
    private var activeDialog: AlertDialog? = null

    private val handler = Handler(Looper.getMainLooper())
    private val debouncedSave = Runnable { commitSave() }

    private val autoSaveWatcher = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        override fun afterTextChanged(s: Editable?) {
            isDirty = true
            handler.removeCallbacks(debouncedSave)
            handler.postDelayed(debouncedSave, 400L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_note_editor)
        InsetsUtil.applySystemBarPadding(this, findViewById(R.id.rootNoteEditor), includeIme = true)

        etTitle = findViewById(R.id.etNoteTitle)
        etBody = findViewById(R.id.etNoteBody)

        if (savedInstanceState != null) {
            noteId = savedInstanceState.getString(STATE_NOTE_ID) ?: UUID.randomUUID().toString()
            existsInRepo = savedInstanceState.getBoolean(STATE_EXISTS_IN_REPO, false)
            isDirty = savedInstanceState.getBoolean(STATE_IS_DIRTY, false)
        } else {
            val existingId = intent.getStringExtra(EXTRA_NOTE_ID)
            if (existingId != null) {
                noteId = existingId
                NoteRepository.getNoteById(this, existingId)?.let { note ->
                    existsInRepo = true
                    etTitle.setText(note.title)
                    etBody.setText(note.body)
                }
            } else {
                noteId = UUID.randomUUID().toString()
            }
        }

        findViewById<TextView>(R.id.btnBackNote).setOnClickListener { finish() }

        findViewById<TextView>(R.id.btnCopyNote).setOnClickListener {
            val fullText = buildString {
                val t = etTitle.text.toString().trim()
                val b = etBody.text.toString().trim()
                if (t.isNotEmpty()) append(t).append("\n\n")
                append(b)
            }.trim()
            if (fullText.isNotEmpty()) {
                val cb = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cb.setPrimaryClip(ClipData.newPlainText("פתקים", fullText))
                // Android 13+ already shows a native system clipboard confirmation overlay
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                    Toast.makeText(this, "הועתק ללוח", Toast.LENGTH_SHORT).show()
                }
            } else {
                Toast.makeText(this, "הפתק ריק", Toast.LENGTH_SHORT).show()
            }
        }

        findViewById<TextView>(R.id.btnDeleteNote).setOnClickListener {
            val title = etTitle.text.toString()
            val body = etBody.text.toString()
            if (!existsInRepo && title.isBlank() && body.isBlank()) {
                isDeleted = true
                finish()
                return@setOnClickListener
            }
            activeDialog?.dismiss()
            activeDialog = MaterialAlertDialogBuilder(this)
                .setTitle("מחיקת פתק")
                .setMessage("למחוק את הפתק לצמיתות?")
                .setPositiveButton("מחק") { _, _ ->
                    isDeleted = true
                    handler.removeCallbacks(debouncedSave)
                    NoteRepository.deleteNote(this, noteId)
                    finish()
                }
                .setNegativeButton("ביטול", null)
                .show()
        }
    }

    override fun onPostCreate(savedInstanceState: Bundle?) {
        super.onPostCreate(savedInstanceState)
        // Attach TextWatchers AFTER onRestoreInstanceState so rotating while reading never triggers isDirty
        etTitle.addTextChangedListener(autoSaveWatcher)
        etBody.addTextChangedListener(autoSaveWatcher)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_NOTE_ID, noteId)
        outState.putBoolean(STATE_EXISTS_IN_REPO, existsInRepo)
        outState.putBoolean(STATE_IS_DIRTY, isDirty)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(debouncedSave)
        commitSave()
        NoteRepository.flushPendingWrites()
    }

    override fun onDestroy() {
        handler.removeCallbacks(debouncedSave)
        activeDialog?.dismiss()
        activeDialog = null
        super.onDestroy()
    }

    private fun commitSave() {
        if (isDeleted || !isDirty) return
        val title = etTitle.text.toString()
        val body = etBody.text.toString()
        if (title.isBlank() && body.isBlank()) {
            if (existsInRepo) {
                NoteRepository.deleteNote(this, noteId)
                existsInRepo = false
            }
            isDirty = false
            return
        }
        NoteRepository.saveNote(
            this,
            Note(
                id = noteId,
                title = title,
                body = body,
                updatedAt = System.currentTimeMillis()
            )
        )
        existsInRepo = true
        isDirty = false
    }

    companion object {
        const val EXTRA_NOTE_ID = "extra_note_id"
        private const val STATE_NOTE_ID = "state_note_id"
        private const val STATE_EXISTS_IN_REPO = "state_exists_in_repo"
        private const val STATE_IS_DIRTY = "state_is_dirty"
    }
}
