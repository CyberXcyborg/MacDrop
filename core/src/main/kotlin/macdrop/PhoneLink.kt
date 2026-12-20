package macdrop

import java.io.DataInputStream
import java.io.IOException
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread

const val LINK_PORT = 47771

/** Letters and digits of the pairing code; spaces, dashes and case do not matter. Null if it is not a full code. */
fun normalizeCode(code: String): String? =
    code.uppercase().filter { it in 'A'..'Z' || it in '2'..'7' }.takeIf { it.length == 20 }

/**
 * The phone's side of the link to the relay on the Mac. The relay always dials in, so the Mac opens no port
 * to the network. Every connection starts with a one-byte purpose and a mutual proof that both sides know
 * the pairing code. The proof covers the phone's certificate, so nobody can sit in between.
 *   C = control lines, M = the Mac's AirDrop is calling, D = answer to our OPEN request
 */
class PhoneLink(
    private val identity: Identity, code: String, private val receiver: Receiver,
    private val onStatus: (macName: String?) -> Unit,
) {
    private val key = SecretKeySpec(code.toByteArray(), "HmacSHA256")
    private val waiting = ConcurrentHashMap<Int, CompletableFuture<Socket>>()
    private val ids = AtomicInteger()
    private val slots = Semaphore(32)
    private val open = ConcurrentHashMap.newKeySet<Socket>()
    @Volatile private var control: SSLSocket? = null
    @Volatile private var server: SSLServerSocket? = null

    fun start(port: Int = LINK_PORT) {
        val s = identity.context.serverSocketFactory.createServerSocket(port) as SSLServerSocket
        server = s
        thread(name = "link", isDaemon = true) {
            while (!s.isClosed) {
                val c = try { s.accept() as SSLSocket } catch (e: IOException) { if (s.isClosed) break else { Thread.sleep(200); continue } }
                if (!slots.tryAcquire()) { c.close(); continue }
                open += c
                thread(isDaemon = true) {
                    var keep = false
                    try { keep = handle(c) } catch (_: Exception) { } finally {
                        slots.release()
                        if (!keep) { open -= c; runCatching { c.close() } }
                    }
                }
            }
        }
    }

    fun stop() {
        runCatching { server?.close() }
        open.forEach { runCatching { it.close() } }
        open.clear()
    }

    /** Asks the relay for a connection to the Mac's own AirDrop. */
    fun connectToMac(): Socket {
        val c = control ?: throw IOException("Your Mac is not connected")
        val id = ids.incrementAndGet()
        val answer = CompletableFuture<Socket>().also { waiting[id] = it }
        try {
            send(c, "OPEN $id")
            return answer.get(30, TimeUnit.SECONDS)
        } catch (e: ExecutionException) { throw e.cause ?: e
        } catch (e: TimeoutException) { throw IOException("Your Mac did not answer")
        } finally { waiting.remove(id) }
    }

    private fun send(c: SSLSocket, line: String) = synchronized(c) { c.outputStream.write("$line\n".toByteArray()); c.outputStream.flush() }

    private fun proof(side: Char, role: Byte, nonces: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run {
        init(key); update(side.code.toByte()); update(role); update(nonces); doFinal(identity.fingerprint)
    }

    /** Returns true if the connection was handed to somebody else. */
    private fun handle(c: SSLSocket): Boolean {
        c.soTimeout = 8000; c.tcpNoDelay = true
        val input = DataInputStream(c.inputStream)
        val hello = ByteArray(21).also(input::readFully)
        if (String(hello, 0, 4, Charsets.ISO_8859_1) != "MDR1") return false
        val role = hello[4]
        val mine = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val nonces = hello.copyOfRange(5, 21) + mine
        c.outputStream.write(mine + proof('P', role, nonces)); c.outputStream.flush()
        val theirs = ByteArray(32).also(input::readFully)
        if (!MessageDigest.isEqual(theirs, proof('R', role, nonces))) return false
        when (role.toInt().toChar()) {
            'C' -> control(c)
            'M' -> { c.soTimeout = 120_000; receiver.serve(c) }
            'D' -> {
                val id = input.readInt()
                c.soTimeout = 180_000 // the Mac's user needs time to accept
                return waiting.remove(id)?.complete(c) ?: false
            }
        }
        return false
    }

    private fun control(c: SSLSocket) {
        c.soTimeout = 45_000 // the relay pings every 15 seconds
        control?.let { runCatching { it.close() } }
        control = c
        try {
            while (true) {
                val line = readLine(c.inputStream) ?: return
                val rest = line.substringAfter(' ', "")
                when (line.substringBefore(' ')) {
                    "PING" -> send(c, "PONG")
                    "MAC" -> onStatus(rest)
                    "FAIL" -> waiting.remove(rest.substringBefore(' ').toIntOrNull() ?: -1)
                        ?.completeExceptionally(IOException(rest.substringAfter(' ')))
                }
            }
        } finally { if (control === c) { control = null; onStatus(null) } }
    }
}
