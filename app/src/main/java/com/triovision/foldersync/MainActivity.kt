package com.triovision.foldersync

import android.content.ClipboardManager
import android.content.Context
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.text.format.Formatter
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.triovision.foldersync.databinding.ActivityMainBinding
import com.triovision.foldersync.databinding.RowFolderBinding
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding
    private lateinit var store: TokenStore
    private lateinit var auth: AuthManager
    private lateinit var graph: GraphClient

    private var selections: List<Sel> = emptyList()
    private var busy = false
    private var shownLog = ""

    private val prefs by lazy { getSharedPreferences("settings", Context.MODE_PRIVATE) }

    private val notifPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { launchService() }

    private val pickerLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { reloadSelections() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)

        val core = Core.get(this)
        store = core.store
        auth = core.auth
        graph = core.graph

        b.etPath.setText(prefs.getString("dest", ""))
        b.swSkip.isChecked = prefs.getBoolean("skip", false)
        b.swSkip.setOnCheckedChangeListener { _, on -> prefs.edit().putBoolean("skip", on).apply() }
        b.etPath.doAfterTextChanged { updateDestPreview() }
        updateDestPreview()

        b.btnSignIn.setOnClickListener { auth.signIn(this) }
        b.btnSignOut.setOnClickListener {
            auth.signOut()
            updateControls()
            status("Signed out.")
        }
        b.btnPaste.setOnClickListener { pastePath() }
        b.btnCheck.setOnClickListener { checkPath() }
        b.btnSelectFolders.setOnClickListener { pickerLauncher.launch(Intent(this, PickerActivity::class.java)) }
        b.btnUpload.setOnClickListener { startUpload() }
        b.btnCancel.setOnClickListener {
            startService(Intent(this, UploadService::class.java).setAction(UploadService.ACTION_CANCEL))
        }

        reloadSelections()
        handleIntent(intent)
        updateControls()

        // Follow the background upload while this screen is visible.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    render()
                    delay(250)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    // ---------------- sign-in ----------------

    private fun handleIntent(intent: Intent?) {
        val data = intent?.data ?: return
        if (data.scheme != "folderbridge" || data.host != "auth") return
        intent.data = null
        if (!auth.hasPendingSignIn()) return
        lifecycleScope.launch {
            showActivity()
            status("Finishing sign-in…")
            try {
                auth.handleRedirect(data)
                store.userName = try { graph.me() } catch (_: Exception) { null }
                status("Signed in.")
            } catch (e: Exception) {
                status("Sign-in failed: ${e.message}")
            }
            updateControls()
        }
    }

    // ---------------- destination path ----------------

    private fun pastePath() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
        if (text.isNullOrBlank()) toast("Clipboard is empty") else b.etPath.setText(normalizeRemotePath(text))
    }

    private fun checkPath() {
        val path = normalizeRemotePath(b.etPath.text.toString())
        b.etPath.setText(path)
        lifecycleScope.launch {
            showActivity()
            status("Checking…")
            try {
                status(
                    when (graph.checkFolder(path)) {
                        FolderState.EXISTS -> "✓ Folder exists in OneDrive."
                        FolderState.MISSING -> "Folder doesn't exist yet – it will be created when you upload."
                        FolderState.IS_FILE -> "That path is a file, not a folder."
                    }
                )
            } catch (e: Exception) {
                status("Could not check path: ${e.message}")
            }
        }
    }

    private fun updateDestPreview() {
        val p = normalizeRemotePath(b.etPath.text?.toString().orEmpty())
        b.tvDestPreview.text = "☁ OneDrive" + if (p.isEmpty()) " (root)" else " › " + p.replace("/", " › ")
    }

    // ---------------- selected folders ----------------

    private fun reloadSelections() {
        selections = SelectionStore.load(this)
        renderFolders()
        if (!busy) releaseUnusedGrants()
    }

    private fun renderFolders() {
        val dest = normalizeRemotePath(b.etPath.text?.toString().orEmpty())
        b.llFolders.removeAllViews()
        val shown = SelectionStore.prune(selections)
        b.tvFolderSummary.text = when {
            shown.isEmpty() -> "Nothing selected yet. Tap “Select folders” and tick the ones you want."
            shown.size == 1 -> "1 folder selected"
            else -> "${shown.size} folders selected"
        }
        for (s in shown) {
            val row = RowFolderBinding.inflate(layoutInflater, b.llFolders, false)
            row.tvFolderName.text = s.name
            row.tvFolderSub.text = "→ " + joinPath(dest, sanitizeName(s.name))
            row.btnRemove.setOnClickListener {
                if (busy) return@setOnClickListener
                selections = selections.filter { it.key != s.key }
                SelectionStore.save(this, selections)
                renderFolders()
            }
            b.llFolders.addView(row.root)
        }
        updateControls()
    }

    /** Android caps how many folder grants an app may hold, so give back the ones we don't use. */
    private fun releaseUnusedGrants() {
        val used = selections.map { it.tree }.toMutableSet()
        SelectionStore.lastRoot(this)?.let { used.add(it.toString()) }
        for (p in contentResolver.persistedUriPermissions) {
            if (p.uri.toString() !in used) {
                try {
                    contentResolver.releasePersistableUriPermission(p.uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } catch (_: Exception) {
                }
            }
        }
    }

    // ---------------- upload (runs in UploadService) ----------------

    private fun startUpload() {
        if (!auth.isSignedIn()) { toast("Sign in to OneDrive first"); return }
        if (UploadHub.running) return
        if (SelectionStore.prune(selections).isEmpty()) { toast("Select at least one folder"); return }
        val dest = normalizeRemotePath(b.etPath.text.toString())
        b.etPath.setText(dest)
        prefs.edit().putString("dest", dest).putBoolean("skip", b.swSkip.isChecked).apply()
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)   // then launchService()
        } else {
            launchService()
        }
    }

    private fun launchService() {
        UploadHub.prepare()
        try {
            ContextCompat.startForegroundService(this, Intent(this, UploadService::class.java))
        } catch (e: Exception) {
            UploadHub.running = false
            UploadHub.message = "Could not start the upload service: ${e.message}"
        }
        render()
    }

    /** Shows the live state of the (background) upload. */
    private fun render() {
        val hub = UploadHub
        val running = hub.running
        if (running != busy) setBusy(running)
        val up = hub.uploader
        if (up == null) {
            if (running) {
                showActivity()
                status("Starting…")
                setIndeterminate(true)
            } else if (hub.message.isNotEmpty()) {
                showActivity()
                status(hub.message)
            }
            return
        }
        showActivity()
        if (hub.logText != shownLog) {
            shownLog = hub.logText
            b.tvLog.text = shownLog
        }
        val plan = hub.plan
        if (plan == null) {
            status(if (up.scanned.get() > 0) "${up.stage} ${up.scanned.get()} files found" else up.stage)
            setIndeterminate(true)
            return
        }
        setIndeterminate(false)
        val total = plan.totalBytes
        val done = up.doneBytes.get()
        val processed = up.doneFiles.get() + up.failed.get()
        val permille = if (total > 0) (done * 1000 / total).toInt() else (processed * 1000 / maxOf(1, plan.files.size))
        if (running) b.progress.setProgressCompat(permille.coerceIn(0, 1000), true)
        val speed = hub.speed
        val sp = Formatter.formatFileSize(this, speed.toLong()) + "/s"
        val remaining = total - done
        val eta = if (running && speed > 1.0 && remaining > 0) "  ·  ETA ${formatTime(remaining / speed)}" else ""
        b.tvStats.visibility = View.VISIBLE
        b.tvStats.text = "$processed / ${plan.files.size} files  ·  ${Formatter.formatFileSize(this, done)} / ${Formatter.formatFileSize(this, total)}\n$sp$eta" +
            (if (up.failed.get() > 0) "  ·  ${up.failed.get()} failed" else "")
        status(if (running) "${up.stage} (you can leave the app – it keeps uploading)" else hub.message)
    }

    private fun setIndeterminate(on: Boolean) {
        if (b.progress.isIndeterminate != on) b.progress.isIndeterminate = on
    }

    // ---------------- UI helpers ----------------

    private fun setBusy(value: Boolean) {
        busy = value
        b.progress.visibility = if (value) View.VISIBLE else View.GONE
        if (value) {
            b.tvStats.visibility = View.GONE
            b.progress.setProgressCompat(0, false)
        }
        updateControls()
    }

    private fun updateControls() {
        val signedIn = auth.isSignedIn()
        val count = SelectionStore.prune(selections).size
        b.tvAccount.text = if (signedIn) store.userName ?: "OneDrive account" else "Not signed in"
        b.btnSignIn.visibility = if (signedIn) View.GONE else View.VISIBLE
        b.btnSignOut.visibility = if (signedIn) View.VISIBLE else View.GONE
        b.btnSignOut.isEnabled = !busy
        b.btnUpload.text = when (count) {
            0 -> "Upload"
            1 -> "Upload 1 folder"
            else -> "Upload $count folders"
        }
        b.btnUpload.isEnabled = signedIn && !busy && count > 0
        b.btnUpload.visibility = if (busy) View.GONE else View.VISIBLE
        b.btnCancel.visibility = if (busy) View.VISIBLE else View.GONE
        b.btnSelectFolders.isEnabled = !busy
        b.btnCheck.isEnabled = signedIn && !busy
        b.etPath.isEnabled = !busy
        b.swSkip.isEnabled = !busy
    }

    private fun showActivity() {
        b.cardActivity.visibility = View.VISIBLE
    }

    private fun status(s: String) {
        b.tvStatus.text = s
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}
