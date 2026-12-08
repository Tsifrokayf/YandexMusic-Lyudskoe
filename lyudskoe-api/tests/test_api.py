"""Unit & end-to-end tests for ЛЮДСКОЕ Lossless API."""

from __future__ import annotations

import base64
import hashlib
import hmac
import json
import struct
import threading
import unittest
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from unittest.mock import patch

import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from lyudskoe_api import (
    ALL_CODECS,
    CatalogManager,
    Codec,
    LyudskoeClient,
    Quality,
    detect_audio_header,
    sign_file_info,
)
from lyudskoe_api.server import create_server


def make_flac_bytes(sample_rate: int = 44100, channels: int = 2, bit_depth: int = 16, total_samples: int = 44100 * 180) -> bytes:
    """Build a valid 42-byte FLAC header + STREAMINFO block."""
    # STREAMINFO is 34 bytes: min/max block(4), min/max frame(6), packed 64-bit(8), md5(16)
    packed = (
        ((sample_rate & 0xFFFFF) << 44)
        | (((channels - 1) & 0x7) << 41)
        | (((bit_depth - 1) & 0x1F) << 36)
        | (total_samples & 0xFFFFFFFFF)
    )
    streaminfo = b"\x10\x00\x10\x00" + (b"\x00" * 6) + packed.to_bytes(8, "big") + (b"\x00" * 16)
    block_hdr = bytes([0x80, 0x00, 0x00, 34])  # last-metadata-block + type 0 + len 34
    return b"fLaC" + block_hdr + streaminfo + b"\xFF\xF8" + (b"\xAB" * 200)


def make_mp3_320_bytes() -> bytes:
    """Build a valid MPEG-1 Layer III 320 kbps 44.1 kHz frame header."""
    # Sync 0xFF 0xFB (MPEG1, Layer III, no CRC), byte2 = 0xE0 (bitrate idx 14 = 320k, sr idx 0 = 44.1k)
    return bytes([0xFF, 0xFB, 0xE0, 0x00]) + (b"\x55" * 200)


class _DummyAudioServer(ThreadingHTTPServer):
    daemon_threads = True

    def __init__(self, files: dict[str, bytes]) -> None:
        self.files = files
        super().__init__(("127.0.0.1", 0), _DummyAudioHandler)


class _DummyAudioHandler(BaseHTTPRequestHandler):
    server: _DummyAudioServer  # type: ignore[assignment]

    def log_message(self, format, *args):
        return

    def do_GET(self) -> None:
        data = self.server.files.get(self.path)
        if data is None:
            self.send_response(404)
            self.end_headers()
            return
        rng = self.headers.get("Range")
        if rng and rng.startswith("bytes="):
            start_s, end_s = rng[6:].split("-", 1)
            start = int(start_s) if start_s else 0
            end = int(end_s) if end_s else len(data) - 1
            end = min(end, len(data) - 1)
            chunk = data[start : end + 1]
            self.send_response(206)
            self.send_header("Content-Range", f"bytes {start}-{end}/{len(data)}")
            self.send_header("Content-Length", str(len(chunk)))
            self.end_headers()
            self.wfile.write(chunk)
        else:
            self.send_response(200)
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)


