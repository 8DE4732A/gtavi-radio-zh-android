"""Asset-free tests. The synthetic waveform is a diagnostic signal, not game audio."""
import array
import json
import math
import os
from pathlib import Path
import random
import shutil
import sqlite3
import struct
import subprocess
import sys
import tempfile
import threading
import unittest
from unittest.mock import Mock, patch
import zlib

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))
import gtavi_cli as cli

ENGINE = Path(os.environ.get("GTAVI_ENGINE", ROOT / "build/gtavi_pcm_engine"))
SCRIPT = ROOT / "gtavi_cli.py"


def make_db(pack, canonical=True, duration=4.0):
    with sqlite3.connect(pack / "subtitles.sqlite") as db:
        if canonical:
            db.executescript("CREATE TABLE tracks(n INTEGER PRIMARY KEY,duration REAL,canon_id INTEGER);"
                             "CREATE TABLE cue(canon_id INTEGER,a REAL,b REAL,src TEXT,zh TEXT,speaker TEXT);")
            db.execute("INSERT INTO tracks VALUES(1,?,42)", (duration,))
            index = 42
        else:
            db.executescript("CREATE TABLE tracks(n INTEGER PRIMARY KEY,duration REAL);"
                             "CREATE TABLE cue(n INTEGER,a REAL,b REAL,src TEXT,zh TEXT,speaker TEXT);")
            db.execute("INSERT INTO tracks VALUES(1,?)", (duration,))
            index = 1
        db.execute("INSERT INTO cue VALUES(?,0,?,'Synthetic check','合成测试警情','测试员')", (index, duration))


def write_index(pack, hashes):
    bits, frame_bits = 20, 10
    entries = sorted(set((h, (1 << frame_bits) | t) for t, h in hashes if 0 <= t < 1024))
    # Count per bucket then prefix sum.
    offsets = array.array("I", [0]) * ((1 << bits) + 1)
    for h, _ in entries:
        offsets[h + 1] += 1
    total = 0
    for i in range(len(offsets)):
        total += offsets[i]
        offsets[i] = total
    if sys.byteorder != "little":
        offsets.byteswap()
    off = (64 + len(offsets) * 4 + 7) // 8 * 8
    header = struct.pack("<8s10I2Q", b"GSFPIDX1", 1, 11025, 512, 256, 70, bits,
                         frame_bits, 1000, 1, 0, len(entries), off)
    with open(pack / "fp_index.bin", "wb") as f:
        f.write(header)
        f.write(offsets.tobytes())
        f.write(b"\0" * (off - f.tell()))
        for _, posting in entries:
            f.write(struct.pack("<I", posting))


def empty_pack(pack):
    make_db(pack)
    write_index(pack, [])
    (pack / "dct.entries.bin").write_bytes(struct.pack("<QI", 0, 0) * 2)
    (pack / "dct.packets.bin").write_bytes(b"")


def diagnostic_wave(rate, duration=4.0):
    rng = random.Random(1024)
    segment = 0.17
    bands = [(rng.uniform(350, 2800), rng.uniform(400, 3100), rng.uniform(300, 2600))
             for _ in range(math.ceil(duration / segment) + 1)]
    out = []
    for i in range(round(rate * duration)):
        t = i / rate
        n = int(t / segment)
        local = t - n * segment
        envelope = min(1.0, local / 0.012, (segment - local) / 0.012)
        f, g, h = bands[n]
        out.append(0.30 * envelope * (math.sin(2 * math.pi * (f * local + 120 * local * local))
                                     + 0.6 * math.sin(2 * math.pi * (g * local - 250 * local * local))
                                     + 0.35 * math.sin(2 * math.pi * h * local)))
    return out


def wvt_packet(wave):
    # Match the reference template prefilter and encode full-width WVT1.
    sos = [
        (0.15049729714039098, 0.30099459428078196, 0.15049729714039098, 0.35034485777032909, 0.07844557986354192),
        (1, 2, 1, 0.6070620404933107, 0.51771702633852157),
        (1, -2, 1, -1.6795303655842622, 0.70993716564631248),
        (1, -2, 1, -1.8589185225188471, 0.88718267120670746),
    ]
    z1, z2 = [0.0] * 4, [0.0] * 4
    filtered = []
    prev = 0.0
    for x in wave:
        for j, (b0, b1, b2, a1, a2) in enumerate(sos):
            y = b0 * x + z1[j]
            z1[j], z2[j] = b1 * x - a1 * y + z2[j], b2 * x - a2 * y
            x = y
        filtered.append(x - 0.9 * prev)
        prev = x
    width = 176
    blocks = math.ceil(len(wave) / width)
    basis = [[math.sqrt((1 if k == 0 else 2) / width)
              * math.cos(math.pi * k * (i + 0.5) / width) for i in range(width)] for k in range(width)]
    scales, values = bytearray(), bytearray()
    for start in range(0, len(wave), width):
        block = filtered[start:start + width]
        block += [0.0] * (width - len(block))
        coefs = [sum(x * y for x, y in zip(row, block)) for row in basis]
        scale = max(0.00001, max(map(abs, coefs)) / 7)
        packed = struct.pack("<e", scale)
        scales.extend(packed)
        scale, = struct.unpack("<e", packed)
        quant = [max(0, min(14, round(c / scale) + 7)) for c in coefs]
        values.extend(a | (b << 4) for a, b in zip(quant[::2], quant[1::2]))
    payload = bytes(2 * blocks) + scales + values
    return struct.pack("<4sBBHIIHH", b"WVT1", 0, 4, width, len(wave), blocks, width, 4) + zlib.compress(payload)


