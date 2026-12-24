"""Multi-quality «ЛЮДСКОЕ» catalog manager (schema v2: FLAC / AAC-MP4 / MP3-320 + legacy feeds)."""

from __future__ import annotations

import json
import os
import threading
import time
import urllib.request
from pathlib import Path
from typing import Dict, Iterable, List, Optional, Tuple

from .models import CatalogSource, CatalogTrack, Codec, ProbeMetadata, Quality, StreamInfo
from .probe import infer_codec_from_url, probe_audio_url

DEFAULT_FEEDS: Tuple[Tuple[str, str], ...] = (
    ("community_catalog", "https://raw.githubusercontent.com/Tsifrokayf/YandexMusic-Lyudskoe/main/community_catalog.json"),
    ("fkcensor_v2", "https://raw.githubusercontent.com/fcensor-data/FkCensorData/refs/heads/main/list_v2.json"),
    ("fckcensor_legacy", "https://raw.githubusercontent.com/Hazzz895/FckCensorData/refs/heads/main/list.json"),
    ("ym_liberty", "https://raw.githubusercontent.com/gagayhhad-tech/ym-liberty-db/refs/heads/main/list.json"),
)

# Known mismatched upload guard (matches UnCensoredManager.java)
KNOWN_MISMATCHED_SIZES: Dict[str, int] = {
    "138778164": 3999912,
}


def normalize_track_id(raw: object) -> Optional[str]:
    if raw is None:
        return None
    s = str(raw).strip()
    if ":" in s:
        s = s.split(":", 1)[0]
    if not s or len(s) > 20 or not s.isdigit():
        return None
    return s


