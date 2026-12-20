package macdrop

import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.text.Normalizer
import java.util.zip.Deflater
import java.util.zip.Inflater

private const val RAW = 0x80000000.toInt()
private const val BLOCK = 128 * 1024
private const val MAX_FRAME = 4 * 1024 * 1024

/** Apple's "DVZip": frames of [u32 length][zlib data]; top length bit set = frame is not compressed. */
class DvZipInput(source: InputStream) : InputStream() {
    private val src = DataInputStream(source)
    private var buf = ByteArray(0)
    private var pos = 0

    private fun fill(): Boolean {
        while (pos == buf.size) {
            val first = src.read()
            if (first < 0) return false
            val head = (first shl 24) or (src.readUnsignedByte() shl 16) or src.readUnsignedShort()
            val len = head and 0x7fffffff
            if (len > MAX_FRAME) throw IOException("DVZip frame too large: $len")
            val data = ByteArray(len).also { src.readFully(it) }
            buf = if (head and RAW != 0) data else inflate(data)
            pos = 0
        }
        return true
    }

    private fun inflate(data: ByteArray): ByteArray {
        val z = Inflater()
        try {
            z.setInput(data)
            val out = java.io.ByteArrayOutputStream(BLOCK)
            val b = ByteArray(BLOCK)
            while (!z.finished()) {
                val n = z.inflate(b)
                if (n == 0 && !z.finished()) throw IOException("Damaged DVZip frame")
                out.write(b, 0, n)
                if (out.size() > MAX_FRAME) throw IOException("DVZip frame expands too far")
            }
            return out.toByteArray()
        } catch (e: java.util.zip.DataFormatException) {
            throw IOException("Damaged DVZip frame", e)
        } finally { z.end() }
    }

    override fun read(): Int = if (fill()) buf[pos++].toInt() and 0xff else -1
    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (!fill()) return -1
        val n = minOf(len, buf.size - pos)
        System.arraycopy(buf, pos, b, off, n); pos += n
        return n
    }
}

/** close() flushes the last frame but leaves the target stream open. */
class DvZipOutput(private val out: OutputStream) : OutputStream() {
    private val buf = ByteArray(BLOCK)
    private var n = 0

    override fun write(b: Int) { buf[n++] = b.toByte(); if (n == BLOCK) frame() }
    override fun write(b: ByteArray, off: Int, len: Int) {
        var o = off; var left = len
        while (left > 0) {
            val c = minOf(left, BLOCK - n)
            System.arraycopy(b, o, buf, n, c); n += c; o += c; left -= c
            if (n == BLOCK) frame()
        }
    }

    private fun frame() {
        if (n == 0) return
        val z = Deflater(Deflater.BEST_SPEED)
        val packed = ByteArray(n)
        z.setInput(buf, 0, n); z.finish()
        val size = z.deflate(packed)
        val smaller = z.finished()
        z.end()
        val head = if (smaller) size else n or RAW
        out.write(byteArrayOf((head ushr 24).toByte(), (head ushr 16).toByte(), (head ushr 8).toByte(), head.toByte()))
        if (smaller) out.write(packed, 0, size) else out.write(buf, 0, n)
        n = 0
    }

    override fun close() { frame(); out.flush() }
}

private const val DIR = 0x4000
private const val FILE = 0x8000
private const val TYPE_MASK = 0xF000
const val MAX_FILE_SIZE = 1L shl 33 // the size field has 11 octal digits

/** Writes the "odc" CPIO format that macOS AirDrop uses. */
class CpioWriter(private val out: OutputStream) {
    private var inode = 0

    private fun header(name: String, mode: Int, size: Long) {
        val raw = name.toByteArray()
        fun oct(v: Long, digits: Int) = v.toString(8).padStart(digits, '0')
        val mtime = System.currentTimeMillis() / 1000
        out.write(("070707" + oct(0, 6) + oct((inode++ and 0x3ffff).toLong(), 6) + oct(mode.toLong(), 6) + oct(501, 6) +
            oct(20, 6) + oct(1, 6) + oct(0, 6) + oct(mtime, 11) + oct(raw.size + 1L, 6) + oct(size, 11)).toByteArray())
        out.write(raw); out.write(0)
    }

    fun dir(name: String) = header(name, DIR or 0x1ED, 0) // 0755

    fun file(name: String, size: Long, data: InputStream, onBytes: (Int) -> Unit) {
        require(size < MAX_FILE_SIZE) { "File is larger than 8 GB" }
        header(name, FILE or 0x1A4, size) // 0644
        val b = ByteArray(BLOCK)
        var left = size
        while (left > 0) {
            val n = data.read(b, 0, minOf(left, b.size.toLong()).toInt())
            if (n < 0) throw EOFException("File got shorter while sending")
            out.write(b, 0, n); left -= n; onBytes(n)
        }
    }

    fun finish() = header("TRAILER!!!", 0, 0)
}

/** Calls [onFile] for every regular file. Links and devices are skipped, unsafe paths are refused. */
fun readCpio(src: InputStream, onFile: (path: List<String>, size: Long, data: InputStream) -> Unit) {
    val input = DataInputStream(src)
    val head = ByteArray(76)
    while (true) {
        input.readFully(head)
        val text = String(head, Charsets.ISO_8859_1)
        if (!text.startsWith("070707")) throw IOException("Unknown archive format")
        fun oct(from: Int, digits: Int) =
            text.substring(from, from + digits).toLongOrNull(8) ?: throw IOException("Damaged archive")
        val mode = oct(18, 6).toInt(); val nameSize = oct(59, 6).toInt(); val size = oct(65, 11)
        if (nameSize !in 1..4096 || size < 0) throw IOException("Damaged archive")
        val name = String(ByteArray(nameSize).also { input.readFully(it) }, 0, nameSize - 1, Charsets.UTF_8)
        if (name == "TRAILER!!!") { // read the padding so the HTTP body ends cleanly
            val b = ByteArray(1024); while (input.read(b) >= 0) Unit
            return
        }
        val data = Limited(input, size)
        if (mode and TYPE_MASK == FILE) onFile(safePath(name), size, data)
        data.drain()
    }
}

fun safePath(name: String): List<String> {
    val parts = name.split('/').filter { it.isNotEmpty() && it != "." }.map(::safeName)
    if (parts.isEmpty() || parts.size > 32) throw IOException("Unsafe file name")
    return parts
}

fun safeName(part: String): String {
    if (part == "..") throw IOException("Unsafe file name")
    // Control and bidi characters could disguise what a file is.
    val s = Normalizer.normalize(part, Normalizer.Form.NFC)
        .replace(Regex("[\\p{Cntrl}\\u200E\\u200F\\u202A-\\u202E\\u2066-\\u2069/\\\\:*?\"<>|]"), "_")
    return s.ifBlank { "file" }
}

internal class Limited(private val src: InputStream, private var left: Long) : InputStream() {
    override fun read(): Int {
        if (left == 0L) return -1
        val b = src.read(); if (b < 0) throw EOFException("Connection ended early")
        left--; return b
    }
    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (left == 0L) return -1
        val n = src.read(b, off, minOf(len.toLong(), left).toInt())
        if (n < 0) throw EOFException("Connection ended early")
        left -= n; return n
    }
    fun drain() { val b = ByteArray(8192); while (read(b) >= 0) Unit }
}
