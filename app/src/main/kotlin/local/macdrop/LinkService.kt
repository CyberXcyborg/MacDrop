package local.macdrop

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.format.Formatter
import macdrop.Delivery
import macdrop.Identity
import macdrop.Inbox
import macdrop.LINK_PORT
import macdrop.Offer
import macdrop.PhoneLink
import macdrop.Receiver
import java.io.File
import java.io.IOException
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

/** Pairing code and certificate, readable only by this app. */
object Store {
    private fun prefs(c: Context) = c.getSharedPreferences("macdrop", Context.MODE_PRIVATE)
    fun code(c: Context): String? = prefs(c).getString("code", null)
    fun setCode(c: Context, code: String?) = prefs(c).edit().putString("code", code).apply()

    @Volatile private var identity: Identity? = null
    /** Slow the first time, because it creates the key. Do not call it on the main thread. */
    @Synchronized fun identity(c: Context): Identity = identity ?: run {
        val key = File(c.filesDir, "key"); val cert = File(c.filesDir, "cert")
        if (!cert.exists()) Identity.create().let { key.writeBytes(it.privateKey); cert.writeBytes(it.certificate) }
        Identity(key.readBytes(), cert.readBytes()).also { identity = it }
    }

    fun deviceName(c: Context): String = Settings.Global.getString(c.contentResolver, Settings.Global.DEVICE_NAME) ?: Build.MODEL
}