class CatalogManager:
    """Aggregates multi-quality uncensored sources and always resolves the highest fidelity stream."""

    def __init__(
        self,
        custom_catalog_paths: Optional[Iterable[str | Path]] = None,
        extra_feed_urls: Optional[Iterable[str]] = None,
        enable_community_feeds: bool = True,
        refresh_ttl_sec: float = 6 * 3600.0,
        probe_ttl_sec: float = 1800.0,
    ) -> None:
        self.custom_catalog_paths: List[Path] = [Path(p) for p in (custom_catalog_paths or [])]
        self.extra_feed_urls: List[str] = list(extra_feed_urls or [])
        self.enable_community_feeds = enable_community_feeds
        self.refresh_ttl_sec = refresh_ttl_sec
        self.probe_ttl_sec = probe_ttl_sec

        self._lock = threading.RLock()
        self._tracks: Dict[str, CatalogTrack] = {}
        self._last_refresh: float = 0.0
        self._probe_cache: Dict[str, Tuple[float, Optional[ProbeMetadata]]] = {}

    @property
    def track_count(self) -> int:
        with self._lock:
            return len(self._tracks)

    def ensure_loaded(self, force: bool = False) -> int:
        with self._lock:
            now = time.time()
            if not force and self._tracks and (now - self._last_refresh) < self.refresh_ttl_sec:
                return len(self._tracks)

        tracks: Dict[str, CatalogTrack] = {}

        # 1. Highest priority: local / custom multi-quality catalogs (e.g. FLAC / Lossless archives)
        for path in self.custom_catalog_paths:
            if path.is_file():
                try:
                    data = json.loads(path.read_text(encoding="utf-8"))
                    self._merge_json_payload(data, tracks, origin=f"local:{path.name}")
                except Exception:
                    pass

        # 2. Extra remote multi-quality feeds (e.g. self-hosted lossless catalog_v2.json)
        for url in self.extra_feed_urls:
            text = self._fetch_text(url)
            if text:
                try:
                    self._merge_json_payload(json.loads(text), tracks, origin="custom_remote")
                except Exception:
                    pass

        # 3. Community uncensored feeds
        if self.enable_community_feeds:
            for name, url in DEFAULT_FEEDS:
                text = self._fetch_text(url)
                if not text:
                    continue
                try:
                    self._merge_json_payload(json.loads(text), tracks, origin=name)
                except Exception:
                    continue

        with self._lock:
            if tracks or force:
                self._tracks = tracks
                self._last_refresh = time.time()
            return len(self._tracks)

    def load_local_tsv(self, tsv_path: str | Path) -> int:
        """Load offline uncensored_db.tsv snapshot (trackId<TAB>url1|url2...)."""
        p = Path(tsv_path)
        if not p.is_file():
            return 0
        added = 0
        with self._lock:
            for line in p.read_text(encoding="utf-8").splitlines():
                if "\t" not in line:
                    continue
                raw_tid, rest = line.split("\t", 1)
                tid = normalize_track_id(raw_tid)
                if not tid:
                    continue
                for raw_url in rest.split("|"):
                    if self._add_source(self._tracks, tid, raw_url.strip(), origin="offline_tsv"):
                        added += 1
        return added

    def add_manual_source(
        self,
        track_id: str,
        url: str,
        codec: Codec | str = Codec.UNKNOWN,
        quality: Quality | str = Quality.LOSSLESS,
        bitrate_kbps: Optional[int] = None,
        title: str = "",
        artist: str = "",
        verified: bool = True,
    ) -> bool:
        tid = normalize_track_id(track_id)
        if not tid:
            return False
        parsed_codec = codec if isinstance(codec, Codec) else Codec.parse(codec)
        if parsed_codec == Codec.UNKNOWN:
            parsed_codec = infer_codec_from_url(url)
        parsed_quality = quality if isinstance(quality, Quality) else Quality.parse(quality)
        with self._lock:
            return self._add_source(
                self._tracks,
                tid,
                url,
                codec=parsed_codec,
                quality=parsed_quality,
                bitrate_kbps=bitrate_kbps,
                title=title,
                artist=artist,
                verified=verified,
                origin="manual",
            )

    def has_track(self, track_id: str) -> bool:
        tid = normalize_track_id(track_id)
        if not tid:
            return False
        with self._lock:
            return tid in self._tracks

    def get_track(self, track_id: str) -> Optional[CatalogTrack]:
        tid = normalize_track_id(track_id)
        if not tid:
            return None
        with self._lock:
            return self._tracks.get(tid)

    def resolve_stream(
        self,
        track_id: str,
        quality: Quality = Quality.LOSSLESS,
        probe: bool = True,
        duration_ms: Optional[int] = None,
    ) -> Optional[StreamInfo]:
        """Resolve the highest-fidelity reachable uncensored stream for track_id."""
        tid = normalize_track_id(track_id)
        if not tid:
            return None
        track = self.get_track(tid)
        if not track or not track.sources:
            return None

        ordered = track.sorted_sources(quality)
        if not probe:
            best = ordered[0]
            codec = best.codec if best.codec != Codec.UNKNOWN else infer_codec_from_url(best.url)
            if codec == Codec.UNKNOWN:
                codec = Codec.MP3
            return StreamInfo(
                track_id=tid,
                url=best.url,
                urls=[s.url for s in ordered],
                codec=codec,
                quality=Quality.LOSSLESS if codec.is_lossless else best.quality,
                bitrate_kbps=best.bitrate_kbps or (1000 if codec.is_lossless else 320),
                transport="raw",
                source="lyudskoe",
                sample_rate_hz=best.sample_rate_hz,
                bit_depth=best.bit_depth,
                size_bytes=best.size_bytes,
            )

        verified_candidates: List[Tuple[int, CatalogSource, ProbeMetadata]] = []
        now = time.time()

        # Probe in quality-ranked order; stop early as soon as a verified lossless source is found
        # when lossless is requested, or collect top working mirrors to avoid downsampling.
        for src in ordered:
            meta = self._probe_cached(tid, src.url, duration_ms=duration_ms or track.duration_ms, now=now)
            if meta is None:
                continue
            src.codec = meta.codec
            src.bitrate_kbps = meta.bitrate_kbps or src.bitrate_kbps
            src.sample_rate_hz = meta.sample_rate_hz or src.sample_rate_hz
            src.bit_depth = meta.bit_depth or src.bit_depth
            src.size_bytes = meta.content_length or src.size_bytes
            src.quality = Quality.LOSSLESS if meta.is_lossless else (
                Quality.HQ if (meta.bitrate_kbps or 0) >= 256 else Quality.NQ
            )
            src.verified = True
            verified_candidates.append((src.rank_for_quality(quality), src, meta))
            if quality == Quality.LOSSLESS and meta.is_lossless:
                break

        if not verified_candidates:
            return None

        verified_candidates.sort(key=lambda x: x[0], reverse=True)
        _, best_src, best_meta = verified_candidates[0]
        all_urls = [best_src.url] + [s.url for s in ordered if s.url != best_src.url]

        return StreamInfo(
            track_id=tid,
            url=best_src.url,
            urls=all_urls,
            codec=best_meta.codec,
            quality=Quality.LOSSLESS if best_meta.is_lossless else best_src.quality,
            bitrate_kbps=best_meta.bitrate_kbps or (1000 if best_meta.is_lossless else 320),
            transport="raw",
            source="lyudskoe",
            sample_rate_hz=best_meta.sample_rate_hz,
            bit_depth=best_meta.bit_depth,
            size_bytes=best_meta.content_length,
        )

    def export_catalog_v2(self, track_id: Optional[str] = None, limit: Optional[int] = None) -> Dict[str, object]:
        """Export unified multi-quality Catalog v2 JSON (consumed by both API clients & Android mod)."""
        with self._lock:
            if track_id:
                tid = normalize_track_id(track_id)
                tr = self._tracks.get(tid) if tid else None
                items = [tr.to_dict()] if tr else []
            else:
                vals = list(self._tracks.values())
                if limit is not None:
                    vals = vals[: max(0, limit)]
                items = [t.to_dict() for t in vals]
            return {
                "schema": 2,
                "generator": "lyudskoe-api",
                "count": len(items),
                "total": len(self._tracks),
                "updatedAt": int(self._last_refresh),
                "tracks": items,
            }

    def _probe_cached(
        self,
        tid: str,
        url: str,
        duration_ms: Optional[int],
        now: float,
    ) -> Optional[ProbeMetadata]:
        with self._lock:
            cached = self._probe_cache.get(url)
            if cached and (now - cached[0]) < self.probe_ttl_sec:
                return cached[1]
        meta = probe_audio_url(url, duration_ms=duration_ms)
        if meta and KNOWN_MISMATCHED_SIZES.get(tid) == meta.content_length:
            meta = None
        with self._lock:
            self._probe_cache[url] = (now, meta)
        return meta

    def _merge_json_payload(self, data: object, out: Dict[str, CatalogTrack], origin: str) -> None:
        if not isinstance(data, dict):
            return

        # Format A: Multi-quality Catalog v2 (schema=2, tracks=[{id, title, artist, sources:[...]}])
        # or own catalog.json (tracks=[{id, url, status, title, artist, sources?}])
        tracks_field = data.get("tracks")
        if isinstance(tracks_field, list):
            for item in tracks_field:
                if not isinstance(item, dict):
                    continue
                status = item.get("status")
                if status is not None and status != "verified":
                    continue
                tid = normalize_track_id(item.get("id"))
                if not tid:
                    continue
                title = str(item.get("title") or "").strip()
                artist = str(item.get("artist") or "").strip()
                dur = item.get("durationMs")
                sources = item.get("sources")
                if isinstance(sources, list):
                    for s in sources:
                        if not isinstance(s, dict) or not s.get("url"):
                            continue
                        self._add_source(
                            out,
                            tid,
                            str(s["url"]),
                            codec=Codec.parse(s.get("codec")),
                            quality=Quality.parse(s.get("quality")),
                            bitrate_kbps=s.get("bitrate"),
                            size_bytes=s.get("size"),
                            sample_rate_hz=s.get("sampleRateHz"),
                            bit_depth=s.get("bitDepth"),
                            title=title,
                            artist=artist,
                            duration_ms=dur,
                            verified=bool(s.get("verified", False)),
                            origin=origin,
                        )
                elif item.get("url"):
                    self._add_source(
                        out,
                        tid,
                        str(item["url"]),
                        codec=Codec.parse(item.get("codec")),
                        quality=Quality.parse(item.get("quality")),
                        bitrate_kbps=item.get("bitrate"),
                        title=title,
                        artist=artist,
                        duration_ms=dur,
                        verified=(status == "verified"),
                        origin=origin,
                    )
            return

        # Format B: FkCensorData v2 (sources -> tracksStorages)
        sources_field = data.get("sources")
        if isinstance(sources_field, list):
            for src in sources_field:
                if not isinstance(src, dict):
                    continue
                for store in src.get("tracksStorages") or []:
                    if not isinstance(store, dict):
                        continue
                    tpl = str(store.get("urlTemplate") or "")
                    if tpl.count("%%") != 1:
                        continue
                    for elem in store.get("trackIds") or []:
                        raw_id = elem.get("id") if isinstance(elem, dict) else elem
                        tid = normalize_track_id(raw_id)
                        if tid:
                            self._add_source(out, tid, tpl.replace("%%", tid), origin=origin)
                    tmap = store.get("tracks")
                    if isinstance(tmap, dict):
                        for raw_k, raw_v in tmap.items():
                            tid = normalize_track_id(raw_k)
                            target = normalize_track_id(raw_v.get("id") if isinstance(raw_v, dict) else raw_v)
                            if tid and target:
                                self._add_source(out, tid, tpl.replace("%%", target), origin=origin)
            return

        # Format C: Simple map {"tracks": {"123": "https://..." or {"url": "..."}}}
        if isinstance(tracks_field, dict):
            for raw_k, val in tracks_field.items():
                tid = normalize_track_id(raw_k)
                if not tid:
                    continue
                if isinstance(val, str):
                    self._add_source(out, tid, val, origin=origin)
                elif isinstance(val, dict):
                    if isinstance(val.get("sources"), list):
                        for s in val["sources"]:
                            if isinstance(s, dict) and s.get("url"):
                                self._add_source(
                                    out,
                                    tid,
                                    str(s["url"]),
                                    codec=Codec.parse(s.get("codec")),
                                    quality=Quality.parse(s.get("quality")),
                                    bitrate_kbps=s.get("bitrate"),
                                    title=str(val.get("title") or ""),
                                    artist=str(val.get("artist") or ""),
                                    origin=origin,
                                )
                    elif val.get("url"):
                        self._add_source(
                            out,
                            tid,
                            str(val["url"]),
                            codec=Codec.parse(val.get("codec")),
                            quality=Quality.parse(val.get("quality")),
                            bitrate_kbps=val.get("bitrate"),
                            title=str(val.get("title") or ""),
                            artist=str(val.get("artist") or ""),
                            origin=origin,
                        )

    @staticmethod
    def _normalize_url(raw_url: str) -> Optional[str]:
        u = raw_url.strip()
        if u.startswith(("raw.githubusercontent.com/", "huggingface.co/")):
            u = "https://" + u
        if not (u.startswith("https://") or u.startswith("http://127.0.0.1") or u.startswith("http://localhost")):
            return None
        return u

    def _add_source(
        self,
        out: Dict[str, CatalogTrack],
        tid: str,
        raw_url: str,
        codec: Codec = Codec.UNKNOWN,
        quality: Quality = Quality.HQ,
        bitrate_kbps: Optional[int] = None,
        size_bytes: Optional[int] = None,
        sample_rate_hz: Optional[int] = None,
        bit_depth: Optional[int] = None,
        title: str = "",
        artist: str = "",
        duration_ms: Optional[int] = None,
        verified: bool = False,
        origin: str = "community",
    ) -> bool:
        url = self._normalize_url(raw_url)
        if not url:
            return False
        inferred = infer_codec_from_url(url)
        final_codec = codec if codec != Codec.UNKNOWN else inferred
        final_quality = Quality.LOSSLESS if final_codec.is_lossless else quality

        track = out.get(tid)
        if track is None:
            track = CatalogTrack(track_id=tid, title=title, artist=artist, duration_ms=duration_ms)
            out[tid] = track
        else:
            if title and not track.title:
                track.title = title
            if artist and not track.artist:
                track.artist = artist
            if duration_ms and not track.duration_ms:
                track.duration_ms = duration_ms

        for existing in track.sources:
            if existing.url == url:
                if final_codec != Codec.UNKNOWN and existing.codec == Codec.UNKNOWN:
                    existing.codec = final_codec
                if bitrate_kbps and not existing.bitrate_kbps:
                    existing.bitrate_kbps = bitrate_kbps
                return False

        track.sources.append(
            CatalogSource(
                url=url,
                codec=final_codec,
                quality=final_quality,
                bitrate_kbps=bitrate_kbps,
                size_bytes=size_bytes,
                sample_rate_hz=sample_rate_hz,
                bit_depth=bit_depth,
                verified=verified,
                origin=origin,
            )
        )
        return True

    @staticmethod
    def _fetch_text(url: str, timeout: float = 10.0) -> Optional[str]:
        req = urllib.request.Request(
            url,
            headers={"Accept": "application/json", "User-Agent": "LyudskoeAPI/1.0"},
        )
        try:
            with urllib.request.urlopen(req, timeout=timeout) as resp:
                if resp.status != 200:
                    return None
                return resp.read(6 * 1024 * 1024).decode("utf-8", errors="replace")
        except Exception:
            return None
