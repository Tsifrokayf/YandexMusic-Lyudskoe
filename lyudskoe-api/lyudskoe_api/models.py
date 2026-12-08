"""Data models and codec/quality enums for ЛЮДСКОЕ Lossless API."""

from __future__ import annotations

from dataclasses import asdict, dataclass, field
from enum import Enum
from typing import Any, Dict, List, Optional


class Quality(str, Enum):
    LOSSLESS = "lossless"
    HQ = "hq"
    NQ = "nq"
    LQ = "lq"
    AUTO = "auto"

    @classmethod
    def parse(cls, value: Optional[str]) -> "Quality":
        if not value:
            return cls.LOSSLESS
        v = value.strip().lower()
        aliases = {
            "lossless": cls.LOSSLESS,
            "flac": cls.LOSSLESS,
            "max": cls.LOSSLESS,
            "high": cls.HQ,
            "high_legacy": cls.HQ,
            "hq": cls.HQ,
            "normal": cls.NQ,
            "nq": cls.NQ,
            "low": cls.LQ,
            "lq": cls.LQ,
            "auto": cls.AUTO,
        }
        return aliases.get(v, cls.LOSSLESS)


class Codec(str, Enum):
    FLAC = "flac"
    FLAC_MP4 = "flac-mp4"
    AAC_MP4 = "aac-mp4"
    AAC = "aac"
    HE_AAC_MP4 = "he-aac-mp4"
    HE_AAC = "he-aac"
    MP3 = "mp3"
    OGG = "ogg"
    WAV = "wav"
    UNKNOWN = "unknown"

    @classmethod
    def parse(cls, value: Optional[str]) -> "Codec":
        if not value:
            return cls.UNKNOWN
        v = value.strip().lower()
        for item in cls:
            if item.value == v:
                return item
        if "flac" in v and "mp4" in v:
            return cls.FLAC_MP4
        if "flac" in v:
            return cls.FLAC
        if "he-aac" in v and "mp4" in v:
            return cls.HE_AAC_MP4
        if "he-aac" in v:
            return cls.HE_AAC
        if "aac" in v and ("mp4" in v or "m4a" in v):
            return cls.AAC_MP4
        if "aac" in v:
            return cls.AAC
        if "mp3" in v:
            return cls.MP3
        if "ogg" in v or "opus" in v:
            return cls.OGG
        if "wav" in v:
            return cls.WAV
        return cls.UNKNOWN

    @property
    def is_lossless(self) -> bool:
        return self in (Codec.FLAC, Codec.FLAC_MP4, Codec.WAV)

    @property
    def file_extension(self) -> str:
        return {
            Codec.FLAC: ".flac",
            Codec.FLAC_MP4: ".m4a",
            Codec.AAC_MP4: ".m4a",
            Codec.HE_AAC_MP4: ".m4a",
            Codec.AAC: ".aac",
            Codec.HE_AAC: ".aac",
            Codec.MP3: ".mp3",
            Codec.OGG: ".ogg",
            Codec.WAV: ".wav",
            Codec.UNKNOWN: ".audio",
        }[self]

    @property
    def content_type(self) -> str:
        return {
            Codec.FLAC: "audio/flac",
            Codec.FLAC_MP4: "audio/mp4",
            Codec.AAC_MP4: "audio/mp4",
            Codec.HE_AAC_MP4: "audio/mp4",
            Codec.AAC: "audio/aac",
            Codec.HE_AAC: "audio/aac",
            Codec.MP3: "audio/mpeg",
            Codec.OGG: "audio/ogg",
            Codec.WAV: "audio/wav",
            Codec.UNKNOWN: "application/octet-stream",
        }[self]

    @property
    def quality_rank(self) -> int:
        """Higher rank means better audio fidelity (lossless first)."""
        return {
            Codec.FLAC: 100,
            Codec.WAV: 98,
            Codec.FLAC_MP4: 95,
            Codec.AAC_MP4: 72,
            Codec.AAC: 68,
            Codec.MP3: 60,
            Codec.OGG: 58,
            Codec.HE_AAC_MP4: 45,
            Codec.HE_AAC: 40,
            Codec.UNKNOWN: 10,
        }[self]


# Full codec priority list matching Yandex Music 2026.11.4 (r76.c) with lossless prioritized.
ALL_CODECS: List[str] = [
    Codec.FLAC.value,
    Codec.FLAC_MP4.value,
    Codec.AAC_MP4.value,
    Codec.AAC.value,
    Codec.HE_AAC_MP4.value,
    Codec.HE_AAC.value,
    Codec.MP3.value,
]

LOSSLESS_CODECS: List[str] = [
    Codec.FLAC.value,
    Codec.FLAC_MP4.value,
]


@dataclass
class R128Info:
    integrated_loudness_db: Optional[float] = None
    true_peak_db: Optional[float] = None

    def to_dict(self) -> Dict[str, Any]:
        return asdict(self)


