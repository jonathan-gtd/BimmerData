/*
 * BimmerData - Copyright (C) 2026 Jonathan GATARD - GPL-3.0-or-later, see LICENSE.
 */
package io.github.jonathangtd.bimmerdata.settings

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbManager
import androidx.core.content.ContextCompat
import io.github.jonathangtd.bimmerdata.api.android.ApiRuntime
import io.github.jonathangtd.bimmerdata.bluetooth.BluetoothAccess
import io.github.jonathangtd.bimmerdata.export.TelegrafRuntime
import io.github.jonathangtd.bimmerdata.live.LiveConnection
import io.github.jonathangtd.bimmerdata.live.LiveMode
import io.github.jonathangtd.bimmerdata.live.LiveRepository
import io.github.jonathangtd.bimmerdata.usb.UsbCable

/**
 * Process-wide services driven by the settings: the REST API server, the Telegraf export, the GPS
 * position and the USB auto-connect; plus the history of read values shown by the Graph tab.
 * Started once when the UI starts ([start] is idempotent).
 */
object AppServices {
    @Volatile private var started = false

    fun start(context: Context) {
        if (started) return
        synchronized(this) {
            if (started) return
            started = true
        }
        val app = context.applicationContext
        ApiRuntime.get(app).start()
        TelegrafRuntime.get(app).start()
        io.github.jonathangtd.bimmerdata.gps.GpsRuntime.get(app).start()
        // profile of the identified car, check of the profile's ECUs, at each connection
        io.github.jonathangtd.bimmerdata.profiles.ProfileRuntime.start(app)
        // history of every value read, for the Graph tab (no read of its own)
        io.github.jonathangtd.bimmerdata.graph.SharedHistory.start(LiveRepository.get(app).liveDataSource)
        // alert tones of the cards (rules with a bell), whatever page is shown
        io.github.jonathangtd.bimmerdata.alerts.AlertMonitor.start(app)
        AutoConnect.register(app)
        // folder the REST API imports ECU files from (adb push target)
        io.github.jonathangtd.bimmerdata.files.EcuImportFolder.prepare(app)
    }
}

/**
 * "Auto-connect when the cable is plugged in": connects over USB when an FTDI K+DCAN cable is
 * attached while a mode is open, and when a mode is opened if the cable is already there (never
 * on the home screen, which talks to nothing: back there, the app disconnects). When the cable's
 * attach intent opens the app, Android has already granted USB access; otherwise the usual USB
 * permission dialog appears once.
 */
internal object AutoConnect {
    /** A mode is open (not the home screen): the automatic connections may start. */
    @Volatile private var inMode = false

    fun register(app: Context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == UsbManager.ACTION_USB_DEVICE_ATTACHED && inMode) maybeConnect(app)
            }
        }
        // System broadcast: delivered to a not-exported receiver too.
        ContextCompat.registerReceiver(app, receiver, IntentFilter(UsbManager.ACTION_USB_DEVICE_ATTACHED), ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    /** A mode was opened from the home screen: cable already plugged in / Bluetooth adapter at start. */
    fun enterMode(app: Context) {
        inMode = true
        if (!maybeConnect(app)) maybeConnectBluetooth(app)
    }

    /** Back on the home screen: nothing talks to the car any more. */
    fun leaveMode(app: Context) {
        inMode = false
        val repo = LiveRepository.get(app)
        if (repo.connection.value != LiveConnection.Disconnected) repo.disconnect()
    }

    /**
     * "Connect to the adapter when the app starts" (Settings › Connection › Bluetooth adapter):
     * when a mode is opened, when nothing else connected and the permission is already granted.
     */
    private fun maybeConnectBluetooth(app: Context) {
        val bt = AppSettings.get(app).state.value.bluetooth
        if (!bt.connectOnStart || bt.address == null) return
        if (!BluetoothAccess.hasConnectPermission(app)) return
        val repo = LiveRepository.get(app)
        if (repo.connection.value != LiveConnection.Disconnected) return
        repo.connect(LiveMode.Bluetooth, automatic = true) // adapter not there: back to "Connect", no error
    }

    /** Returns true when it started a USB connection. */
    private fun maybeConnect(app: Context): Boolean {
        if (!AppSettings.get(app).state.value.autoConnectOnCable) return false
        val repo = LiveRepository.get(app)
        val c = repo.connection.value
        val usbBusy = (c is LiveConnection.Connected && c.mode == LiveMode.Usb) || (c is LiveConnection.Connecting && c.mode == LiveMode.Usb)
        if (usbBusy) return false
        if (UsbCable.findCable(UsbCable.usbManager(app)) == null) return false
        repo.connect(LiveMode.Usb)
        return true
    }
}
