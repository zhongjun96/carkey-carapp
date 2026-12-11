package com.zhongjun.carkey

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast

/**
 * 唯一界面：扫描并选择 CarKey（ESP32），选完自动开始推送。
 * 车机是横屏：横屏时左边控制区、右边设备列表；竖屏则上下排。
 */
class MainActivity : Activity() {

    private val main = Handler(Looper.getMainLooper())
    private lateinit var status: TextView
    private lateinit var dataView: TextView
    private lateinit var mediaView: TextView
    private lateinit var uploadStatus: TextView
    private lateinit var versionView: TextView
    private lateinit var list: ListView
    private lateinit var listWrap: FrameLayout
    private lateinit var emptyHint: TextView
    private lateinit var scanBtn: Button
    private lateinit var uploadBtn: Button
    private lateinit var autoBtn: Button

    private val found = LinkedHashMap<String, ScanResult>()
    private var adapter: ArrayAdapter<String>? = null
    private var scanning = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Logs.init(this)
        Logs.w("app", "MainActivity onCreate")
        setContentView(buildUi())
        val dm = resources.displayMetrics
        Logs.w("ui", "orient=${resources.configuration.orientation} ${dm.widthPixels}x${dm.heightPixels} " +
            "land=${land()} density=${dm.density}")
        requestPerms()

