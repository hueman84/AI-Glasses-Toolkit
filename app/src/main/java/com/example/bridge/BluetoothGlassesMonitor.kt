package com.example.bridge

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class ConnectedAudioDevice(
    val name: String,
    val isRayBanMeta: Boolean,
    val supportsHfp: Boolean,
    val supportsA2dp: Boolean
)

data class GlassesConnectionState(
    val bluetoothSupported: Boolean = true,
    val bluetoothEnabled: Boolean = false,
    val hasBluetoothPermission: Boolean = false,
    val primaryDevice: ConnectedAudioDevice? = null,
    val allDevices: List<ConnectedAudioDevice> = emptyList(),
    val hfpConnected: Boolean = false,
    val a2dpConnected: Boolean = false,
    val scoConnected: Boolean = false
) {
    val isRayBanMetaConnected: Boolean
        get() = primaryDevice?.isRayBanMeta == true

    val isAnyAudioDeviceConnected: Boolean
        get() = primaryDevice != null
}

class BluetoothGlassesMonitor(private val context: Context) {

    private val bluetoothManager: BluetoothManager? =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val bluetoothAdapter: BluetoothAdapter? = bluetoothManager?.adapter
    private val audioManager: AudioManager =
        context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private var headsetProxy: BluetoothHeadset? = null
    private var a2dpProxy: BluetoothA2dp? = null
    private var isStarted = false

    private val _state = MutableStateFlow(
        GlassesConnectionState(
            hasBluetoothPermission = hasBluetoothConnectPermission(context)
        )
    )
    val state: StateFlow<GlassesConnectionState> = _state.asStateFlow()

