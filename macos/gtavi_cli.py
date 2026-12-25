#!/usr/bin/env python3
"""Headless police-radio recognizer: native PCM engine + read-only SQLite + optional speech."""
from __future__ import annotations

import argparse
import collections
import dataclasses
import datetime
import json
import math
import os
from pathlib import Path
import shutil
import sqlite3
import subprocess
import sys
import tempfile
import threading
import time

ROOT = Path(__file__).resolve().parent
RATE = 48000
MAX_TRACKS = 2_000_000
REQUIRED = ("fp_index.bin", "subtitles.sqlite", "dct.entries.bin", "dct.packets.bin")
PREVIEW = "这里是警用无线电中文语音测试。请注意路面情况。"


def warn(text):
    print(text, file=sys.stderr, flush=True)


@dataclasses.dataclass(frozen=True)
class Cue:
    start: float
    end: float
    src: str
    zh: str
    speaker: str


class PolicePack:
    def __init__(self, path: Path):
        self.path = path.expanduser().resolve()
        if not all((self.path / name).is_file() for name in REQUIRED):
            if all((self.path / "police" / name).is_file() for name in REQUIRED):
                self.path /= "police"
            else:
                raise ValueError("警用资源包不完整：请解压到包含 " + ", ".join(REQUIRED) + " 的目录")
        self.db = sqlite3.connect((self.path / "subtitles.sqlite").as_uri() + "?mode=ro", uri=True)
        try:
            self.db.execute("PRAGMA query_only=ON")
            self.canonical = any(row[1] == "canon_id" for row in self.db.execute("PRAGMA table_info(tracks)"))
            self.cached_track = None
            self.cached_cues = ()
        except BaseException:
            self.db.close()
            raise

    def write_durations(self, path):
        maximum = self.db.execute("SELECT COALESCE(MAX(n),0) FROM tracks").fetchone()[0]
        if type(maximum) is not int or not 1 <= maximum <= MAX_TRACKS:
            raise ValueError("警用资源包 tracks 数据异常")
        durations = [0.0] * (maximum + 1)
        for n, value in self.db.execute("SELECT n,duration FROM tracks"):
            if type(n) is not int or not 1 <= n <= maximum or value is None:
                raise ValueError("无效警用 track")
            duration = float(value)
            if not math.isfinite(duration) or duration < 0:
                raise ValueError("无效警用 track 时长")
            durations[n] = duration
        with open(path, "w", encoding="ascii") as f:
            f.write(str(len(durations)) + "\n")
            f.writelines(f"{x:.17g}\n" for x in durations)

    def cues(self, track):
        if self.cached_track != track:
            if self.canonical:
                row = self.db.execute("SELECT canon_id FROM tracks WHERE n=?", (track,)).fetchone()
                rows = [] if not row or not row[0] else self.db.execute(
                    "SELECT a,b,src,zh,speaker FROM cue WHERE canon_id=? ORDER BY a", (row[0],))
            else:
                rows = self.db.execute("SELECT a,b,src,zh,speaker FROM cue WHERE n=? ORDER BY a", (track,))
            cues = []
            for a, b, src, zh, speaker in rows:
                a, b = float(a), float(b)
                if math.isfinite(a) and math.isfinite(b) and 0 <= a < b:
                    cues.append(Cue(a, b, src or "", zh or "", speaker or ""))
            self.cached_cues = tuple(cues)
            self.cached_track = track
        return self.cached_cues

    def find(self, track, position, late=False):
        cues = self.cues(track)
        # On a newly locked clip only, recover a cue that ended <= 0.5s ago.
        # Never replay earlier cues in a long clip or hold a stale match.
        for i in range(len(cues) - 1, -1, -1):
            cue = cues[i]
            if cue.start <= position:
                if position < cue.end or (late and position - cue.end <= 0.5):
                    return i, cue
                break
        return None

    def close(self):
        self.db.close()


@dataclasses.dataclass(frozen=True)
class Snapshot:
    state: int
    lib: int
    track: int
    position: float
    revision: int
    votes: int
    confidence: float
    level: float
    match_ms: float
    elapsed: float
    channels: int

    @classmethod
    def parse(cls, line):
        fields = line.strip().split("\t")
        if len(fields) != 11:
            raise ValueError("原生引擎返回了无效数据")
        s = cls(int(fields[0]), int(fields[1]), int(fields[2]), float(fields[3]),
                int(fields[4]), int(fields[5]), float(fields[6]), float(fields[7]),
                float(fields[8]), float(fields[9]), int(fields[10]))
        if not all(math.isfinite(x) for x in (s.position, s.confidence, s.level, s.match_ms, s.elapsed)):
            raise ValueError("原生引擎返回了非有限数值")
        return s


