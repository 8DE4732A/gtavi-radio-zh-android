"""Local relay contract tests; no Edge service or game resources required."""
import http.client
import importlib.util
import json
from pathlib import Path
import sys
import threading
import types
import unittest
from unittest.mock import patch


class FakeSpeech:
    def __init__(self, text, voice, rate):
        if (text, voice, rate) != ("测试", "zh-CN-XiaoxiaoNeural", "+10%"):
            raise ValueError("Unexpected synthesis input")

    async def stream(self):
        yield {"type": "WordBoundary"}
        yield {"type": "audio", "data": b"ID3synthetic"}


spec = importlib.util.spec_from_file_location("relay", Path(__file__).with_name("edge_tts_relay.py"))
relay = importlib.util.module_from_spec(spec)
with patch.dict(sys.modules, {"edge_tts": types.SimpleNamespace(Communicate=FakeSpeech)}):
    spec.loader.exec_module(relay)


class RelayTest(unittest.TestCase):
    def setUp(self):
        self.server = relay.HTTPServer(("127.0.0.1", 0), relay.Handler)
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()

    def tearDown(self):
        self.server.shutdown()
        self.thread.join()
        self.server.server_close()

    def request(self, text="测试", voice="zh-CN-XiaoxiaoNeural", rate=10):
        host, port = self.server.server_address
        connection = http.client.HTTPConnection(host, port, timeout=2)
        try:
            connection.request(
                "POST", "/speak", body=json.dumps({"text": text, "voice": voice, "rate": rate}),
                headers={"Content-Type": "application/json"},
            )
            response = connection.getresponse()
            return response.status, response.getheader("Content-Type"), response.read()
        finally:
            connection.close()

    def test_forwards_valid_synthetic_text_and_returns_mp3(self):
        self.assertEqual(self.request(), (200, "audio/mpeg", b"ID3synthetic"))

    def test_rejects_invalid_inputs(self):
        for invalid in ({"voice": "invalid"}, {"rate": True}, {"rate": 100}, {"text": "  "}):
            with self.subTest(invalid=invalid):
                self.assertEqual(self.request(**invalid)[0], 400)


if __name__ == "__main__":
    unittest.main()
