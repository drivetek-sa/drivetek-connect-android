package sa.drivetek.connect.util

import android.app.NotificationManager
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Moves what Drivetek Connect 1.4 and earlier kept under upstream's names to the names in
 * [AppFiles], so an upgraded install keeps its accounts, session, settings and logs:
 *
 * - `files/Pangolin/` (accounts.json, pangolin.json) → `files/drivetek-connect/` (accounts.json,
 *   drivetek-connect.json)
 * - `files/pangolin.log` and its backups → `files/drivetek-connect.log…`
 * - the encrypted `pangolin_secrets` preferences → `drivetek_connect_secrets`, re-encrypted
 *   entry by entry (the file name is part of each entry's encryption, so a copy won't do). The
 *   Keystore master key is androidx's default alias, which never had our name, and stays.
 * - the VPN notification channel `pangolin_vpn` is deleted; the VPN service creates
 *   `drivetek_connect_vpn` when it next shows its notification.
 * - the stale `pangolin.sock` and old log archives in the cache are deleted.
 *
 * Runs at every start, before anything reads these files. Each step acts only while an old name
 * still exists and deletes it once its data is safe under the new one, so after the first start
 * there's nothing left to do; a step that fails is retried at the next start. Where both names
 * exist (a move cut short), the new one wins. What it did goes to logcat and the app log.
 */
object NameMigration {
    private const val TAG = "NameMigration"

    // The names used up to 1.4, here only so their data can be moved.
    internal const val LEGACY_DATA_DIR = "Pangolin"
    internal const val LEGACY_ORG_CONFIG_FILE = "pangolin.json"
    internal const val LEGACY_LOG_FILE = "pangolin.log"
    internal const val LEGACY_SOCKET_FILE = "pangolin.sock"
    internal const val LEGACY_LOG_ZIP_PREFIX = "pangolin_logs_"
    internal const val LEGACY_SECRETS_PREFS = "pangolin_secrets"
    internal const val LEGACY_VPN_CHANNEL = "pangolin_vpn"

    fun run(context: Context) {
        val done = mutableListOf<String>()
        step("files") { done += migrateFiles(context.filesDir, context.cacheDir) }
        step("secrets") { migrateSecrets(context)?.let { done += it } }
        step("notification channel") { deleteLegacyChannel(context)?.let { done += it } }
        if (done.isEmpty()) return
        done.forEach { Log.i(TAG, it) }
        appendToAppLog(context, done)
    }

