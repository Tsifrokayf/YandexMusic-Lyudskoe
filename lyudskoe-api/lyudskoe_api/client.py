"""Yandex Music Lossless API client (/resources/v2/file-info + /get-file-info + ЛЮДСКОЕ)."""

from __future__ import annotations

import hashlib
import json
import os
import re
import urllib.error
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET
from pathlib import Path
from typing import Any, Dict, List, Optional, Sequence, Tuple

from .catalog import CatalogManager, normalize_track_id
from .models import (
    ALL_CODECS,
    LOSSLESS_CODECS,
    Codec,
    LyricsInfo,
    Quality,
    R128Info,
    StreamInfo,
    TrackMetadata,
)
from .signing import sign_file_info

API_BASE = "https://api.music.yandex.net"
LRCLIB_API = "https://lrclib.net/api/get"
DEFAULT_CLIENT_HEADER = "YandexMusicAndroid/24026592"


class LyudskoeApiError(RuntimeError):
    def __init__(self, message: str, status_code: Optional[int] = None, payload: Any = None) -> None:
        super().__init__(message)
        self.status_code = status_code
        self.payload = payload


class LyudskoeClient:
    """Lossless-first Yandex Music API client with optional multi-quality «ЛЮДСКОЕ» integration.

    - Queries Yandex Music's /resources/v2/file-info and /get-file-info with transport=raw
      so tracks stream in true FLAC / FLAC-MP4 / AAC-MP4 instead of MP3 192/320.
    - Requires the user's own legitimate Yandex Plus OAuth token (never bypasses paywall/DRM).
    - Optionally resolves censored/removed tracks via the multi-quality «ЛЮДСКОЕ» catalog,
      always selecting the highest available fidelity (FLAC > AAC-MP4 > MP3 320).
    """

    def __init__(
        self,
        token: Optional[str] = None,
        catalog: Optional[CatalogManager] = None,
        timeout: float = 12.0,
        client_header: str = DEFAULT_CLIENT_HEADER,
        auto_load_catalog: bool = False,
    ) -> None:
        self.token = (token or os.environ.get("YANDEX_MUSIC_TOKEN") or "").strip() or None
        self.catalog = catalog if catalog is not None else CatalogManager()
        self.timeout = timeout
        self.client_header = client_header
        if auto_load_catalog:
            self.catalog.ensure_loaded()

    def _headers(self, token_override: Optional[str] = None) -> Dict[str, str]:
        h = {
            "Accept": "application/json",
            "User-Agent": "Yandex-Music-API",
            "X-Yandex-Music-Client": self.client_header,
        }
        tok = (token_override or self.token or "").strip()
        if tok:
            if tok.lower().startswith("oauth "):
                h["Authorization"] = tok
            else:
                h["Authorization"] = f"OAuth {tok}"
        return h

    def _request_raw(
        self,
        method: str,
        path: str,
        params: Optional[Dict[str, Any]] = None,
        body: Optional[bytes] = None,
        content_type: Optional[str] = None,
        token_override: Optional[str] = None,
    ) -> Tuple[int, Dict[str, str], bytes]:
        url = path if path.startswith("http") else f"{API_BASE}/{path.lstrip('/')}"
        if params:
            clean = {k: str(v) for k, v in params.items() if v is not None}
            if clean:
                sep = "&" if "?" in url else "?"
                url = f"{url}{sep}{urllib.parse.urlencode(clean)}"
        headers = self._headers(token_override)
        if content_type:
            headers["Content-Type"] = content_type
        req = urllib.request.Request(url, data=body, headers=headers, method=method.upper())
        try:
            with urllib.request.urlopen(req, timeout=self.timeout) as resp:
                return resp.status, dict(resp.headers), resp.read()
        except urllib.error.HTTPError as e:
            raw = b""
            try:
                raw = e.read()
            except Exception:
                pass
            return e.code, dict(e.headers) if e.headers else {}, raw
        except Exception as e:
            raise LyudskoeApiError(f"Network error on {path}: {e}") from e

    def _get_json(
        self,
        path: str,
        params: Optional[Dict[str, Any]] = None,
        token_override: Optional[str] = None,
    ) -> Dict[str, Any]:
        status, _, raw_bytes = self._request_raw("GET", path, params=params, token_override=token_override)
        raw = raw_bytes.decode("utf-8", errors="replace")
        if status < 200 or status >= 300:
            parsed: Any = None
            try:
                parsed = json.loads(raw)
            except Exception:
                parsed = raw
            raise LyudskoeApiError(
                f"Yandex API HTTP {status} on {path}: {raw[:300]}",
                status_code=status,
                payload=parsed,
            )
        return json.loads(raw)

    # ------------------------------------------------------------------
    # Stream resolution (Lossless /resources/v2/file-info -> /get-file-info)
    # ------------------------------------------------------------------

    def get_track_stream(
        self,
        track_id: str,
        quality: Quality | str = Quality.LOSSLESS,
        codecs: Optional[Sequence[str]] = None,
        prefer_uncensored: bool = True,
        probe_uncensored: bool = True,
        fallback_legacy: bool = True,
        lossless_only: bool = False,
        token_override: Optional[str] = None,
    ) -> StreamInfo:
        """Resolve the highest-quality direct stream URL for track_id without transcoding.

        Resolution order:
          1. Multi-quality «ЛЮДСКОЕ» catalog (if prefer_uncensored=True and track is listed)
          2. Yandex Music /resources/v2/file-info (transport=raw, lossless FLAC/FLAC-MP4)
          3. Yandex Music /get-file-info (transport=raw)
          4. Legacy /tracks/{id}/download-info (highest bitrate, only if fallback_legacy=True and not lossless_only)
        """
        tid = normalize_track_id(track_id)
        if not tid:
            raise LyudskoeApiError(f"Invalid track_id: {track_id!r}", status_code=400)

        q = quality if isinstance(quality, Quality) else Quality.parse(quality)
        codec_list = list(codecs) if codecs else (list(LOSSLESS_CODECS) if lossless_only else list(ALL_CODECS))

        # 1. Check «ЛЮДСКОЕ» multi-quality uncensored catalog first when enabled
        if prefer_uncensored and self.catalog is not None:
            if self.catalog.track_count == 0 and self.catalog.enable_community_feeds:
                self.catalog.ensure_loaded()
            if self.catalog.has_track(tid):
                lyud_stream = self.catalog.resolve_stream(tid, quality=q, probe=probe_uncensored)
                if lyud_stream is not None:
                    if not lossless_only or lyud_stream.is_lossless:
                        return lyud_stream

        # 2. Modern Yandex Music /resources/v2/file-info (transport=raw)
        errors: List[str] = []
        v2 = self._fetch_file_info_v2(tid, q, codec_list, token_override=token_override, errors=errors)
        if v2 is not None and (not lossless_only or v2.is_lossless):
            return v2

        # 3. Standard Yandex Music /get-file-info (transport=raw)
        v1 = self._fetch_file_info_v1(tid, q, codec_list, token_override=token_override, errors=errors)
        if v1 is not None and (not lossless_only or v1.is_lossless):
            return v1

        # 4. Legacy /tracks/{id}/download-info fallback (MP3/AAC highest bitrate)
        if fallback_legacy and not lossless_only:
            legacy = self._fetch_legacy_download_info(tid, token_override=token_override, errors=errors)
            if legacy is not None:
                return legacy

        if lossless_only:
            raise LyudskoeApiError(
                f"Lossless stream unavailable for track {tid} (requires active Yandex Plus OAuth token or FLAC source). "
                + "; ".join(errors),
                status_code=404,
            )
        raise LyudskoeApiError(
            f"Unable to resolve stream for track {tid}: " + ("; ".join(errors) or "no sources available"),
            status_code=502,
        )

    def _fetch_file_info_v2(
        self,
        tid: str,
        quality: Quality,
        codecs: Sequence[str],
        token_override: Optional[str],
        errors: List[str],
    ) -> Optional[StreamInfo]:
        ts, sign = sign_file_info(tid, quality.value, codecs, transport="raw")
        params = {
            "trackId": tid,
            "codecs": ",".join(codecs),
            "transports": "raw",
            "quality": quality.value,
            "ts": ts,
            "sign": sign,
        }
        try:
            data = self._get_json("resources/v2/file-info", params=params, token_override=token_override)
        except LyudskoeApiError as e:
            errors.append(f"v2:{e.status_code or 'err'}")
            return None

        res = data.get("result")
        if not isinstance(res, dict):
            errors.append("v2:empty_result")
            return None

        urls = [u for u in (res.get("urls") or []) if isinstance(u, str) and u]
        if not urls:
            errors.append("v2:no_urls")
            return None

        codec = Codec.parse(res.get("codec"))
        r128_raw = res.get("r128")
        r128 = None
        if isinstance(r128_raw, dict):
            r128 = R128Info(
                integrated_loudness_db=r128_raw.get("integratedLoudnessDb"),
                true_peak_db=r128_raw.get("truePeakDb"),
            )
        return StreamInfo(
            track_id=tid,
            url=urls[0],
            urls=urls,
            codec=codec,
            quality=Quality.parse(res.get("quality")),
            bitrate_kbps=int(res.get("bitrate") or (1000 if codec.is_lossless else 320)),
            transport="raw",
            source="yandex_v2",
            gain=bool(res.get("gain", False)),
            r128=r128,
        )

    def _fetch_file_info_v1(
        self,
        tid: str,
        quality: Quality,
        codecs: Sequence[str],
        token_override: Optional[str],
        errors: List[str],
    ) -> Optional[StreamInfo]:
        ts, sign = sign_file_info(tid, quality.value, codecs, transport="raw")
        params = {
            "trackId": tid,
            "codecs": ",".join(codecs),
            "transports": "raw",
            "quality": quality.value,
            "ts": ts,
            "sign": sign,
        }
        try:
            data = self._get_json("get-file-info", params=params, token_override=token_override)
        except LyudskoeApiError as e:
            errors.append(f"v1:{e.status_code or 'err'}")
            return None

        res = data.get("result")
        dl = res.get("downloadInfo") if isinstance(res, dict) else None
        if not isinstance(dl, dict):
            errors.append("v1:no_downloadInfo")
            return None

        primary = dl.get("url")
        urls = [u for u in (dl.get("urls") or []) if isinstance(u, str) and u]
        if isinstance(primary, str) and primary and primary not in urls:
            urls.insert(0, primary)
        if not urls:
            errors.append("v1:no_urls")
            return None

        codec = Codec.parse(dl.get("codec"))
        return StreamInfo(
            track_id=tid,
            url=urls[0],
            urls=urls,
            codec=codec,
            quality=Quality.parse(dl.get("quality")),
            bitrate_kbps=int(dl.get("bitrate") or (1000 if codec.is_lossless else 320)),
            transport=str(dl.get("transport") or "raw"),
            source="yandex_v1",
            gain=bool(dl.get("gain", False)),
        )

    def _fetch_legacy_download_info(
        self,
        tid: str,
        token_override: Optional[str],
        errors: List[str],
    ) -> Optional[StreamInfo]:
        try:
            data = self._get_json(f"tracks/{tid}/download-info", token_override=token_override)
        except LyudskoeApiError as e:
            errors.append(f"legacy:{e.status_code or 'err'}")
            return None

        items = data.get("result")
        if not isinstance(items, list) or not items:
            errors.append("legacy:empty")
            return None

        # Pick highest codec rank & bitrate (never pick 192 if 320/aac is available)
        def _rank(entry: Dict[str, Any]) -> int:
            c = Codec.parse(entry.get("codec"))
            br = int(entry.get("bitrateInKbps") or 0)
            return c.quality_rank * 10000 + br

        best = max((it for it in items if isinstance(it, dict) and it.get("downloadInfoUrl")), key=_rank, default=None)
        if not best:
            return None

        info_url = str(best["downloadInfoUrl"])
        try:
            req = urllib.request.Request(info_url, headers=self._headers(token_override))
            with urllib.request.urlopen(req, timeout=self.timeout) as resp:
                xml_body = resp.read().decode("utf-8", errors="replace")
            root = ET.fromstring(xml_body)
            host = root.findtext("host") or ""
            path = root.findtext("path") or ""
            ts_val = root.findtext("ts") or ""
            s_val = root.findtext("s") or ""
            if not (host and path and ts_val and s_val):
                errors.append("legacy:bad_xml")
                return None
            sign = hashlib.md5(f"XGRlBW9FXlekgbPrRHuSiA{path[1:]}{s_val}".encode("utf-8")).hexdigest()
            direct_url = f"https://{host}/get-mp3/{sign}/{ts_val}{path}"
        except Exception as e:
            errors.append(f"legacy_xml:{e}")
            return None

        codec = Codec.parse(best.get("codec"))
        br = int(best.get("bitrateInKbps") or 192)
        return StreamInfo(
            track_id=tid,
            url=direct_url,
            urls=[direct_url],
            codec=codec,
            quality=Quality.HQ if br >= 256 else Quality.NQ,
            bitrate_kbps=br,
            transport="raw",
            source="yandex_legacy",
            gain=bool(best.get("gain", False)),
        )

    # ------------------------------------------------------------------
    # Track Metadata, Search & Uncensored Lyrics (LRCLIB + Yandex)
    # ------------------------------------------------------------------

    def get_track_info(self, track_id: str, token_override: Optional[str] = None) -> TrackMetadata:
        tid = normalize_track_id(track_id)
        if not tid:
            raise LyudskoeApiError(f"Invalid track_id: {track_id!r}", status_code=400)

        cat_track = self.catalog.get_track(tid) if self.catalog else None
        uncensored_avail = cat_track is not None and bool(cat_track.sources)
        uncensored_lossless = bool(
            cat_track and any(s.codec.is_lossless for s in cat_track.sources)
        )

        try:
            data = self._get_json("tracks", params={"track-ids": tid}, token_override=token_override)
            items = data.get("result") or []
            tr = items[0] if items and isinstance(items[0], dict) else None
        except LyudskoeApiError:
            tr = None

        if tr is None:
            if cat_track:
                return TrackMetadata(
                    track_id=tid,
                    title=cat_track.title or f"Track #{tid}",
                    artists=[cat_track.artist] if cat_track.artist else ["Unknown Artist"],
                    duration_ms=cat_track.duration_ms or 0,
                    available=False,
                    uncensored_available=True,
                    uncensored_lossless=uncensored_lossless,
                )
            raise LyudskoeApiError(f"Track {tid} not found", status_code=404)

        artists = [
            str(a.get("name"))
            for a in (tr.get("artists") or [])
            if isinstance(a, dict) and a.get("name")
        ]
        albums = tr.get("albums") or []
        album_title = str(albums[0].get("title") or "") if albums and isinstance(albums[0], dict) else ""
        cover = str(tr.get("coverUri") or "")
        if not cover and albums and isinstance(albums[0], dict):
            cover = str(albums[0].get("coverUri") or "")
        if cover and not cover.startswith("http"):
            cover = "https://" + cover.replace("%%", "400x400")

        return TrackMetadata(
            track_id=tid,
            title=str(tr.get("title") or ""),
            artists=artists,
            album=album_title,
            duration_ms=int(tr.get("durationMs") or 0),
            cover_uri=cover,
            available=bool(tr.get("available", True)),
            content_warning=str(tr.get("contentWarning") or ""),
            uncensored_available=uncensored_avail,
            uncensored_lossless=uncensored_lossless,
            raw=tr,
        )

    def get_lyrics(
        self,
        track_id: str,
        artist: Optional[str] = None,
        title: Optional[str] = None,
        duration_sec: Optional[int] = None,
        token_override: Optional[str] = None,
    ) -> Optional[LyricsInfo]:
        """Fetch uncensored synced/plain lyrics from LRCLIB first."""
        tid = normalize_track_id(track_id) or str(track_id)
        if not (artist and title):
            try:
                meta = self.get_track_info(tid, token_override=token_override)
                artist = artist or (", ".join(meta.artists) if meta.artists else None)
                title = title or meta.title
                if duration_sec is None and meta.duration_ms > 0:
                    duration_sec = round(meta.duration_ms / 1000.0)
            except LyudskoeApiError:
                pass

        if artist and title:
            params: Dict[str, Any] = {"artist_name": artist, "track_name": title}
            if duration_sec:
                params["duration"] = duration_sec
            url = f"{LRCLIB_API}?{urllib.parse.urlencode(params)}"
            req = urllib.request.Request(url, headers={"User-Agent": "LyudskoeAPI/1.0"})
            try:
                with urllib.request.urlopen(req, timeout=8.0) as resp:
                    if resp.status == 200:
                        obj = json.loads(resp.read().decode("utf-8", errors="replace"))
                        synced = (obj.get("syncedLyrics") or "").strip()
                        plain = (obj.get("plainLyrics") or "").strip()
                        if synced:
                            return LyricsInfo(track_id=tid, format="LRC", text=synced, source="lrclib")
                        if plain:
                            return LyricsInfo(track_id=tid, format="TEXT", text=plain, source="lrclib")
            except Exception:
                pass
        return None

    def search(
        self,
        query: str,
        type_: str = "track",
        page: int = 0,
        token_override: Optional[str] = None,
    ) -> Dict[str, Any]:
        """Search Yandex Music and annotate track results with uncensored availability."""
        data = self._get_json(
            "search",
            params={"text": query, "type": type_, "page": page},
            token_override=token_override,
        )
        res = data.get("result") or {}
        tracks_block = res.get("tracks") if isinstance(res, dict) else None
        results = tracks_block.get("results") if isinstance(tracks_block, dict) else None
        out_tracks: List[Dict[str, Any]] = []
        if isinstance(results, list):
            for tr in results:
                if not isinstance(tr, dict):
                    continue
                tid = normalize_track_id(tr.get("id"))
                cat_tr = self.catalog.get_track(tid) if (tid and self.catalog) else None
                out_tracks.append(
                    {
                        "trackId": tid,
                        "title": tr.get("title") or "",
                        "artists": [a.get("name") for a in (tr.get("artists") or []) if isinstance(a, dict)],
                        "durationMs": tr.get("durationMs") or 0,
                        "available": tr.get("available", True),
                        "contentWarning": tr.get("contentWarning") or "",
                        "uncensoredAvailable": bool(cat_tr and cat_tr.sources),
                        "uncensoredLossless": bool(cat_tr and any(s.codec.is_lossless for s in cat_tr.sources)),
                    }
                )
        return {
            "query": query,
            "page": page,
            "total": tracks_block.get("total", len(out_tracks)) if isinstance(tracks_block, dict) else len(out_tracks),
            "tracks": out_tracks,
        }

    # ------------------------------------------------------------------
    # Full Player Library API (Account, Likes, Playlists, Albums, Wave)
    # ------------------------------------------------------------------

    def _annotate_track(self, tr: Dict[str, Any]) -> Dict[str, Any]:
        tid = normalize_track_id(tr.get("id"))
        cat_tr = self.catalog.get_track(tid) if (tid and self.catalog) else None
        artists = [a.get("name") for a in (tr.get("artists") or []) if isinstance(a, dict) and a.get("name")]
        albums = tr.get("albums") or []
        cover = str(tr.get("coverUri") or "")
        album_title = ""
        if albums and isinstance(albums[0], dict):
            album_title = str(albums[0].get("title") or "")
            if not cover:
                cover = str(albums[0].get("coverUri") or "")
        if cover and not cover.startswith("http"):
            cover = "https://" + cover.replace("%%", "400x400")
        return {
            "trackId": tid,
            "title": tr.get("title") or "",
            "artists": artists,
            "artist": ", ".join(artists),
            "album": album_title,
            "durationMs": int(tr.get("durationMs") or 0),
            "coverUri": cover,
            "available": bool(tr.get("available", True)),
            "contentWarning": tr.get("contentWarning") or "",
            "uncensoredAvailable": bool(cat_tr and cat_tr.sources),
            "uncensoredLossless": bool(cat_tr and any(s.codec.is_lossless for s in cat_tr.sources)),
        }

    def get_account_status(self, token_override: Optional[str] = None) -> Dict[str, Any]:
        """Fetch authenticated user profile & Yandex Plus subscription status."""
        data = self._get_json("account/status", token_override=token_override)
        res = data.get("result") or {}
        acc = res.get("account") or {}
        plus = res.get("plus") or {}
        return {
            "uid": acc.get("uid"),
            "login": acc.get("login"),
            "displayName": acc.get("displayName") or acc.get("fullName"),
            "hasPlus": bool(plus.get("hasPlus", False)),
            "isTutorialCompleted": acc.get("isTutorialCompleted"),
            "raw": res,
        }

    def _resolve_uid(self, uid: Optional[str], token_override: Optional[str]) -> str:
        if uid and str(uid).strip():
            return str(uid).strip()
        me = self.get_account_status(token_override=token_override)
        resolved = me.get("uid")
        if not resolved:
            raise LyudskoeApiError("Cannot resolve uid: provide a valid Yandex OAuth token", status_code=401)
        return str(resolved)

    def get_likes(
        self,
        uid: Optional[str] = None,
        limit: int = 100,
        offset: int = 0,
        resolve_metadata: bool = True,
        token_override: Optional[str] = None,
    ) -> Dict[str, Any]:
        """Fetch user's liked tracks with optional full metadata & uncensored annotations."""
        resolved_uid = self._resolve_uid(uid, token_override)
        data = self._get_json(f"users/{resolved_uid}/likes/tracks", token_override=token_override)
        lib = (data.get("result") or {}).get("library") or {}
        raw_tracks = lib.get("tracks") or []
        sliced = raw_tracks[offset : offset + max(1, min(limit, 200))]
        ids = [normalize_track_id(t.get("id")) for t in sliced if isinstance(t, dict)]
        ids = [i for i in ids if i]

        tracks_out: List[Dict[str, Any]] = []
        if resolve_metadata and ids:
            # Batch fetch in chunks of 100
            by_id: Dict[str, Dict[str, Any]] = {}
            for i in range(0, len(ids), 100):
                chunk = ids[i : i + 100]
                t_data = self._get_json("tracks", params={"track-ids": ",".join(chunk)}, token_override=token_override)
                for tr in t_data.get("result") or []:
                    if isinstance(tr, dict):
                        tid = normalize_track_id(tr.get("id"))
                        if tid:
                            by_id[tid] = self._annotate_track(tr)
            for tid in ids:
                if tid in by_id:
                    tracks_out.append(by_id[tid])
                else:
                    cat_tr = self.catalog.get_track(tid) if self.catalog else None
                    tracks_out.append(
                        {
                            "trackId": tid,
                            "title": cat_tr.title if cat_tr else f"Track #{tid}",
                            "artist": cat_tr.artist if cat_tr else "",
                            "available": False,
                            "uncensoredAvailable": bool(cat_tr and cat_tr.sources),
                            "uncensoredLossless": bool(cat_tr and any(s.codec.is_lossless for s in cat_tr.sources)),
                        }
                    )
        else:
            for tid in ids:
                cat_tr = self.catalog.get_track(tid) if self.catalog else None
                tracks_out.append(
                    {
                        "trackId": tid,
                        "uncensoredAvailable": bool(cat_tr and cat_tr.sources),
                        "uncensoredLossless": bool(cat_tr and any(s.codec.is_lossless for s in cat_tr.sources)),
                    }
                )

        return {
            "uid": resolved_uid,
            "total": len(raw_tracks),
            "offset": offset,
            "count": len(tracks_out),
            "tracks": tracks_out,
        }

    def get_playlists(
        self,
        uid: Optional[str] = None,
        include_lyudskoe: bool = True,
        token_override: Optional[str] = None,
    ) -> Dict[str, Any]:
        """Fetch user's playlists plus the virtual «ЛЮДСКОЕ» uncensored playlist."""
        resolved_uid = self._resolve_uid(uid, token_override)
        data = self._get_json(f"users/{resolved_uid}/playlists/list", token_override=token_override)
        items = data.get("result") or []
        out: List[Dict[str, Any]] = []
        if include_lyudskoe and self.catalog is not None:
            out.append(
                {
                    "owner": "999999001",
                    "kind": "999999001",
                    "title": "ЛЮДСКОЕ",
                    "description": "Оригинальные версии треков без цензуры",
                    "trackCount": self.catalog.track_count,
                    "virtual": True,
                }
            )
        for pl in items:
            if not isinstance(pl, dict):
                continue
            owner = pl.get("owner") or {}
            out.append(
                {
                    "owner": str(owner.get("uid") or resolved_uid),
                    "kind": str(pl.get("kind") or ""),
                    "title": pl.get("title") or "",
                    "description": pl.get("description") or "",
                    "trackCount": int(pl.get("trackCount") or 0),
                    "virtual": False,
                }
            )
        return {"uid": resolved_uid, "count": len(out), "playlists": out}

    def get_playlist(
        self,
        owner: str,
        kind: str,
        token_override: Optional[str] = None,
    ) -> Dict[str, Any]:
        """Fetch playlist tracks (including virtual 999999001/999999001 «ЛЮДСКОЕ»)."""
        if str(owner) == "999999001" and str(kind) == "999999001":
            if self.catalog.track_count == 0 and self.catalog.enable_community_feeds:
                self.catalog.ensure_loaded()
            cat = self.catalog.export_catalog_v2()
            tracks = [
                {
                    "trackId": t["id"],
                    "title": t["title"] or f"Track #{t['id']}",
                    "artist": t["artist"],
                    "durationMs": t["durationMs"] or 0,
                    "uncensoredAvailable": True,
                    "uncensoredLossless": any(s["codec"] in ("flac", "flac-mp4", "wav") for s in t["sources"]),
                    "sources": t["sources"],
                }
                for t in cat["tracks"]  # type: ignore[index]
            ]
            return {
                "owner": "999999001",
                "kind": "999999001",
                "title": "ЛЮДСКОЕ",
                "trackCount": len(tracks),
                "tracks": tracks,
            }

        data = self._get_json(f"users/{owner}/playlists/{kind}", token_override=token_override)
        pl = data.get("result") or {}
        tracks: List[Dict[str, Any]] = []
        for item in pl.get("tracks") or []:
            tr = item.get("track") if isinstance(item, dict) else None
            if isinstance(tr, dict):
                tracks.append(self._annotate_track(tr))
        return {
            "owner": str(owner),
            "kind": str(kind),
            "title": pl.get("title") or "",
            "description": pl.get("description") or "",
            "trackCount": len(tracks),
            "tracks": tracks,
        }

    def get_album(self, album_id: str, token_override: Optional[str] = None) -> Dict[str, Any]:
        data = self._get_json(f"albums/{album_id}/with-tracks", token_override=token_override)
        al = data.get("result") or {}
        tracks: List[Dict[str, Any]] = []
        for vol in al.get("volumes") or []:
            if isinstance(vol, list):
                for tr in vol:
                    if isinstance(tr, dict):
                        tracks.append(self._annotate_track(tr))
        return {
            "albumId": str(al.get("id") or album_id),
            "title": al.get("title") or "",
            "year": al.get("year"),
            "genre": al.get("genre") or "",
            "trackCount": len(tracks),
            "tracks": tracks,
        }

    def get_wave(
        self,
        station: str = "user:onyourwave",
        queue: Optional[str] = None,
        token_override: Optional[str] = None,
    ) -> Dict[str, Any]:
        """Fetch «Моя волна» (or any rotor station) track sequence."""
        params: Dict[str, Any] = {"settings2": "true"}
        if queue:
            params["queue"] = queue
        data = self._get_json(f"rotor/station/{station}/tracks", params=params, token_override=token_override)
        res = data.get("result") or {}
        tracks: List[Dict[str, Any]] = []
        for item in res.get("sequence") or []:
            tr = item.get("track") if isinstance(item, dict) else None
            if isinstance(tr, dict):
                tracks.append(self._annotate_track(tr))
        return {
            "station": station,
            "batchId": res.get("batchId"),
            "count": len(tracks),
            "tracks": tracks,
        }

    def proxy_yandex_api(
        self,
        method: str,
        path: str,
        query: str = "",
        body: Optional[bytes] = None,
        content_type: Optional[str] = None,
        token_override: Optional[str] = None,
    ) -> Tuple[int, Dict[str, str], bytes]:
        """Transparently forward any standard Yandex Music API request to api.music.yandex.net."""
        full_path = f"{path.lstrip('/')}" + (f"?{query}" if query else "")
        return self._request_raw(
            method=method,
            path=full_path,
            body=body,
            content_type=content_type,
            token_override=token_override,
        )

    # ------------------------------------------------------------------
    # Byte-exact Lossless Download (zero transcoding)
    # ------------------------------------------------------------------

    def download_track(
        self,
        track_id: str,
        output_dir: str | Path,
        quality: Quality | str = Quality.LOSSLESS,
        prefer_uncensored: bool = True,
        lossless_only: bool = False,
        filename: Optional[str] = None,
        token_override: Optional[str] = None,
    ) -> Tuple[Path, StreamInfo]:
        """Download a track byte-for-byte directly from CDN without re-encoding."""
        stream = self.get_track_stream(
            track_id,
            quality=quality,
            prefer_uncensored=prefer_uncensored,
            lossless_only=lossless_only,
            token_override=token_override,
        )
        out_dir = Path(output_dir)
        out_dir.mkdir(parents=True, exist_ok=True)

        if not filename:
            try:
                meta = self.get_track_info(stream.track_id, token_override=token_override)
                safe_name = f"{', '.join(meta.artists)} - {meta.title}" if meta.artists else meta.title
            except Exception:
                safe_name = stream.track_id
            safe_name = re.sub(r'[\\/:*?"<>|]+', "_", safe_name).strip() or stream.track_id
            filename = f"{safe_name}{stream.file_extension}"

        dst = out_dir / filename
        req = urllib.request.Request(stream.url, headers={"User-Agent": "LyudskoeAPI/1.0"})
        with urllib.request.urlopen(req, timeout=60.0) as resp, open(dst, "wb") as f:
            while True:
                chunk = resp.read(262144)
                if not chunk:
                    break
                f.write(chunk)
        return dst, stream
