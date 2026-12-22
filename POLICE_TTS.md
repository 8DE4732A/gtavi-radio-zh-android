# 警用无线电中文播报（MVP）

本分支是在原 Android 离线字幕工程上增加语音输出，声学指纹识别、字幕及 PS5 音频串流仍使用原有实现。语音默认关闭，须由用户主动开启。

## 安装及资源

- Android 8.0+。无资源版采用独立应用 ID（`com.gtaviradio.subtitles.policetts`），避免覆盖原作者签名的应用。
- 安装无资源版后，在设置中选择自己合法取得的 `base_packs.zip`（恢复原有电台、音乐、NPC 字幕）及 `police_pack.zip`（警用识别；解压约 2.1 GB，预留足够空间）。本分支不提供游戏音频、指纹库或字幕数据库。
- 也可以仅导入警用包验证警用识别；原有资源包的来源及完整性要求见 [原项目说明](https://github.com/cuicui-V5/gtavi-radio-zh-android)。
- 允许麦克风和必要的通知权限，在设置中启用警用资源及「警用电台 · 中文语音」的「语音播报（仅警用）」。
- 选择音色、语速（-40% 至 +60%）、音量（0–100%）。「试听（测试语句）」可使用合成测试文字，无需游戏资源。
- 手机靠近游戏扬声器；如用音频串流，须构建启用 Chiaki 的 arm64 版本，再按原项目 PS5 配对说明操作。普通构建仍支持麦克风。

## 语音引擎

本 MVP 不内置未受支持的 Edge 服务凭据，而采用两条路径：

1. **手机系统离线中文 TTS**：未配置中继时使用手机已安装的中文离线声音（不同设备可用音色不同）。若没有中文离线声音，请在 Android 文字转语音设置安装语音数据。系统声音不等价于下述 Edge 神经音色。
2. **Edge TTS**：需要自己部署 HTTPS 中继。中继使用开源 Python `edge-tts` 库，将文字和音色参数转换为 MP3。它不是微软提供的正式稳定 API；需联网，服务改变或故障时可能失效。本地识别继续工作，应用会尝试回退至离线中文声音。

已有服务器可在独立 Python 环境运行（中继仅监听回环地址）：

```bash
python3 -m venv .venv
. .venv/bin/activate
python -m pip install edge-tts
python tools/edge_tts_relay.py
```

通过可信 TLS 证书的 HTTPS 反向代理将 `/speak` 转发到 `http://127.0.0.1:18767/speak`。仅在自己可控或受访问限制的网络提供此接口；不要暴露无认证的公共合成端点。将完整 HTTPS URL 填入应用设置并保存。可用合成文字测试：

```bash
curl --fail --silent --show-error \
  -H 'Content-Type: application/json' \
  -d '{"text":"这是语音播报测试。","voice":"zh-CN-XiaoxiaoNeural","rate":0}' \
  https://YOUR-HOST/speak -o test.mp3
```

开启中继后，**仅识别出的警用中文字幕**及选定的音色、语速发送给所配置的中继及其 Edge TTS 服务，不上传游戏录音、麦克风 PCM 或 PS5 音频。没有配置中继则不向该服务发送文字。

## 播报策略

- 仅播放 police 类型原始识别文字；radio、music、NPC 不进入播报队列。
- 队列有容量限制，旧消息可被淘汰；超过 7 秒的待播消息丢弃；短时间内重复字幕不会重复播报。识别和字幕显示不等待 TTS。
- 开启后台播报时在 Android 前台服务通知可停止监听；熄屏和后台运行仍受设备的权限、系统省电及后台限制。不要强制停止应用；先让应用在前台获得麦克风授权。
- 手机扬声器有可能干扰麦克风识别。推荐先用耳机（或 PS5 串流）验证；角色独立音色、无线电音效、持续缓存、优先级抢占及更完整的回声消除留待第二阶段。

## 构建和测试

使用 JDK 17、Gradle 8.5、SDK 34、NDK 28.2.13676358、CMake 3.31.6。无资源调试版：

```bash
gradle -PassetlessMvp=true testPhoneDebugUnitTest assemblePhoneDebug --no-daemon
```

产物为 `app/build/outputs/apk/phone/debug/app-phone-debug.apk`。CI 中的 `Build Police TTS APK (no game packs)` 会自动运行构建及测试，并检查 APK 不含游戏资源；可查看 Actions 日志。CI 不自动上传 APK，避免公开再分发许可尚未明确的二进制；个人测试可在本地构建。若需要 PS5，使用原项目 Chiaki 依赖构建脚本并传入 `-PGAMESUB_HAS_CHIAKI=true`。该功能仅 arm64 可用。在本次本地 PS5 构建中使用的 Chiaki 对应源码为 [75b46121e5dc667fad7de253c823a439a94b1316](https://github.com/chiaki-ng/chiaki-ng/tree/75b46121e5dc667fad7de253c823a439a94b1316)（含其 Git 子模块）；完整构建脚本位于本仓库的 `scripts/`。在本地执行完整构建时，可按原项目流程提供自己合法获取的基础资源包，而不使用 `assetlessMvp`。

建议真机验收：试听测试；开启警用识别后验证非 police 不播放、重复警用字幕不重播、过期消息丢弃；修改语速和音量；关闭播报；切换麦克风和 PS5；熄屏后测试并从通知停止。使用合法获取的游戏与资源包。另测试中继断网及无离线中文声音时字幕仍正常显示。

## 署名与资源许可

保留原项目作者及 Veyra、Veyra-LocalizationPlus、Chiaki 的致谢。原项目 [README 许可声明](https://github.com/cuicui-V5/gtavi-radio-zh-android#-开源协议与致谢声明) 指明资源格式遵循上游许可与署名要求，Chiaki 遵循 AGPL-3.0；上游 Veyra-LocalizationPlus 源代码采用 GPL-3.0。Android 原仓库未提供独立 LICENSE 文件，不推定对游戏资源或二进制具有额外再分发许可。不发布含游戏资源的 APK；在公开分发 APK（尤其链接 Chiaki 的构建）前核实源代码及对应源码提供义务。

