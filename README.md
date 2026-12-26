# ZCode 远程（Android）

在手机上远程操作电脑上的 ZCode 的 Android 应用。

**非官方第三方壳**：应用内用一个全屏 WebView 打开 ZCode 官方的网页远程控制页面，再补上 WebView 自己做不了的事——登录态保持、文件上传下载、返回键、加载失败重试、连接设置。远程控制的能力和限制以官方为准。

**English** — ZCode Remote (Android) opens ZCode's official web remote-control page (`zcode.z.ai`) in a full-screen WebView and adds what a WebView can't do on its own: persistent login, file upload/download, back-key handling, an offline retry page and a settings screen. Pure Java, built without Gradle or AndroidX; build scripts run on Windows. This project is not affiliated with Zhipu AI / Z.ai.

- 官方远控说明：<https://zcode.z.ai/cn/docs/remote-control>
- 手机页面：`https://zcode.z.ai/remote/v4`（要连自己的电脑，用桌面端「复制链接」得到的带 `sid` 的地址）

## 功能

**远程操作 ZCode**（由官方页面提供）

- 任务首页：和桌面共用项目/任务列表，可以新建任务、搜索、按项目/分组/最近更新/未读筛选
- 继续会话：看回复和执行过程，在输入框里继续发指令，在卡片里回应权限请求
- 侧边抽屉：文件、终端、审查（查看内容、运行命令、检查代码变更）
- 模型和 Agent 配置

**应用壳补充**

- 登录态保持（Cookie、网站存储持久化，登录一次长期有效）
- 页面用新窗口打开的外链，交给系统浏览器
- 会话里上传图片/文件（系统文件选择器，支持多选）
- 下载文件到 `下载/ZCode`：直链走系统下载管理器；`blob:` 链接由应用内桥接保存
- **事件通知**（v1.1）：电脑端请求审批、需要输入、任务完成或失败时推送系统通知；
  电脑端处理完待办后对应通知自动撤回。原理是向官方页面注入脚本监听其连接帧，
  不实现任何协议（v1.1 起，借鉴 zcode-mobile-app / zremote 的开源实现，见 THIRD-PARTY-NOTICES.md）
- **后台保活**（v1.1）：前台服务 + 息屏唤醒锁让切后台后仍能收通知；设置里可关
- 返回键 = 网页后退；已经在首页时退到后台，下次打开接着用
- 加载失败时的重试页；WebView 渲染进程崩溃后自动重建
- **崩溃自动记录**（v1.1.1）：异常退出自动写入本地（最多 10 份），下次启动提醒
- **就地反馈**（v1.1.1）：任意页面右下角可拖动的「反馈」小圆钮，点开即可提交问题，自动附带环境信息（版本、机型、WebView 版本、页面地址）与最近崩溃记录，**一键局域网直传电脑**（无需登录任何账号；内容里的 `sid/mid/hash` 设备凭据会先脱敏，绝不会离开手机）
  - 接收端就是 `scripts/serve_apk.py`（与 APK 下载共用一个服务），反馈落在项目根目录 `received-feedback/` 下
  - 不在同一个 Wi-Fi 时自动留档，回到家里网络打开应用会自动补发
- 设置页（长按桌面图标 →「设置」）：修改电脑连接链接、通知开关、电池优化白名单、反馈开关与入口、清除登录数据、在浏览器中打开

## 已知限制

- 同一个远控连接**同时只允许一个手机控制端**（官方限制）。被占用时，关掉其它手机或浏览器标签页再试。
- 电脑要开着机、ZCode 在运行、远程控制已开启。
- **通知依赖后台保活开关**：开着保活（默认开）切后台才能收通知，会增加一些耗电；激进的后台管理机型（vivo 等杀后台渲染进程）可能仍会漏通知，需把应用加入电池优化白名单。后续版本会加隐藏 WebView 接管兜底。
- **通知按"状态差分"解析官方页面流量**：官方页面改版可能导致漏通知（不会误报风暴）；审批类事件因有冷启动基线，可靠性高于完成/失败类。
- 手机系统 WebView 太旧可能白屏，请留意没有 Google 服务的机型。

## 安装

要求 Android 8.0（API 26）及以上。

- 有 Releases 时，直接下载里面的 APK 安装。这类 APK 内置的是通用地址，首次打开请粘贴自己的电脑链接。
- 或者按下一节自己构建。

## 使用

1. **电脑端**：打开 ZCode，点左下角的手机图标 →「移动端远程控制」，确认处于开启状态。窗口关到托盘不影响。
2. **手机端**：打开「ZCode 远程」，登录和电脑**相同**的 ZCode 账号（区域也要一致），之后会自动连上这台电脑。
3. 之后和官方网页一样：看任务、发指令、回应权限请求、用终端和文件面板。

换电脑或重装 ZCode 后链接会变，到设置页粘贴新的链接即可。

## 构建自己的版本

不需要 Android Studio 或 Gradle，但**构建脚本只支持 Windows**。工具链是便携的，放在用户目录下的 `android-toolchain`（例如 `C:\Users\<你>\android-toolchain`），不写注册表、不改 PATH，删掉目录即卸载，首次下载约 310MB。可以用环境变量 `ZCODE_TOOLCHAIN` 指定别的目录。

