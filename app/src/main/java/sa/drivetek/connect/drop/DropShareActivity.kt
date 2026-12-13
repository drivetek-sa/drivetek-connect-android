package sa.drivetek.connect.drop

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.IntentCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import sa.drivetek.connect.DrivetekConnectApplication
import sa.drivetek.connect.R

/**
 * The share sheet's "Drop": asks which device to send the shared files to, hands them to the
 * model and finishes. Only its dialogs show, over the app that shared.
 */
class DropShareActivity : AppCompatActivity() {
    private var dialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uris = sharedUris(intent)
        if (uris.isEmpty()) {
            fail(getString(R.string.drop_cant_send), getString(R.string.drop_nothing_to_send))
            return
        }
        val model = (application as DrivetekConnectApplication).runtime.drop
        lifecycleScope.launch {
            model.refresh()
            var state = model.state.value
            if (!settled(state)) {
                show(
                    MaterialAlertDialogBuilder(this@DropShareActivity)
                        .setMessage(R.string.drop_looking)
                        .setNegativeButton(android.R.string.cancel) { _, _ -> finish() }
                        .setOnCancelListener { finish() }
                )
                // Right after the app starts, the server takes a moment to find.
                state = withTimeoutOrNull(15_000) { model.state.first { settled(it) } } ?: model.state.value
            }
            val inboxes = state.inboxes.orEmpty()
            if (state.phase != DropPhase.READY || inboxes.isEmpty()) {
                if (state.phase == DropPhase.READY) {
                    // No list yet means the server couldn't be reached; its error says why.
                    val why = if (state.inboxes == null) state.error else null
                    fail(getString(R.string.drop_cant_send), why ?: getString(R.string.drop_no_devices))
                } else {
                    val (title, detail) = DropUi.status(this@DropShareActivity, state, model.saveFolderName)
                    fail(title, listOfNotNull(detail, state.error).joinToString("\n\n"))
                }
                return@launch
            }
            val title = if (uris.size == 1) {
                getString(R.string.drop_send_file_to, DropUi.displayName(this@DropShareActivity, uris[0]))
            } else {
                getString(R.string.drop_send_files_to, uris.size)
            }
            show(
                MaterialAlertDialogBuilder(this@DropShareActivity)
                    .setTitle(title)
                    .setItems(inboxes.toTypedArray()) { _, which ->
                        // Opening files from a cloud provider can take a while.
                        show(
                            MaterialAlertDialogBuilder(this@DropShareActivity)
                                .setMessage(R.string.drop_preparing)
                                .setCancelable(false)
                        )
                        DropUi.send(this@DropShareActivity, uris, inboxes[which]) { finish() }
                    }
                    .setNegativeButton(android.R.string.cancel) { _, _ -> finish() }
                    .setOnCancelListener { finish() }
            )
        }
    }

    override fun onDestroy() {
        dialog?.setOnDismissListener(null)
        dialog?.dismiss()
        super.onDestroy()
    }

    /** Whether [s] says what to show: the devices, or why there are none. */
    private fun settled(s: DropState) = when (s.phase) {
        DropPhase.SEARCHING -> false
        DropPhase.READY -> s.inboxes != null
        // Connecting or discovering may be under way; READY or NOT_FOUND follow.
        else -> true
    }

    private fun show(builder: MaterialAlertDialogBuilder) {
        dialog?.setOnCancelListener(null)
        dialog?.dismiss()
        dialog = builder.show()
    }

    private fun fail(title: String, message: String) {
        show(
            MaterialAlertDialogBuilder(this)
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton(android.R.string.ok) { _, _ -> finish() }
                .setOnCancelListener { finish() }
        )
    }

    private fun sharedUris(intent: Intent): List<Uri> {
        val out = LinkedHashSet<Uri>()
        when (intent.action) {
            Intent.ACTION_SEND -> parcelable(intent)?.let { out += it }
            Intent.ACTION_SEND_MULTIPLE -> out += parcelables(intent)
        }
        intent.clipData?.let { clip -> for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { out += it } }
        return out.toList()
    }

    // IntentCompat avoids the typed getters' bug on Android 13.
    private fun parcelable(intent: Intent): Uri? =
        IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)

    private fun parcelables(intent: Intent): List<Uri> =
        IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
}
