package macdrop

import com.dd.plist.BinaryPropertyListParser
import com.dd.plist.BinaryPropertyListWriter
import com.dd.plist.NSArray
import com.dd.plist.NSDictionary
import com.dd.plist.NSNumber
import com.dd.plist.NSObject
import com.dd.plist.NSString
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.GZIPInputStream

class OfferFile(val name: String, val size: Long)
class Offer(val id: String, val sender: String, val files: List<OfferFile>, val links: List<String>)

/** What the phone does with incoming transfers. */
interface Inbox {
    /** Blocks until the user decides. */
    fun ask(offer: Offer): Boolean
    fun begin(offer: Offer): Delivery
}

interface Delivery {
    fun file(path: List<String>, size: Long): OutputStream
    /** [missing] is how many announced bytes the Mac did not send (it drops folders with umlauts in the name). */
    fun done(missing: Long)
    fun failed(error: Exception)
}

private const val MAX_PLIST = 16 * 1024 * 1024 // includes the preview picture

private fun NSDictionary.text(key: String) = (this[key] as? NSString)?.content.orEmpty()
private fun parse(bytes: ByteArray): NSDictionary = try {
    BinaryPropertyListParser.parse(bytes) as? NSDictionary ?: throw IOException("Unexpected message")
} catch (e: IOException) { throw e } catch (e: Exception) { throw IOException("Damaged message", e) }

private fun transferId(d: NSDictionary): String =
    (d["TransferID"] as? NSDictionary)?.text("id") ?: d.text("TransferID")

internal fun parseOffer(d: NSDictionary): Offer {
    val files = (d["Files"] as? NSArray)?.array.orEmpty().filterIsInstance<NSDictionary>().map {
        OfferFile(safeName(it.text("FileName")), (it["FileSize"] as? NSNumber)?.longValue() ?: 0)
    }
    val links = (d["Items"] as? NSArray)?.array.orEmpty().filterIsInstance<NSString>().map { it.content }
    return Offer(transferId(d), d.text("SenderComputerName").ifBlank { "Mac" }, files, links)
}

/** Answers the Mac's AirDrop on one connection at a time. */
class Receiver(private val identity: Identity, private val deviceName: () -> String, private val model: String, private val inbox: Inbox) {
    private val accepted = ConcurrentHashMap<String, Offer>()

    fun serve(raw: Socket) = identity.wrap(raw, client = false).use { tls ->
        val input = tls.inputStream.buffered()
        val out = tls.outputStream.buffered()
        while (true) {
            val request = readHttp(input, out) ?: return
            when (request.start.split(' ').getOrNull(1)) {
                "/Discover" -> { request.bytes(MAX_PLIST); reply(out, 200, me()) }
                "/Ask" -> {
                    val offer = parseOffer(parse(request.bytes(MAX_PLIST)))
                    val yes = inbox.ask(offer)
                    if (yes && offer.files.isNotEmpty()) accepted[offer.id] = offer
                    reply(out, if (yes) 200 else 406, if (yes) me() else ByteArray(0))
                }
                "/Upload" -> {
                    val offer = accepted.remove(request.headers["transferid"].orEmpty())
                    if (offer == null) { reply(out, 403, ByteArray(0)); return }
                    upload(request, offer)
                    reply(out, 200, ByteArray(0))
                }
                else -> { reply(out, 404, ByteArray(0)); return }
            }
        }
    }

    private fun upload(request: HttpMessage, offer: Offer) {
        val delivery = inbox.begin(offer)
        try {
            val archive = if (request.headers["content-type"] == "application/x-dvzip") DvZipInput(request.body)
                else request.body.buffered().let { b ->
                    b.mark(2); val gzip = b.read() == 0x1f && b.read() == 0x8b; b.reset()
                    if (gzip) GZIPInputStream(b) else b
                }
            var got = 0L
            readCpio(archive) { path, size, data ->
                delivery.file(path, size).use { data.copyTo(it, 128 * 1024) }
                got += size
            }
            delivery.done(maxOf(0, (request.headers["totalbytes"]?.toLongOrNull() ?: got) - got))
        } catch (e: Exception) {
            delivery.failed(e)
            throw e
        }
    }

    private fun me(): ByteArray = BinaryPropertyListWriter.writeToArray(NSDictionary().apply {
        put("ReceiverComputerName", deviceName())
        put("ReceiverModelName", model)
        put("ReceiverMediaCapabilities", "{\"Version\":1}".toByteArray())
    })

    private fun reply(out: OutputStream, code: Int, body: ByteArray) {
        val text = mapOf(200 to "OK", 403 to "Forbidden", 404 to "Not Found", 406 to "Not Acceptable")[code]
        out.write("HTTP/1.1 $code $text\r\nContent-Type: application/octet-stream\r\nContent-Length: ${body.size}\r\n\r\n".toByteArray())
        out.write(body); out.flush()
    }
}

