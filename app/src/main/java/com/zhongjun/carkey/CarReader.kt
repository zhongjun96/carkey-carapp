package com.zhongjun.carkey

import android.content.Context
import com.zhongjun.carkey.adb.AdbKeyStore
import com.zhongjun.carkey.adb.AdbProtocolClient

/**
 * 车况读取：走车机本机 ADB（127.0.0.1:5555）执行
 *   service call autoservice 5 i32 <dev> i32 <fid>     (int)
 *   service call autoservice 7 i32 <dev> i32 <fid>     (float，返回的是 float 位)
 *
 * dev/fid 来自 BYDMate 的 FidMap（多车型通用，钛3 未实测）。
 */
data class CarSample(
    val speedKmh: Float? = null,
    val powerKw: Float? = null,
    val gear: Int? = null,
    val doorFl: Int? = null,
    val doorFr: Int? = null,
    val doorRl: Int? = null,
    val doorRr: Int? = null,
    val trunk: Int? = null,
    val frunk: Int? = null,
    val lightLow: Int? = null,
    val drl: Int? = null,
    val lightHigh: Int? = null,
    val turn: Int? = null,
    /* 主驾门锁：1=解锁 2=上锁（BYDMate Ota.OTA_LF_DOOR_LOCK），其它=未知 */
    val lockFL: Int? = null,
    /* 整车电源：0=OFF 1=ON 2=DRIVE（BYDMate Setting.SET_VEHICLE_STATE） */
    val powerState: Int? = null,
    val batteryKwh: Float? = null,
    val volt12: Float? = null,
) {
    /**
     * 给 ESP32 的一行（固件按 bit 解析）：
     *   doors  bit0 左前 bit1 右前 bit2 左后 bit3 右后
     *   lights bit0 近光 bit1 远光 bit2 日行
     */
    fun toLine(): String {
        fun f(v: Float?) = v?.let { String.format(java.util.Locale.US, "%.1f", it) } ?: "-"
        fun i(v: Int?) = v?.toString() ?: "-"
        fun lock(v: Int?) = if (v == 1 || v == 2) v.toString() else "-"
        fun pwr(v: Int?) = if (v != null && v in 0..2) v.toString() else "-"

        var doors = 0
        if (doorFl == 1) doors = doors or 1
        if (doorFr == 1) doors = doors or 2
        if (doorRl == 1) doors = doors or 4
        if (doorRr == 1) doors = doors or 8

        var lights = 0
        if (lightLow == 1) lights = lights or 1
        if (lightHigh == 1) lights = lights or 2
        if (drl == 1) lights = lights or 4

        return "D:speed=${f(speedKmh)},power=${f(powerKw)},gear=${i(gear)}," +
            "doors=$doors,trunk=${if (trunk == 1 || trunk == 3) 1 else 0}," +
            "frunk=${if (frunk == 1 || frunk == 3) 1 else 0},lights=$lights," +
            "turn=${turn ?: 0},lock=${lock(lockFL)},pwr=${pwr(powerState)}," +
            "soc=-,v12=${f(volt12)}"
    }
}

class CarReader(context: Context) {

    private val adb = AdbProtocolClient(AdbKeyStore(context).loadOrGenerate())

    fun connect(): Boolean = adb.connect()
    internal fun client(): AdbProtocolClient = adb
    fun exec(cmd: String): String? = adb.exec(cmd)
    fun isConnected(): Boolean = adb.isConnected()
    fun disconnect() = adb.disconnect()

    private var debugLeft = 1

    private fun word(tx: Int, dev: Int, fid: Int): Int? {
        val out = adb.exec("service call autoservice $tx i32 $dev i32 $fid") ?: return null
        if (debugLeft > 0) {
            Logs.w("adb", "tx=$tx dev=$dev fid=$fid raw=${out.replace('\n', ' ').take(180)}")
        }
        val m = PARCEL.find(out) ?: return null
        return m.groupValues[1].toLong(16).toInt()
    }

    private fun i(dev: Int, fid: Int): Int? = word(5, dev, fid)
    private fun f(dev: Int, fid: Int): Float? = word(7, dev, fid)?.let { Float.fromBits(it) }

    /* 每轮只读「3 个快变量 + 1 个慢变量」：
       · 车速/功率/挡位是每轮都读的，且放在最后读，读到就发；
       · 门/灯/电压这些慢变量轮着来，一轮一个 —— 这样每轮耗时稳定在
         ~160ms，不会因为「第 4 轮要读 11 个」出现 0.5 秒的空档，
         挡位切换最多等一轮。 */
    private var slowIdx = 0
    private var dFl: Int? = null
    private var dFr: Int? = null
    private var dRl: Int? = null
    private var dRr: Int? = null
    private var dTrunk: Int? = null
    private var dFrunk: Int? = null
    private var dLightLow: Int? = null
    private var dDrl: Int? = null
    private var dLightHigh: Int? = null
    private var dTurn: Int? = null
    private var dLock: Int? = null
    private var dSoc: Float? = null
    private var dV12: Float? = null

    private fun readOneSlow() {
        when (slowIdx) {
            0 -> dFl = i(1001, 692060168)
            1 -> dFr = i(1001, 692060170)
            2 -> dRl = i(1001, 692060172)
            3 -> dRr = i(1001, 692060174)
            4 -> dTrunk = i(1001, 1074790416)
            5 -> dFrunk = i(1001, 1156579344)
            6 -> dLightLow = i(1004, 950009866)
            7 -> dDrl = i(1004, 1231040528)
            8 -> dV12 = f(1001, 1128267816)
            9 -> dLock = i(1032, 1081081864)
            else -> dSoc = f(1005, 882901008)
        }
        slowIdx = (slowIdx + 1) % 11
    }

    fun sample(): CarSample {
        readOneSlow()
        /* 快值最后读：从读到发只有几毫秒。
           转向灯和远光是“操作类”信号，慢了就能看出来，所以放快组里每轮都读。 */
        val turn = i(1004, 950009900)
        val high = i(1004, 950009868)
        val speed = f(1013, -1807745016)
        val power = i(1012, 339738656)?.toFloat()
        val gear = i(1011, 555745336)
        /* 熄火判据：每轮都读，车机下电前最后一条 D: 还能带上 pwr=0 */
        val pwr = i(1023, 315621408)

        return CarSample(
            speedKmh = speed,
            powerKw = power,
            gear = gear,
            doorFl = dFl, doorFr = dFr, doorRl = dRl, doorRr = dRr,
            trunk = dTrunk,
            frunk = dFrunk,
            lightLow = dLightLow, drl = dDrl, lightHigh = high, turn = turn,
            lockFL = dLock,
            powerState = pwr,
            batteryKwh = dSoc, volt12 = dV12,
        )
    }

    fun debugTick() {
        if (debugLeft > 0) debugLeft--
    }

    private companion object {
        val PARCEL = Regex("""Parcel\(\s*00000000\s+([0-9a-fA-F]{8})""")
    }
}