    private val profileListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            when (profile) {
                BluetoothProfile.HEADSET -> headsetProxy = proxy as? BluetoothHeadset
                BluetoothProfile.A2DP -> a2dpProxy = proxy as? BluetoothA2dp
            }
            refresh()
        }

        override fun onServiceDisconnected(profile: Int) {
            when (profile) {
                BluetoothProfile.HEADSET -> headsetProxy = null
                BluetoothProfile.A2DP -> a2dpProxy = null
            }
            refresh()
        }
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            when (intent?.action) {
                BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED,
                BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED,
                BluetoothAdapter.ACTION_STATE_CHANGED,
                BluetoothDevice.ACTION_ACL_CONNECTED,
                BluetoothDevice.ACTION_ACL_DISCONNECTED -> refresh()

                AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED -> {
                    val scoState = intent.getIntExtra(
                        AudioManager.EXTRA_SCO_AUDIO_STATE,
                        AudioManager.SCO_AUDIO_STATE_DISCONNECTED
                    )
                    when (scoState) {
                        AudioManager.SCO_AUDIO_STATE_CONNECTED -> {
                            BridgeRuntimeState.setScoAudioState(ScoAudioState.ACTIVE)
                        }
                        AudioManager.SCO_AUDIO_STATE_CONNECTING -> {
                            BridgeRuntimeState.setScoAudioState(ScoAudioState.ROUTING)
                        }
                        else -> {
                            BridgeRuntimeState.setScoAudioState(ScoAudioState.IDLE)
                        }
                    }
                    refresh()
                }
            }
        }
    }

    fun start() {
        if (isStarted) {
            refresh()
            return
        }
        isStarted = true

        val filter = IntentFilter().apply {
            addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
            addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            addAction(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED)
        }
        ContextCompat.registerReceiver(
            context,
            receiver,
            filter,
            ContextCompat.RECEIVER_EXPORTED
        )

        attachProfileProxies()
        refresh()
    }

    fun stop() {
        if (!isStarted) return
        isStarted = false
        runCatching { context.unregisterReceiver(receiver) }
        headsetProxy?.let { bluetoothAdapter?.closeProfileProxy(BluetoothProfile.HEADSET, it) }
        a2dpProxy?.let { bluetoothAdapter?.closeProfileProxy(BluetoothProfile.A2DP, it) }
        headsetProxy = null
        a2dpProxy = null
    }

    private fun attachProfileProxies() {
        val adapter = bluetoothAdapter ?: return
        if (!hasBluetoothConnectPermission(context)) return
        runCatching {
            if (headsetProxy == null) {
                adapter.getProfileProxy(context, profileListener, BluetoothProfile.HEADSET)
            }
            if (a2dpProxy == null) {
                adapter.getProfileProxy(context, profileListener, BluetoothProfile.A2DP)
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun refresh() {
        val adapter = bluetoothAdapter
        if (adapter == null) {
            _state.value = GlassesConnectionState(bluetoothSupported = false)
            return
        }

        val hasPerm = hasBluetoothConnectPermission(context)
        if (hasPerm && (headsetProxy == null || a2dpProxy == null)) {
            attachProfileProxies()
        }

        val btEnabled = runCatching { adapter.isEnabled }.getOrDefault(false)
        val devicesByName = linkedMapOf<String, ConnectedAudioDevice>()

        if (hasPerm && btEnabled) {
            runCatching {
                headsetProxy?.connectedDevices.orEmpty().forEach { device ->
                    val name = device.name?.takeIf { it.isNotBlank() } ?: "Bluetooth Headset"
                    val existing = devicesByName[name]
                    devicesByName[name] = ConnectedAudioDevice(
                        name = name,
                        isRayBanMeta = isRayBanMetaDeviceName(name),
                        supportsHfp = true,
                        supportsA2dp = existing?.supportsA2dp == true
                    )
                }
            }
            runCatching {
                a2dpProxy?.connectedDevices.orEmpty().forEach { device ->
                    val name = device.name?.takeIf { it.isNotBlank() } ?: "Bluetooth Audio"
                    val existing = devicesByName[name]
                    devicesByName[name] = ConnectedAudioDevice(
                        name = name,
                        isRayBanMeta = isRayBanMetaDeviceName(name),
                        supportsHfp = existing?.supportsHfp == true,
                        supportsA2dp = true
                    )
                }
            }
        }

        // Cross-check active AudioManager Bluetooth output devices as well
        val audioOutputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        audioOutputs.forEach { info ->
            val isScoType = info.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    info.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
            val isA2dpType = info.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP

            if (isScoType || isA2dpType) {
                val productName = info.productName?.toString()?.takeIf { it.isNotBlank() }
                    ?: "Bluetooth Audio Device"
                val existing = devicesByName[productName]
                devicesByName[productName] = ConnectedAudioDevice(
                    name = productName,
                    isRayBanMeta = isRayBanMetaDeviceName(productName),
                    supportsHfp = existing?.supportsHfp == true || isScoType,
                    supportsA2dp = existing?.supportsA2dp == true || isA2dpType
                )
            }
        }

        val allDevices = devicesByName.values.sortedWith(
            compareByDescending<ConnectedAudioDevice> { it.isRayBanMeta }
                .thenByDescending { it.supportsHfp && it.supportsA2dp }
                .thenBy { it.name }
        )

        val scoActive = isScoAudioActive(audioManager)
        if (scoActive) {
            BridgeRuntimeState.setScoAudioState(ScoAudioState.ACTIVE)
        } else if (BridgeRuntimeState.scoAudioState.value == ScoAudioState.ACTIVE) {
            BridgeRuntimeState.setScoAudioState(ScoAudioState.IDLE)
        }

        _state.value = GlassesConnectionState(
            bluetoothSupported = true,
            bluetoothEnabled = btEnabled,
            hasBluetoothPermission = hasPerm,
            primaryDevice = allDevices.firstOrNull(),
            allDevices = allDevices,
            hfpConnected = allDevices.any { it.supportsHfp },
            a2dpConnected = allDevices.any { it.supportsA2dp },
            scoConnected = scoActive
        )
    }

    companion object {
        private val RAY_BAN_META_KEYWORDS = listOf(
            "ray-ban",
            "rayban",
            "rb meta",
            "burbank",
            "meta glasses",
            "meta stories",
            "wayfarer",
            "headliner",
            "skyler"
        )

        fun isRayBanMetaDeviceName(name: String?): Boolean {
            if (name.isNullOrBlank()) return false
            val lower = name.lowercase()
            return RAY_BAN_META_KEYWORDS.any { lower.contains(it) } ||
                (lower.contains("meta") && (lower.contains("audio") || lower.contains("rb")))
        }

        fun hasBluetoothConnectPermission(context: Context): Boolean {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.BLUETOOTH_CONNECT
                ) == PackageManager.PERMISSION_GRANTED
            } else {
                true
            }
        }

        @Suppress("DEPRECATION")
        fun isScoAudioActive(audioManager: AudioManager): Boolean {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val commDevice = audioManager.communicationDevice
                if (commDevice != null &&
                    (commDevice.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        commDevice.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
                ) {
                    return true
                }
            }
            return runCatching { audioManager.isBluetoothScoOn }.getOrDefault(false)
        }

        /**
         * Returns true for any active voice/call/assistant audio mode, including
         * MODE_IN_CALL (2), MODE_IN_COMMUNICATION (3), redirect modes (5/6),
         * and Android 14–16 Gemini Live voice mode (MODE_7).
         */
        fun isVoiceAudioMode(audioManager: AudioManager): Boolean {
            val mode = audioManager.mode
            return mode != AudioManager.MODE_NORMAL && mode != AudioManager.MODE_RINGTONE
        }
    }
}
