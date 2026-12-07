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
    val lightLow: Int? = null,
    val drl: Int? = null,
    val lightHigh: Int? = null,
    val turn: Int? = null,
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
            "doors=$doors,trunk=${if (trunk == 1) 1 else 0},lights=$lights," +
            "turn=${turn ?: 0}," +
            "soc=-,v12=${f(volt12)}"
    }
}

class CarReader(context: Context) {

    private val adb = AdbProtocolClient(AdbKeyStore(context).loadOrGenerate())

    fun connect(): Boolean = adb.connect()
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

    fun sample(): CarSample = CarSample(
        speedKmh = f(1013, -1807745016),
        powerKw = i(1012, 339738656)?.toFloat(),
        gear = i(1011, 555745336),
        doorFl = i(1001, 692060168),
        doorFr = i(1001, 692060170),
        doorRl = i(1001, 692060172),
        doorRr = i(1001, 692060174),
        trunk = i(1001, 1074790416),
        lightLow = i(1004, 950009866),
        drl = i(1004, 1231040528),
        lightHigh = i(1004, 950009868),
        turn = i(1004, 950009900),
        batteryKwh = f(1005, 882901008),
        volt12 = f(1001, 1128267816),
    )

    fun debugTick() {
        if (debugLeft > 0) debugLeft--
    }

    private companion object {
        val PARCEL = Regex("""Parcel\(\s*00000000\s+([0-9a-fA-F]{8})""")
    }
}