```
python -I scripts/setup_toolchain.py     # 首次：下载并校验 JDK 17、build-tools 34.0.0、android-35
python -I scripts/build.py               # 构建：dist/zcode-remote-<版本>.apk
python -I scripts/smoke_test.py          # 纯逻辑冒烟测试，在电脑的 JVM 上跑，不需要手机
python -I scripts/serve_apk.py           # 局域网下载页，手机连同一个 Wi-Fi 即可下载
```

需要 Python 3.8 或更高版本。`setup_toolchain.py` 会核对官方校验值（微软的 SHA-256、Google 仓库索引里的 SHA-1），并验证 `java.exe`、`aapt2.exe` 等可执行文件的数字签名。

**内置自己的电脑链接**（可选）：新建 `app/connect.local.properties`（已被 `.gitignore` 忽略），写一行

```
connect_url=https://zcode.z.ai/remote/v4?sid=...&mid=...&name=...&app_version=...
```

构建时会优先使用它。不写就用仓库里的通用地址 `app/connect.properties`。

**改版本号**：

```
python -I scripts/build.py --version-name 1.0.1 --version-code 10001
```

**签名证书**在 `keystore/`（`zcode-remote.p12` 和存口令的 `keystore.properties`），首次构建时自动生成，**务必备份**：丢了就无法覆盖升级，只能卸载重装，登录态也会一起丢。它已被 `.gitignore` 忽略，不要提交或发给别人。覆盖安装要求签名一致、`versionCode` 增大。

## 目录结构

```
app/
  AndroidManifest.xml
  connect.properties          内置默认链接（通用值）
  res/                        字符串、颜色、主题、矢量图标、快捷方式
  src/com/gslhz/zcoderemote/
    MainActivity.java         WebView 壳主体
    SettingsActivity.java     设置页，兼首次启动引导
    AppPreferences.java       连接链接等设置
    DownloadSaver.java        直链下载、文件落盘、文件名清洗
    BlobBridge.java           接收网页分块传来的 blob（@JavascriptInterface）
    BridgeJs.java             注入页面的下载桥接脚本
scripts/
  setup_toolchain.py          下载并校验便携工具链
  build.py                    aapt2 → javac → d8 → zipalign → apksigner
  smoke_test.py               跑 tests/LogicSmokeTest.java
  serve_apk.py                局域网下载页
tests/LogicSmokeTest.java     纯逻辑冒烟测试
keystore/                     签名证书（自动生成，不入库）
dist/                         产物 APK（不入库）
build/                        中间产物，可随时删除
```

参数：包名 `com.gslhz.zcoderemote`，minSdk 26，targetSdk 34，compileSdk 35。权限：`INTERNET`，以及 v1.1 起
事件通知与后台保活所需的 `POST_NOTIFICATIONS`、`FOREGROUND_SERVICE(_SPECIAL_USE)`、`WAKE_LOCK`、
`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`——只加必要项，极简安全姿态不变。

## 隐私与安全

- 应用只加载 Z.ai 官方页面，不收集、不上报任何数据。
- `allowBackup=false`，登录态不会进云备份；禁用明文流量和本地文件访问。
- 链接只用于定位电脑，不是免登录凭证；手机仍需登录同一个账号，这是官方的鉴权方式。

## 常见问题

**打开后白屏或一直转圈**
先确认手机浏览器能打开 `https://zcode.z.ai/remote/v4`。浏览器也打不开就是网络问题；浏览器能打开而应用不行，多半是系统 WebView 太旧，去应用商店更新「Android System WebView」。

**收不到通知**
依次检查：① 应用设置里「事件通知」和「后台保活」都开着；② 系统设置里允许应用通知（首次使用会弹权限申请）；③ 把应用加入电池优化白名单（设置页里有入口）；④ 国产 ROM 的自启动/后台运行权限。这些都正常还收不到，多半是系统杀了后台渲染进程，重开应用即可——后续版本会加兜底。

**提示「无法连接到 ZCode」**
检查手机网络，并确认电脑上的 ZCode 在运行、已开启远程控制。点「重试」或进「连接设置」核对链接。

**登录后停在首页、没有连上电脑**
确认登录的账号和电脑端相同、区域一致。仍不行就在电脑端重新「复制链接」，到设置页粘贴后保存。

**下载的文件在哪**
`内部存储/下载/ZCode/`。Android 9 及以下放在 `Android/data/com.gslhz.zcoderemote/files/Download/`。

## 许可证

[MIT](LICENSE) © goodman520luck。借鉴的第三方内容与许可信息见 [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md)。

## 免责声明

本项目是个人维护的第三方开源项目，与智谱（Zhipu AI / Z.ai）没有任何关联，也未获其背书。「ZCode」「Z.ai」等名称和商标归其各自所有者所有。本项目不包含任何官方代码，只是在应用内打开官方网页。官方页面的地址、协议和功能可能随时调整，届时本应用可能需要跟进修改。使用本项目产生的任何后果由使用者自行承担。