        /* 之前选过 CarKey 就直接把服务拉起来（开机自启也是这条路） */
        val mac = getSharedPreferences(PushService.PREFS, MODE_PRIVATE)
            .getString(PushService.KEY_MAC, null)
        if (!mac.isNullOrBlank()) {
            Logs.w("app", "auto start service, mac=$mac")
            PushService.start(this)
        }
        ensureBackground()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        /* 车机横屏/竖屏切换：不重建 Activity，但界面要按新方向重排 */
        setContentView(buildUi())
        tick()
    }

    override fun onResume() {
        super.onResume()
        tick()
    }

    override fun onPause() {
        main.removeCallbacksAndMessages(null)
        super.onPause()
    }

    private fun land(): Boolean =
        resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    private fun buildUi(): View {
        val horizontal = land()

        val root = LinearLayout(this).apply {
            orientation = if (horizontal) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0E1116"))
            val p = dp(if (horizontal) 14 else 20)
            setPadding(p, p, p, p)
        }

        /* ── 左侧/上部：控制区 ── */
        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        controls.addView(TextView(this).apply {
            text = "CarKey 车机端"
            setTextColor(Color.WHITE)
            textSize = 22f
        })
        controls.addView(TextView(this).apply {
            text = "选择 ESP32（CarKeyLink），选完自动推送车况"
            setTextColor(Color.parseColor("#8A94A6"))
            textSize = 12f
            setPadding(0, dp(4), 0, dp(10))
        })

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        scanBtn = Button(this).apply {
            text = "扫描 CarKey"
            setOnClickListener { toggleScan() }
        }
        uploadBtn = Button(this).apply {
            text = "一键上报日志"
            setOnClickListener { doUpload() }
        }
        autoBtn = Button(this).apply {
            text = "自启动设置"
            setOnClickListener { openAutoStartSettings() }
        }
        btnRow.addView(scanBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        btnRow.addView(uploadBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        btnRow.addView(autoBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        controls.addView(btnRow)

        status = TextView(this).apply {
            setTextColor(Color.parseColor("#5AD1A0"))
            textSize = 12.5f
            setPadding(0, dp(8), 0, dp(2))
            text = "未启动"
        }
        controls.addView(status)

        uploadStatus = TextView(this).apply {
            setTextColor(Color.parseColor("#8A94A6"))
            textSize = 11f
            text = "日志：${Logs.path()}"
        }
        controls.addView(uploadStatus)

        versionView = TextView(this).apply {
            text = "版本 ${Updater.versionText(this@MainActivity)} · 检查更新"
            setTextColor(Color.parseColor("#8A94A6"))
            textSize = 12f
            setPadding(0, dp(8), 0, 0)
            setOnClickListener { checkUpdate() }
        }
        controls.addView(versionView)

        dataView = TextView(this).apply {
            setTextColor(Color.parseColor("#6B7280"))
            textSize = 11f
            setPadding(0, dp(6), 0, 0)
        }
        controls.addView(dataView)

        mediaView = TextView(this).apply {
            setTextColor(Color.parseColor("#5AD1A0"))
            textSize = 11f
            setPadding(0, dp(2), 0, 0)
        }
        controls.addView(mediaView)

        /* ── 右侧/下部：设备列表 ── */
        list = ListView(this).apply {
            setBackgroundColor(Color.parseColor("#151A22"))
            setOnItemClickListener { _, _, pos, _ ->
                val mac = found.keys.toList().getOrNull(pos) ?: return@setOnItemClickListener
                getSharedPreferences(PushService.PREFS, MODE_PRIVATE)
                    .edit().putString(PushService.KEY_MAC, mac).apply()
                stopScan()
                found.clear()
                this@MainActivity.adapter?.notifyDataSetChanged()
                Toast.makeText(this@MainActivity, "已选择 $mac", Toast.LENGTH_SHORT).show()
                PushService.start(this@MainActivity)
                status.text = "已选择 $mac，推送服务已启动"
            }
        }
        adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, ArrayList<String>())
        list.adapter = adapter

        emptyHint = TextView(this).apply {
            text = "还没有扫描到设备\n点「扫描 CarKey」"
            setTextColor(Color.parseColor("#555B65"))
            textSize = 12.5f
            gravity = Gravity.CENTER
            visibility = View.VISIBLE
        }
        listWrap = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#111318"))
            addView(list, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(emptyHint, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }

        if (horizontal) {
            val divider = View(this).apply {
                setBackgroundColor(Color.parseColor("#23262C"))
            }
            root.addView(controls, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
            root.addView(divider, LinearLayout.LayoutParams(dp(1), ViewGroup.LayoutParams.MATCH_PARENT))
            root.addView(listWrap, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.15f))
        } else {
            root.addView(controls, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            root.addView(listWrap, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        return root
    }

    /** 首次启动：弹系统的「允许后台运行」对话框（BYDMate 同款做法） */
    private fun ensureBackground() {
        if (android.os.Build.VERSION.SDK_INT < 23) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (pm.isIgnoringBatteryOptimizations(packageName)) return
        Logs.w("app", "request ignore battery optimizations")
        runCatching {
            startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName"))
            )
        }.onFailure {
            runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        }
    }

    /**
     * 打开 DiLink 的「禁止自启动」黑名单页（BYDMate 同款组件）。
     *
     * com.byd.appstartmanagement/com.byd.appstartmanagement.frame.AppStartManagement
     * 这是黑名单：列表里开关是 OFF = 允许自启动，ON = 禁止。
     */
    private fun openAutoStartSettings() {
        val candidates = listOf(
            "com.byd.appstartmanagement/com.byd.appstartmanagement.frame.AppStartManagement",
            "com.byd.setting/com.byd.setting.autostart.AutoStartActivity",
            "com.byd.settings/com.byd.settings.autostart.AutoStartActivity",
            "com.byd.setting/com.byd.setting.app.AutoStartActivity",
            "com.android.settings/com.android.settings.Settings\$ManageApplicationsActivity",
        )
        for (c in candidates) {
            val i = Intent(Intent.ACTION_MAIN)
            val parts = c.split("/")
            i.component = android.content.ComponentName(parts[0], parts[1])
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (runCatching { startActivity(i) }.isSuccess) {
                Logs.w("app", "opened autostart page: $c")
                Toast.makeText(
                    this,
                    "列表里找到「CarKey 车机端」，设为允许自启动（若页面是「禁止自启动」黑名单，则把开关关掉）",
                    Toast.LENGTH_LONG
                ).show()
                return
            }
        }
        Logs.w("app", "autostart page not found, fallback to app details")
        runCatching {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:$packageName"))
            )
        }
        Toast.makeText(
            this,
            "没找到 DiLink 自启页。请到系统设置 → 应用 → CarKey 车机端 里允许自启动/后台运行",
            Toast.LENGTH_LONG
        ).show()
    }

    /** 手动「检查更新」→ 有新版弹确认 → 手动「安装」 */
    private fun checkUpdate() {
        versionView.text = "正在检查…"
        Updater.check { info, err ->
            runOnUiThread {
                versionView.text = "版本 ${Updater.versionText(this)} · 检查更新"
                if (info == null) {
                    versionView.text = "检查失败：$err · 再试一次"
                    return@runOnUiThread
                }
                val me = packageManager.getPackageInfo(packageName, 0).versionCode
                if (info.versionCode <= me) {
                    versionView.text = "已是最新（${Updater.versionText(this)}）"
                    return@runOnUiThread
                }
                android.app.AlertDialog.Builder(this)
                    .setTitle("发现新版本 v${info.versionName}")
                    .setMessage(info.notes.ifBlank { "（无更新说明）" })
                    .setPositiveButton("安装") { _, _ -> startInstall(info) }
                    .setNegativeButton("取消", null)
                    .show()
            }
        }
    }

    private fun startInstall(info: Updater.Info) {
        versionView.text = "下载中 0%…"
        Updater.download(this, info, { pct ->
            runOnUiThread { versionView.text = "下载中 $pct%…" }
        }) { file, err ->
            runOnUiThread {
                if (file == null) {
                    versionView.text = "下载失败：$err"
                    return@runOnUiThread
                }
                if (Updater.installSilently(file)) {
                    versionView.text = "安装中，完成后会自动重启…"
                    /* 兜底：ADB 命令发出去但没装成（进程没被替换）时，25 秒后改走系统安装器 */
                    val before = runCatching {
                        val pi = packageManager.getPackageInfo(packageName, 0)
                        if (android.os.Build.VERSION.SDK_INT >= 28) pi.longVersionCode else pi.versionCode.toLong()
                    }.getOrDefault(-1L)
                    main.postDelayed({
                        val now = runCatching {
                            val pi = packageManager.getPackageInfo(packageName, 0)
                            if (android.os.Build.VERSION.SDK_INT >= 28) pi.longVersionCode else pi.versionCode.toLong()
                        }.getOrDefault(before)
                        if (now == before) {
                            versionView.text = "ADB 安装未完成，正在调起系统安装器…"
                            if (!Updater.installWithSystem(this@MainActivity, file)) {
                                versionView.text = "无法调起系统安装器，请检查「安装未知应用」权限"
                            }
                        }
                    }, 25000L)
                } else {
                    /* 用户口径：ADB 装不了就直接调官方安装器，不要再弹窗让人去网站下载 */
                    versionView.text = "ADB 未连接，正在调起系统安装器…"
                    if (!Updater.installWithSystem(this, file)) {
                        versionView.text = "无法调起系统安装器，请检查「安装未知应用」权限"
                    }
                }
            }
        }
    }

    private fun doUpload() {
        val token = getString(R.string.log_token)
        if (token.isBlank()) {
            uploadStatus.text = "未配置上报 token（res/values/secrets.xml）"
            return
        }
        uploadBtn.isEnabled = false
        uploadStatus.text = "上传中…"
        LogUploader.upload(this, token) { ok, msg ->
            runOnUiThread {
                uploadBtn.isEnabled = true
                uploadStatus.text = if (ok) "已上传：$msg" else "上传失败：$msg"
            }
        }
    }

    private fun tick() {
        status.text = PushService.state
        dataView.text = PushService.dataLine
        mediaView.text = PushService.mediaLine
        main.postDelayed({ tick() }, 800)
    }

    private fun requestPerms() {
        val need = ArrayList<String>()
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED)
            need.add(Manifest.permission.ACCESS_FINE_LOCATION)
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED)
                need.add(Manifest.permission.BLUETOOTH_SCAN)
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED)
                need.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), 1)
    }

    private fun toggleScan() {
        if (scanning) stopScan() else startScan()
    }

    private fun startScan() {
        val ad = (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        if (ad?.isEnabled != true) {
            status.text = "蓝牙没打开"
            return
        }
        found.clear()
        adapter?.notifyDataSetChanged()
        emptyHint.visibility = View.VISIBLE
        scanning = true
        scanBtn.text = "停止扫描"
        status.text = "扫描中…"
        val filter = ScanFilter.Builder().setDeviceName(BlePusher.DEVICE_NAME).build()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        runCatching { ad.bluetoothLeScanner.startScan(listOf(filter), settings, cb) }
            .onFailure { status.text = "扫描失败：${it.message}" }
    }

    private fun stopScan() {
        if (!scanning) return
        scanning = false
        scanBtn.text = "扫描 CarKey"
        val ad = (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        runCatching { ad?.bluetoothLeScanner?.stopScan(cb) }
    }

    private val cb = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val mac = result.device?.address ?: return
            found[mac] = result
            main.post {
                val items = found.map { (m, r) ->
                    "${r.device?.name ?: BlePusher.DEVICE_NAME}   $m   ${r.rssi}dBm"
                }
                adapter?.clear()
                adapter?.addAll(items)
                adapter?.notifyDataSetChanged()
                emptyHint.visibility = if (found.isEmpty()) View.VISIBLE else View.GONE
                status.text = "找到 ${found.size} 个，点一下选中"
            }
        }

        override fun onScanFailed(errorCode: Int) {
            scanning = false
            scanBtn.text = "扫描 CarKey"
            status.text = "扫描失败 code=$errorCode"
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
}
