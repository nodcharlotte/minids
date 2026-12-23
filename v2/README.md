# MiniDS v2

一个极简的安卓聊天客户端，直接调用 DeepSeek 官方 API。

> 非官方项目，与 DeepSeek（深度求索）无关。仅使用其公开 API。
> 这是与 v1.x 并行的分支：在 v1.1 的基础上增加双模型群聊。v1.x 的源码在仓库根目录，本目录是 v2.0。

## 下载

| 版本 | 变化 |
| --- | --- |
| [**v2.0**](https://github.com/nodcharlotte/minids/releases/download/v2.0/MiniDS-v2.0.apk) | 双模型群聊与人格设定 |

SHA-256：`73F191A5940F2756F2F800BBEC738A02C6CF27ABFEF211EA71C2631E69F4BDB8`

与 v1.x 签名相同、包名相同，可以直接覆盖安装（后装的替换先装的）。

## 功能

沿用 v1.1 的全部功能：

- 流式对话、Markdown 渲染
- 图片可一次多选，按 EXIF 方向转正后上传
- 联网搜索、深度思考开关
- 电脑访问（同一 Wi‑Fi 下用浏览器继续聊）
- 压缩会话、编辑重发、带上当前时间
- 滚动跟随

v2 新增：

- **群聊模式**：模型 A、模型 B 各填一个 API Key，各自设置角色名、称呼用户的方式、身份描述
- 随机先答，然后另一方自主判断是否接话（每轮每人最多 3 条）；也可以 `@` 点名指定成员回答
- 「回复轮数」可设 1–3（每人每次最多连续说几条，@ 点名不受影响）
- 判断不需要接话时输出「【无回复】」，界面不显示
- 压缩摘要按约 10k token 控制，界面显示摘要 token 数；摘要可原地编辑，多次压缩会合并成一条
- 上下文裁剪一次丢到预算的约 70%，便于保住缓存命中；每条消息的时间标记随历史一起回传，前缀稳定
- 网页端输入栏改用 SVG 图标（＋ / ↑ / ■）
- 「安全审查解除」开关（默认关）：仅群聊生效，开启后追加 NSFW 提示词；界面有风险提示，可能影响账号

## 隐私

- API Key 用 Android Keystore 中的 AES-256 密钥加密后保存，密钥不可导出；设置关闭后不再回显
- `allowBackup=false`，Key 不会随系统备份离开设备
- 除 `api.deepseek.com` 外不访问任何服务器，无统计、无第三方 SDK
- 「电脑访问」会在手机上开一个局域网 HTTP 服务，只对同一网段可见，开关关闭即停止

## 技术栈

Kotlin + Jetpack Compose (Material3) + OkHttp + kotlinx.serialization + DataStore + NanoHTTPD。

需要 **DeepSeek 官方 API Key**。模型固定 `deepseek-flash`：官方目前唯一支持图片输入的型号。

## 目录

```
v2/app/src/main/java/com/minids/
├── MainActivity.kt
├── ChatViewModel.kt          # 状态、发送、群聊接龙、压缩、编辑重发
├── data/                     # 模型、设置（含人格，加密存储）、会话 JSON
├── net/DeepSeekApi.kt        # Files 上传、SSE 对话、余额查询
├── net/WebServer.kt          # 局域网 HTTP 服务
├── ui/ChatScreen.kt          # 聊天页、输入栏、思考折叠、来源列表
├── ui/Sheets.kt              # 设置面板、群聊设置、＋ 菜单
├── ui/Markdown.kt            # 轻量 Markdown 渲染
├── ui/Theme.kt               # 浅色 / 近黑深色
└── util/                     # 群聊逻辑、token 估算、图片压缩上传、Key 加解密
```

`app/src/main/assets/web/` 是电脑访问用的网页界面。

## 构建

需要 JDK 17 与 Android SDK（compileSdk 35），用 Android Studio 打开本目录即可。

本仓库**不含 Gradle wrapper**（没有 `gradlew` / `gradle-wrapper.jar`），所以不要用
`./gradlew`，Studio 会使用自带的 Gradle。

release 构建需要仓库外的 `keystore.properties` 与 `.jks` 文件；没有它们时
`assembleRelease` 产出未签名包，`assembleDebug` 不受影响。

## 已知取舍

- 图片上传前压到长边 1300px、JPEG 88；官方会再缩放，单图最多计 1024 token
- token 预算是本地估算（中文按 0.9、英文按 0.3），仅用于裁剪，不影响计费
- 压缩会调用一次非思考模型生成摘要，产生少量费用
- 群聊里每轮可能产生多次 API 调用；开启「安全审查解除」可能带来不可控内容与账号风险
- 电脑访问期间手机要留在前台，息屏后系统会把流式攒成一段一段

## 图标

应用图标由 AI 图像生成工具（Gemini）生成。

## 许可

[MIT](LICENSE)

## API 依据

- https://api-docs.deepseek.com/guides/vision
- https://api-docs.deepseek.com/guides/files_api
- https://api-docs.deepseek.com/guides/document_parsing
- https://api-docs.deepseek.com/guides/web_tools
- https://api-docs.deepseek.com/api/get-user-balance
