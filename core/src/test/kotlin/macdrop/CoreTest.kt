package macdrop

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.HexFormat
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlin.test.*

class CoreTest {
    private fun read(bytes: ByteArray): Map<String, ByteArray> {
        val got = LinkedHashMap<String, ByteArray>()
        readCpio(ByteArrayInputStream(bytes)) { path, _, data -> got[path.joinToString("/")] = data.readBytes() }
        return got
    }

    /** The complete upload body macOS 26.5.1 sent for a file "hello.txt". */
    @Test fun readsARealMacUpload() {
        val real = HexFormat.of().parseHex(
            "0000002d789c3330370041646062606e6a0aa4cdcd4c1182462610dad0d4d8d0d00ca8c6d010228ea4518f0100538a0eca00" +
            "00003a789c3330370041043034343030333101b2cccd4c91c5a194a9b1a1a19981b1b9195893a1095c8191b19e7e466a4e4e" +
            "be5e4945090300ff6412aa0000001b789ccb48cdc9c957482bcacf5528c94855c84d4ce6020046dc06a500000025789c3330" +
            "370041043032c00e0cb18b1a237142821c3d7d5c8314151519461a0000a26610d3")
        val got = read(DvZipInput(ByteArrayInputStream(real)).readBytes())
        assertEquals("hello from the mac\n", String(got.getValue("hello.txt")))
        assertEquals(1, got.size)
    }

    @Test fun archiveRoundTrip() {
        val noise = Random(1).nextBytes(700_001)
        val out = ByteArrayOutputStream()
        val zip = DvZipOutput(out)
        CpioWriter(zip).apply {
            dir("."); file("./a ü😀.txt", 5, ByteArrayInputStream("hello".toByteArray())) {}
            file("./empty", 0, ByteArrayInputStream(ByteArray(0))) {}
            file("./dir/noise.bin", noise.size.toLong(), ByteArrayInputStream(noise)) {}; finish()
        }
        zip.close()
        val bytes = out.toByteArray()
        assertTrue(bytes.size < noise.size + 2000, "incompressible data must be stored raw")
        val got = read(DvZipInput(ByteArrayInputStream(bytes)).readBytes())
        assertEquals(listOf("a ü😀.txt", "empty", "dir/noise.bin"), got.keys.toList())
        assertContentEquals(noise, got["dir/noise.bin"])
    }

    @Test fun refusesUnsafePathsAndCutOffData() {
        for (bad in listOf("../x", "./a/../../x", "/", ".")) assertFailsWith<IOException>(bad) { safePath(bad) }
        assertEquals(listOf("etc", "passwd"), safePath("/etc/passwd"))
        assertEquals("evil_gpj.exe", safeName("evil\u202Egpj.exe"))
        val out = ByteArrayOutputStream()
        CpioWriter(out).file("./f", 100, ByteArrayInputStream(ByteArray(100))) {}
        assertFailsWith<IOException> { read(out.toByteArray().copyOf(120)) }
        assertFailsWith<IOException> { DvZipInput(ByteArrayInputStream(byteArrayOf(0x7f, 0, 0, 0))).read() }
    }

    @Test fun duplicateNamesStaySeparate() {
        fun f(n: String) = OutFile(n, 0, "") { ByteArrayInputStream(ByteArray(0)) }
        assertEquals(listOf("a.jpg", "A 2.jpg", "a 3.jpg"), uniqueNames(listOf(f("a.jpg"), f("A.jpg"), f("a.jpg"))))
    }

    private class Box(val yes: Boolean) : Inbox, Delivery {
        val files = HashMap<String, ByteArrayOutputStream>(); var missing = -1L; var offer: Offer? = null
        override fun ask(offer: Offer): Boolean { this.offer = offer; return yes }
        override fun begin(offer: Offer) = this
        override fun file(path: List<String>, size: Long): OutputStream = ByteArrayOutputStream().also { files[path.joinToString("/")] = it }
        override fun done(missing: Long) { this.missing = missing }
        override fun failed(error: Exception) = throw error
    }

    private fun transfer(box: Box, link: String? = null): Boolean = ServerSocket(0).use { server ->
        val id = Identity.create()
        val t = thread { runCatching { Receiver(id, { "Phone" }, "X", box).serve(server.accept()) } }
        val data = Random(2).nextBytes(300_000)
        val files = if (link != null) emptyList() else listOf(OutFile("foto.jpg", data.size.toLong(), "image/jpeg") { data.inputStream() })
        sendToMac(Socket("127.0.0.1", server.localPort), Identity.create(), "Me", "X", files, link, {}, {}).also {
            t.join(5000)
            if (it && link == null) assertContentEquals(data, box.files["foto.jpg"]!!.toByteArray())
        }
    }

    @Test fun senderAndReceiverUnderstandEachOther() {
        val box = Box(true)
        assertTrue(transfer(box)); assertEquals(0, box.missing); assertEquals("Me", box.offer!!.sender)
        assertFalse(transfer(Box(false)))
        val l = Box(true); assertTrue(transfer(l, "https://example.com/")); assertEquals(listOf("https://example.com/"), l.offer!!.links)
    }

    @Test fun pairingCode() {
        assertEquals("ABCDEFGHIJKLMNOPQRST", normalizeCode("abcde-fghij klmno-pqrst"))
        assertNull(normalizeCode("ABC"))
    }
}
