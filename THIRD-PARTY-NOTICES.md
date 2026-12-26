# 第三方声明（THIRD-PARTY-NOTICES）

本项目「ZCode 远程」为原创的第三方开源项目，与智谱（Zhipu AI / Z.ai）无任何隶属或背书关系。
以下是借鉴或引用的第三方内容及其许可信息。

## 借鉴的思路与代码（均为 MIT 许可证）

| 项目 | 借鉴内容 | 用在本项目 |
| --- | --- | --- |
| [my-dlq/zcode-mobile-app](https://github.com/my-dlq/zcode-mobile-app) | 注入脚本包装 `window.WebSocket` 镜像页面流量的结构；「回调线程只入队 + 单 worker 保序解析」的桥接模式；「显式事件帧 + 会话状态差分」双路径解析设计 | `EventMirrorJs.java`、`EventBridge.java`、`EventParser.java` |
| [pjpv/zremote](https://github.com/pjpv/zremote) | 稳定通知 ID（设备^类型^任务异或取正）与「桌面端处理完自动撤回手机通知」的机制；前台保活服务结构（specialUse 类型、息屏持锁、失败重试） | `NotifyHelper.java`、`KeepAliveService.java` |
| [HumanAILoop/zemote](https://github.com/HumanAILoop/zemote)（已停更） | 通知状态纯函数推导（running→终态迁移恰好一次、interactionId 去重）的思路 | `EventParser.java` 的差分设计 |
| [biglizi775/zcode-APP](https://github.com/biglizi775/zcode-APP) | 种子页注入登录态、`GET /api/v1/remote/device` 设备列表归并（计划在 v1.2 移植） | 尚未使用 |

以上项目均为 MIT 许可证，版权归各自作者（详见各仓库）。本项目未逐行复制其文件，
实现为等效的原创 Java 代码；如后续直接移植其代码文件，会在此补充逐文件声明。

## 仅学习思路、未使用代码

- [Damianjiang/ZCode-Android](https://github.com/Damianjiang/ZCode-Android)：仓库内**无 LICENSE 文件**，
  本项目仅借鉴其公开描述的思路（如前台服务 null-intent 防假活），未复制任何代码。

## 测试依赖（不进入 APK）

- [org/json](https://github.com/orgs/community/discussions)（`org.json:json`，Maven Central）：
  仅用于电脑端 JVM 冒烟测试的 classpath（Android 的 android.jar 里是桩类）。APK 本体使用
  Android 系统内置的 org.json，不打包此依赖。
