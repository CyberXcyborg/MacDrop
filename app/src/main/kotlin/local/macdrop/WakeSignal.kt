package local.macdrop

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import java.io.Closeable
import java.io.IOException

/**
 * The Bluetooth signal that AirDrop senders broadcast. macOS starts its receiver only after hearing it.
 * The fields for the sender's phone number and email hashes stay zero: "Everyone" mode does not need them.
 */
class WakeSignal(c: Context) : Closeable {
    private val callback = object : AdvertiseCallback() {}
    private val advertiser = c.getSystemService(BluetoothManager::class.java)?.adapter?.takeIf { it.isEnabled }?.bluetoothLeAdvertiser
        ?: throw IOException(c.getString(R.string.bluetooth_off))

    init {
        if (!allowed(c)) throw IOException(c.getString(R.string.bluetooth_denied))
        start()
    }

    @SuppressLint("MissingPermission") // checked in init
    private fun start() {
        val settings = AdvertiseSettings.Builder().setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH).setConnectable(true).build()
        val airDrop = ByteArray(20).also { it[0] = 0x05; it[1] = 18; it[10] = 1 } // type, length, version
        advertiser.startAdvertising(settings, AdvertiseData.Builder().addManufacturerData(APPLE, airDrop).build(), callback)
    }

    @SuppressLint("MissingPermission")
    override fun close() { runCatching { advertiser.stopAdvertising(callback) } }

    companion object {
        private const val APPLE = 0x004C
        fun allowed(c: Context) = Build.VERSION.SDK_INT < 31 ||
            c.checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED
    }
}
