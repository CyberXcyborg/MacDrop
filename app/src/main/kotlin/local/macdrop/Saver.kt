package local.macdrop

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import java.io.FilterOutputStream
import java.io.IOException
import java.io.OutputStream

/** Saves received files in Downloads/AirDrop. They stay hidden until the whole transfer is complete. */
class Saver(c: Context) {
    class Saved(val uri: Uri, val name: String, val mime: String)

    private val resolver = c.contentResolver
    private val files = ArrayList<Saved>()

    fun create(path: List<String>, onBytes: (Int) -> Unit): OutputStream {
        val name = path.last()
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream"
        val folder = (listOf(Environment.DIRECTORY_DOWNLOADS, "AirDrop") + path.dropLast(1)).joinToString("/")
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, folder)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }) ?: throw IOException("Cannot create $name")
        files += Saved(uri, name, mime)
        val out = resolver.openOutputStream(uri, "w") ?: throw IOException("Cannot write $name")
        return object : FilterOutputStream(out) {
            override fun write(b: ByteArray, off: Int, len: Int) { out.write(b, off, len); onBytes(len) }
        }
    }

    fun publish(): List<Saved> {
        files.forEach { resolver.update(it.uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) }
        return files
    }

    fun discard() = files.forEach { runCatching { resolver.delete(it.uri, null, null) } }
}
