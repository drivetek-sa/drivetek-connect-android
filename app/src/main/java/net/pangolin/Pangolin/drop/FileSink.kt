package net.pangolin.Pangolin.drop

import android.annotation.SuppressLint
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.StandardOpenOption

/**
 * Saves collected files in a folder: each is written to a hidden temporary file there and, once
 * complete, linked to a free name (never overwriting). Where hard links aren't supported it
 * falls back to a rename that refuses a taken name.
 */
class FileSink(
    private val dir: File,
    /** java.nio.file is there (Android 8 and later, or a JVM). */
    private val nio: Boolean,
) : DropClient.Sink {
    override fun begin(name: String): DropClient.Pending {
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw IOException("can't create $dir")
        val tmp = File.createTempFile("." + DropNames.truncate(name, 100) + ".", ".drop", dir)
        val stream = FileOutputStream(tmp)
        return object : DropClient.Pending {
            override val out: OutputStream = stream

            override fun commit(): Pair<String, String> {
                stream.fd.sync()
                stream.close()
                var target: File? = null
                DropNames.freeName(name) { candidate ->
                    val t = File(dir, candidate)
                    target = t
                    !place(tmp, t)
                }
                tmp.delete() // gone already after a rename
                syncDir()
                val saved = target!!
                return saved.name to saved.path
            }

            override fun abort() {
                runCatching { stream.close() }
                tmp.delete()
            }
        }
    }

    /**
     * Flushes the folder's entries, so the new name survives a power loss after the server copy
     * is deleted. Not every system can sync a folder this way; that is ignored.
     */
    @SuppressLint("NewApi") // only with nio
    private fun syncDir() {
        if (!nio) return
        runCatching { FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { it.force(true) } }
    }

    /** Puts [tmp] at [target]; false when [target] is taken. */
    private fun place(tmp: File, target: File): Boolean {
        if (!nio) {
            // Android 7 has no hard links or no-replace rename here; checked, with a small race.
            if (target.exists()) return false
            if (!tmp.renameTo(target)) throw IOException("can't move $tmp to $target")
            return true
        }
        return placeNio(tmp, target)
    }

    @SuppressLint("NewApi") // only with nio
    private fun placeNio(tmp: File, target: File): Boolean {
        try {
            Files.createLink(target.toPath(), tmp.toPath())
            return true
        } catch (_: FileAlreadyExistsException) {
            return false
        } catch (_: Exception) {
            // No hard links here (some Android storage); fall through to a rename.
        }
        if (target.exists()) return false
        return try {
            Files.move(tmp.toPath(), target.toPath())
            true
        } catch (_: FileAlreadyExistsException) {
            false
        }
    }
}