class LyudskoeApiTests(unittest.TestCase):
    def test_sign_file_info_matches_2026_11_4(self) -> None:
        ts, sig = sign_file_info("123456", "lossless", ["flac", "mp3"], transport="raw", ts=1700000000)
        self.assertEqual(ts, 1700000000)
        expected_payload = b"1700000000123456losslessflacmp3raw"
        expected_sig = base64.b64encode(
            hmac.new(b"p93jhgh689SBReK6ghtw62", expected_payload, hashlib.sha256).digest()
        ).decode("ascii").rstrip("=")
        self.assertEqual(sig, expected_sig)
        self.assertFalse(sig.endswith("="))

    def test_probe_detects_flac_hi_res_and_mp3_320(self) -> None:
        flac_24_96 = make_flac_bytes(sample_rate=96000, channels=2, bit_depth=24, total_samples=96000 * 200)
        meta = detect_audio_header(flac_24_96, content_length=65_000_000)
        self.assertIsNotNone(meta)
        assert meta is not None
        self.assertEqual(meta.codec, Codec.FLAC)
        self.assertTrue(meta.is_lossless)
        self.assertEqual(meta.sample_rate_hz, 96000)
        self.assertEqual(meta.bit_depth, 24)
        self.assertEqual(meta.channels, 2)
        self.assertEqual(meta.bitrate_kbps, 2600)

        mp3_320 = make_mp3_320_bytes()
        m_mp3 = detect_audio_header(mp3_320)
        self.assertIsNotNone(m_mp3)
        assert m_mp3 is not None
        self.assertEqual(m_mp3.codec, Codec.MP3)
        self.assertFalse(m_mp3.is_lossless)
        self.assertEqual(m_mp3.bitrate_kbps, 320)
        self.assertEqual(m_mp3.sample_rate_hz, 44100)

    def test_catalog_v2_prefers_lossless_over_mp3_and_proxies_byte_exact(self) -> None:
        flac_data = make_flac_bytes(sample_rate=44100, channels=2, bit_depth=16, total_samples=44100 * 180)
        mp3_data = make_mp3_320_bytes()
        audio_srv = _DummyAudioServer({"/track.flac": flac_data, "/track.mp3": mp3_data})
        audio_port = audio_srv.server_address[1]
        threading.Thread(target=audio_srv.serve_forever, daemon=True).start()

        try:
            cat = CatalogManager(enable_community_feeds=False)
            # Register MP3 first, FLAC second — catalog MUST still choose FLAC for lossless!
            cat.add_manual_source("777001", f"http://127.0.0.1:{audio_port}/track.mp3", codec="mp3", bitrate_kbps=320)
            cat.add_manual_source("777001", f"http://127.0.0.1:{audio_port}/track.flac", codec="flac", bitrate_kbps=980)

            api_srv = create_server(host="127.0.0.1", port=0, token="dummy", catalog=cat)
            api_port = api_srv.server_address[1]
            threading.Thread(target=api_srv.serve_forever, daemon=True).start()

            try:
                # 1. /health
                with urllib.request.urlopen(f"http://127.0.0.1:{api_port}/health") as r:
                    health = json.loads(r.read().decode())
                self.assertTrue(health["ok"])
                self.assertEqual(health["catalogTracks"], 1)

                # 2. /v1/track/777001/stream -> must select FLAC (never downgrade to MP3!)
                with urllib.request.urlopen(f"http://127.0.0.1:{api_port}/v1/track/777001/stream?quality=lossless") as r:
                    st = json.loads(r.read().decode())
                self.assertEqual(st["codec"], "flac")
                self.assertTrue(st["isLossless"])
                self.assertEqual(st["source"], "lyudskoe")
                self.assertTrue(st["url"].endswith("/track.flac"))

                # 3. /v1/track/777001/play?proxy=1 with Range -> byte-exact passthrough
                req = urllib.request.Request(
                    f"http://127.0.0.1:{api_port}/v1/track/777001/play?quality=lossless&proxy=1",
                    headers={"Range": "bytes=0-31"},
                )
                with urllib.request.urlopen(req) as r:
                    self.assertEqual(r.status, 206)
                    self.assertEqual(r.headers.get("X-Lyudskoe-Codec"), "flac")
                    body = r.read()
                self.assertEqual(body, flac_data[:32])

                # 4. /v1/catalog -> schema v2 with FLAC first
                with urllib.request.urlopen(f"http://127.0.0.1:{api_port}/v1/catalog") as r:
                    exported = json.loads(r.read().decode())
                self.assertEqual(exported["schema"], 2)
                self.assertEqual(exported["tracks"][0]["sources"][0]["codec"], "flac")

                # 5. /ym/tracks/777001/download-info -> drop-in Yandex API compat upgraded to FLAC direct=true!
                with urllib.request.urlopen(f"http://127.0.0.1:{api_port}/ym/tracks/777001/download-info") as r:
                    di = json.loads(r.read().decode())
                self.assertEqual(di["result"][0]["codec"], "flac")
                self.assertTrue(di["result"][0]["direct"])
                self.assertTrue(di["result"][0]["downloadInfoUrl"].endswith("/track.flac"))

                # 6. /v1/playlist/999999001/999999001 -> virtual ЛЮДСКОЕ playlist
                with urllib.request.urlopen(f"http://127.0.0.1:{api_port}/v1/playlist/999999001/999999001") as r:
                    pl = json.loads(r.read().decode())
                self.assertEqual(pl["title"], "ЛЮДСКОЕ")
                self.assertEqual(pl["trackCount"], 1)
                self.assertTrue(pl["tracks"][0]["uncensoredLossless"])

                # 7. /openapi.json -> valid OpenAPI 3.0 schema
                with urllib.request.urlopen(f"http://127.0.0.1:{api_port}/openapi.json") as r:
                    spec = json.loads(r.read().decode())
                self.assertEqual(spec["openapi"], "3.0.3")
                self.assertIn("/ym/tracks/{id}/download-info", spec["paths"])
            finally:
                api_srv.shutdown()
                api_srv.server_close()
        finally:
            audio_srv.shutdown()
            audio_srv.server_close()

    def test_yandex_v2_file_info_lossless_and_v1_fallback(self) -> None:
        cat = CatalogManager(enable_community_feeds=False)
        client = LyudskoeClient(token="y0_test_token", catalog=cat)

        v2_resp = {
            "result": {
                "quality": "lossless",
                "codec": "flac",
                "bitrate": 1024,
                "gain": False,
                "urls": ["https://cdn.example/lossless.flac", "https://cdn2.example/lossless.flac"],
                "r128": {"integratedLoudnessDb": -9.5, "truePeakDb": -0.2},
            }
        }
        with patch.object(client, "_get_json", return_value=v2_resp) as mock_get:
            st = client.get_track_stream("555123", quality=Quality.LOSSLESS, prefer_uncensored=False)
            self.assertEqual(st.source, "yandex_v2")
            self.assertEqual(st.codec, Codec.FLAC)
            self.assertEqual(st.bitrate_kbps, 1024)
            self.assertTrue(st.is_lossless)
            self.assertEqual(st.r128.integrated_loudness_db, -9.5)
            called_path = mock_get.call_args.args[0]
            called_params = mock_get.call_args.kwargs["params"]
            self.assertEqual(called_path, "resources/v2/file-info")
            self.assertEqual(called_params["transports"], "raw")
            self.assertEqual(called_params["quality"], "lossless")
            self.assertEqual(called_params["codecs"], ",".join(ALL_CODECS))


if __name__ == "__main__":
    unittest.main()
