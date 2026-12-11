package com.zhongjun.carkey

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.UUID

/**
 * 连接 CarKey（ESP32）并把遥测写进它的配置特征。
 *
 * 服务/特征沿用 CarKey 固件的配置通道：
 *   4259C001-4155-544F-E0A9-E50E24DCCA9E
 *   4259C002-4155-544F-E0A9-E50E24DCCA9E
 *
 * 固件里屏幕是 16x16 GB2312 点阵，所以文本一律按 GBK 编码发，
 * 中英混排不用额外协议。
 */
class BlePusher(
    private val ctx: Context,
    private val onState: (String) -> Unit,
) {
    companion object {
        private const val TAG = "CarKeyApp.Ble"
        const val DEVICE_NAME = "CarKeyLink"

        /** BLE 一就绪就先发一条占位 D:：让 ESP32 立刻把这条链路记成“屏幕链路”
            （否则 8 秒内没写 D: 会被当成陌生设备踢掉），同时让圆屏从黑屏亮起。
            ADB 没连上时也靠它每 5 秒续命。 */
        const val HELLO = "D:speed=-,power=-,gear=-,doors=0,trunk=0,frunk=0," +
            "lights=0,turn=0,lock=-,pwr=-,soc=-,v12=-"
        val SVC: UUID = UUID.fromString("4259C001-4155-544F-E0A9-E50E24DCCA9E")
        val CHR: UUID = UUID.fromString("4259C002-4155-544F-E0A9-E50E24DCCA9E")

        private const val MAX_BYTES = 180
        private val GBK = charset("GBK")
    }

    private val main = Handler(Looper.getMainLooper())
    private val adapter: BluetoothAdapter? =
        (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    private var gatt: BluetoothGatt? = null
    private var chr: BluetoothGattCharacteristic? = null
    private var scanning = false
    private var wantMac: String? = null
    private var closed = false
    private var writeBusy = false
    private var writeSentMs = 0L
    private var lastDLogMs = 0L
    private var bondAsked = false
    private var directFails = 0

    /** 服务和特征都拿到了，可以发数据 */
    @Volatile var isReady = false
        private set

    /** 发送队列：车况 / 音乐 / 歌词三行连着发，BLE 写必须一条一条来 */
    private val queue = ArrayDeque<String>()

    fun start(mac: String?) {
        wantMac = mac?.uppercase()
        closed = false
        Logs.w("ble", "start mac=$wantMac")
        if (wantMac != null) connect() else scan()
    }

    fun stop() {
        Logs.w("ble", "stop")
        closed = true
        stopScan()
        runCatching { gatt?.disconnect() }
        runCatching { gatt?.close() }
        gatt = null
        chr = null
        writeBusy = false
        queue.clear()
    }

    /** 入队一行；编码 GBK 并按 180 字节截断（不切断汉字） */
    fun send(line: String) {
        if (chr == null || !isReady) return
        val bytes = encode(line)
        if (bytes.isEmpty()) return
        if (line.startsWith("D:")) {
            val nowMs = android.os.SystemClock.elapsedRealtime()
            if (nowMs - lastDLogMs >= 1000) {
                lastDLogMs = nowMs
                Logs.w("send", line)
            }
            /* 车况是“最新值优先”：队列里旧的 D 全部作废。
               链路慢的时候（连接间隔大/写等待），排队会把画面拖后好几秒，
               丢掉旧的只留最新一帧，延迟就固定在一个连接间隔内。 */
            queue.removeAll { it.startsWith("D:") }
        }
        if (queue.size >= 8) queue.removeFirst()
        queue.addLast(String(bytes, GBK))
        pump()
    }

    private fun encode(line: String): ByteArray {
        var s = line
        var b = s.toByteArray(GBK)
        while (b.size > MAX_BYTES && s.isNotEmpty()) {
            s = s.substring(0, s.length - 1)
            b = s.toByteArray(GBK)
        }
        return b
    }

    private fun pump() {
        if (writeBusy) return
        val g = gatt ?: return
        val c = chr ?: return
        val line = queue.removeFirstOrNull() ?: return
        val bytes = line.toByteArray(GBK)
        writeBusy = true
        writeSentMs = android.os.SystemClock.elapsedRealtime()
        /* 车况/音乐一律无响应写：设备端只要收到回调即可，不需要 GATT 回执。
           以前用 WRITE_TYPE_DEFAULT，ESP32 偶尔 5 秒不回执，安卓就按链路超时
           断开（write status=133 / conn state=0 status=8），表现就是每半分钟
           重连一次、等十几秒。 */
        c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        c.value = bytes
        if (!g.writeCharacteristic(c)) {
            writeBusy = false
            Logs.w("ble", "writeCharacteristic=false len=${bytes.size}")
        } else {
            /* 个别机型无响应写不回 onCharacteristicWrite，200ms 兜底放行 */
            main.postDelayed({
                if (writeBusy && android.os.SystemClock.elapsedRealtime() - writeSentMs >= 200) {
                    writeBusy = false
                    pump()
                }
            }, 250L)
        }
    }

    private fun connect() {
        val mac = wantMac
        if (mac.isNullOrBlank()) { scan(); return }
        val dev = runCatching { adapter?.getRemoteDevice(mac) }.getOrNull()
        if (dev == null) { main.postDelayed({ if (!closed) scan() }, 2000); return }
        onState("连接 $mac …")
        gatt?.close()
        isReady = false
        runCatching { gatt = dev.connectGatt(ctx, false, cb, 2 /* TRANSPORT_LE */) }
            .onFailure {
                Logs.w("ble", "connectGatt fail: ${it.message} -> scan")
                gatt = null
                main.postDelayed({ if (!closed) scan() }, 2000)
            }
    }

    private fun scan() {
        val sc = adapter?.bluetoothLeScanner ?: return
        if (scanning) return
        scanning = true
        onState("扫描 $DEVICE_NAME …")
        val filter = ScanFilter.Builder().setDeviceName(DEVICE_NAME).build()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        runCatching { sc.startScan(listOf(filter), settings, scanCb) }
            .onFailure { onState("扫描失败：${it.message}") }
    }

    private fun stopScan() {
        if (!scanning) return
        scanning = false
        runCatching { adapter?.bluetoothLeScanner?.stopScan(scanCb) }
    }

    private val scanCb = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val mac = result.device?.address ?: return
            Log.i(TAG, "found ${result.device?.name} $mac ${result.rssi}")
            stopScan()
            wantMac = mac.uppercase()
            directFails = 0
            main.post { connect() }
        }

        override fun onScanFailed(errorCode: Int) {
            scanning = false
            onState("扫描失败 code=$errorCode")
        }
    }

    /** 官方车机端同款：探测到未加密就 createBond，12 秒后无论结果都恢复上报。 */
    private fun requestBond(g: BluetoothGatt) {
        if (bondAsked) return
        bondAsked = true
        val d = g.device ?: return
        if (d.bondState == BluetoothDevice.BOND_BONDED) {
            Logs.w("ble", "already bonded")
            return
        }
        Logs.w("ble", "request bond for car-app auth")
        runCatching { d.createBond() }
        main.postDelayed({
            Logs.w("ble", "bond state after 12s: ${d.bondState}")
        }, 12000L)
    }

    private val cb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            Logs.w("ble", "conn state=$newState status=$status")
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                onState("已连接，发现服务…")
                g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                isReady = false
                chr = null
                writeBusy = false
                queue.clear()
                onState("已断开")
                runCatching { g.close() }
                if (!closed) {
                    directFails++
                    /* 直连连续失败 3 次就退回扫描：钥匙端连着手机时广播可能被
                       控制器静默停掉，靠已知 MAC 直连会一直 133。 */
                    main.postDelayed({
                        if (!closed) {
                            if (directFails >= 3) { directFails = 0; scan() } else connect()
                        }
                    }, 3000)
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            Logs.w("ble", "services status=$status")
            val c = g.getService(SVC)?.getCharacteristic(CHR)
            if (c == null) {
                onState("没找到配置特征（固件版本不对？）")
                runCatching { g.disconnect() }
                return
            }
            chr = c
            isReady = true
            directFails = 0
            runCatching { g.requestMtu(247) }
            onState("就绪（${wantMac}）")
            send(HELLO)
            /* 鉴权放到后台探测，不挡车况：读到空才发起配对，配对期间照常推送。 */
            val asked = runCatching { g.readCharacteristic(c) }.getOrDefault(false)
            if (!asked) requestBond(g)
        }

        override fun onCharacteristicRead(
            g: BluetoothGatt,
            c: BluetoothGattCharacteristic,
            status: Int,
        ) {
            val v = runCatching { c.value }.getOrNull()
            if (status == 0 && v != null && v.isNotEmpty()) {
                Logs.w("ble", "config read ok len=${v.size} -> encrypted")
            } else {
                Logs.w("ble", "config read empty status=$status -> bond")
                requestBond(g)
            }
        }

        override fun onCharacteristicWrite(
            g: BluetoothGatt,
            c: BluetoothGattCharacteristic,
            status: Int,
        ) {
            if (status != 0) Logs.w("ble", "write status=$status")
            val dt = android.os.SystemClock.elapsedRealtime() - writeSentMs
            if (dt > 800) Logs.w("ble", "write took ${dt}ms")
            writeBusy = false
            pump()
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            Logs.w("ble", "mtu=$mtu status=$status")
        }
    }
}
