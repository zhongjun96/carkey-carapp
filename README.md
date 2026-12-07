# CarKey 车机端（carkey-carapp）

车机侧的小常驻 App：**从车机本机 ADB 读车况 → 通过 BLE 推给 CarKey（ESP32 数字钥匙）**，让钥匙上的小圆屏显示车速、功率、挡位、车门状态。

只读不写：不碰车控指令，解锁/上锁仍然由 CarKey 固件 + 手机负责。

---

## 工作链路

```
车机 Android
   │  ADB(127.0.0.1:5555, RSA)
   │     service call autoservice <tx> i32 <dev> i32 <fid>
   ├──────────────────────────────► 车机系统服务（车况）
   │
   │  BLE GATT client
   └──────────────────────────────► CarKey ESP32
          服务 4259C001-4155-544F-E0A9-E50E24DCCA9E
          特征 4259C002-4155-544F-E0A9-E50E24DCCA9E（写入）
```

- 车况读取用 `service call autoservice`：`tx=5` 取 int，`tx=7` 取 float 位，
  解析 `Parcel(00000000 XXXXXXXX)` 里的十六进制；
- 文本一律按 **GBK** 发给屏幕（固件字库是 GB2312 区位索引）。

## 协议（写给 ESP32 的行）

```
D:speed=45.0,power=12.5,gear=4,doors=0,trunk=0,lights=0,soc=-,v12=13.4
M:playing=1,pos=63,dur=214,title=晴天,artist=周杰伦
```

| 字段 | 含义 |
|---|---|
| `speed` | 车速 km/h |
| `power` | 功率 kW，负值 = 动能回收 |
| `gear` | 1=P 2=R 3=N 4=D |
| `doors` | 位掩码：bit0 左前、bit1 右前、bit2 左后、bit3 右后，1=开 |
| `trunk` | 后备箱 1=开 |
| `lights` | 位掩码：bit0 近光、bit1 远光、bit2 日行 |
| `soc` | 动力电池 %（`-` = 未取到） |
| `v12` | 12V 电压 |

`M:` 只在歌曲变化时发送（减少 BLE 写入压力）。

## 前提条件

1. 车机「开发者选项」里打开 USB 调试，且本机 `127.0.0.1:5555` 可连；
2. 第一次连 ADB 时车机会弹「允许 USB 调试？」——点允许，RSA 公钥会被记住；
3. 读歌名需要通知使用权：App 连上 ADB 后会自己执行
   `cmd notification allow_listener com.zhongjun.carkey/.MediaWatcher`，
   失败时可在系统设置里手动开。

## 使用

```bash
adb install -r carkey-carapp-v0.2.1.apk
```

1. 打开 App → 「扫描 CarKey」→ 点列表里的 `CarKeyLink`（名称 + MAC + RSSI）；
2. 选完自动启动前台服务，开始每秒推 `D:`；
3. 想重新选设备：停掉服务或清除应用数据后再扫描。

界面（横屏时左控制区 / 右设备列表）：

- **状态**：`推送中（1 Hz）` / `等待 CarKey 连接` / `ADB 连不上…`
- **车况**：当前 `D:` 行
- **媒体**：歌名 — 歌手
- **一键上报日志**：把本地日志 POST 到自建接收服务
- **自启动设置**：跳到系统的应用自启动页（找不到就退到应用详情页）

## 日志

- 落盘：`Android/data/com.zhongjun.carkey/files/carkey.log`
  （超过 512KB 转存 `carkey.prev.log`，只留两代）
- 记录：BLE 每次连接/断开的 state+status、服务发现、MTU、写入失败、
  每秒 `D:` 行、ADB 连接与异常、连上后第一轮 `service call` 的原始输出
- 没有网络时直接取：

```bash
adb pull /sdcard/Android/data/com.zhongjun.carkey/files/carkey.log
```

### 一键上报

上报地址在 `LogUploader.ENDPOINT`，token 放在 `app/src/main/res/values/secrets.xml`。
**token 不进仓库**，本地构建前：

```bash
cp secrets.xml.example app/src/main/res/values/secrets.xml
# 然后把 log_token 填成自己的
```

## 自启动

车机（DiLink）上 `BOOT_COMPLETED` 不一定发，所以同时监听：

- `BOOT_COMPLETED` / `LOCKED_BOOT_COMPLETED`
- `QUICKBOOT_POWERON`（快速启动）
- `USER_PRESENT`（上电解锁，服务在跑则忽略）
- `MY_PACKAGE_REPLACED`（装完 APK 后拉起）

另外：

- 首次启动会弹系统的「允许应用在后台运行？」（`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`）；
- 连上 ADB 后自我放行：
  `cmd appops set ... RUN_IN_BACKGROUND allow`、`dumpsys deviceidle whitelist +包名`；
- 「自启动设置」按钮尝试打开厂商自启动页，组件名按机型不同，
  可在车机上确认：

```bash
adb shell dumpsys package com.byd.setting | grep -i "autostart\|auto_start"
```

## 目录结构

```
app/src/main/java/com/zhongjun/carkey/
├── MainActivity.kt      界面（横屏双栏、扫描、上报、自启动）
├── PushService.kt       前台服务：1Hz 循环（ADB 读 → BLE 写）
├── CarReader.kt         service call 读车况 + fid 表
├── BlePusher.kt         GATT 客户端，写队列，断线 3s 重连
├── MediaReader.kt       读比亚迪媒体中心（歌名/歌手）
├── MediaWatcher.kt      通知使用权入口
├── Logs.kt              落盘日志
├── LogUploader.kt       一键上报
├── BootReceiver.kt      开机/解锁/装机自启
└── adb/                 本机 ADB 客户端（协议 + RSA 密钥）
```

## 构建

- AGP 4.2.2 / Gradle 6.9.4 / Kotlin 1.9.24
- compileSdk 32、minSdk 26、targetSdk 30

```bash
gradle assembleDebug
# 产物 app/build/outputs/apk/debug/app-debug.apk
```

## 已知限制

- fid 表来自 BYDMate 的通用映射，不同车型/年款可能取不到或取值不同，
  以日志里第一轮原始 parcel 为准再校准；
- 前备箱（`frunk`）字段已预留，尚未接 fid；
- 只读车况，不含任何控车指令。

## 鸣谢

- **[BYDMate](https://github.com/AndyShaman/BYDMate)** —— 车机本机 ADB 客户端
  （`AdbProtocolClient` / `AdbKeyStore`）、`service call autoservice` 的 dev/fid 表、
  以及「多广播 + 电池优化系统弹窗」的自启动做法，都来自这个项目。
  没有它，这部分要重新啃一遍车机的 ADB 与 fid 映射。
