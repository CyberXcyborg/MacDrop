package macdrop

import java.io.File
import java.io.OutputStream

/** The phone's code on a computer, for testing against the real relay and the real AirDrop. */
fun main(args: Array<String>) {
    val outDir = File(System.getProperty("java.io.tmpdir"), "devphone").apply { mkdirs() }
    val id = Identity.create()
    val inbox = object : Inbox {
        override fun ask(offer: Offer): Boolean {
            println("ASK from ${offer.sender}: files=${offer.files.map { it.name to it.size }} links=${offer.links}")
            return offer.files.none { it.name.contains("decline") }
        }
        override fun begin(offer: Offer) = object : Delivery {
            override fun file(path: List<String>, size: Long): OutputStream {
                println("FILE $path $size")
                return File(outDir, path.joinToString("/")).apply { parentFile.mkdirs() }.outputStream()
            }
            override fun done(missing: Long) = println("DONE missing=$missing in $outDir")
            override fun failed(error: Exception) = println("FAILED $error")
        }
    }
    lateinit var link: PhoneLink
    link = PhoneLink(id, normalizeCode(args[0])!!, Receiver(id, { "Dev Phone" }, "SM-S908B", inbox)) { mac ->
        println("STATUS $mac")
        if (mac != null && args.size > 1) Thread {
            try {
                val files = if (args[1].startsWith("http")) emptyList() else args.drop(1).map { p -> File(p).let { OutFile(it.name, it.length(), "application/octet-stream") { it.inputStream() } } }
                val ok = sendToMac(link.connectToMac(), id, "Dev Phone", "SM-S908B", files, args[1].takeIf { it.startsWith("http") }, { println("ACCEPTED") }, {})
                println("SENT $ok")
            } catch (e: Exception) { println("SEND FAILED $e") }
        }.start()
    }
    link.start()
    println("READY")
    Thread.currentThread().join()
}
