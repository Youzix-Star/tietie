package io.github.youzixstar.tietie.mutualshare

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattConnectionSettings
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import androidx.annotation.RequiresApi
import java.util.TreeMap
import java.util.UUID
import java.util.concurrent.Executor

/**
 * Receiver-side BLE peripheral: advertises the MTA vendor service-data
 * frames (main capability frame + 27-byte name frame) and hosts the GATT
 * service 0x9955 with CHAR_STATUS (read) and CHAR_P2P (write).
 */
internal class MtaBleReceiver(
    private val context: Context,
    private val deviceId: String,
    private val deviceName: String,
    private val onP2p: (MtaP2pInfo) -> Unit,
    private val onError: (String) -> Unit,
    private val log: (String) -> Unit = {},
) {
    private val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val adapter: BluetoothAdapter? get() = bluetoothManager?.adapter
    private val mainHandler = Handler(Looper.getMainLooper())

    private var gattServer: BluetoothGattServer? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var statusChar: BluetoothGattCharacteristic? = null
    private var p2pChar: BluetoothGattCharacteristic? = null
    private val pendingWrites = HashMap<String, TreeMap<Int, ByteArray>>()
    private val keyPair = MtaCrypto.generateP256KeyPair()
    private val deviceInfoBytes: ByteArray = MtaDeviceInfo(
        state = 0,
        mac = localMac(),
        key = MtaCrypto.publicKeyBase64(keyPair.public),
    ).toJson().toByteArray(Charsets.UTF_8)
    @Volatile
    private var started = false
    private var fallbackAdvertised = false

    @SuppressLint("MissingPermission", "HardwareIds")
    private fun localMac(): String {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                context.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED
            ) {
                "00:00:00:00:00:00"
            } else {
                adapter?.address ?: "00:00:00:00:00:00"
            }
        } catch (_: Exception) {
            "00:00:00:00:00:00"
        }
    }

    @SuppressLint("MissingPermission")
    fun start() {
        if (started) return
        try {
            val btAdapter = adapter
            if (btAdapter == null) {
                onError("这台设备不支持蓝牙")
                return
            }
            if (!btAdapter.isEnabled) {
                onError("请先打开蓝牙")
                return
            }
            val adv = btAdapter.bluetoothLeAdvertiser
            if (adv == null) {
                onError("蓝牙不支持 BLE 广播")
                return
            }
            advertiser = adv

            val server = bluetoothManager?.openGattServer(context, gattCallback)
            if (server == null) {
                onError("无法创建蓝牙服务")
                return
            }
            gattServer = server
            val service = BluetoothGattService(
                UUID.fromString(Mta.GATT_SERVICE_UUID),
                BluetoothGattService.SERVICE_TYPE_PRIMARY,
            )
            val status = BluetoothGattCharacteristic(
                UUID.fromString(Mta.CHAR_STATUS_UUID),
                BluetoothGattCharacteristic.PROPERTY_READ,
                BluetoothGattCharacteristic.PERMISSION_READ,
            )
            val p2p = BluetoothGattCharacteristic(
                UUID.fromString(Mta.CHAR_P2P_UUID),
                BluetoothGattCharacteristic.PROPERTY_WRITE or
                    BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                BluetoothGattCharacteristic.PERMISSION_WRITE,
            )
            service.addCharacteristic(status)
            service.addCharacteristic(p2p)
            statusChar = status
            p2pChar = p2p
            server.addService(service)
            started = true
            startAdvertising()
        } catch (e: SecurityException) {
            onError("缺少蓝牙权限")
        } catch (e: Exception) {
            log("BLE 启动失败: ${e.message}")
            onError("蓝牙启动失败：${e.message ?: "未知错误"}")
        }
    }

    @SuppressLint("MissingPermission")
    private fun startAdvertising() {
        val adv = advertiser ?: return
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .setTimeout(0)
            .build()
        try {
            adv.startAdvertising(settings, buildAdvertiseData(withServiceUuid = true), buildScanResponse(), advertiseCallback)
        } catch (e: SecurityException) {
            onError("缺少蓝牙广播权限")
        } catch (e: Exception) {
            log("开始广播失败: ${e.message}")
            onError("蓝牙广播失败")
        }
    }

    private fun buildAdvertiseData(withServiceUuid: Boolean): AdvertiseData {
        val builder = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addServiceData(
                ParcelUuid(UUID.fromString(Mta.serviceDataUuid(Mta.DEFAULT_FLAGS, Mta.DEFAULT_BRAND))),
                Mta.deviceIdPrefix(deviceId),
            )
        if (withServiceUuid) {
            builder.addServiceUuid(ParcelUuid(UUID.fromString(Mta.ADV_SERVICE_UUID)))
        }
        return builder.build()
    }

    private fun buildScanResponse(): AdvertiseData =
        AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addServiceData(
                ParcelUuid(UUID.fromString(Mta.NAME_FRAME_UUID)),
                Mta.buildNameFrame(deviceId, deviceName),
            )
            .build()

    @SuppressLint("MissingPermission")
    private fun stopAdvertisingInternal() {
        try {
            advertiser?.stopAdvertising(advertiseCallback)
        } catch (_: Exception) {
        }
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
            log("BLE 广播已启动 name=$deviceName id=$deviceId")
            synchronized(this@MtaBleReceiver) { started = true }
        }

        override fun onStartFailure(errorCode: Int) {
            log("BLE 广播失败 code=$errorCode")
            if (errorCode == ADVERTISE_FAILED_DATA_TOO_LARGE && !fallbackAdvertised) {
                // 31-byte legacy limit: retry without the 128-bit filter UUID so
                // third-party NekoShare devices can still discover us by service data.
                fallbackAdvertised = true
                stopAdvertisingInternal()
                val adv = advertiser ?: return
                try {
                    adv.startAdvertising(
                        AdvertiseSettings.Builder()
                            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                            .setConnectable(true)
                            .setTimeout(0)
                            .build(),
                        buildAdvertiseData(withServiceUuid = false),
                        buildScanResponse(),
                        this,
                    )
                } catch (e: Exception) {
                    log("降级广播失败: ${e.message}")
                }
                return
            }
            onError("蓝牙广播失败（$errorCode），可能被系统占用")
        }
    }

    @SuppressLint("MissingPermission")
    private val gattCallback = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, service: BluetoothGattService?) {
            log("GATT 服务已添加 status=$status uuid=${service?.uuid}")
        }

        override fun onCharacteristicReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            characteristic: BluetoothGattCharacteristic,
        ) {
            val server = gattServer ?: return
            if (characteristic.uuid == statusChar?.uuid) {
                val data = deviceInfoBytes
                if (offset >= data.size) {
                    server.sendResponse(device, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, null)
                } else {
                    val slice = data.copyOfRange(offset, data.size)
                    server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, slice)
                }
                log("对端读取 DeviceInfo（offset=$offset）")
            } else {
                server.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, offset, null)
            }
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?,
        ) {
            val server = gattServer ?: return
            if (characteristic.uuid != p2pChar?.uuid) {
                if (responseNeeded) {
                    server.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, offset, null)
                }
                return
            }
            val bytes = value ?: ByteArray(0)
            if (preparedWrite) {
                synchronized(pendingWrites) {
                    pendingWrites.getOrPut(device.address) { TreeMap() }[offset] = bytes.copyOf()
                }
                if (responseNeeded) {
                    server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, bytes)
                }
            } else {
                if (responseNeeded) {
                    server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, bytes)
                }
                if (offset == 0) {
                    handleP2pWrite(device, bytes)
                } else {
                    synchronized(pendingWrites) {
                        pendingWrites.getOrPut(device.address) { TreeMap() }[offset] = bytes.copyOf()
                    }
                }
            }
        }

        override fun onExecuteWrite(device: BluetoothDevice, requestId: Int, execute: Boolean) {
            val server = gattServer ?: return
            val merged = synchronized(pendingWrites) {
                val chunks = pendingWrites.remove(device.address)
                if (execute && chunks != null) mergeChunks(chunks) else null
            }
            server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            if (merged != null) handleP2pWrite(device, merged)
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            log("GATT MTU=$mtu")
        }
    }

    private fun mergeChunks(chunks: TreeMap<Int, ByteArray>): ByteArray {
        val maxEnd = chunks.entries.maxOfOrNull { it.key + it.value.size } ?: 0
        val out = ByteArray(maxEnd)
        for ((offset, data) in chunks) {
            if (offset in out.indices) {
                val len = minOf(data.size, out.size - offset)
                System.arraycopy(data, 0, out, offset, len)
            }
        }
        return out
    }

    private fun handleP2pWrite(device: BluetoothDevice, raw: ByteArray) {
        val firstBrace = raw.indexOf('{'.code.toByte())
        val jsonStart = if (firstBrace >= 0) firstBrace else 0
        val text = String(raw, jsonStart, raw.size - jsonStart, Charsets.UTF_8)
        val parsed = MtaP2pInfo.parse(text)
        if (parsed == null) {
            log("CHAR_P2P 写入无法解析（${raw.size}B）")
            return
        }
        try {
            val info = if (!parsed.key.isNullOrEmpty()) {
                log("收到加密 P2pInfo，正在解密")
                MtaCrypto.decryptP2pInfo(parsed, keyPair.private)
            } else {
                parsed
            }
            log("收到 P2pInfo ssid=${info.ssid} port=${info.port} freq=${info.freq}")
            mainHandler.post { onP2p(info) }
        } catch (e: Exception) {
            log("P2pInfo 解密失败: ${e.message}")
        }
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        if (!started && gattServer == null) {
            stopAdvertisingInternal()
            return
        }
        started = false
        stopAdvertisingInternal()
        try {
            gattServer?.close()
        } catch (_: Exception) {
        }
        gattServer = null
        statusChar = null
        p2pChar = null
        synchronized(pendingWrites) { pendingWrites.clear() }
    }
}

