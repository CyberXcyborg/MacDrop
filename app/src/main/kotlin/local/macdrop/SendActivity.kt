package local.macdrop

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.OpenableColumns
import android.text.format.Formatter
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import macdrop.MAX_FILE_SIZE
import macdrop.OutFile
import macdrop.sendToMac
import java.io.File
import java.io.IOException
import java.net.Socket
import java.util.UUID

/** The small window shown after choosing "Mac (AirDrop)" in any app's Share menu. */
class SendActivity : Activity() {
    @Volatile private var socket: Socket? = null
    @Volatile private var cancelled = false
    private var temp: File? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setTitle(R.string.send_label)
        setContentView(R.layout.send)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        findViewById<View>(R.id.close).setOnClickListener { finish() }
        if (Store.code(this) == null) return finished(getString(R.string.unpaired_send))
        LinkService.start(this)
        if (WakeSignal.allowed(this) || Build.VERSION.SDK_INT < 31) Thread { send() }.start()
        else requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_ADVERTISE), 1)
    }

    override fun onRequestPermissionsResult(request: Int, permissions: Array<out String>, results: IntArray) {
        if (results.isNotEmpty()) Thread { send() }.start() // without the permission, send() explains what to do
    }

    override fun onDestroy() {
        cancelled = true
        // Closing a TLS socket writes to the network, which is not allowed on the main thread.
        Thread { runCatching { socket?.close() } }.start()
        super.onDestroy()
    }

    private fun send() {
        val awake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "macdrop:send").apply { acquire(60 * 60 * 1000L) }
        try {
            state(getString(R.string.preparing))
            val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.trim()
            val uris = sharedUris()
            val link = text?.takeIf { uris.isEmpty() && it.matches(Regex("https?://\\S+", RegexOption.IGNORE_CASE)) }
            val files = when {
                link != null -> emptyList()
                uris.isNotEmpty() -> uris.map(::describe)
                !text.isNullOrEmpty() -> text.toByteArray().let { b -> listOf(OutFile("Text.txt", b.size.toLong(), "text/plain") { b.inputStream() }) }
                else -> return finished(getString(R.string.nothing))
            }
            files.find { it.size >= MAX_FILE_SIZE }?.let { return finished(getString(R.string.too_large, it.name)) }
            runOnUiThread { findViewById<TextView>(R.id.what).text = link ?: files.joinToString(", ") { it.name } }

            var tries = 0
            while (LinkService.macName == null && tries++ < 50 && !cancelled) Thread.sleep(200)
            if (cancelled) return
            state(getString(R.string.waking))
            val s = WakeSignal(this).use { LinkService.connectToMac() }.also { socket = it }
            if (cancelled) { s.close(); return }
            state(getString(R.string.waiting, LinkService.macName ?: "Mac"))
            val total = files.sumOf { it.size }
            var shown = 0L
            val accepted = sendToMac(s, Store.identity(this), Store.deviceName(this), Build.MODEL, files, link, { }) { sent ->
                val now = System.currentTimeMillis()
                if (now - shown > 200) {
                    shown = now
                    state(getString(R.string.sending, Formatter.formatShortFileSize(this, sent), Formatter.formatShortFileSize(this, total)),
                        if (total > 0) (sent * 1000 / total).toInt() else null)
                }
            }
            finished(getString(if (accepted) R.string.sent else R.string.declined))
        } catch (e: Exception) { // SecurityException and others come from the app that shared the file
            finished(getString(R.string.send_failed, e.message ?: e.javaClass.simpleName))
        } finally {
            temp?.deleteRecursively()
            if (awake.isHeld) awake.release()
        }
    }

    @Suppress("DEPRECATION")
    private fun sharedUris(): List<Uri> {
        val list = intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).takeIf { intent.action == Intent.ACTION_SEND_MULTIPLE }
            ?: listOfNotNull(intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM).takeIf { intent.action == Intent.ACTION_SEND })
        val clip = intent.clipData?.let { c -> (0 until c.itemCount).mapNotNull { c.getItemAt(it).uri } }.orEmpty()
        // Only content links: a file path could point at this app's own private key.
        return list.ifEmpty { clip }.ifEmpty { listOfNotNull(intent.data) }.filter { it.scheme == "content" }
    }

    private fun describe(uri: Uri): OutFile {
        var name: String? = null; var size = -1L
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use {
            if (it.moveToFirst()) { name = it.getString(0); if (!it.isNull(1)) size = it.getLong(1) }
        }
        fun open() = contentResolver.openInputStream(uri) ?: throw IOException("Cannot read ${name ?: uri}")
        val real = contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1
        val mime = contentResolver.getType(uri) ?: "application/octet-stream"
        val title = name ?: uri.lastPathSegment?.substringAfterLast('/') ?: "file"
        if (real >= 0) return OutFile(title, real, mime, ::open)
        // The archive needs the exact size first, so files without one are copied.
        val dir = temp ?: File(cacheDir, "send-" + UUID.randomUUID()).also { it.mkdirs(); temp = it }
        val copy = File(dir, UUID.randomUUID().toString())
        open().use { i -> copy.outputStream().use { i.copyTo(it) } }
        return OutFile(title, copy.length(), mime) { copy.inputStream() }
    }

    private fun state(text: String, progress: Int? = null) = runOnUiThread {
        findViewById<TextView>(R.id.state).text = text
        findViewById<ProgressBar>(R.id.progress).apply { isIndeterminate = progress == null; if (progress != null) this.progress = progress }
    }

    private fun finished(text: String) = runOnUiThread {
        findViewById<TextView>(R.id.state).text = text
        findViewById<View>(R.id.progress).visibility = View.GONE
        findViewById<Button>(R.id.close).setText(R.string.close)
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }
}
