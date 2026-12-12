package ru.govorun.intercom

import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioDeviceInfo.*
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Handler

// Keep the system's selected accessory when more than one is connected.
private val accessories = listOf(TYPE_WIRED_HEADSET, TYPE_WIRED_HEADPHONES, TYPE_USB_HEADSET,
    TYPE_USB_DEVICE, TYPE_USB_ACCESSORY, TYPE_BLE_HEADSET, TYPE_BLUETOOTH_SCO, TYPE_HEARING_AID,
    TYPE_BLUETOOTH_A2DP, TYPE_BLE_SPEAKER)
internal fun preferredOutputType(available: List<Int>, current: Int?): Int? {
    if (current != null && current in accessories && current in available) return current
    return accessories.firstOrNull { it in available } ?: TYPE_BUILTIN_SPEAKER.takeIf { it in available }
}

@Suppress("DEPRECATION")
internal class IntercomAudioRoute(
    private val manager: AudioManager, private val handler: Handler,
    private val headsetRemoved: () -> Unit, private val updateTrack: () -> Unit,
) {
    private var enabled = false
    private var selectedCommunication = false
    private var startedSco = false
    private var previousSpeaker = false
    @Volatile private var sink: AudioDeviceInfo? = null
    private val changes = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(devices: Array<out AudioDeviceInfo>) = refresh()
        override fun onAudioDevicesRemoved(devices: Array<out AudioDeviceInfo>) {
            val selected = sink
            if (selected != null && selected.type in accessories && devices.any { it.id == selected.id }) headsetRemoved()
            refresh()
        }
    }

    fun start() {
        enabled = true
        if (Build.VERSION.SDK_INT < 31) previousSpeaker = manager.isSpeakerphoneOn
        manager.registerAudioDeviceCallback(changes, handler)
        refresh()
    }

    private fun pick(devices: List<AudioDeviceInfo>, current: AudioDeviceInfo?): AudioDeviceInfo? {
        val type = preferredOutputType(devices.map { it.type }, current?.type)
        return devices.firstOrNull { it.id == current?.id && it.type == type } ?: devices.firstOrNull { it.type == type }
    }

    private fun refresh() {
        if (!enabled) return
        val outputs = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList()
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                val current = manager.communicationDevice
                val communication = pick(manager.availableCommunicationDevices, current)
                val media = pick(outputs, current)
                // A playback-only Bluetooth headset may not appear among communication devices.
                val mediaOnly = media?.type in accessories && communication?.type !in accessories
                sink = if (mediaOnly) media else communication ?: media
                if (mediaOnly && selectedCommunication) {
                    manager.clearCommunicationDevice()
                    selectedCommunication = false
                } else if (!mediaOnly && communication != null && communication.id != current?.id) {
                    if (manager.setCommunicationDevice(communication)) selectedCommunication = true
                }
            } else {
                val target = pick(outputs, sink)
                sink = target
                val useSco = target?.type == TYPE_BLUETOOTH_SCO
                if (!useSco) releaseSco()
                manager.isSpeakerphoneOn = target?.type !in accessories
                if (useSco && !startedSco && !manager.isBluetoothScoOn && manager.isBluetoothScoAvailableOffCall) {
                    manager.startBluetoothSco()
                    manager.isBluetoothScoOn = true
                    startedSco = true
                }
            }
        } catch (error: RuntimeException) {
            sink = pick(outputs, sink)
            Diagnostics.event("audio.route.select", error)
        }
        updateTrack()
    }

    fun applyTo(track: AudioTrack?) {
        val target = sink
        if (track == null) return
        try {
            if (track.preferredDevice?.id != target?.id) track.setPreferredDevice(target)
        } catch (error: RuntimeException) {
            Diagnostics.event("audio.route.track", error)
        }
    }

    private fun releaseSco() {
        if (startedSco) {
            manager.stopBluetoothSco()
            manager.isBluetoothScoOn = false
            startedSco = false
        }
    }

    fun stop() {
        if (!enabled) return
        enabled = false
        manager.unregisterAudioDeviceCallback(changes)
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                if (selectedCommunication) manager.clearCommunicationDevice()
            } else {
                releaseSco()
                manager.isSpeakerphoneOn = previousSpeaker
            }
        } catch (error: RuntimeException) {
            Diagnostics.event("audio.route.release", error)
        } finally {
            selectedCommunication = false
            startedSco = false
            sink = null
        }
    }
}
