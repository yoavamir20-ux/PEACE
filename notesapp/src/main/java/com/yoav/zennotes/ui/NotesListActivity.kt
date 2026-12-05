package com.yoav.zennotes.ui

import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.yoav.zennotes.R
import com.yoav.zennotes.data.Note
import com.yoav.zennotes.data.NoteRepository
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class NotesListActivity : AppCompatActivity() {

    private lateinit var etSearchNotes: EditText
    private lateinit var tvEmptyNotes: TextView
    private lateinit var rvNotes: RecyclerView

    private val allNotes = mutableListOf<Note>()
    private lateinit var adapter: NotesAdapter
    private var activeDialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_notes_list)
        InsetsUtil.applySystemBarPadding(this, findViewById(R.id.rootNotesList), includeIme = true)

        etSearchNotes = findViewById(R.id.etSearchNotes)
        tvEmptyNotes = findViewById(R.id.tvEmptyNotes)
        rvNotes = findViewById(R.id.rvNotes)

        findViewById<TextView>(R.id.btnNewNote).setOnClickListener {
            startActivity(Intent(this, NoteEditorActivity::class.java))
        }

        adapter = NotesAdapter(
            onClick = { note ->
                val intent = Intent(this, NoteEditorActivity::class.java).apply {
                    putExtra(NoteEditorActivity.EXTRA_NOTE_ID, note.id)
                }
                startActivity(intent)
            },
            onLongClick = { note ->
                confirmDeleteNote(note)
            }
        )
        rvNotes.layoutManager = LinearLayoutManager(this)
        rvNotes.adapter = adapter

        etSearchNotes.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                applyFilter(s?.toString() ?: "")
            }
            override fun afterTextChanged(s: Editable?) {}
        })
    }

    override fun onResume() {
        super.onResume()
        reloadNotes()
    }

    override fun onDestroy() {
        activeDialog?.dismiss()
        activeDialog = null
        super.onDestroy()
    }

    private fun reloadNotes() {
        allNotes.clear()
        allNotes.addAll(NoteRepository.getAllNotes(this))
        applyFilter(etSearchNotes.text.toString())
    }

    private fun confirmDeleteNote(note: Note) {
        val label = note.title.ifBlank { "ללא כותרת" }
        activeDialog?.dismiss()
        activeDialog = MaterialAlertDialogBuilder(this)
            .setTitle("מחיקת פתק")
            .setMessage("למחוק את \"$label\" לצמיתות?")
            .setPositiveButton("מחק") { _, _ ->
                NoteRepository.deleteNote(this, note.id)
                reloadNotes()
            }
            .setNegativeButton("ביטול", null)
            .show()
    }

    private fun applyFilter(query: String) {
        val q = query.trim().lowercase(Locale.getDefault())
        val filtered = if (q.isEmpty()) {
            allNotes.toList()
        } else {
            allNotes.filter {
                it.title.lowercase(Locale.getDefault()).contains(q) ||
                    it.body.lowercase(Locale.getDefault()).contains(q)
            }
        }
        if (filtered.isEmpty()) {
            tvEmptyNotes.visibility = View.VISIBLE
            tvEmptyNotes.text = if (q.isNotEmpty() && allNotes.isNotEmpty()) {
                "לא נמצאו פתקים תואמים."
            } else {
                "אין פתקים עדיין.\nלחץ על '+ חדש' כדי לכתוב."
            }
        } else {
            tvEmptyNotes.visibility = View.GONE
        }
        adapter.submitList(filtered)
    }

    private class NotesAdapter(
        private val onClick: (Note) -> Unit,
        private val onLongClick: (Note) -> Unit
    ) : ListAdapter<Note, NotesAdapter.VH>(DIFF) {

        private val dateFormat = SimpleDateFormat("dd/MM/yyyy  HH:mm", Locale.getDefault())

        class VH(view: View) : RecyclerView.ViewHolder(view) {
            val tvTitle: TextView = view.findViewById(R.id.tvNoteTitle)
            val tvPreview: TextView = view.findViewById(R.id.tvNotePreview)
            val tvDate: TextView = view.findViewById(R.id.tvNoteDate)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_note, parent, false)
            return VH(v)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val note = getItem(position)
            holder.tvTitle.text = note.title.ifBlank { "ללא כותרת" }
            holder.tvPreview.text = note.body.ifBlank { "—" }
            holder.tvDate.text = dateFormat.format(Date(note.updatedAt))
            holder.itemView.setOnClickListener { onClick(note) }
            holder.itemView.setOnLongClickListener {
                onLongClick(note)
                true
            }
        }

        companion object {
            private val DIFF = object : DiffUtil.ItemCallback<Note>() {
                override fun areItemsTheSame(oldItem: Note, newItem: Note): Boolean =
                    oldItem.id == newItem.id

                override fun areContentsTheSame(oldItem: Note, newItem: Note): Boolean =
                    oldItem == newItem
            }
        }
    }
}
