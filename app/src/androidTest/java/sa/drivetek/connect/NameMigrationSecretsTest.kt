package sa.drivetek.connect

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import sa.drivetek.connect.util.NameMigration
import sa.drivetek.connect.util.SecretManager
import java.io.File

@RunWith(AndroidJUnit4::class)
class NameMigrationSecretsTest {
    private val legacyName = "pangolin_secrets"
    private val testKeys = listOf("session-token-migration-test", "olm-id-migration-test")

    @Test
    fun secretsAreReEncryptedUnderTheNewNameAndTheOldFileGoes() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val newPrefs = SecretManager.openEncryptedPrefs(context, "drivetek_connect_secrets")
        try {
            SecretManager.openEncryptedPrefs(context, legacyName).edit()
                .putString(testKeys[0], "token")
                .putString(testKeys[1], "olm")
                .commit()
            // Already moved: the new value must not be overwritten.
            newPrefs.edit().putString(testKeys[1], "newer").commit()

            NameMigration.migrateSecrets(context)

            assertEquals("token", newPrefs.getString(testKeys[0], null))
            assertEquals("newer", newPrefs.getString(testKeys[1], null))
            assertFalse(File(context.applicationInfo.dataDir, "shared_prefs/$legacyName.xml").exists())
            assertNull(NameMigration.migrateSecrets(context))
        } finally {
            newPrefs.edit().apply { testKeys.forEach { remove(it) } }.commit()
            context.deleteSharedPreferences(legacyName)
        }
    }
}