/** Keeps the phone reachable for the Mac's relay and handles what arrives. */
class LinkService : Service(), Inbox {
    private val notifications by lazy { getSystemService(NotificationManager::class.java) }
    private val nsd by lazy { getSystemService(NsdManager::class.java) }
    private val questions = ConcurrentHashMap<Int, CompletableFuture<Boolean>>()
    @Volatile private var stopped = false
    private var nsdListener: NsdManager.RegistrationListener? = null

    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        service = this
        notifications.createNotificationChannel(NotificationChannel(LINK, getString(R.string.channel_link), NotificationManager.IMPORTANCE_MIN))
        notifications.createNotificationChannel(NotificationChannel(INCOMING, getString(R.string.channel_incoming), NotificationManager.IMPORTANCE_HIGH))
        startForeground(LINK_ID, linkNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        val code = Store.code(this) ?: return stopSelf()
        Thread {
            val receiver = Receiver(Store.identity(this), { Store.deviceName(this) }, Build.MODEL, this)
            val l = PhoneLink(Store.identity(this), code, receiver) { name -> setState(name, false) }
            try { l.start() } catch (_: IOException) { setState(null, true); return@Thread }
            synchronized(this) { if (stopped) l.stop() else link = l }
        }.start()
        val info = NsdServiceInfo().apply { serviceName = Store.deviceName(this@LinkService); serviceType = "_macdrop._tcp"; port = LINK_PORT }
        nsdListener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(i: NsdServiceInfo) = Unit
            override fun onServiceUnregistered(i: NsdServiceInfo) = Unit
            override fun onRegistrationFailed(i: NsdServiceInfo, error: Int) = Unit // the relay also tries the last address
            override fun onUnregistrationFailed(i: NsdServiceInfo, error: Int) = Unit
        }.also { nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, it) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        intent?.let { questions[it.getIntExtra("id", 0)]?.complete(it.action == ACCEPT) }
        return START_STICKY
    }

    override fun onDestroy() {
        val l = synchronized(this) { stopped = true; link.also { link = null } }
        Thread { l?.stop() }.start() // closing TLS connections writes to the network
        service = null
        nsdListener?.let { runCatching { nsd.unregisterService(it) } }
        questions.values.forEach { it.complete(false) }
        setState(null, false)
        super.onDestroy()
    }

    private fun setState(name: String?, portBusy: Boolean) {
        if (stopped && name != null) return
        macName = name; portTaken = portBusy
        if (!stopped) notifications.notify(LINK_ID, linkNotification())
        main.post { onChange?.invoke() }
    }

    private fun linkNotification(): Notification = Notification.Builder(this, LINK).setSmallIcon(R.drawable.ic_drop)
        .setContentTitle(macName?.let { getString(R.string.status_connected, it) } ?: getString(R.string.status_searching))
        .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
        .setOngoing(true).build()

    private fun incoming() = Notification.Builder(this, INCOMING).setSmallIcon(R.drawable.ic_drop).setColor(getColor(R.color.blue))

    // Inbox: called from connection threads

    override fun ask(offer: Offer): Boolean {
        val link = offer.links.firstOrNull()?.let(Uri::parse)
        if (link != null && link.scheme?.lowercase() !in setOf("http", "https")) return false
        val id = nextId.incrementAndGet()
        val answer = CompletableFuture<Boolean>().also { questions[id] = it }
        fun button(action: String) = PendingIntent.getService(this, id, Intent(this, LinkService::class.java).setAction(action).putExtra("id", id),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_CANCEL_CURRENT)
        val what = offer.links.firstOrNull() ?: offer.files.take(5).joinToString("\n") {
            if (it.size > 0) "${it.name} (${Formatter.formatShortFileSize(this, it.size)})" else it.name
        } + if (offer.files.size > 5) "\n+ ${offer.files.size - 5}" else ""
        val title = getString(R.string.ask_title, offer.sender)
        val window = Intent(this, AskActivity::class.java).putExtra("id", id).putExtra("title", title).putExtra("what", what)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val show = PendingIntent.getActivity(this, id, window, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_CANCEL_CURRENT)
        try {
            if (onChange != null) main.post { startActivity(window) } // MainActivity is on screen
            notifications.notify(id, incoming().setContentTitle(title).setContentText(what).setCategory(Notification.CATEGORY_CALL)
                .setContentIntent(show).setFullScreenIntent(show, true)
                .setStyle(Notification.BigTextStyle().bigText(what)).setOngoing(true).setTimeoutAfter(ASK_SECONDS * 1000)
                .addAction(Notification.Action.Builder(null, getString(R.string.decline), button(DECLINE)).build())
                .addAction(Notification.Action.Builder(null, getString(R.string.accept), button(ACCEPT)).build()).build())
            val yes = try { answer.get(ASK_SECONDS, TimeUnit.SECONDS) } catch (_: TimeoutException) { false }
            if (yes && link != null) {
                val open = PendingIntent.getActivity(this, id, Intent(Intent.ACTION_VIEW, link), PendingIntent.FLAG_IMMUTABLE)
                notifications.notify(nextId.incrementAndGet(), incoming().setContentTitle(link.toString())
                    .setContentText(getString(R.string.link_received)).setContentIntent(open).setAutoCancel(true).build())
            }
            return yes
        } finally { questions.remove(id); notifications.cancel(id); main.post { onAnswered?.invoke(id) } }
    }

    override fun begin(offer: Offer): Delivery = Download(offer)

    private inner class Download(private val offer: Offer) : Delivery {
        private val id = nextId.incrementAndGet()
        private val saver = Saver(this@LinkService)
        private val total = offer.files.sumOf { it.size }
        private var got = 0L
        private var shown = 0L
        private val awake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "macdrop:receive")
            .apply { acquire(60 * 60 * 1000L) }

        override fun file(path: List<String>, size: Long) = saver.create(path) { n ->
            got += n
            val now = System.currentTimeMillis()
            if (now - shown > 500) {
                shown = now
                notifications.notify(id, incoming().setContentTitle(getString(R.string.receiving, offer.sender)).setOnlyAlertOnce(true).setOngoing(true)
                    .setProgress(1000, if (total > 0) (got * 1000 / total).coerceAtMost(1000).toInt() else 0, total == 0L).build())
            }
        }

        override fun done(missing: Long) {
            val files = saver.publish()
            val text = if (missing > 0) getString(R.string.received_missing, Formatter.formatShortFileSize(this@LinkService, missing)) else getString(R.string.received_where)
            val open = if (files.size == 1) Intent(Intent.ACTION_VIEW).setDataAndType(files[0].uri, files[0].mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                else Intent(android.app.DownloadManager.ACTION_VIEW_DOWNLOADS)
            finish(if (files.size == 1) getString(R.string.received_one, files[0].name) else getString(R.string.received_many, files.size), text, open)
        }

        override fun failed(error: Exception) { saver.discard(); finish(getString(R.string.receive_failed), error.message.orEmpty(), null) }

        private fun finish(title: String, text: String, open: Intent?) {
            if (awake.isHeld) awake.release()
            val b = incoming().setContentTitle(title).setContentText(text).setStyle(Notification.BigTextStyle().bigText(text)).setAutoCancel(true)
            if (open != null) b.setContentIntent(PendingIntent.getActivity(this@LinkService, id, open, PendingIntent.FLAG_IMMUTABLE))
            notifications.notify(id, b.build())
        }
    }

    companion object {
        private const val LINK = "link"
        private const val INCOMING = "incoming"
        private const val LINK_ID = 1
        private const val ACCEPT = "accept"
        private const val DECLINE = "decline"
        private const val ASK_SECONDS = 60L
        private val nextId = AtomicInteger(100)
        private val main = Handler(Looper.getMainLooper())

        @Volatile private var service: LinkService? = null
        @Volatile private var link: PhoneLink? = null
        @Volatile var macName: String? = null; private set
        @Volatile var portTaken = false; private set
        /** Called on the main thread. */
        var onChange: (() -> Unit)? = null

        /** Tells the question window that its question is settled. */
        var onAnswered: ((Int) -> Unit)? = null

        fun answer(c: Context, id: Int, yes: Boolean) {
            c.startService(Intent(c, LinkService::class.java).setAction(if (yes) ACCEPT else DECLINE).putExtra("id", id))
        }
        fun isOpen(id: Int) = service?.questions?.containsKey(id) == true

        fun start(c: Context) { if (Store.code(c) != null) c.startForegroundService(Intent(c, LinkService::class.java)) }
        fun stop(c: Context) { c.stopService(Intent(c, LinkService::class.java)) }
        fun connectToMac(): Socket = (link ?: throw IOException("Your Mac is not connected")).connectToMac()
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) LinkService.start(c)
    }
}
