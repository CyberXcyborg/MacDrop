package macdrop

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** The small part of HTTP/1.1 that AirDrop uses. */
internal class HttpMessage(val start: String, val headers: Map<String, String>, val body: InputStream) {
    fun bytes(limit: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val b = ByteArray(8192)
        while (true) {
            val n = body.read(b); if (n < 0) return out.toByteArray()
            out.write(b, 0, n)
            if (out.size() > limit) throw IOException("Message too large")
        }
    }
}

internal fun readLine(src: InputStream): String? {
    val line = java.io.ByteArrayOutputStream()
    while (true) {
        val c = src.read()
        if (c < 0) { if (line.size() == 0) return null else throw EOFException("Connection ended early") }
        if (c == '\n'.code) return line.toString("UTF-8").removeSuffix("\r")
        line.write(c)
        if (line.size() > 8192) throw IOException("Line too long")
    }
}

/** Returns null when the other side closed the connection between messages. */
internal fun readHttp(src: InputStream, out: OutputStream? = null): HttpMessage? {
    val start = readLine(src) ?: return null
    val headers = HashMap<String, String>()
    while (true) {
        val line = readLine(src) ?: throw EOFException("Connection ended early")
        if (line.isEmpty()) break
        if (headers.size > 100) throw IOException("Too many headers")
        headers[line.substringBefore(':').trim().lowercase()] = line.substringAfter(':', "").trim()
    }
    if (out != null && headers["expect"].equals("100-continue", true)) {
        out.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray()); out.flush()
    }
    val length = headers["content-length"]?.let { it.toLongOrNull()?.takeIf { n -> n >= 0 } ?: throw IOException("Bad length") }
    val body = if (headers["transfer-encoding"].orEmpty().contains("chunked", true)) ChunkedInput(src) else Limited(src, length ?: 0)
    return HttpMessage(start, headers, body)
}

private class ChunkedInput(private val src: InputStream) : InputStream() {
    private var left = 0L
    private var started = false
    private var done = false

    private fun next(): Boolean {
        if (done) return false
        if (left > 0) return true
        if (started) readLine(src) // line end after the previous chunk
        started = true
        val size = readLine(src)?.substringBefore(';')?.trim()?.toLongOrNull(16)
        if (size == null || size < 0) throw IOException("Bad chunk")
        left = size
        if (size == 0L) { done = true; while (!readLine(src).isNullOrEmpty()) Unit }
        return !done
    }
    override fun read(): Int { val b = ByteArray(1); return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 0xff }
    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (!next()) return -1
        val n = src.read(b, off, minOf(len.toLong(), left).toInt())
        if (n < 0) throw EOFException("Connection ended early")
        left -= n; return n
    }
}

internal class ChunkedOutput(private val out: OutputStream) : OutputStream() {
    override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
    override fun write(b: ByteArray, off: Int, len: Int) {
        if (len == 0) return
        out.write("${len.toString(16)}\r\n".toByteArray()); out.write(b, off, len); out.write("\r\n".toByteArray())
    }
    override fun flush() = out.flush()
    override fun close() { out.write("0\r\n\r\n".toByteArray()); out.flush() }
}
