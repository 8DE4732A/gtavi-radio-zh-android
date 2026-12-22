#!/usr/bin/env python3
"""Local Edge TTS relay; deploy behind an HTTPS, access-restricted reverse proxy."""
import asyncio
import json
import logging
from http.server import BaseHTTPRequestHandler, HTTPServer

import edge_tts

VOICES = {"zh-CN-XiaoxiaoNeural", "zh-CN-YunxiNeural", "zh-CN-YunyangNeural"}


async def synthesize(text, voice, rate):
    output = bytearray()
    async for chunk in edge_tts.Communicate(text, voice, rate=f"{rate:+d}%").stream():
        if chunk["type"] == "audio":
            output.extend(chunk["data"])
            if len(output) > 1_000_000:
                raise ValueError("audio output too large")
    if not output:
        raise ValueError("empty audio")
    return output


class Handler(BaseHTTPRequestHandler):
    def setup(self):
        self.request.settimeout(8)
        super().setup()

    def do_POST(self):
        if self.path != "/speak":
            self.send_error(404)
            return
        try:
            length = int(self.headers.get("Content-Length", "0"))
            if not 0 < length <= 4096:
                raise ValueError()
            payload = json.loads(self.rfile.read(length))
            text = payload["text"]
            voice = payload["voice"]
            rate = payload["rate"]
            if (
                not isinstance(text, str) or not 0 < len(text.strip()) <= 500
                or voice not in VOICES or type(rate) is not int or not -40 <= rate <= 60
            ):
                raise ValueError()
        except (ValueError, KeyError, TypeError):
            self.send_error(400)
            return
        try:
            audio = asyncio.run(asyncio.wait_for(synthesize(text, voice, rate), timeout=5))
        except Exception as exc:  # Do not log any subtitle text.
            logging.warning("Edge synthesis failed: %s", type(exc).__name__)
            self.send_error(502)
            return
        self.send_response(200)
        self.send_header("Content-Type", "audio/mpeg")
        self.send_header("Content-Length", str(len(audio)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(audio)

    def log_message(self, format, *args):
        pass


if __name__ == "__main__":
    with HTTPServer(("127.0.0.1", 18767), Handler) as server:
        server.serve_forever()
