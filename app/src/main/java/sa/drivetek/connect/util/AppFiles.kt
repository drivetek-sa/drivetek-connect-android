package sa.drivetek.connect.util

import android.content.Context
import java.io.File

/** Where the app keeps its files and preferences. [NameMigration] moves the older names here. */
object AppFiles {
    /** Folder in filesDir holding the account store and the org settings. */
    const val DATA_DIR = "drivetek-connect"
    const val ACCOUNTS_FILE = "accounts.json"
    /** The `orgs` settings, as in the other clients' drivetek-connect.json. */
    const val ORG_CONFIG_FILE = "drivetek-connect.json"

    /** In filesDir. Go rotates it into LOG_FILE.1 to LOG_FILE.3. */
    const val LOG_FILE = "drivetek-connect.log"
    const val LOG_BACKUPS = 3
    /** olm's API socket, in filesDir. */
    const val SOCKET_FILE = "drivetek-connect.sock"
    /** Log archives shared from the Logs screen, in cacheDir. */
    const val LOG_ZIP_PREFIX = "drivetek_connect_logs_"

    /** EncryptedSharedPreferences file with session tokens and olm credentials. */
    const val SECRETS_PREFS = "drivetek_connect_secrets"

    fun dataDir(context: Context): File = File(context.filesDir, DATA_DIR)
    fun logFile(context: Context): File = File(context.filesDir, LOG_FILE)
    fun logBackup(context: Context, index: Int): File = File(context.filesDir, "$LOG_FILE.$index")
    fun socketFile(context: Context): File = File(context.filesDir, SOCKET_FILE)
}