    private inline fun step(name: String, block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            Log.e(TAG, "Moving the $name to the new names failed; retrying at the next start", e)
        }
    }

    /** The file part of [run], without Android APIs. Returns what it did. */
    fun migrateFiles(filesDir: File, cacheDir: File): List<String> {
        val done = mutableListOf<String>()

        val oldDir = File(filesDir, LEGACY_DATA_DIR)
        if (oldDir.isDirectory) {
            val newDir = File(filesDir, AppFiles.DATA_DIR)
            newDir.mkdirs()
            oldDir.listFiles()?.sortedBy { it.name }?.forEach { old ->
                val name = if (old.name == LEGACY_ORG_CONFIG_FILE) AppFiles.ORG_CONFIG_FILE else old.name
                done += move(old, File(newDir, name), "$LEGACY_DATA_DIR/${old.name}", "${AppFiles.DATA_DIR}/$name")
            }
            if (oldDir.list()?.isEmpty() == true && oldDir.delete()) done += "Removed $LEGACY_DATA_DIR/"
        }

        val logName = Regex("^" + Regex.escape(LEGACY_LOG_FILE) + "(\\.\\d+)?$")
        filesDir.listFiles()?.filter { it.isFile && logName.matches(it.name) }?.sortedBy { it.name }?.forEach { old ->
            val name = AppFiles.LOG_FILE + old.name.removePrefix(LEGACY_LOG_FILE)
            done += move(old, File(filesDir, name), old.name, name)
        }

        val socket = File(filesDir, LEGACY_SOCKET_FILE)
        if (socket.exists() && socket.delete()) done += "Deleted the stale $LEGACY_SOCKET_FILE"

        cacheDir.listFiles()?.filter { it.name.startsWith(LEGACY_LOG_ZIP_PREFIX) }?.forEach { old ->
            if (old.delete()) done += "Deleted the cached ${old.name}"
        }
        return done
    }

    /** Moves [old] to [new] unless [new] exists, in which case [old] is only deleted. */
    private fun move(old: File, new: File, oldName: String, newName: String): String {
        if (new.exists()) {
            old.deleteRecursively()
            return "Kept $newName and deleted the older $oldName"
        }
        if (!old.renameTo(new)) {
            // Same folder and file system, so rename shouldn't fail; copy if it does.
            if (!old.copyRecursively(new, overwrite = false)) error("could not copy $oldName to $newName")
            old.deleteRecursively()
        }
        return "Moved $oldName to $newName"
    }

    /** The entries of the old secrets that the new ones don't have yet. */
    fun entriesToCopy(old: Map<String, *>, newKeys: Set<String>): Map<String, Any?> =
        old.filterKeys { it !in newKeys }

    internal fun migrateSecrets(context: Context): String? {
        val oldFile = File(context.applicationInfo.dataDir, "shared_prefs/$LEGACY_SECRETS_PREFS.xml")
        if (!oldFile.exists()) return null

        // Opening the new file first: if the master key is broken, both fail, and this waits
        // for SecretManager's recovery instead of deleting what might still be readable.
        val new = SecretManager.openEncryptedPrefs(context, AppFiles.SECRETS_PREFS)
        val oldEntries = try {
            SecretManager.openEncryptedPrefs(context, LEGACY_SECRETS_PREFS).all
        } catch (e: Exception) {
            // The master key works (the new file opened), so the old file can never be read.
            Log.e(TAG, "$LEGACY_SECRETS_PREFS can't be decrypted; deleting it", e)
            context.deleteSharedPreferences(LEGACY_SECRETS_PREFS)
            return "Deleted $LEGACY_SECRETS_PREFS, which couldn't be decrypted"
        }

        val toCopy = entriesToCopy(oldEntries, new.all.keys)
        val editor = new.edit()
        toCopy.forEach { (key, value) -> put(editor, key, value) }
        if (!editor.commit()) error("could not save ${AppFiles.SECRETS_PREFS}")
        context.deleteSharedPreferences(LEGACY_SECRETS_PREFS)
        return "Moved ${toCopy.size} of ${oldEntries.size} secrets from $LEGACY_SECRETS_PREFS " +
            "to ${AppFiles.SECRETS_PREFS}"
    }

    @Suppress("UNCHECKED_CAST")
    private fun put(editor: SharedPreferences.Editor, key: String, value: Any?) {
        when (value) {
            is String -> editor.putString(key, value)
            is Boolean -> editor.putBoolean(key, value)
            is Int -> editor.putInt(key, value)
            is Long -> editor.putLong(key, value)
            is Float -> editor.putFloat(key, value)
            is Set<*> -> editor.putStringSet(key, value as Set<String>)
            else -> Unit
        }
    }

    private fun deleteLegacyChannel(context: Context): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return null
        val manager = context.getSystemService(NotificationManager::class.java) ?: return null
        if (manager.getNotificationChannel(LEGACY_VPN_CHANNEL) == null) return null
        manager.deleteNotificationChannel(LEGACY_VPN_CHANNEL)
        return "Deleted the notification channel $LEGACY_VPN_CHANNEL"
    }

    /** So the move shows up in exported logs too. */
    private fun appendToAppLog(context: Context, lines: List<String>) {
        try {
            val time = SimpleDateFormat("yyyy/MM/dd HH:mm:ss", Locale.US).format(Date())
            AppFiles.logFile(context).appendText(lines.joinToString("") { "$time [INFO] $TAG: $it\n" })
        } catch (e: Exception) {
            Log.w(TAG, "Could not write to the app log", e)
        }
    }
}
