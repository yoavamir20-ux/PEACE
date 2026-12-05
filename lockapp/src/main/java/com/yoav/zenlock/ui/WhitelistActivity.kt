package com.yoav.zenlock.ui

import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.yoav.zenlock.R
import com.yoav.zenlock.data.LockManager
import java.util.Locale

class WhitelistActivity : AppCompatActivity() {

    private lateinit var tvWhitelistTitle: TextView
    private lateinit var etSearch: EditText
    private lateinit var rvApps: RecyclerView
    private val allApps = mutableListOf<InstalledApp>()
    private val filteredApps = mutableListOf<InstalledApp>()
    private val selectedPackages = mutableSetOf<String>()
    private lateinit var adapter: WhitelistAdapter
    private var activeDialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Strictly unavailable while locked
        if (LockManager.isLocked(this)) {
            startActivity(Intent(this, LockScreenActivity::class.java))
            finish()
            return
        }

        setContentView(R.layout.activity_whitelist)
        InsetsUtil.applySystemBarPadding(this, findViewById(R.id.rootWhitelist), includeIme = true)

        tvWhitelistTitle = findViewById(R.id.tvWhitelistTitle)
        etSearch = findViewById(R.id.etSearch)
        rvApps = findViewById(R.id.rvApps)

        findViewById<TextView>(R.id.btnBack).setOnClickListener { finish() }
        findViewById<TextView>(R.id.btnSelectDefaults).setOnClickListener {
            activeDialog?.dismiss()
            activeDialog = MaterialAlertDialogBuilder(this)
                .setTitle("שחזור ברירת מחדל")
                .setMessage("להחליף את הרשימה הנוכחית ברשימת האפליקציות המומלצות?")
                .setPositiveButton("שחזר") { _, _ ->
                    LockManager.resetWhitelistToDefaults(this)
                    selectedPackages.clear()
                    selectedPackages.addAll(LockManager.getWhitelist(this))
                    updateHeaderCount()
                    sortAndFilter(etSearch.text.toString())
                    Toast.makeText(this, "שוחזרה רשימת ברירת המחדל", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("ביטול", null)
                .show()
        }

        selectedPackages.addAll(LockManager.getWhitelist(this))
        updateHeaderCount()

        adapter = WhitelistAdapter(filteredApps, selectedPackages) { pkg, checked ->
            if (checked) selectedPackages.add(pkg) else selectedPackages.remove(pkg)
            LockManager.setWhitelist(this, selectedPackages)
            updateHeaderCount()
        }

        rvApps.layoutManager = LinearLayoutManager(this)
        rvApps.adapter = adapter

        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                sortAndFilter(s?.toString() ?: "")
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        loadInstalledAppsAsync()
    }

    override fun onResume() {
        super.onResume()
        if (LockManager.isLocked(this)) {
            startActivity(Intent(this, LockScreenActivity::class.java))
            finish()
        }
    }

    override fun onDestroy() {
        activeDialog?.dismiss()
        activeDialog = null
        super.onDestroy()
    }

    private fun updateHeaderCount() {
        val count = if (allApps.isNotEmpty()) {
            allApps.count { it.packageName in selectedPackages }
        } else {
            selectedPackages.size
        }
        tvWhitelistTitle.text = "אפליקציות מותרות ($count)"
    }

    private fun loadInstalledAppsAsync() {
        val appContext = applicationContext
        val pm = appContext.packageManager
        val selfPkg = appContext.packageName
        val locale = Locale.getDefault()
        Thread {
            val launchable = LockManager.getLaunchablePackages(pm)
            val loaded = mutableListOf<InstalledApp>()
            for (pkg in launchable) {
                if (pkg == selfPkg) continue
                val label = try {
                    pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
                } catch (_: Exception) {
                    pkg
                }
                loaded.add(
                    InstalledApp(
                        label = label,
                        packageName = pkg,
                        labelLower = label.lowercase(locale),
                        pkgLower = pkg.lowercase(Locale.ROOT)
                    )
                )
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                allApps.clear()
                allApps.addAll(loaded)
                updateHeaderCount()
                sortAndFilter(etSearch.text.toString())
            }
        }.start()
    }

    private fun sortAndFilter(query: String) {
        val q = query.trim().lowercase(Locale.getDefault())
        filteredApps.clear()
        val matches = if (q.isEmpty()) {
            allApps
        } else {
            allApps.filter { it.labelLower.contains(q) || it.pkgLower.contains(q) }
        }
        // Show selected apps first, then alphabetical
        filteredApps.addAll(
            matches.sortedWith(
                compareByDescending<InstalledApp> { it.packageName in selectedPackages }
                    .thenBy { it.labelLower }
                    .thenBy { it.pkgLower }
            )
        )
        if (::adapter.isInitialized) {
            adapter.notifyDataSetChanged()
        }
    }

    private data class InstalledApp(
        val label: String,
        val packageName: String,
        val labelLower: String,
        val pkgLower: String
    )

    private class WhitelistAdapter(
        private val items: List<InstalledApp>,
        private val selected: Set<String>,
        private val onToggle: (String, Boolean) -> Unit
    ) : RecyclerView.Adapter<WhitelistAdapter.VH>() {

        class VH(view: View) : RecyclerView.ViewHolder(view) {
            val tvLabel: TextView = view.findViewById(R.id.tvAppLabel)
            val tvPkg: TextView = view.findViewById(R.id.tvAppPackage)
            val cb: CheckBox = view.findViewById(R.id.cbAllowed)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_whitelist_app, parent, false)
            return VH(v)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            holder.tvLabel.text = item.label
            holder.tvPkg.text = item.packageName
            holder.cb.setOnCheckedChangeListener(null)
            holder.cb.isChecked = item.packageName in selected
            holder.cb.setOnCheckedChangeListener { _, isChecked ->
                onToggle(item.packageName, isChecked)
            }
            holder.itemView.setOnClickListener {
                holder.cb.isChecked = !holder.cb.isChecked
            }
        }

        override fun getItemCount(): Int = items.size
    }
}
