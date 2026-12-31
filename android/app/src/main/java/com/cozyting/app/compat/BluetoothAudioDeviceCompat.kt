package com.cozyting.app.compat

import android.media.AudioDeviceInfo
import android.os.Build
import androidx.annotation.RequiresApi

/**
 * 蓝牙媒体输出设备过滤与初始存量隔离封装层（零蓝牙权限，仅依赖 `AudioManager.registerAudioDeviceCallback`）。
 *
 * 将 API 31+ (`TYPE_BLE_HEADSET` / `TYPE_BLE_SPEAKER`) 常量隔离在 `compat/` 内部，
 * 满足 `minSdk = 29` 且 `NewApi` / `InlinedApi` 门禁零告警。
 */
object BluetoothAudioDeviceCompat {

    data class AudioDeviceSnapshot(
        val id: Int,
        val type: Int,
        val isSink: Boolean,
    )

    fun fromAudioDeviceInfo(info: AudioDeviceInfo): AudioDeviceSnapshot =
        AudioDeviceSnapshot(
            id = info.id,
            type = info.type,
            isSink = info.isSink,
        )

    /**
     * 严格判定是否为目标蓝牙媒体输出设备类型：
     * - 仅允许：`TYPE_BLUETOOTH_A2DP`、`TYPE_HEARING_AID`（API 28+）、API 31+ `TYPE_BLE_HEADSET` / `TYPE_BLE_SPEAKER`；
     * - 明确排除：`TYPE_BLUETOOTH_SCO`（通话通道/智能手表）以及有线/USB 耳机与内置扬声器。
     */
    fun isBluetoothMediaOutputType(
        deviceType: Int,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): Boolean {
        if (deviceType == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
            deviceType == AudioDeviceInfo.TYPE_HEARING_AID
        ) {
            return true
        }
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            sdkInt >= Build.VERSION_CODES.S &&
            Api31.isBleMediaOutputType(deviceType)
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private object Api31 {
        fun isBleMediaOutputType(deviceType: Int): Boolean =
            deviceType == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                deviceType == AudioDeviceInfo.TYPE_BLE_SPEAKER
    }

    /**
     * 投送期间新接入蓝牙媒体输出设备的状态跟踪器（线程安全、纯逻辑可单测）：
     * - 忽略起投前已连接的存量设备以及 `registerAudioDeviceCallback` 首次注册时的全量存量回调；
     * - 设备断开（`onDevicesRemoved`）后从已知集合移除，允许后续重新佩戴连接时再次触发；
     * - 仅在 `isCasting == true && toggleEnabled == true` 且观测到**新接入**的蓝牙媒体输出 Sink 时返回触发设备。
     */
    class AutoSwitchTracker(
        private val sdkInt: Int = Build.VERSION.SDK_INT,
    ) {
        private val knownEligibleDeviceIds = LinkedHashSet<Int>()
        private var baselineInitialized = false

        @Synchronized
        fun reset() {
            knownEligibleDeviceIds.clear()
            baselineInitialized = false
        }

        @Synchronized
        fun seedInitialDevices(devices: Collection<AudioDeviceSnapshot>) {
            knownEligibleDeviceIds.clear()
            for (device in devices) {
                if (isEligibleBluetoothMediaOutput(device)) {
                    knownEligibleDeviceIds.add(device.id)
                }
            }
            baselineInitialized = true
        }

        fun isEligibleBluetoothMediaOutput(device: AudioDeviceSnapshot): Boolean =
            device.isSink && isBluetoothMediaOutputType(device.type, sdkInt)

        @Synchronized
        fun onDevicesAdded(
            devices: Collection<AudioDeviceSnapshot>,
            isCasting: Boolean,
            toggleEnabled: Boolean,
        ): AudioDeviceSnapshot? {
            val eligible = devices.filter { isEligibleBluetoothMediaOutput(it) }
            if (!baselineInitialized) {
                for (device in eligible) {
                    knownEligibleDeviceIds.add(device.id)
                }
                baselineInitialized = true
                return null
            }
            var newlyConnected: AudioDeviceSnapshot? = null
            for (device in eligible) {
                val added = knownEligibleDeviceIds.add(device.id)
                if (added && newlyConnected == null) {
                    newlyConnected = device
                }
            }
            return if (isCasting && toggleEnabled) newlyConnected else null
        }

        @Synchronized
        fun onDevicesRemoved(devices: Collection<AudioDeviceSnapshot>) {
            for (device in devices) {
                knownEligibleDeviceIds.remove(device.id)
            }
        }
    }
}
