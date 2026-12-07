package com.triovision.foldersync

import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import com.triovision.foldersync.databinding.ActivityPickerBinding
import com.triovision.foldersync.databinding.ItemFolderCardBinding
import com.triovision.foldersync.databinding.ItemThisFolderBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Gallery-style folder picker: every sub-folder is a card with a check box. Tick as many as you
 * like, open a folder with the arrow to go deeper (ticks are kept), then press Done.
 */
class PickerActivity : AppCompatActivity() {

    private class Level(val docId: String, val name: String, val key: String)
    private class Row(val docId: String, val name: String, val key: String, val isThis: Boolean)

    private lateinit var b: ActivityPickerBinding
    private var tree: Uri? = null
    private val stack = ArrayList<Level>()
    private val selected = LinkedHashMap<String, Sel>()
    private var rows: List<Row> = emptyList()
    private var loadJob: Job? = null
    private val adapter = Adapter()
    private lateinit var grid: GridLayoutManager

    private val pickTree = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) setRoot(uri) else if (tree == null) finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityPickerBinding.inflate(layoutInflater)
        setContentView(b.root)

        SelectionStore.load(this).forEach { selected[it.key] = it }

        grid = GridLayoutManager(this, spanCount())
        grid.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int): Int =
                if (rows.getOrNull(position)?.isThis == true) grid.spanCount else 1
        }
        b.rv.layoutManager = grid
        b.rv.adapter = adapter
        b.rv.itemAnimator = null

        b.toolbar.setNavigationOnClickListener { goBack() }
        b.btnDone.setOnClickListener { finishWithSave() }
        b.btnChange.setOnClickListener { pickTree.launch(null) }
        b.btnClear.setOnClickListener {
            selected.clear()
            adapter.notifyDataSetChanged()
            updateBar()
        }
        b.btnSelectAll.setOnClickListener { selectAllHere() }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = goBack()
        })

        val start = intent.getStringExtra("tree")?.let { Uri.parse(it) } ?: SelectionStore.lastRoot(this)
        if (start != null) setRoot(start) else pickTree.launch(null)
        updateBar()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        grid.spanCount = spanCount()
    }

    private fun spanCount(): Int {
        val widthDp = resources.displayMetrics.widthPixels / resources.displayMetrics.density
        return maxOf(2, (widthDp / 170f).toInt())
    }

    // ---------------- navigation ----------------

    private fun setRoot(uri: Uri) {
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: SecurityException) {
        }
        tree = uri
        SelectionStore.setLastRoot(this, uri)
        val rootId = LocalFs.rootDocId(uri)
        stack.clear()
        stack.add(Level(rootId, LocalFs.displayName(contentResolver, uri, rootId), uri.toString() + "\n" + rootId))
        load()
    }

    private fun goBack() {
        if (stack.size > 1) {
            stack.removeAt(stack.lastIndex)
            load()
        } else {
            finishWithSave()
        }
    }

    private fun open(row: Row) {
        stack.add(Level(row.docId, row.name, row.key))
        load()
    }

    private fun finishWithSave() {
        SelectionStore.save(this, SelectionStore.prune(selected.values.toList()))
        setResult(RESULT_OK)
        finish()
    }

    private fun load() {
        val t = tree ?: return
        val level = stack.last()
        b.toolbar.title = level.name
        b.toolbar.subtitle = stack.joinToString(" › ") { it.name }
        b.loading.visibility = View.VISIBLE
        b.tvEmpty.visibility = View.GONE
        loadJob?.cancel()
        loadJob = lifecycleScope.launch {
            val dirs = withContext(Dispatchers.IO) {
                LocalFs.list(contentResolver, t, level.docId)
                    .filter { it.isDir }
                    .sortedBy { it.name.lowercase() }
            }
            val list = ArrayList<Row>()
            list.add(Row(level.docId, level.name, level.key, true))
            for (d in dirs) list.add(Row(d.docId, d.name, level.key + "\n" + d.docId, false))
            rows = list
            adapter.notifyDataSetChanged()
            b.rv.scrollToPosition(0)
            b.loading.visibility = View.GONE
            b.tvEmpty.visibility = if (dirs.isEmpty()) View.VISIBLE else View.GONE
            updateBar()
        }
    }

    // ---------------- selection ----------------

    /** True when a folder above this row is already ticked (so everything below is included). */
    private fun isInherited(row: Row): Boolean {
        val above = if (row.isThis) stack.subList(0, stack.size - 1) else stack
        return above.any { selected.containsKey(it.key) }
    }

    private fun setSelected(row: Row, on: Boolean) {
        if (on) selected[row.key] = Sel(tree.toString(), row.docId, row.name, row.key)
        else selected.remove(row.key)
    }

    private fun selectAllHere() {
        if (stack.any { selected.containsKey(it.key) }) {
            Toast.makeText(this, "This whole folder is already selected", Toast.LENGTH_SHORT).show()
            return
        }
        rows.filter { !it.isThis }.forEach { setSelected(it, true) }
        adapter.notifyDataSetChanged()
        updateBar()
    }

    private fun updateBar() {
        val n = selected.size
        b.tvCount.text = when (n) {
            0 -> "Nothing selected"
            1 -> "1 folder selected"
            else -> "$n folders selected"
        }
    }

    private fun styleCard(card: MaterialCardView, checked: Boolean) {
        val primary = MaterialColors.getColor(card, com.google.android.material.R.attr.colorPrimary)
        val surface = MaterialColors.getColor(card, com.google.android.material.R.attr.colorSurface)
        val d = resources.displayMetrics.density
        card.strokeWidth = ((if (checked) 2 else 1) * d).toInt()
        card.strokeColor = if (checked) primary else getColor(R.color.card_stroke)
        card.setCardBackgroundColor(if (checked) getColor(R.color.sel_bg) else surface)
    }

    // ---------------- list ----------------

    private inner class Adapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount() = rows.size

        override fun getItemViewType(position: Int) = if (rows[position].isThis) 0 else 1

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder =
            if (viewType == 0) ThisVH(ItemThisFolderBinding.inflate(layoutInflater, parent, false))
            else FolderVH(ItemFolderCardBinding.inflate(layoutInflater, parent, false))

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val row = rows[position]
            when (holder) {
                is ThisVH -> holder.bind(row)
                is FolderVH -> holder.bind(row)
            }
        }
    }

    private fun toggle(row: Row, position: Int) {
        if (isInherited(row)) {
            Toast.makeText(this, "Included because a parent folder is ticked", Toast.LENGTH_SHORT).show()
        } else {
            setSelected(row, !selected.containsKey(row.key))
        }
        if (position != RecyclerView.NO_POSITION) adapter.notifyItemChanged(position)
        updateBar()
    }

    private inner class FolderVH(private val v: ItemFolderCardBinding) : RecyclerView.ViewHolder(v.root) {
        fun bind(row: Row) {
            val inherited = isInherited(row)
            val checked = inherited || selected.containsKey(row.key)
            v.tvName.text = row.name
            v.cb.isChecked = checked
            v.cb.alpha = if (inherited) 0.5f else 1f
            styleCard(v.card, checked)
            v.card.setOnClickListener { toggle(row, bindingAdapterPosition) }
            v.cb.setOnClickListener { toggle(row, bindingAdapterPosition) }
            v.btnOpen.setOnClickListener { open(row) }
        }
    }

    private inner class ThisVH(private val v: ItemThisFolderBinding) : RecyclerView.ViewHolder(v.root) {
        fun bind(row: Row) {
            val inherited = isInherited(row)
            val checked = inherited || selected.containsKey(row.key)
            v.tvTitle.text = row.name
            v.cb.isChecked = checked
            v.cb.alpha = if (inherited) 0.5f else 1f
            styleCard(v.card, checked)
            v.card.setOnClickListener { toggle(row, bindingAdapterPosition) }
            v.cb.setOnClickListener { toggle(row, bindingAdapterPosition) }
        }
    }
}
