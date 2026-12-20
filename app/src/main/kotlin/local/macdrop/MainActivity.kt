package local.macdrop

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.NotificationManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.EditText
import android.widget.TextView
import macdrop.normalizeCode

class MainActivity : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setContentView(R.layout.main)
        val code = findViewById<EditText>(R.id.code)
        fun pair() {
            val c = normalizeCode(code.text.toString())
            if (c == null) { code.error = getString(R.string.code_bad); return }
            Store.setCode(this, c); code.text.clear()
            LinkService.start(this)
            if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
            show()
        }
        findViewById<View>(R.id.pair).setOnClickListener { pair() }
        code.setOnEditorActionListener { _, _, _ -> pair(); true }
        findViewById<View>(R.id.unpair).setOnClickListener {
            AlertDialog.Builder(this).setMessage(R.string.unpair_question).setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.unpair) { _, _ -> LinkService.stop(this); Store.setCode(this, null); show() }.show()
        }
        findViewById<View>(R.id.notifications).setOnClickListener {
            startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
        }
        findViewById<View>(R.id.send).setOnClickListener {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE)
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true), 2)
        }
    }

    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        if (request != 2 || result != RESULT_OK || data == null) return
        startActivity(Intent(data).setClass(this, SendActivity::class.java).setAction(Intent.ACTION_SEND_MULTIPLE).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    }

    override fun onRequestPermissionsResult(request: Int, permissions: Array<out String>, results: IntArray) = show()

    override fun onStart() { super.onStart(); LinkService.onChange = ::show; LinkService.start(this); show() }
    override fun onStop() { LinkService.onChange = null; super.onStop() }
    override fun onResume() { super.onResume(); show() }

    private fun show() {
        val paired = Store.code(this) != null
        val mac = LinkService.macName
        findViewById<TextView>(R.id.status).text = when {
            !paired -> getString(R.string.status_unpaired)
            LinkService.portTaken -> getString(R.string.status_port)
            mac != null -> getString(R.string.status_connected, mac)
            else -> getString(R.string.status_searching)
        }
        findViewById<TextView>(R.id.hint).setText(when { !paired -> R.string.hint_unpaired; mac != null -> R.string.hint_connected; else -> R.string.hint_searching })
        fun visible(id: Int, on: Boolean) { findViewById<View>(id).visibility = if (on) View.VISIBLE else View.GONE }
        visible(R.id.pairing, !paired); visible(R.id.paired, paired)
        visible(R.id.notifications, paired && !getSystemService(NotificationManager::class.java).areNotificationsEnabled())
    }
}
