package sa.drivetek.connect.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class NameMigrationTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var files: File
    private lateinit var cache: File

    @Before
    fun setUp() {
        files = tmp.newFolder("files")
        cache = tmp.newFolder("cache")
    }

    private fun write(dir: File, path: String, text: String) =
        File(dir, path).apply { parentFile?.mkdirs(); writeText(text) }

    /** What 1.4 leaves behind. */
    private fun legacyInstall() {
        write(files, "Pangolin/accounts.json", "accounts")
        write(files, "Pangolin/pangolin.json", "orgs")
        write(files, "pangolin.log", "log")
        write(files, "pangolin.log.1", "log1")
        write(files, "pangolin.log.3", "log3")
        write(files, "pangolin.sock", "")
        write(files, "Drop/kept.txt", "drop")
        write(cache, "pangolin_logs_20261213_101010.zip", "zip")
    }

    @Test
    fun movesEverythingToTheNewNames() {
        legacyInstall()

        val done = NameMigration.migrateFiles(files, cache)

        assertEquals("accounts", File(files, "drivetek-connect/accounts.json").readText())
        assertEquals("orgs", File(files, "drivetek-connect/drivetek-connect.json").readText())
        assertEquals("log", File(files, "drivetek-connect.log").readText())
        assertEquals("log1", File(files, "drivetek-connect.log.1").readText())
        assertEquals("log3", File(files, "drivetek-connect.log.3").readText())
        assertFalse(File(files, "Pangolin").exists())
        assertFalse(File(files, "pangolin.log").exists())
        assertFalse(File(files, "pangolin.log.1").exists())
        assertFalse(File(files, "pangolin.sock").exists())
        assertEquals(0, cache.list()!!.size)
        assertEquals("drop", File(files, "Drop/kept.txt").readText())
        assertTrue(done.contains("Moved Pangolin/accounts.json to drivetek-connect/accounts.json"))
        assertTrue(done.contains("Moved Pangolin/pangolin.json to drivetek-connect/drivetek-connect.json"))
        assertTrue(done.contains("Removed Pangolin/"))
    }

    @Test
    fun secondRunDoesNothing() {
        legacyInstall()
        NameMigration.migrateFiles(files, cache)
        val after = files.walkTopDown().map { it.relativeTo(files).path to it.length() }.toSet()

        assertEquals(emptyList<String>(), NameMigration.migrateFiles(files, cache))
        assertEquals(after, files.walkTopDown().map { it.relativeTo(files).path to it.length() }.toSet())
    }

    @Test
    fun freshInstallHasNothingToMove() {
        assertEquals(emptyList<String>(), NameMigration.migrateFiles(files, cache))
        assertFalse(File(files, "drivetek-connect").exists())
    }

    @Test
    fun newNameWinsWhenBothExist() {
        // A move cut short: accounts.json made it, the old copy wasn't deleted yet.
        write(files, "Pangolin/accounts.json", "old")
        write(files, "Pangolin/pangolin.json", "orgs")
        write(files, "drivetek-connect/accounts.json", "new")
        write(files, "pangolin.log", "old log")
        write(files, "drivetek-connect.log", "new log")

        NameMigration.migrateFiles(files, cache)

        assertEquals("new", File(files, "drivetek-connect/accounts.json").readText())
        assertEquals("orgs", File(files, "drivetek-connect/drivetek-connect.json").readText())
        assertEquals("new log", File(files, "drivetek-connect.log").readText())
        assertFalse(File(files, "Pangolin").exists())
        assertFalse(File(files, "pangolin.log").exists())
    }

    @Test
    fun movesUnknownFilesInTheOldFolderToo() {
        write(files, "Pangolin/other/state.bin", "x")

        NameMigration.migrateFiles(files, cache)

        assertEquals("x", File(files, "drivetek-connect/other/state.bin").readText())
        assertFalse(File(files, "Pangolin").exists())
    }

    @Test
    fun secretsCopyOnlyWhatTheNewFileLacks() {
        val old = mapOf("session-token-u1" to "old", "olm-id-u1" to "id", "olm-secret-u1" to "secret")

        val copy = NameMigration.entriesToCopy(old, setOf("session-token-u1"))

        assertEquals(mapOf("olm-id-u1" to "id", "olm-secret-u1" to "secret"), copy)
        assertEquals(old, NameMigration.entriesToCopy(old, emptySet()))
    }
}