def positive_pack(pack):
    make_db(pack)
    test_engine = ENGINE.parent / "native" / "test_engine"
    wave = diagnostic_wave(11025)
    raw = pack / "diagnostic.f32"
    raw.write_bytes(struct.pack(f"<{len(wave)}f", *wave))
    lines = subprocess.check_output([str(test_engine), "extract", str(raw)], text=True, timeout=20)
    hashes = [tuple(map(int, line.split())) for line in lines.splitlines()]
    assert len(hashes) > 30, "Diagnostic waveform has too few fingerprints"
    write_index(pack, hashes)
    packet = wvt_packet(wave)
    (pack / "dct.entries.bin").write_bytes(struct.pack("<QI", 0, 0) + struct.pack("<QI", 0, len(packet)))
    (pack / "dct.packets.bin").write_bytes(packet)
    captured = diagnostic_wave(48000)
    return struct.pack(f"<{len(captured)}h", *(round(x * 32767) for x in captured))


class CliTests(unittest.TestCase):
    def test_canonical_and_legacy_lookup_readonly(self):
        for canonical in (True, False):
            with self.subTest(canonical=canonical), tempfile.TemporaryDirectory() as tmp:
                pack_path = Path(tmp) / "police"
                pack_path.mkdir()
                make_db(pack_path, canonical)
                for f in cli.REQUIRED:
                    (pack_path / f).touch()
                pack = cli.PolicePack(Path(tmp))
                try:
                    self.assertEqual(pack.find(1, 1.0)[1].zh, "合成测试警情")
                    self.assertIsNone(pack.find(1, 4.1))
                    self.assertIsNotNone(pack.find(1, 4.1, late=True))
                    self.assertIsNone(pack.find(1, 4.6, late=True))
                    with self.assertRaises(sqlite3.OperationalError):
                        pack.db.execute("DELETE FROM tracks")
                    durations = Path(tmp) / "durations"
                    pack.write_durations(durations)
                    self.assertEqual(durations.read_text().splitlines(), ["2", "0", "4"])
                finally:
                    pack.close()

    def test_event_gate(self):
        detector = cli.CueEvents()
        cue = cli.Cue(0.0, 3.0, "check", "测试", "unit")
        pack = Mock()
        pack.find.return_value = (0, cue)
        snap = cli.Snapshot.parse("2\t0\t1\t1.5\t3\t12\t0.8\t-20\t10\t2\t1")
        self.assertIsNotNone(detector.update(snap, pack))
        self.assertIsNone(detector.update(snap, pack))
        self.assertIsNone(detector.update(cli.dataclasses.replace(snap, state=1), pack))
        self.assertIsNone(detector.update(cli.dataclasses.replace(snap, lib=1), pack))
        self.assertIsNotNone(detector.update(snap, pack))

    def test_dedupe(self):
        now = [0.0]
        recent = cli.Recent(12, lambda: now[0])
        cue = cli.Cue(0, 1, "synthetic", "测试 警情", "")
        self.assertTrue(recent.accept(cue))
        self.assertFalse(recent.accept(cli.dataclasses.replace(cue, zh="测试  警情")))
        now[0] = 12
        self.assertTrue(recent.accept(cue))

    def test_queue_drops_oldest_and_expired(self):
        now = [0.0]
        entered, release = threading.Event(), threading.Event()
        class Player:
            stopped = threading.Event()
            spoken = []
            def play(self, item):
                self.spoken.append(item.text)
                if item.text == "first":
                    entered.set()
                    release.wait(2)
                return True
        player = Player()
        q = cli.SpeechQueue(player, ttl=5, limit=2, clock=lambda: now[0])
        try:
            q.offer("first")
            self.assertTrue(entered.wait(2))
            q.offer("drop")
            q.offer("expire")
            q.offer("expire too")
            now[0] = 6
            q.offer("new")
        finally:
            release.set()
            q.close(drain=True)
        self.assertEqual(player.spoken, ["first", "new"])

    def test_edge_fallback_and_expiry_before_playback(self):
        args = cli.argparse.Namespace(tts="edge", edge_voice="zh-CN-Test", rate=0, voice="Tingting", volume=0.5)
        now = [1.0]
        player = cli.SpeechPlayer(args, lambda: now[0])
        calls = []
        def fake_run(cmd, deadline, limit, start_deadline=None):
            calls.append(cmd)
            if cmd[0].endswith("edge-tts"):
                return False
            if cmd[0].endswith("say"):
                Path(cmd[cmd.index("-o") + 1]).touch()
                return True
            return True
        with patch.object(cli.shutil, "which", return_value="/test/edge-tts"), patch.object(player, "_run", side_effect=fake_run):
            self.assertTrue(player.play(cli.Speech("中文测试", 5)))
            self.assertEqual([Path(cmd[0]).name for cmd in calls], ["edge-tts", "say", "afplay"])
            self.assertEqual(calls[-1][2], "0.5")
            now[0] = 6
            self.assertFalse(player.play(cli.Speech("expired", 5)))
            self.assertEqual(len(calls), 3)
        # Synthesis that finishes after the deadline must never start playback.
        now[0] = 1.0
        calls.clear()
        def slow_synthesis(cmd, deadline, limit, start_deadline=None):
            ok = fake_run(cmd, deadline, limit, start_deadline)
            if cmd[0].endswith("say"):
                now[0] = 6.0
            return ok
        with patch.object(cli.shutil, "which", return_value="/test/edge-tts"), patch.object(player, "_run", side_effect=slow_synthesis):
            self.assertFalse(player.play(cli.Speech("中文测试", 5)))
        self.assertEqual([Path(cmd[0]).name for cmd in calls], ["edge-tts", "say"])

    def run_cli(self, pack, pcm, *args):
        return subprocess.run([sys.executable, str(SCRIPT), "--engine", str(ENGINE), "--pack", str(pack),
                               "--stdin", "--tts", "off", "--json", *args],
                              input=pcm, capture_output=True, timeout=60)

    @unittest.skipUnless(ENGINE.is_file(), "build the PCM engine first")
    def test_silence_and_corrupt_pcm_full_path(self):
        with tempfile.TemporaryDirectory() as tmp:
            pack = Path(tmp)
            empty_pack(pack)
            run = self.run_cli(pack, bytes(48000 * 2 * 2), "--debug")
            self.assertEqual(run.returncode, 0, run.stderr.decode())
            self.assertEqual(run.stdout, b"")
            self.assertIn(b"1.2s", run.stderr)
            broken = self.run_cli(pack, b"\x01")
            self.assertNotEqual(broken.returncode, 0)
            self.assertIn(b"Truncated PCM frame", broken.stderr)

    @unittest.skipUnless(ENGINE.is_file(), "build the PCM engine first")
    def test_positive_synthetic_full_path(self):
        with tempfile.TemporaryDirectory() as tmp:
            pack = Path(tmp)
            pcm = positive_pack(pack)
            run = self.run_cli(pack, pcm, "--debug")
            self.assertEqual(run.returncode, 0, run.stderr.decode())
            events = [json.loads(line) for line in run.stdout.splitlines()]
            self.assertEqual(len(events), 1, run.stderr.decode())
            self.assertEqual(events[0]["type"], "police")
            self.assertEqual(events[0]["zh"], "合成测试警情")

    @unittest.skipUnless(ENGINE.is_file() and shutil.which("ffmpeg"), "requires PCM engine and ffmpeg")
    def test_file_input_pipeline(self):
        import wave
        with tempfile.TemporaryDirectory() as tmp:
            pack = Path(tmp)
            empty_pack(pack)
            path = pack / "diagnostic input.wav"
            with wave.open(str(path), "wb") as audio:
                audio.setparams((2, 2, 44100, 22050, "NONE", "not compressed"))
                audio.writeframes(bytes(22050 * 4))
            command = [sys.executable, str(SCRIPT), "--engine", str(ENGINE), "--pack", str(pack),
                       "--file", str(path), "--tts", "off", "--json"]
            run = subprocess.run(command, capture_output=True, timeout=15)
            self.assertEqual(run.returncode, 0, run.stderr.decode())
            self.assertEqual(run.stdout, b"")

    @unittest.skipUnless(ENGINE.is_file(), "build the PCM engine first")
    def test_pack_corruption_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            pack = Path(tmp)
            empty_pack(pack)
            (pack / "fp_index.bin").write_bytes(b"broken")
            run = self.run_cli(pack, bytes(48000 * 2))
            self.assertNotEqual(run.returncode, 0)
            self.assertIn(b"Police pack could not open", run.stderr)


if __name__ == "__main__":
    unittest.main()