/** Sender-side BLE central: scans MTA advertisements and merges main + name frames. */
internal class MtaBleScanner(
    private val context: Context,
    private val onDevices: (List<MtaDevice>) -> Unit,
    private val onError: (String) -> Unit,
    private val log: (String) -> Unit = {},
) {
    private val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val adapter: BluetoothAdapter? get() = bluetoothManager?.adapter
    private var scanner: android.bluetooth.le.BluetoothLeScanner? = null
    private var scanning = false
    private val entries = LinkedHashMap<String, Entry>()

    private data class Entry(
        val device: BluetoothDevice,
        var main: Mta.MainAdv? = null,
        var nameFrame: Mta.NameFrame? = null,
        var rssi: Int = -127,
    )

    @SuppressLint("MissingPermission")
    fun start() {
        if (scanning) return
        try {
            val btAdapter = adapter
            if (btAdapter == null) {
                onError("这台设备不支持蓝牙")
                return
            }
            if (!btAdapter.isEnabled) {
                onError("请先打开蓝牙")
                return
            }
            val leScanner = btAdapter.bluetoothLeScanner
            if (leScanner == null) {
                onError("蓝牙扫描不可用")
                return
            }
            synchronized(entries) { entries.clear() }
            scanner = leScanner
            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build()
            // No ScanFilter: the 27-byte name frame lives in the scan response,
            // which a service-UUID filter on the advertising packet would drop.
            leScanner.startScan(emptyList(), settings, scanCallback)
            scanning = true
            log("BLE 扫描已启动")
        } catch (e: SecurityException) {
            onError("缺少蓝牙扫描权限")
        } catch (e: Exception) {
            log("BLE 扫描失败: ${e.message}")
            onError("蓝牙扫描失败")
        }
    }

    @SuppressLint("MissingPermission")
    fun pause() {
        if (!scanning) return
        try {
            scanner?.stopScan(scanCallback)
        } catch (_: Exception) {
        }
        scanning = false
    }

    fun resume() {
        if (!scanning) {
            synchronized(entries) { entries.clear() }
            start()
        }
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        pause()
        synchronized(entries) { entries.clear() }
        scanner = null
        onDevices(emptyList())
    }

    fun deviceFor(address: String): BluetoothDevice? = synchronized(entries) {
        entries[address]?.device
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult?) {
            result ?: return
            val record = result.scanRecord ?: return
            val serviceData = record.serviceData ?: return
            if (serviceData.isEmpty()) return
            var hasAny = false
            val address = result.device.address ?: return
            synchronized(entries) {
                for ((parcelUuid, data) in serviceData) {
                    val uuid = parcelUuid.uuid.toString()
                    val main = Mta.parseMainAdv(uuid, data)
                    val nameFrame = if (main == null) Mta.parseNameFrame(data) else null
                    if (main == null && nameFrame == null) continue
                    val entry = entries.getOrPut(address) { Entry(result.device) }
                    if (main != null) entry.main = main
                    if (nameFrame != null) entry.nameFrame = nameFrame
                    entry.rssi = result.rssi
                    hasAny = true
                }
            }
            if (hasAny) notifyDevices()
        }

        override fun onScanFailed(errorCode: Int) {
            log("BLE 扫描失败 code=$errorCode")
            scanning = false
            onError("蓝牙扫描失败（$errorCode）")
        }
    }

    private fun notifyDevices() {
        val list = synchronized(entries) {
            entries.values
                .filter { it.main != null }
                .map { entry ->
                    val main = entry.main!!
                    val nameFrame = entry.nameFrame
                    MtaDevice(
                        bleAddress = entry.device.address ?: "",
                        deviceId = main.prefix + (nameFrame?.prefix.orEmpty()),
                        name = nameFrame?.name?.takeIf { it.isNotBlank() } ?: "互传设备",
                        brand = main.brand,
                        flags = main.flags,
                        rssi = entry.rssi,
                    )
                }
        }
        onDevices(list)
    }
}