class OutFile(val name: String, val size: Long, val mime: String, val open: () -> InputStream)

private fun uti(mime: String) = when (mime) {
    "image/jpeg" -> "public.jpeg"; "image/png" -> "public.png"; "image/heic", "image/heif" -> "public.heic"
    "image/gif" -> "com.compuserve.gif"; "image/webp" -> "org.webmproject.webp"
    "video/mp4" -> "public.mpeg-4"; "video/quicktime" -> "com.apple.quicktime-movie"
    "audio/mpeg" -> "public.mp3"; "audio/mp4" -> "public.mpeg-4-audio"
    "application/pdf" -> "com.adobe.pdf"; "application/zip" -> "public.zip-archive"; "text/plain" -> "public.plain-text"
    else -> "public.data"
}

internal fun uniqueNames(files: List<OutFile>): List<String> {
    val used = HashSet<String>()
    return files.map { f ->
        val clean = safeName(f.name)
        generateSequence(1) { it + 1 }.map { i ->
            val dot = clean.lastIndexOf('.').takeIf { it > 0 } ?: clean.length
            if (i == 1) clean else clean.substring(0, dot) + " $i" + clean.substring(dot)
        }.first { used.add(it.lowercase()) }
    }
}

/** Offers files or one link to the Mac. Returns false if the Mac's user declined. */
fun sendToMac(
    raw: Socket, identity: Identity, deviceName: String, model: String,
    files: List<OutFile>, link: String?, onAccepted: () -> Unit, onProgress: (Long) -> Unit,
): Boolean = identity.wrap(raw, client = true).use { tls ->
    val input = tls.inputStream.buffered()
    val out = tls.outputStream.buffered(32 * 1024)
    val id = UUID.randomUUID().toString().uppercase()
    val names = uniqueNames(files)
    val ask = NSDictionary().apply {
        put("TransferID", NSDictionary().apply { put("id", id) })
        put("TransferType", NSDictionary().apply { put(if (link == null) "files" else "links", NSDictionary()) })
        put("SenderID", identity.fingerprint.take(6).joinToString("") { "%02x".format(it) })
        put("SenderComputerName", deviceName)
        put("SenderModelName", model)
        put("BundleID", "com.apple.finder")
        put("ConvertMediaFormats", false)
        put("Items", NSArray(*listOfNotNull(link).map { NSString(it) as NSObject }.toTypedArray()))
        put("Files", NSArray(*files.mapIndexed { i, f ->
            NSDictionary().apply {
                put("FileName", names[i]); put("FileType", uti(f.mime)); put("FileSize", f.size)
                put("FileBomPath", "./" + names[i]); put("FileIsDirectory", false); put("ShouldConvertMediaFormats", false)
            } as NSObject
        }.toTypedArray()))
    }
    val body = BinaryPropertyListWriter.writeToArray(ask)
    out.write(("POST /Ask HTTP/1.1\r\nHost: airdrop\r\nUser-Agent: AirDrop/1.0\r\nConnection: keep-alive\r\n" +
        "Content-Type: application/octet-stream\r\nContent-Length: ${body.size}\r\n\r\n").toByteArray())
    out.write(body); out.flush()
    val answer = readHttp(input) ?: throw IOException("The Mac closed the connection")
    answer.bytes(MAX_PLIST)
    when (val code = answer.start.split(' ').getOrNull(1)) {
        "200" -> Unit
        "401", "403", "406" -> return false
        else -> throw IOException("The Mac answered with code $code")
    }
    onAccepted()
    if (link != null) return true

    out.write(("POST /Upload HTTP/1.1\r\nHost: airdrop\r\nUser-Agent: AirDrop/1.0\r\nConnection: keep-alive\r\n" +
        "TransferID: $id\r\nTotalBytes: ${files.sumOf { it.size }}\r\n" +
        "Content-Type: application/x-dvzip\r\nTransfer-Encoding: chunked\r\n\r\n").toByteArray())
    val chunks = ChunkedOutput(out)
    val zip = DvZipOutput(chunks)
    val cpio = CpioWriter(zip)
    var sent = 0L
    cpio.dir(".")
    files.forEachIndexed { i, f ->
        f.open().use { data -> cpio.file("./" + names[i], f.size, data) { sent += it; onProgress(sent) } }
    }
    cpio.finish(); zip.close(); chunks.close()
    val result = readHttp(input) ?: throw IOException("The Mac closed the connection")
    if (result.start.split(' ').getOrNull(1) != "200") throw IOException("The Mac could not save the files")
    true
}
