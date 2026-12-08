"""Zero-dependency threaded HTTP REST API, OpenAPI 3.0 & drop-in /ym Lossless Proxy."""

from __future__ import annotations

import json
import re
import urllib.error
import urllib.parse
import urllib.request
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any, Dict, Optional, Tuple

from .catalog import CatalogManager
from .client import LyudskoeApiError, LyudskoeClient
from .models import Quality

_YM_DOWNLOAD_INFO_RE = re.compile(r"^/tracks/(\d+(?::\d+)?)/download-info$")


def build_openapi_spec(base_url: str = "http://127.0.0.1:8765") -> Dict[str, Any]:
    return {
        "openapi": "3.0.3",
        "info": {
            "title": "ЛЮДСКОЕ Lossless API",
            "version": "1.1.0",
            "description": (
                "Lossless Yandex Music API (/resources/v2/file-info + multi-quality ЛЮДСКОЕ catalog) "
                "and drop-in /ym proxy for third-party apps. Requires the user's own Yandex Plus OAuth token."
            ),
        },
        "servers": [{"url": base_url}],
        "components": {
            "securitySchemes": {
                "YandexOAuth": {
                    "type": "apiKey",
                    "in": "header",
                    "name": "Authorization",
                    "description": "Format: OAuth <your_yandex_plus_token>",
                }
            }
        },
        "security": [{"YandexOAuth": []}],
        "paths": {
            "/health": {"get": {"summary": "Health & capabilities"}},
            "/v1/me": {"get": {"summary": "Authenticated account & Yandex Plus status"}},
            "/v1/likes": {"get": {"summary": "User liked tracks with uncensored flags"}},
            "/v1/playlists": {"get": {"summary": "User playlists + virtual ЛЮДСКОЕ playlist"}},
            "/v1/playlist/{owner}/{kind}": {"get": {"summary": "Playlist tracks"}},
            "/v1/album/{album_id}": {"get": {"summary": "Album tracks"}},
            "/v1/wave": {"get": {"summary": "Моя волна (rotor station tracks)"}},
            "/v1/search": {"get": {"summary": "Search tracks annotated with uncensored availability"}},
            "/v1/track/{id}/info": {"get": {"summary": "Track metadata"}},
            "/v1/track/{id}/stream": {"get": {"summary": "Lossless stream URL, codec, bitrate & r128"}},
            "/v1/track/{id}/play": {"get": {"summary": "302 redirect or byte-exact Range proxy (?proxy=1)"}},
            "/v1/track/{id}/lyrics": {"get": {"summary": "Uncensored synced/plain lyrics (LRCLIB)"}},
            "/v1/catalog": {"get": {"summary": "Unified multi-quality Catalog v2 JSON"}},
            "/ym/tracks/{id}/download-info": {
                "get": {
                    "summary": "Drop-in Yandex API compat endpoint upgraded to Lossless FLAC (direct=true)"
                }
            },
        },
    }


