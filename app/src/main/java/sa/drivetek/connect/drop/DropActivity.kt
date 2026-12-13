package sa.drivetek.connect.drop

import android.app.Activity
import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.text.format.DateUtils
import android.text.format.Formatter
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.progressindicator.LinearProgressIndicator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import sa.drivetek.connect.BaseNavigationActivity
import sa.drivetek.connect.MainActivity
import sa.drivetek.connect.DrivetekConnectApplication
import sa.drivetek.connect.R
import sa.drivetek.connect.SettingsActivity
import sa.drivetek.connect.databinding.ActivityDropBinding

/** Drop: where it stands, the devices to send to, and the files received. */
class DropActivity : BaseNavigationActivity() {
    private lateinit var binding: ActivityDropBinding
    private val model: DropModel get() = (application as DrivetekConnectApplication).runtime.drop

    /** The inbox the file picker is choosing files for. */
    private var pickTarget: String? = null

    private val pick = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val to = pickTarget ?: return@registerForActivityResult
        pickTarget = null
        if (uris.isNotEmpty()) DropUi.send(this, uris, to)
    }

    override fun getSelectedNavItemId(): Int = R.id.nav_drop

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityDropBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setupNavigation(binding.drawerLayout, binding.navView, binding.toolbar)
        pickTarget = savedInstanceState?.getString(KEY_PICK_TARGET)

        binding.swipeRefresh.setOnRefreshListener {
            model.refresh()
            lifecycleScope.launch {
                delay(1_000)
                binding.swipeRefresh.isRefreshing = false
            }
        }
        binding.clearReceived.setOnClickListener { model.clearHistory() }
        // Before Android 10 files go to the app's own folder, which Downloads doesn't show.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) binding.openDownloads.visibility = View.GONE
        binding.openDownloads.setOnClickListener {
            try {
                startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS))
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(this, R.string.drop_cant_open, Toast.LENGTH_SHORT).show()
            }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                model.kick()
                model.state.collect { render(it) }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_PICK_TARGET, pickTarget)
    }

    private fun render(s: DropState) {
        val (title, detail) = DropUi.status(this, s, model.saveFolderName)
        binding.statusTitle.text = title
        binding.statusDetail.text = detail
        binding.statusError.text = s.error
        val showsError = s.phase == DropPhase.READY || s.phase == DropPhase.SEARCHING
        binding.statusError.visibility = if (s.error != null && showsError) View.VISIBLE else View.GONE

        val action: Pair<Int, () -> Unit>? = when (s.phase) {
            DropPhase.OFF -> R.string.drop_open_settings to {
                startActivity(Intent(this, SettingsActivity::class.java))
            }
            DropPhase.SIGNED_OUT, DropPhase.DISCONNECTED -> R.string.drop_go_home to {
                startActivity(Intent(this, MainActivity::class.java))
                finish()
            }
            else -> null
        }
        binding.statusAction.visibility = if (action != null) View.VISIBLE else View.GONE
        action?.let { (label, run) ->
            binding.statusAction.setText(label)
            binding.statusAction.setOnClickListener { run() }
        }

        val ready = s.phase == DropPhase.READY
        binding.sendSection.visibility = if (ready) View.VISIBLE else View.GONE
        val inboxes = s.inboxes.orEmpty()
        fill(binding.devicesList, inboxes) { row, inbox ->
            row.bind(R.drawable.ic_devices, inbox, chevron = true)
            row.root.setOnClickListener {
                pickTarget = inbox
                try {
                    pick.launch(arrayOf("*/*"))
                } catch (_: ActivityNotFoundException) {
                    Toast.makeText(this, R.string.drop_cant_open, Toast.LENGTH_SHORT).show()
                }
            }
        }
        binding.devicesEmpty.visibility = if (s.inboxes != null && inboxes.isEmpty()) View.VISIBLE else View.GONE

        binding.sendingSection.visibility = if (s.sending.isEmpty()) View.GONE else View.VISIBLE
        fill(binding.sendingList, s.sending) { row, item ->
            val size = if (item.size > 0) {
                Formatter.formatShortFileSize(this, item.sent) + " of " + Formatter.formatShortFileSize(this, item.size)
            } else {
                Formatter.formatShortFileSize(this, item.sent)
            }
            row.bind(R.drawable.ic_file, item.name, "To ${item.inbox} · $size")
            row.progress.visibility = View.VISIBLE
            row.progress.isIndeterminate = item.size <= 0
            if (item.size > 0) row.progress.setProgressCompat((item.sent * 100 / item.size).toInt(), true)
        }

        fill(binding.receivedList, s.received) { row, item ->
            val ago = DateUtils.getRelativeTimeSpanString(item.time, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)
            row.bind(R.drawable.ic_file, item.name, ago.toString())
            row.root.setOnClickListener {
                try {
                    startActivity(model.openIntent(item))
                } catch (_: Exception) {
                    Toast.makeText(this, R.string.drop_cant_open, Toast.LENGTH_SHORT).show()
                }
            }
        }
        binding.receivedEmpty.text = getString(R.string.drop_received_empty, model.saveFolderName)
        binding.receivedEmpty.visibility = if (s.received.isEmpty()) View.VISIBLE else View.GONE
        binding.clearReceived.visibility = if (s.received.isEmpty()) View.GONE else View.VISIBLE
    }

    private class Row(val root: View) {
        val icon: ImageView = root.findViewById(R.id.icon)
        val title: TextView = root.findViewById(R.id.title)
        val subtitle: TextView = root.findViewById(R.id.subtitle)
        val progress: LinearProgressIndicator = root.findViewById(R.id.progress)
        val chevron: View = root.findViewById(R.id.chevron)

        fun bind(iconRes: Int, title: String, subtitle: String? = null, chevron: Boolean = false) {
            icon.setImageResource(iconRes)
            this.title.text = title
            this.subtitle.text = subtitle
            this.subtitle.visibility = if (subtitle != null) View.VISIBLE else View.GONE
            this.chevron.visibility = if (chevron) View.VISIBLE else View.GONE
            progress.visibility = View.GONE
            root.setOnClickListener(null)
            root.isClickable = chevron
        }
    }

    /** Shows one row per item in [list], reusing the rows already there. */
    private fun <T> fill(list: ViewGroup, items: List<T>, bind: (Row, T) -> Unit) {
        while (list.childCount > items.size) list.removeViewAt(list.childCount - 1)
        while (list.childCount < items.size) {
            val view = layoutInflater.inflate(R.layout.item_drop_row, list, false)
            view.tag = Row(view)
            list.addView(view)
        }
        items.forEachIndexed { i, item -> bind(list.getChildAt(i).tag as Row, item) }
    }

    private companion object {
        const val KEY_PICK_TARGET = "pickTarget"
    }
}