class CueEvents:
    def __init__(self):
        self.locked_track = None
        self.last = None

    def update(self, snapshot, pack):
        if snapshot.state != 2 or snapshot.lib != 0 or snapshot.track <= 0:
            self.locked_track = self.last = None
            return None
        track = snapshot.track
        new = self.locked_track != track
        self.locked_track = track
        found = pack.find(track, snapshot.position, late=new)
        if not found:
            self.last = None
            return None
        i, cue = found
        key = (track, i)
        if key == self.last:
            return None
        self.last = key
        return key, cue


class Recent:
    def __init__(self, ttl=12.0, clock=time.monotonic):
        self.ttl, self.clock = ttl, clock
        self.times = collections.OrderedDict()

    def accept(self, cue):
        text = " ".join((cue.zh or cue.src).split())
        if not text:
            return False
        now = self.clock()
        while self.times and next(iter(self.times.values())) <= now - self.ttl:
            self.times.popitem(last=False)
        if text in self.times:
            return False
        self.times[text] = now
        if len(self.times) > 512:
            self.times.popitem(last=False)
        return True


@dataclasses.dataclass(frozen=True)
class Speech:
    text: str
    expires: float


class SpeechPlayer:
    def __init__(self, args, clock=time.monotonic):
        self.args, self.clock = args, clock
        self.stopped = threading.Event()

    def _run(self, command, deadline, max_seconds, start_deadline=None):
        # No shell, no command substitution from recognized text.
        end = min(deadline, self.clock() + max_seconds)
        if self.stopped.is_set() or self.clock() >= end or (
                start_deadline is not None and self.clock() >= start_deadline):
            return False
        process = None
        try:
            process = subprocess.Popen(command, stdin=subprocess.DEVNULL,
                                       stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            while process.poll() is None:
                if self.stopped.is_set() or self.clock() >= end:
                    return False
                self.stopped.wait(0.05)
            return process.returncode == 0
        except OSError:
            return False
        finally:
            if process is not None and process.poll() is None:
                process.kill()
                process.wait()

    def play(self, item):
        if self.stopped.is_set() or self.clock() >= item.expires:
            return False
        with tempfile.TemporaryDirectory(prefix="gtavi-tts-") as folder:
            directory = Path(folder)
            output = directory / "voice.mp3"
            success = False
            if self.args.tts == "edge":
                cli = shutil.which("edge-tts")
                if cli:
                    success = self._run(
                        [cli, "--voice", self.args.edge_voice,
                         f"--rate={self.args.rate:+d}%", "--text=" + item.text,
                         "--write-media", str(output)], item.expires, 8)
                if not success and self.clock() < item.expires and not self.stopped.is_set():
                    warn("Edge TTS 不可用，尝试本地中文语音。")
            if not success:
                output = directory / "voice.aiff"
                text = directory / "phrase.txt"
                text.write_text(item.text, encoding="utf-8")
                success = self._run(
                    ["/usr/bin/say", "-v", self.args.voice,
                     "-r", str(round(190 * (1 + self.args.rate / 100))),
                     "-o", str(output), "-f", str(text)], item.expires, 8)
            if not success or not output.is_file() or self.clock() >= item.expires:
                return False
            # Expiry applies to the beginning of playback, not an already spoken phrase.
            return self._run(["/usr/bin/afplay", "-v", str(self.args.volume), str(output)],
                             self.clock() + 30, 30, start_deadline=item.expires)


class SpeechQueue:
    def __init__(self, player, ttl=8.0, limit=3, clock=time.monotonic):
        self.player, self.ttl, self.limit, self.clock = player, ttl, limit, clock
        self.pending = collections.deque()
        self.condition = threading.Condition()
        self.closed = False
        self.worker = threading.Thread(target=self._work, name="tts", daemon=True)
        self.worker.start()

    def offer(self, text):
        if not text.strip():
            return
        with self.condition:
            if self.closed:
                return
            now = self.clock()
            while self.pending and self.pending[0].expires <= now:
                self.pending.popleft()
            if len(self.pending) >= self.limit:
                self.pending.popleft()
            self.pending.append(Speech(text, now + self.ttl))
            self.condition.notify()

    def _work(self):
        while True:
            with self.condition:
                self.condition.wait_for(lambda: self.pending or self.closed)
                if not self.pending:
                    return
                item = self.pending.popleft()
            if self.clock() < item.expires:
                try:
                    if not self.player.play(item) and self.clock() < item.expires and not self.player.stopped.is_set():
                        warn("语音播放失败；请检查 say 中文音色/Edge TTS。识别仍在运行。")
                except Exception as exc:
                    warn(f"语音播放失败 ({type(exc).__name__})；识别仍在运行。")

    def close(self, drain):
        with self.condition:
            self.closed = True
            if not drain:
                self.pending.clear()
                self.player.stopped.set()
            self.condition.notify_all()
        self.worker.join()


def stop_process(proc):
    if proc is not None and proc.poll() is None:
        proc.terminate()
        try:
            proc.wait(timeout=2)
        except subprocess.TimeoutExpired:
            proc.kill()
            proc.wait()


def ffmpeg_command(args):
    ffmpeg = shutil.which("ffmpeg")
    if not ffmpeg:
        raise ValueError("没有找到 ffmpeg；请运行 brew install ffmpeg")
    cmd = [ffmpeg, "-hide_banner", "-loglevel", "warning", "-nostdin"]
    if args.file:
        path = args.file.expanduser().resolve()
        if not path.is_file():
            raise ValueError("音频文件不存在")
        cmd += ["-re", "-i", str(path)]
    else:
        if sys.platform != "darwin":
            raise ValueError("设备采集使用 macOS AVFoundation；其他平台请使用 --stdin 或 --file")
        if ":" in args.device:
            raise ValueError("请使用音频设备索引或不含冒号的设备名称")
        cmd += ["-f", "avfoundation", "-i", "none:" + args.device]
    return cmd + ["-vn", "-ac", str(args.channels), "-ar", str(RATE),
                  "-acodec", "pcm_s16le", "-f", "s16le", "pipe:1"]


def recognize(args):
    if args.pack is None:
        raise ValueError("请使用 --pack 指定已解压的警用资源包")
    if not args.engine.is_file():
        raise ValueError("没有找到原生引擎；先运行 cmake 构建（见 macos/README.md）")
    if args.tts != "off" and sys.platform != "darwin":
        raise ValueError("非 macOS 环境请用 --tts off")
    if args.stdin_pcm and sys.stdin.isatty():
        raise ValueError("--stdin 需要 PCM 管道输入，不要直接在终端键入文本")
    command = None if args.stdin_pcm else ffmpeg_command(args)
    pack = PolicePack(args.pack)
    native = capture = speech = None
    write_fd = None
    normal_exit = False
    try:
        with tempfile.TemporaryDirectory(prefix="gtavi-cli-") as folder:
            durations = Path(folder) / "durations.txt"
            pack.write_durations(durations)
            read_fd = None
            if not args.stdin_pcm:
                read_fd, write_fd = os.pipe()
            try:
                native = subprocess.Popen(
                    [str(args.engine.resolve()), str(pack.path), str(durations), str(args.channels),
                     str(args.silence_db), str(args.gain), str(args.sensitivity)],
                    stdin=sys.stdin.buffer if args.stdin_pcm else read_fd,
                    stdout=subprocess.PIPE, text=True, encoding="ascii")
            finally:
                if read_fd is not None:
                    os.close(read_fd)
            if native.stdout.readline().strip() != "READY":
                raise ValueError("原生引擎未就绪；检查警用资源包和引擎错误提示")
            warn(f"警用识别已就绪，PCM {RATE} Hz / {args.channels}ch。Ctrl+C 停止。")
            if command:
                capture = subprocess.Popen(command, stdout=write_fd, stdin=subprocess.DEVNULL)
                os.close(write_fd)
                write_fd = None
            if args.tts != "off":
                speech = SpeechQueue(SpeechPlayer(args), ttl=args.expire, limit=args.queue)
            detector, recent = CueEvents(), Recent(args.dedupe)
            next_debug = 0.0
            for line in native.stdout:
                snap = Snapshot.parse(line)
                if args.debug and snap.elapsed >= next_debug:
                    warn(f"音频 {snap.elapsed:.1f}s, {snap.level:.1f} dBFS, "
                         f"有效声道 {snap.channels}, 匹配 {snap.match_ms:.1f}ms, state={snap.state}")
                    next_debug = snap.elapsed + 1
                event = detector.update(snap, pack)
                if not event:
                    continue
                (track, cue_index), cue = event
                if not recent.accept(cue):
                    continue
                stamp = datetime.datetime.now().astimezone().isoformat(timespec="seconds")
                if args.json:
                    print(json.dumps({"time": stamp, "type": "police", "track": track,
                                      "cue": cue_index, "speaker": cue.speaker, "zh": cue.zh,
                                      "src": cue.src, "elapsed": snap.elapsed}, ensure_ascii=False), flush=True)
                else:
                    # Avoid control characters in terminal output from user-supplied DB.
                    label = " ".join((cue.speaker + " " + (cue.zh or cue.src)).split())
                    label = "".join(c for c in label if c.isprintable())
                    print(f"[{stamp[11:19]}] [警用] {label}", flush=True)
                if speech and cue.zh.strip():
                    speech.offer(cue.zh.strip())
            code = native.wait()
            if code:
                raise ValueError(f"原生引擎退出 (状态 {code})")
            if capture:
                try:
                    code = capture.wait(timeout=3)
                except subprocess.TimeoutExpired:
                    raise ValueError("音频采集未正常结束")
                if code:
                    raise ValueError(f"ffmpeg 采集失败 (状态 {code})；检查设备及麦克风权限")
            normal_exit = True
            return 0
    finally:
        if write_fd is not None:
            os.close(write_fd)
        stop_process(capture)
        stop_process(native)
        if native and native.stdout:
            native.stdout.close()
        try:
            if speech:
                try:
                    speech.close(drain=normal_exit)
                except KeyboardInterrupt:
                    speech.close(drain=False)
                    raise
        finally:
            pack.close()


def ranged_float(low, high):
    def parse(value):
        out = float(value)
        if not math.isfinite(out) or not low <= out <= high:
            raise argparse.ArgumentTypeError(f"需要 {low} 到 {high} 的数字")
        return out
    return parse


def main(argv=None):
    parser = argparse.ArgumentParser(description="GTA VI 警用无线电中文 CLI（macOS，资源包自行提供）")
    inputs = parser.add_mutually_exclusive_group()
    inputs.add_argument("--device", default="default", help="AVFoundation 音频设备索引/名称 (默认 default)")
    inputs.add_argument("--stdin", dest="stdin_pcm", action="store_true", help="读取 48kHz raw s16le PCM")
    inputs.add_argument("--file", type=Path, help="本地音频文件，按实时速度回放识别")
    parser.add_argument("--pack", type=Path, help="已解压 police 资源包目录")
    parser.add_argument("--engine", type=Path, default=Path(os.environ.get("GTAVI_ENGINE", ROOT / "build" / "gtavi_pcm_engine")))
    parser.add_argument("--channels", type=int, choices=(1, 2, 3, 4), default=1)
    parser.add_argument("--tts", choices=("system", "edge", "off"), default="system")
    parser.add_argument("--voice", default="Tingting", help="macOS say 中文音色")
    parser.add_argument("--edge-voice", default="zh-CN-XiaoxiaoNeural")
    parser.add_argument("--rate", type=int, choices=range(-50, 101), default=0, metavar="-50..100", help="语速百分比")
    parser.add_argument("--volume", type=ranged_float(0, 1), default=1.0)
    parser.add_argument("--expire", type=ranged_float(1, 60), default=8.0, help="未播放语音过期秒数")
    parser.add_argument("--dedupe", type=ranged_float(0, 120), default=12.0)
    parser.add_argument("--queue", type=int, choices=range(1, 11), default=3, metavar="1..10")
    parser.add_argument("--silence-db", type=ranged_float(-100, 0), default=-65.0)
    parser.add_argument("--gain", type=ranged_float(0.1, 10), default=1.0)
    parser.add_argument("--sensitivity", type=int, choices=(0, 1, 2), default=2)
    parser.add_argument("--list-devices", action="store_true")
    parser.add_argument("--list-voices", action="store_true")
    parser.add_argument("--preview", action="store_true", help="播报测试，不需要资源包")
    parser.add_argument("--json", action="store_true", help="输出 JSON Lines 到 stdout")
    parser.add_argument("--debug", action="store_true")
    args = parser.parse_args(argv)
    try:
        if sum((args.list_devices, args.list_voices, args.preview)) > 1:
            raise ValueError("请选择一个独立操作")
        if args.list_devices:
            if sys.platform != "darwin" or not shutil.which("ffmpeg"):
                raise ValueError("列出设备需要 macOS 和 ffmpeg")
            # AVFoundation prints its device list to stderr and normally returns nonzero.
            proc = subprocess.run([shutil.which("ffmpeg"), "-hide_banner", "-f", "avfoundation",
                                   "-list_devices", "true", "-i", ""],
                                  stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, timeout=15)
            print(proc.stdout, end="")
            return 0 if "AVFoundation audio devices" in proc.stdout else 1
        if args.list_voices:
            if sys.platform != "darwin":
                raise ValueError("列出音色需要 macOS")
            return subprocess.run(["/usr/bin/say", "-v", "?"], check=False).returncode
        if args.preview:
            if sys.platform != "darwin" or args.tts == "off":
                raise ValueError("试听需要 macOS 并开启语音")
            ok = SpeechPlayer(args).play(Speech(PREVIEW, time.monotonic() + 25))
            if not ok:
                raise ValueError("试听失败，请检查中文语音是否安装")
            return 0
        return recognize(args)
    except KeyboardInterrupt:
        warn("已停止。")
        return 130
    except (ValueError, OSError, sqlite3.Error, subprocess.SubprocessError) as exc:
        warn(f"错误：{exc}")
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