class LyudskoeHTTPServer(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True

    def __init__(self, server_address: Tuple[str, int], client: LyudskoeClient) -> None:
        self.client = client
        super().__init__(server_address, LyudskoeRequestHandler)


class LyudskoeRequestHandler(BaseHTTPRequestHandler):
    server: LyudskoeHTTPServer  # type: ignore[assignment]
    protocol_version = "HTTP/1.1"

    def log_message(self, format: str, *args: Any) -> None:
        return

    def _send_json(self, status: int, payload: Any) -> None:
        body = json.dumps(payload, ensure_ascii=False, indent=2).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(body)

    def _send_bytes(self, status: int, body: bytes, content_type: str = "application/json; charset=utf-8") -> None:
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Access-Control-Allow-Origin", "*")
        self.end_headers()
        self.wfile.write(body)

    def _token_from_request(self) -> Optional[str]:
        auth = self.headers.get("Authorization")
        if auth:
            return auth.strip()
        return self.headers.get("X-Yandex-Token")

    def do_OPTIONS(self) -> None:
        self.send_response(HTTPStatus.NO_CONTENT)
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
        self.send_header("Access-Control-Allow-Headers", "Authorization, X-Yandex-Token, Content-Type, Range")
        self.send_header("Content-Length", "0")
        self.end_headers()

    def do_POST(self) -> None:
        parsed = urllib.parse.urlsplit(self.path)
        path = parsed.path.rstrip("/") or "/"
        if path.startswith("/ym/"):
            self._handle_ym_dropin("POST", path[3:], parsed.query)
            return
        self._send_json(405, {"error": "POST is only supported on drop-in /ym/* proxy routes"})

    def do_GET(self) -> None:
        parsed = urllib.parse.urlsplit(self.path)
        path = parsed.path.rstrip("/") or "/"
        qs = urllib.parse.parse_qs(parsed.query)

        # Drop-in transparent Yandex Music API proxy with Lossless FLAC upgrade (/ym/...)
        if path.startswith("/ym/"):
            self._handle_ym_dropin("GET", path[3:], parsed.query)
            return

        def qget(name: str, default: Optional[str] = None) -> Optional[str]:
            vals = qs.get(name)
            return vals[0] if vals else default

        def qbool(name: str, default: bool) -> bool:
            v = qget(name)
            if v is None:
                return default
            return v.strip().lower() in ("1", "true", "yes", "on")

        client = self.server.client
        token = self._token_from_request()

        try:
            if path in ("/", "/health"):
                self._send_json(
                    200,
                    {
                        "ok": True,
                        "service": "lyudskoe-lossless-api",
                        "version": "1.1.0",
                        "catalogTracks": client.catalog.track_count if client.catalog else 0,
                        "hasDefaultToken": bool(client.token),
                        "openapi": "/openapi.json",
                        "dropInYandexBaseUrl": "/ym",
                        "endpoints": [
                            "/v1/me",
                            "/v1/likes?limit=100&offset=0",
                            "/v1/playlists",
                            "/v1/playlist/{owner}/{kind}",
                            "/v1/album/{album_id}",
                            "/v1/wave",
                            "/v1/search?q=...",
                            "/v1/track/{id}/info",
                            "/v1/track/{id}/stream?quality=lossless&uncensored=1",
                            "/v1/track/{id}/play?quality=lossless&uncensored=1&proxy=0",
                            "/v1/track/{id}/lyrics",
                            "/v1/catalog?track_id=...&limit=...",
                            "/ym/* (drop-in Yandex Music API proxy with automatic Lossless FLAC upgrade)",
                        ],
                    },
                )
                return

            if path == "/openapi.json":
                host_hdr = self.headers.get("Host") or f"{self.server.server_address[0]}:{self.server.server_address[1]}"
                self._send_json(200, build_openapi_spec(f"http://{host_hdr}"))
                return

            if path == "/v1/me":
                self._send_json(200, client.get_account_status(token_override=token))
                return

            if path == "/v1/likes":
                limit = int(qget("limit", "100") or "100")
                offset = int(qget("offset", "0") or "0")
                res = client.get_likes(
                    uid=qget("uid"),
                    limit=limit,
                    offset=offset,
                    resolve_metadata=qbool("meta", True),
                    token_override=token,
                )
                self._send_json(200, res)
                return

            if path == "/v1/playlists":
                res = client.get_playlists(
                    uid=qget("uid"),
                    include_lyudskoe=qbool("include_lyudskoe", True),
                    token_override=token,
                )
                self._send_json(200, res)
                return

            if path == "/v1/wave":
                res = client.get_wave(
                    station=qget("station", "user:onyourwave") or "user:onyourwave",
                    queue=qget("queue"),
                    token_override=token,
                )
                self._send_json(200, res)
                return

            if path == "/v1/catalog":
                if qbool("refresh", False):
                    client.catalog.ensure_loaded(force=True)
                else:
                    client.catalog.ensure_loaded(force=False)
                lim_raw = qget("limit")
                limit = int(lim_raw) if (lim_raw and lim_raw.isdigit()) else None
                self._send_json(200, client.catalog.export_catalog_v2(track_id=qget("track_id"), limit=limit))
                return

            if path == "/v1/search":
                q = (qget("q") or "").strip()
                if not q:
                    self._send_json(400, {"error": "Missing query parameter 'q'"})
                    return
                page = int(qget("page", "0") or "0")
                res = client.search(q, type_=qget("type", "track") or "track", page=page, token_override=token)
                self._send_json(200, res)
                return

            parts = [p for p in path.split("/") if p]

            # /v1/album/{album_id}
            if len(parts) == 3 and parts[0] == "v1" and parts[1] == "album":
                self._send_json(200, client.get_album(parts[2], token_override=token))
                return

            # /v1/playlist/{owner}/{kind}
            if len(parts) == 4 and parts[0] == "v1" and parts[1] == "playlist":
                self._send_json(200, client.get_playlist(parts[2], parts[3], token_override=token))
                return

            # /v1/track/{id}/{action}
            if len(parts) == 4 and parts[0] == "v1" and parts[1] == "track":
                track_id, action = parts[2], parts[3]

                if action == "info":
                    meta = client.get_track_info(track_id, token_override=token)
                    self._send_json(200, meta.to_dict())
                    return

                if action == "lyrics":
                    lyr = client.get_lyrics(
                        track_id,
                        artist=qget("artist"),
                        title=qget("title"),
                        token_override=token,
                    )
                    if not lyr:
                        self._send_json(404, {"error": "Lyrics not found", "trackId": track_id})
                        return
                    self._send_json(200, lyr.to_dict())
                    return

                if action in ("stream", "play"):
                    quality = Quality.parse(qget("quality", "lossless"))
                    codecs_raw = qget("codecs")
                    codecs = [c.strip() for c in codecs_raw.split(",") if c.strip()] if codecs_raw else None
                    prefer_uncensored = qbool("uncensored", True)
                    probe_uncensored = qbool("probe", True)
                    lossless_only = qbool("lossless_only", False)

                    stream = client.get_track_stream(
                        track_id,
                        quality=quality,
                        codecs=codecs,
                        prefer_uncensored=prefer_uncensored,
                        probe_uncensored=probe_uncensored,
                        lossless_only=lossless_only,
                        token_override=token,
                    )
                    if action == "stream":
                        self._send_json(200, stream.to_dict())
                        return

                    if not qbool("proxy", False):
                        self.send_response(HTTPStatus.FOUND)
                        self.send_header("Location", stream.url)
                        self.send_header("X-Lyudskoe-Codec", stream.codec.value)
                        self.send_header("X-Lyudskoe-Bitrate", str(stream.bitrate_kbps))
                        self.send_header("X-Lyudskoe-Source", stream.source)
                        self.send_header("Content-Length", "0")
                        self.end_headers()
                        return

                    self._proxy_audio(stream.url, stream.content_type, stream.codec.value, stream.bitrate_kbps)
                    return

            self._send_json(404, {"error": f"Unknown route: {path}"})
        except LyudskoeApiError as e:
            self._send_json(e.status_code or 502, {"error": str(e)})
        except Exception as e:
            self._send_json(500, {"error": f"Internal error: {e}"})

    def _handle_ym_dropin(self, method: str, ym_path: str, query: str) -> None:
        """Drop-in replacement for https://api.music.yandex.net for third-party clients.

        Any app using yandex-music-api (or custom Yandex Music REST calls) can set:
            base_url = "http://127.0.0.1:8765/ym"
        - /ym/tracks/{id}/download-info is automatically upgraded via /resources/v2/file-info
          (transport=raw, quality=lossless) + ЛЮДСКОЕ catalog and returned with direct=true
          so existing players stream true FLAC instead of MP3 192/320 without code changes!
        - All other endpoints pass straight through to api.music.yandex.net.
        """
        client = self.server.client
        token = self._token_from_request()
        qs = urllib.parse.parse_qs(query)

        try:
            # 1. Intercept legacy /tracks/{id}/download-info and upgrade to true Lossless FLAC!
            m = _YM_DOWNLOAD_INFO_RE.match(ym_path)
            if method == "GET" and m:
                track_id = m.group(1)
                q_param = (qs.get("quality") or ["lossless"])[0]
                uncensored = (qs.get("uncensored") or ["1"])[0].lower() in ("1", "true", "yes")
                stream = client.get_track_stream(
                    track_id,
                    quality=Quality.parse(q_param),
                    prefer_uncensored=uncensored,
                    token_override=token,
                )
                # Build Yandex-compatible download-info payload with direct=true (no XML round-trip needed)
                entries = [
                    {
                        "codec": stream.codec.value,
                        "gain": stream.gain,
                        "preview": False,
                        "downloadInfoUrl": stream.url,
                        "direct": True,
                        "bitrateInKbps": stream.bitrate_kbps,
                    }
                ]
                self._send_json(
                    200,
                    {
                        "invocationInfo": {
                            "req-id": "lyudskoe-lossless-dropin",
                            "hostname": "lyudskoe-api",
                            "exec-duration-millis": 1,
                        },
                        "result": entries,
                    },
                )
                return

            # 2. Intercept /resources/v2/file-info and /get-file-info to inject ЛЮДСКОЕ lossless/uncensored tracks
            if method == "GET" and ym_path in ("/resources/v2/file-info", "/get-file-info"):
                track_id = (qs.get("trackId") or [""])[0]
                q_param = (qs.get("quality") or ["lossless"])[0]
                if track_id:
                    if client.catalog.track_count == 0 and client.catalog.enable_community_feeds:
                        client.catalog.ensure_loaded()
                    if client.catalog.has_track(track_id):
                        lyud = client.catalog.resolve_stream(track_id, quality=Quality.parse(q_param))
                        if lyud is not None:
                            if ym_path == "/resources/v2/file-info":
                                self._send_json(
                                    200,
                                    {
                                        "invocationInfo": {"req-id": "lyudskoe-v2"},
                                        "result": {
                                            "quality": lyud.quality.value,
                                            "codec": lyud.codec.value,
                                            "bitrate": lyud.bitrate_kbps,
                                            "gain": False,
                                            "urls": lyud.urls,
                                        },
                                    },
                                )
                            else:
                                self._send_json(
                                    200,
                                    {
                                        "invocationInfo": {"req-id": "lyudskoe-v1"},
                                        "result": {
                                            "downloadInfo": {
                                                "quality": lyud.quality.value,
                                                "codec": lyud.codec.value,
                                                "bitrate": lyud.bitrate_kbps,
                                                "transport": "raw",
                                                "url": lyud.url,
                                                "urls": lyud.urls,
                                                "gain": False,
                                            }
                                        },
                                    },
                                )
                            return

            # 3. Pass all other standard Yandex Music API requests straight through
            body: Optional[bytes] = None
            ct = self.headers.get("Content-Type")
            cl = self.headers.get("Content-Length")
            if method == "POST" and cl and cl.isdigit():
                body = self.rfile.read(int(cl))
            status, headers, raw = client.proxy_yandex_api(
                method=method,
                path=ym_path,
                query=query,
                body=body,
                content_type=ct,
                token_override=token,
            )
            self._send_bytes(status, raw, headers.get("Content-Type") or "application/json; charset=utf-8")
        except LyudskoeApiError as e:
            self._send_json(e.status_code or 502, {"error": str(e)})
        except Exception as e:
            self._send_json(500, {"error": f"Drop-in proxy error: {e}"})

    def _proxy_audio(self, target_url: str, fallback_ct: str, codec: str, bitrate: int) -> None:
        upstream_headers = {"User-Agent": "LyudskoeAPI/1.1"}
        rng = self.headers.get("Range")
        if rng:
            upstream_headers["Range"] = rng

        req = urllib.request.Request(target_url, headers=upstream_headers, method="GET")
        try:
            with urllib.request.urlopen(req, timeout=30.0) as resp:
                self.send_response(resp.status)
                ct = resp.headers.get("Content-Type") or fallback_ct
                self.send_header("Content-Type", ct)
                for hdr in ("Content-Length", "Content-Range", "Accept-Ranges", "ETag"):
                    val = resp.headers.get(hdr)
                    if val:
                        self.send_header(hdr, val)
                self.send_header("X-Lyudskoe-Codec", codec)
                self.send_header("X-Lyudskoe-Bitrate", str(bitrate))
                self.send_header("Access-Control-Allow-Origin", "*")
                self.end_headers()
                while True:
                    chunk = resp.read(65536)
                    if not chunk:
                        break
                    self.wfile.write(chunk)
        except urllib.error.HTTPError as e:
            self._send_json(e.code, {"error": f"Upstream audio HTTP {e.code}"})


def create_server(
    host: str = "127.0.0.1",
    port: int = 8765,
    token: Optional[str] = None,
    catalog: Optional[CatalogManager] = None,
) -> LyudskoeHTTPServer:
    client = LyudskoeClient(token=token, catalog=catalog)
    return LyudskoeHTTPServer((host, port), client)
