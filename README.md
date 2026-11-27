<p align="center">
  <img src="screenshots/icon.png" width="120" alt="powerView 图标" />
</p>

<h1 align="center">powerView · 充电功率计</h1>

<p align="center">
  <a href="https://github.com/zy8270/powerView/releases/latest">⬇️ GitHub Releases</a>
  ·
  <a href="https://github.com/zy8270/powerView">仓库主页</a>
</p>

一个自用向的 Android 充电功率监测器：实时显示当前充放电功率，后台持续记录 24 小时曲线，插拔充电器产生的每一段都按当时的状态着色；桌面悬浮窗常驻，伪息屏全屏适合插着充电器长期挂机。无广告、无登录、无云同步，所有数据只存在本机。

> 当前版本：v1.5.1（versionCode 18；Release 仅在作者本人验证通过后发布）

## 界面预览

| 主界面（曲线 + 指标按钮实时值） | 设置抽屉 |
|---|---|
| ![主界面](screenshots/主界面.png) | ![设置](screenshots/设置.png) |

| 列表视图（横向可滚） | 伪息屏全屏（常亮 + 防烧屏漂移） |
|---|---|
| ![列表](screenshots/列表.png) | ![全屏](screenshots/全屏.png) |

*截图取自模拟器（Android 17 / 1280×2856），电池数值由 `dumpsys battery` 注入。*

## 功能特性

### 功率检测

- 计算公式与 base.apk（功率计）保持同源：`|CURRENT_NOW| × EXTRA_VOLTAGE × 1e-9`；
- **双电芯电池**开关把电压 ×2 估算整机功率（部分机型只上报单芯电压）；
- 充放电方向看 `EXTRA_PLUGGED`（AC / USB / 无线 / 底座），不看电流符号——各厂商符号约定不统一；
- 联发科平台常见 3/4 mV 的无效电压按不可信处理，调试面板中高亮提示；
- 采样频率 0.5 / 1 / 2 / 3 秒可调，默认 1 秒。

### 曲线与记录

- **24 小时持续记录**，进程被杀 / 手机重启后接着上次的进度继续记；
- 落盘为 32 字节定长记录的追加写文件（时间戳 / 原始电压 / 原始电流 / 原始功率 / 温度 / 电量 / 充放电状态），周期 `fsync`，超阈值原子重写压缩；记录里存**原始值**，双电芯与 mA 换算只在渲染时进行——切换开关只会让整条曲线等比缩放，永远不会把历史数据写坏；
- **按充放电状态分段着色**：放电深红、充电粉蓝，历史段保持当时的颜色，不会因为插上充电器整根变蓝；
- **功率曲线常驻**不可关闭；**电量 / 电压 / 电流 / 温度**可勾选叠加（电量曲线为绿色），按钮里直接显示当前实时值；
- **Y 轴无视单位，按数值映射**：区间 = 当前可见曲线数值的最小值~最大值。例如功率 8、电量 100、电流 0.8、电压 7.6、温度 31 时轴为 0.8~100——电量（100）在最高点、电流（0.8）在最低点；关闭电量后轴变为 0.8~31。中间刻度只取整数，带小数的区间端点（如 0.8）保留一位小数；
- **单击曲线弹出数值气泡**：在点击位置上方显示该时刻的时间与全部勾选指标的值（各按曲线配色），5 秒后自动消失；
- 标题行右侧显示**当前曲线范围的能量统计**（右对齐）：`充入x 放电y`——用显示范围内每条记录的功率 × 相邻时间差积分、按该条记录自身的充放电状态分桶，拖到历史时段数字会跟着变；1 位小数、数字与单位之间不加空格，不足 1 Wh 自动换算 mWh；
- 左右拖动回看历史，松手 3 秒自动回弹到实时；
- 列表视图：时间 / 功率 / 电压 / 电流 / 温度 / 电量，横向可滚；纵向**无限滚动**——首屏只取最近一批，滑到底部自动加载更早的记录直到 24 小时内的数据取完，期间新样本实时插到顶部、已加载的历史不被挤掉，停在顶部时自动跟随最新一条；列表下方可切换**展示间隔**（1秒 / 5秒 / 10秒 / 30秒 / 1分，默认 1 秒每条都展示），按墙钟对齐抽样、每个间隔只显示最新一条；

### 数据导出

