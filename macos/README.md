# GTAVI Police Radio · macOS CLI

无需 Android 模拟器、无需 GUI。在 Mac 终端运行原 C++20 指纹引擎，仅识别警用电台（police），查询自备警用资源包中的中英字幕，并异步播放中文语音。默认离线，读音频不上传。不含游戏资源。

## 0. 免编译下载（Apple Silicon）

在 [macOS police CLI Actions](https://github.com/8DE4732A/gtavi-radio-zh-android/actions/workflows/macos-cli.yml) 中选择最新成功的 feature/macos-cli 运行，登录 GitHub 后从 **Artifacts** 下载 `gtavi-cli-macos-arm64`。解开 ZIP 后，运行：

```bash
cd ~/Downloads/gtavi-cli-macos-arm64
shasum -a 256 -c gtavi-cli-macos-arm64.tar.gz.sha256
tar -xzf gtavi-cli-macos-arm64.tar.gz
cd gtavi-cli-arm64
./gtavi --preview
./gtavi --list-devices
./gtavi --pack ~/Downloads/police
```

按实际下载位置调整路径。无需安装 CMake 或编译 C++，仅需 Python 3.10+（`python3 --version`）、FFmpeg（设备/音频文件输入时）和已安装的中文系统语音。缺少运行依赖时，使用 `brew install python ffmpeg`。程序未进行 Apple Developer ID 签名或公证，建议仅从自己的仓库 Actions 下载，并核对 SHA256。下载包只含原生 CLI、Python 入口、启动脚本及说明，不含任何游戏资源或串流客户端。Actions 产物保留 7 天；过期可在分支上重新运行构建。仓库是公开的，因此其他有权限访问 Actions 的 GitHub 用户也可能下载临时产物；没有发布 GitHub Release。

后续章节以源码目录中的 `python3 macos/gtavi_cli.py` 为例；下载版将此前缀换成 `./gtavi` 即可。

## 1. 安装和编译（Apple Silicon / Intel Mac）

需要 macOS、Xcode Command Line Tools、CMake 3.22+、Python 3.10+、FFmpeg（用于音频设备和文件输入；纯 PCM 管道不需要 FFmpeg）。在 Apple Silicon Mac 上默认编译原生 ARM64，无需 Rosetta。

```bash
# 如果尚未安装 Command Line Tools
xcode-select --install
# 通过已安装的 Homebrew 安装缺失依赖
brew install cmake ffmpeg python

git clone -b feature/macos-cli https://github.com/8DE4732A/gtavi-radio-zh-android.git
cd gtavi-radio-zh-android
cmake -S macos -B macos/build -DCMAKE_BUILD_TYPE=Release
cmake --build macos/build --parallel
ctest --test-dir macos/build --output-on-failure
```

日常运行无需再编译，可直接执行 `python3 macos/gtavi_cli.py`。在其他路径使用时指定 `--engine /绝对路径/gtavi_pcm_engine` 或环境变量 `GTAVI_ENGINE`。

## 2. 测试本地中文语音（无需资源包）

```bash
python3 macos/gtavi_cli.py --list-voices
python3 macos/gtavi_cli.py --preview
# Tingting 不可用时，选列表里已安装的中文语音（zh_CN 等）
python3 macos/gtavi_cli.py --preview --voice Tingting --rate 10 --volume 0.7
```

系统中文语音需要先在 macOS 系统设置中下载/启用相应中文语音。默认音色为 Tingting；系统 `say` 生成临时 AIFF 后由 `afplay` 播放，临时文件自动删除。不改变系统音量，也不保存语音文件。

**可选 Edge TTS（联网，默认关闭）**：若希望使用神经网络音色，在独立 Python 环境安装 `edge-tts`，使其命令在 PATH 中可用。例如：

```bash
python3 -m venv macos/.venv-mac
source macos/.venv-mac/bin/activate
python -m pip install edge-tts
python macos/gtavi_cli.py --preview --tts edge --edge-voice zh-CN-XiaoxiaoNeural
```

Edge 模式仅向语音服务发送当前识别的中文文字，不发送录音。合成失败在仍未过期时回退系统音色；服务不保证可用。离线模式不需要该依赖。

## 3. 警用指纹包

自备合法获得的 `police_pack.zip`，解压后将 `--pack` 指向包含以下文件的目录（或其上一级含 `police/` 的目录）：

```
police/
  fp_index.bin
  subtitles.sqlite
  dct.entries.bin
  dct.packets.bin
  spectral.entries.bin  # 如原包提供，建议保留：短语音 SPF1 复核
  spectral.packets.bin
  manifest.json
```

与 Android 的警用包格式兼容，不需要基础 radio/music/NPC 包。Mac 版不下载、处理 ZIP 或公开分发任何资源。数据库只读打开，时长表写入临时目录供原生引擎使用。只导入可信来源的完整包（原生索引格式并非用于处理任意不可信二进制文件）。

## 4. 实时识别

```bash
# 枚举 AVFoundation 音频设备
python3 macos/gtavi_cli.py --list-devices

# 默认音频输入
python3 macos/gtavi_cli.py --pack ~/Downloads/police

# 用上一步列出的 **音频** 设备编号，例如 2；支持 USB 麦克风、USB 声卡、采集卡音频等
python3 macos/gtavi_cli.py --device 2 --pack ~/Downloads/police --debug

# 查看字幕但不开启 TTS
python3 macos/gtavi_cli.py --device 2 --pack ~/Downloads/police --tts off

# Edge TTS（需已安装 edge-tts）
python3 macos/gtavi_cli.py --device 2 --pack ~/Downloads/police --tts edge --edge-voice zh-CN-XiaoxiaoNeural

# 本地文件按实时速度回放识别（用户自备测试素材；不输出原始音频）
python3 macos/gtavi_cli.py --file /path/to/recording.wav --pack ~/Downloads/police --tts off
```

终端输出示例（合成测试数据）：

```
[20:30:01] [警用] 测试员 合成测试警情
```

首次设备访问请在 **系统设置 → 隐私与安全性 → 麦克风** 中允许终端应用访问麦克风。Mac mini 本身没有内置麦克风；需要外接麦克风、带麦克风的显示器或支持音频输入的设备。Mac 本身的 HDMI 接口是视频/音频输出，不是 HDMI 输入，必须使用能枚举为音频输入的设备。输入设备需实际可用，FFmpeg AVFoundation 不能直接捕获 Xbox Remote Play 服务；目前没有 Xbox 或 PS5 串流客户端集成。

`--channels 2`、`3` 或 `4` 可尝试多通道设备，实际通道需硬件提供；原生引擎会去除镜像/失效通道。用 `--debug` 看有效声道、采集时间、音量及匹配耗时。默认单声道，数字游戏音频建议下混为单声道，不把立体声游戏声道当成麦阵列。

## 5. 接外部音频流、管道与常驻

任意本地采集/串流程序只要能稳定输出 **48 kHz、signed 16-bit little-endian、单声道、无文件头 PCM**，即可接入识别：

```bash
# 示例：FFmpeg 对用户自备本地文件转换，-re 保证实时速度
ffmpeg -hide_banner -loglevel warning -re -i /path/to/recording.wav -vn -ac 1 -ar 48000 -f s16le - \
  | python3 macos/gtavi_cli.py --stdin --pack ~/Downloads/police --tts off --json
```

也支持 `--channels N` 的交错 PCM，采样率固定 48 kHz。输出 `--json` 为一条条 JSON Lines（stdout），日志单独输出至 stderr，便于后续开发 Xbox 音频适配、接机器人或前端。输入端负责实时送流；目前原生引擎按每 250 ms 的音频帧步进，若机器处理慢于实时，输入可能积压，建议关注 debug 中的 match_ms，必要时降低灵敏度。

进程在终端常驻，Ctrl+C 安全退出。可使用 `caffeinate -i python3 macos/gtavi_cli.py ...` 避免 Mac 闲置休眠；不配置系统服务或自动启动。麦克风拾音时，Mac 扬声器播报的中文也可能盖住英文警情，建议耳机或隔离的数字音频输入。本版未实现回声抵消，不因播报暂停识别。

## 参数

| 参数 | 用途 |
| --- | --- |
| `--tts system / edge / off` | 系统离线（默认）／Edge 联网／仅字幕 |
| `--voice Tingting` / `--edge-voice zh-CN-XiaoxiaoNeural` | 音色 |
| `--rate 0` / `--volume 1.0` | 语速相对百分比（-50..100）和应用播报音量（0..1） |
| `--queue 3` / `--expire 8` | 最多待播条数/未播放消息有效期（秒），满则丢最旧消息 |
| `--dedupe 12` | 相同文本过滤时长（秒） |
| `--silence-db -65` / `--gain 1` | 静音阈值、输入增益 |
| `--sensitivity 2` | 0 标准、1 均衡、2 极限高敏 |
| `--debug` / `--json` | 诊断 / 结构化输出 |

### 验证与范围

- 原生代码与 Android 共用；仅添加了一个标准头文件兼容修复和独立 CLI 入口。
- `ctest` 运行上游 C++ 回归套件及 Python 测试，包括从自行生成的诊断波形建立完整指纹、WVT1 和 SQLite 夹具，再通过真实 PCM CLI 匹配并输出中文警情。不含任何游戏内容。
- Linux/macOS ARM64 GitHub Actions 编译测试。CI 不下载资源、不访问 Edge TTS；仅保留临时、无游戏资源的 macOS CLI 构建产物，不发布 Release。遵守原项目及依赖的许可证；实际游戏资源请遵守其原有授权。
- 实际 Mac 音频硬件、中文音色、真实游戏资源识别、Xbox/PS5 串流尚需使用设备验证。