/** What the Drop screen and the share target have in common. */
object DropUi {
    /** The status card's title and text. */
    fun status(activity: Activity, s: DropState, folder: String): Pair<String, String> = with(activity) {
        when (s.phase) {
            DropPhase.OFF -> getString(R.string.drop_off_title) to getString(R.string.drop_off)
            DropPhase.SIGNED_OUT -> getString(R.string.drop_signed_out_title) to getString(R.string.drop_signed_out)
            DropPhase.DISCONNECTED -> getString(R.string.drop_disconnected_title) to getString(R.string.drop_disconnected)
            DropPhase.SEARCHING -> getString(R.string.drop_searching_title) to getString(R.string.drop_searching)
            DropPhase.NOT_FOUND -> getString(R.string.drop_not_found_title) to getString(R.string.drop_not_found)
            DropPhase.READY -> getString(R.string.drop_ready_title, s.device) to
                getString(R.string.drop_ready, s.device, folder)
        }
    }

    /**
     * Opens the picked or shared files and hands them to the model to send to [inbox]. They
     * are opened here, before the activity can finish, because a share's read grant ends with
     * it. [done] runs once they're handed over, or right away when there's nothing to send.
     */
    fun send(activity: AppCompatActivity, uris: List<Uri>, inbox: String, done: () -> Unit = {}) {
        val model = (activity.application as DrivetekConnectApplication).runtime.drop
        val resolver = activity.contentResolver
        activity.lifecycleScope.launch {
            val failed = ArrayList<String>()
            val opened = ArrayList<DropOutgoing>()
            try {
                withContext(Dispatchers.IO) {
                    for (uri in uris) {
                        val name = displayName(activity, uri)
                        val file = if (isForeign(activity, uri)) open(activity, uri, name) else null
                        if (file == null) failed += name else opened += file
                    }
                }
            } catch (e: CancellationException) {
                // Left before the files were handed over: nothing is sent.
                opened.forEach { runCatching { it.stream.close() } }
                throw e
            }
            failed.firstOrNull()?.let {
                Toast.makeText(activity, activity.getString(R.string.drop_cant_read, it), Toast.LENGTH_LONG).show()
            }
            if (opened.isNotEmpty()) {
                val message = if (model.send(opened, inbox)) {
                    activity.getString(R.string.drop_sending_toast, inbox)
                } else {
                    activity.getString(R.string.drop_unavailable)
                }
                Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
            }
            done()
        }
    }

    /** The name a provider gives a file, else the last part of its address. */
    fun displayName(activity: Activity, uri: Uri): String = runCatching {
        activity.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null }
    }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/') ?: "file"

    /**
     * Whether [uri] is another app's content. Another app could share a file: URI or one of
     * this app's own providers to make Drop upload this app's private files; those are refused.
     */
    private fun isForeign(activity: Activity, uri: Uri): Boolean {
        if (uri.scheme != "content") return false
        val authority = uri.authority ?: return false
        // This app's own providers always resolve; another app's may be hidden by package
        // visibility, which is no reason to refuse it.
        val provider = activity.packageManager.resolveContentProvider(authority, 0)
        return provider?.packageName != activity.packageName
    }

    /**
     * Opens a file to send. The size comes from the file itself where it can (a provider's
     * reported size may be stale, which would fail the upload); otherwise it's sent without one.
     */
    private fun open(activity: Activity, uri: Uri, name: String): DropOutgoing? {
        val resolver = activity.contentResolver
        runCatching { resolver.openFileDescriptor(uri, "r") }.getOrNull()?.let { pfd ->
            val size = pfd.statSize // -1 for a pipe or socket
            return DropOutgoing(name, if (size > 0) size else -1, ParcelFileDescriptor.AutoCloseInputStream(pfd))
        }
        val stream = runCatching { resolver.openInputStream(uri) }.getOrNull() ?: return null
        return DropOutgoing(name, -1, stream)
    }
}