- 设置里一键把**当前保留的全部记录**导出为 CSV 到系统下载文件夹，文件名 `powerView_起始时间-结束时间_data.csv`（时间区间 = 导出数据的首尾采样时刻）；
- 列：`time, power_w, voltage_v, current_a, temperature_c, level_percent, charging`，数值与界面一致（按当前双电芯 / mA 设置换算），时间为设备本地时间，充电状态 1/0；
- Android 10+ 走 `MediaStore.Downloads` 免权限；7~9 需要存储权限（仅 `maxSdkVersion=28` 时声明，运行时申请）。

### 悬浮窗

- 拖到距左右边缘 1/8 屏宽内自动贴边，其余位置停在松手处，绝不吸附到角落；
- **严格贴齐屏幕边缘**：贴右时右框线紧贴屏幕右缘（`x = 屏宽 - 窗宽`），贴左时 `x = 0`；
- 功率位数变化导致窗口变宽变窄时，先算好新位置再同帧提交，**不会先变宽再靠边地抖一下**；
- 右侧竖排 `+/-` 状态符：充电粉蓝 `+`、放电亮红 `-`，W 始终与数字同色、基线对齐；
- 点击悬浮窗回到 App，长按 500ms 关闭悬浮窗（回 App 重新打开开关即可恢复）。

### 伪息屏全屏

- 点击首页功率数字进入：纯黑背景、屏幕常亮，只保留功率、时间与电池电量；
- 功率文字每 30 秒在屏幕中间 2/3 区域内上 / 中 / 下漂移，防 OLED 烧屏；
- 点击屏幕任意位置退出。

### 保活

- `specialUse` 前台服务——不受 Android 15 对 `dataSync` 类型的 6 小时硬上限约束；
- 心跳闹钟（`setAndAllowWhileIdle`）+ 持久化 JobScheduler + 开机自启广播 + `PARTIAL_WAKE_LOCK`；
- 从最近任务划掉后自动重启采样。

> 国产 ROM（MIUI / ColorOS / OriginOS）的自启动与冻结策略仍需手动把本应用加入白名单，设置里的「忽略电池优化」与「极致保活」会引导你完成配置。

## 技术栈

| 项 | 选型 |
|---|---|
| 语言 / UI | Kotlin + Jetpack Compose（Material3，纯深色 / OLED 纯黑底） |
| 架构 | 单采样循环跑在前台服务里，UI / 悬浮窗 / 通知共用同一组 `StateFlow` |
| 记录 | 32 字节定长记录 + 追加写 + 原子重写压缩，`RandomAccessFile` 直排 |
| 图表 | Compose `Canvas` 手绘，按状态分段的 `Path` 折线与填充 |
| 悬浮窗 | `WindowManager` + `TYPE_APPLICATION_OVERLAY`，基线级文字对齐 |
| 持久化 | SharedPreferences（`StateFlow` 全局设置） |

minSdk 24（Android 7.0+），targetSdk 36，仅 `arm64-v8a`。

## 权限说明

| 权限 | 用途 |
|---|---|
| `FOREGROUND_SERVICE_SPECIAL_USE` | 常驻采样服务（`PROPERTY_SPECIAL_USE_FGS_SUBTYPE` 已声明用途） |
| `POST_NOTIFICATIONS` | 前台服务通知（Android 13+ 运行时申请） |
| `SYSTEM_ALERT_WINDOW` | 悬浮窗（开启开关时检测 `Settings.canDrawOverlays`，未授权会引导去系统设置） |
| `RECEIVE_BOOT_COMPLETED` | 开机自启采样 |
| `WAKE_LOCK` | 采样期间持锁，防 Doze 掐断 |
| `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | 引导加入电池优化白名单（已配置时重复点击会提示，不会反复跳系统页） |

## 构建

```bash
./gradlew assembleRelease
# APK 输出：app/build/outputs/apk/release/app-release.apk
```

或在 Android Studio 中直接打开构建。未配置 `keystore.properties` 时 release 自动回退到本机 debug 签名，产出的 APK 可直接安装。

## 已验证环境

- Android 模拟器 Pixel 10 Pro（Android 17 / API 36）：全链路——采样、曲线分段着色、列表、伪息屏、悬浮窗贴边、设置抽屉
- 真机行为（各厂商电流单位、双电芯、贴边是否被曲面屏裁切）未经实测，欢迎提 issue 反馈

## License

[MIT](LICENSE)