data class MtaDevice(
    val bleAddress: String,
    val deviceId: String,
    val name: String,
    val brand: Int,
    val flags: Int,
    val rssi: Int,
)

/**
 * Minimal GATT client: connect, negotiate MTU, discover service 0x9955,
 * read DeviceInfo from CHAR_STATUS and write P2pInfo to CHAR_P2P.
 */
internal class MtaGattClient(
    private val context: Context,
    private val device: BluetoothDevice,
    private val onDeviceInfo: (MtaDeviceInfo) -> Unit,
    private val onError: (String) -> Unit,
    private val log: (String) -> Unit = {},
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var gatt: BluetoothGatt? = null
    private var statusChar: BluetoothGattCharacteristic? = null
    private var p2pChar: BluetoothGattCharacteristic? = null
    private var mtu = 23
    private var servicesRequested = false
    private var infoDelivered = false
    private var writeCallback: ((Boolean) -> Unit)? = null
    private var closed = false
    private val timeoutRunnable = Runnable {
        if (!infoDelivered && !closed) {
            onError("读取对方状态超时")
            close()
        }
    }

    @SuppressLint("MissingPermission")
    fun connect() {
        try {
            gatt = if (Build.VERSION.SDK_INT >= 37) {
                connectGattApi37(device)
            } else {
                @Suppress("DEPRECATION")
                device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
            }
            if (gatt == null) {
                onError("无法连接蓝牙设备")
                return
            }
            mainHandler.postDelayed(timeoutRunnable, 20_000)
        } catch (e: SecurityException) {
            onError("缺少蓝牙连接权限")
        } catch (e: Exception) {
            onError("连接蓝牙失败：${e.message}")
        }
    }

    @RequiresApi(37)
    @SuppressLint("MissingPermission")
    private fun connectGattApi37(device: BluetoothDevice): BluetoothGatt? {
        val settings = BluetoothGattConnectionSettings.Builder()
            .setAutoConnectEnabled(false)
            .setTransport(BluetoothDevice.TRANSPORT_LE)
            .build()
        return device.connectGatt(
            settings,
            Executor { task -> mainHandler.post(task) },
            gattCallback,
        )
    }

    @SuppressLint("MissingPermission")
    private fun writeCharacteristicBytes(characteristic: BluetoothGattCharacteristic, bytes: ByteArray): Boolean {
        val g = gatt ?: return false
        return if (Build.VERSION.SDK_INT >= 33) {
            g.writeCharacteristic(characteristic, bytes, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) ==
                BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            run {
                characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                characteristic.value = bytes
                g.writeCharacteristic(characteristic)
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun writeP2p(json: String, onDone: (Boolean) -> Unit) {
        val g = gatt
        val characteristic = p2pChar
        if (g == null || characteristic == null || closed) {
            onDone(false)
            return
        }
        val bytes = json.toByteArray(Charsets.UTF_8)
        log("写入 P2pInfo（${bytes.size}B, mtu=$mtu）")
        writeCallback = onDone
        try {
            val ok = writeCharacteristicBytes(characteristic, bytes)
            if (!ok) {
                writeCallback = null
                onDone(false)
            } else {
                mainHandler.postDelayed({
                    val cb = writeCallback
                    if (cb != null) {
                        writeCallback = null
                        cb(false)
                    }
                }, 10_000)
            }
        } catch (e: SecurityException) {
            writeCallback = null
            onError("缺少蓝牙写入权限")
            onDone(false)
        } catch (e: Exception) {
            writeCallback = null
            log("写入 P2pInfo 失败: ${e.message}")
            onDone(false)
        }
    }

    @SuppressLint("MissingPermission")
    private fun requestServices() {
        if (servicesRequested || closed) return
        servicesRequested = true
        val g = gatt ?: return
        try {
            g.discoverServices()
        } catch (_: Exception) {
        }
    }

    private fun handleReadValue(value: ByteArray?) {
        if (infoDelivered) return
        val text = String(value ?: ByteArray(0), Charsets.UTF_8)
        val info = MtaDeviceInfo.parse(text)
        if (info == null) {
            log("DeviceInfo 解析失败: $text")
            onError("对方设备状态无法解析")
            close()
            return
        }
        infoDelivered = true
        mainHandler.removeCallbacks(timeoutRunnable)
        log("读到 DeviceInfo mac=${info.mac} encrypted=${!info.key.isNullOrEmpty()}")
        onDeviceInfo(info)
    }

    private val gattCallback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothGatt.STATE_CONNECTED) {
                log("GATT 已连接，协商 MTU")
                try {
                    if (!gatt.requestMtu(517)) requestServices()
                    mainHandler.postDelayed({ requestServices() }, 1500)
                } catch (_: Exception) {
                    requestServices()
                }
            } else if (newState == BluetoothGatt.STATE_DISCONNECTED) {
                if (!infoDelivered && !closed) {
                    onError("蓝牙连接已断开")
                    close()
                }
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            this@MtaGattClient.mtu = mtu
            log("MTU 协商结果=$mtu status=$status")
            requestServices()
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                onError("蓝牙服务发现失败（$status）")
                close()
                return
            }
            val service = gatt.getService(UUID.fromString(Mta.GATT_SERVICE_UUID))
            val statusCharacteristic = service?.getCharacteristic(UUID.fromString(Mta.CHAR_STATUS_UUID))
            val p2pCharacteristic = service?.getCharacteristic(UUID.fromString(Mta.CHAR_P2P_UUID))
            if (service == null || statusCharacteristic == null || p2pCharacteristic == null) {
                log("未找到互传 GATT 服务/特征")
                onError("对方设备不支持互传服务")
                close()
                return
            }
            statusChar = statusCharacteristic
            p2pChar = p2pCharacteristic
            try {
                gatt.readCharacteristic(statusCharacteristic)
            } catch (_: Exception) {
                onError("读取对方状态失败")
                close()
            }
        }

        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int,
        ) {
            if (Build.VERSION.SDK_INT >= 33) {
                if (status == BluetoothGatt.GATT_SUCCESS) handleReadValue(value) else {
                    onError("读取对方状态失败（$status）")
                    close()
                }
            }
        }

        @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            if (Build.VERSION.SDK_INT < 33) {
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    @Suppress("DEPRECATION")
                    handleReadValue(characteristic.value)
                } else {
                    onError("读取对方状态失败（$status）")
                    close()
                }
            }
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            val cb = writeCallback
            writeCallback = null
            log("P2pInfo 写入结果 status=$status")
            cb?.invoke(status == BluetoothGatt.GATT_SUCCESS)
        }
    }

    @SuppressLint("MissingPermission")
    fun close() {
        if (closed) return
        closed = true
        mainHandler.removeCallbacks(timeoutRunnable)
        try {
            gatt?.disconnect()
        } catch (_: Exception) {
        }
        try {
            gatt?.close()
        } catch (_: Exception) {
        }
        gatt = null
    }
}

internal fun ByteArray.indexOf(byte: Byte): Int {
    for (i in indices) if (this[i] == byte) return i
    return -1
}