@dataclass
class ProbeMetadata:
    codec: Codec
    bitrate_kbps: Optional[int] = None
    sample_rate_hz: Optional[int] = None
    bit_depth: Optional[int] = None
    channels: Optional[int] = None
    content_length: Optional[int] = None

    @property
    def is_lossless(self) -> bool:
        return self.codec.is_lossless

    def score(self) -> int:
        return self.codec.quality_rank * 10000 + (self.bitrate_kbps or 0)

    def to_dict(self) -> Dict[str, Any]:
        d = asdict(self)
        d["codec"] = self.codec.value
        d["is_lossless"] = self.is_lossless
        return d


@dataclass
class CatalogSource:
    url: str
    codec: Codec = Codec.UNKNOWN
    quality: Quality = Quality.HQ
    bitrate_kbps: Optional[int] = None
    size_bytes: Optional[int] = None
    sample_rate_hz: Optional[int] = None
    bit_depth: Optional[int] = None
    verified: bool = False
    origin: str = "community"

    def rank_for_quality(self, requested: Quality) -> int:
        br = self.bitrate_kbps or (1000 if self.codec.is_lossless else 320)
        if requested == Quality.LOSSLESS:
            return self.codec.quality_rank * 10000 + br
        if requested == Quality.HQ:
            # Prefer high-bitrate lossless or 256+ AAC / 320 MP3
            if self.codec.is_lossless:
                return 900000 + br
            return self.codec.quality_rank * 10000 + br
        if requested == Quality.NQ:
            # Prefer ~192-256 kbps if multiple sources exist, without failing if only FLAC exists
            return 500000 - abs(br - 256)
        if requested == Quality.LQ:
            return 500000 - abs(br - 128)
        return self.codec.quality_rank * 10000 + br

    def to_dict(self) -> Dict[str, Any]:
        return {
            "url": self.url,
            "codec": self.codec.value,
            "quality": self.quality.value,
            "bitrate": self.bitrate_kbps,
            "size": self.size_bytes,
            "sampleRateHz": self.sample_rate_hz,
            "bitDepth": self.bit_depth,
            "verified": self.verified,
            "origin": self.origin,
        }


@dataclass
class CatalogTrack:
    track_id: str
    title: str = ""
    artist: str = ""
    duration_ms: Optional[int] = None
    sources: List[CatalogSource] = field(default_factory=list)

    def sorted_sources(self, requested: Quality = Quality.LOSSLESS) -> List[CatalogSource]:
        return sorted(self.sources, key=lambda s: s.rank_for_quality(requested), reverse=True)

    def to_dict(self) -> Dict[str, Any]:
        return {
            "id": self.track_id,
            "title": self.title,
            "artist": self.artist,
            "durationMs": self.duration_ms,
            "sources": [s.to_dict() for s in self.sorted_sources(Quality.LOSSLESS)],
        }


@dataclass
class StreamInfo:
    track_id: str
    url: str
    urls: List[str]
    codec: Codec
    quality: Quality
    bitrate_kbps: int
    transport: str = "raw"
    source: str = "yandex_v2"  # yandex_v2 | yandex_v1 | yandex_legacy | lyudskoe
    gain: bool = False
    r128: Optional[R128Info] = None
    sample_rate_hz: Optional[int] = None
    bit_depth: Optional[int] = None
    size_bytes: Optional[int] = None

    @property
    def is_lossless(self) -> bool:
        return self.codec.is_lossless

    @property
    def file_extension(self) -> str:
        return self.codec.file_extension

    @property
    def content_type(self) -> str:
        return self.codec.content_type

    def to_dict(self) -> Dict[str, Any]:
        return {
            "trackId": self.track_id,
            "url": self.url,
            "urls": self.urls,
            "codec": self.codec.value,
            "quality": self.quality.value,
            "bitrate": self.bitrate_kbps,
            "isLossless": self.is_lossless,
            "fileExtension": self.file_extension,
            "contentType": self.content_type,
            "transport": self.transport,
            "source": self.source,
            "gain": self.gain,
            "r128": self.r128.to_dict() if self.r128 else None,
            "sampleRateHz": self.sample_rate_hz,
            "bitDepth": self.bit_depth,
            "sizeBytes": self.size_bytes,
        }


@dataclass
class TrackMetadata:
    track_id: str
    title: str
    artists: List[str]
    album: str = ""
    duration_ms: int = 0
    cover_uri: str = ""
    available: bool = True
    content_warning: str = ""
    uncensored_available: bool = False
    uncensored_lossless: bool = False
    raw: Dict[str, Any] = field(default_factory=dict, repr=False)

    def to_dict(self) -> Dict[str, Any]:
        return {
            "trackId": self.track_id,
            "title": self.title,
            "artists": self.artists,
            "artist": ", ".join(self.artists),
            "album": self.album,
            "durationMs": self.duration_ms,
            "coverUri": self.cover_uri,
            "available": self.available,
            "contentWarning": self.content_warning,
            "uncensoredAvailable": self.uncensored_available,
            "uncensoredLossless": self.uncensored_lossless,
        }


@dataclass
class LyricsInfo:
    track_id: str
    format: str  # "LRC" or "TEXT"
    text: str
    source: str  # "lrclib" or "yandex"

    def to_dict(self) -> Dict[str, Any]:
        return asdict(self)
