package net.pangolin.Pangolin.drop

import android.content.ContentResolver
import android.content.ContentValues
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream

/**
 * Saves collected files in Downloads through MediaStore (Android 10 and later, which need no
 * storage permission for it). A file stays pending, hidden from other apps, until it's complete;
 * MediaStore picks a free name when one is taken, so nothing is overwritten.
 */
@RequiresApi(Build.VERSION_CODES.Q)
class MediaStoreSink(private val resolver: ContentResolver) : DropClient.Sink {
    override fun begin(name: String): DropClient.Pending {
        val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(collection, values) ?: throw IOException("can't create $name in Downloads")
        val pfd = try {
            resolver.openFileDescriptor(uri, "w") ?: throw IOException("can't open $name in Downloads")
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
        val stream = FileOutputStream(pfd.fileDescriptor)
        return object : DropClient.Pending {
            override val out: OutputStream = stream

            override fun commit(): Pair<String, String> {
                stream.flush()
                pfd.fileDescriptor.sync()
                stream.close()
                pfd.close()
                val done = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
                // Still pending, the system would delete it within days, after the server copy.
                if (resolver.update(uri, done, null, null) == 0) {
                    runCatching { resolver.delete(uri, null, null) }
                    throw IOException("can't finish saving $name in Downloads")
                }
                val saved = resolver.query(uri, arrayOf(MediaStore.Downloads.DISPLAY_NAME), null, null, null)
                    ?.use { c -> if (c.moveToFirst()) c.getString(0) else null } ?: name
                return saved to uri.toString()
            }

            override fun abort() {
                runCatching { stream.close() }
                runCatching { pfd.close() }
                resolver.delete(uri, null, null)
            }
        }
    }
}
