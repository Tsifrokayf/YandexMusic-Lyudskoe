"""ЛЮДСКОЕ Lossless API — zero-dependency Python SDK & HTTP server for Yandex Music.

Uses Yandex Music's modern /resources/v2/file-info and /get-file-info endpoints with
transport=raw to stream true lossless FLAC/FLAC-MP4 without downsampling to MP3 192/320,
combined with multi-quality (FLAC / AAC-MP4 / MP3 320) resolution for the community
«ЛЮДСКОЕ» uncensored catalog and LRCLIB original lyrics.

Requires the user's own legitimate Yandex Plus OAuth token. Never bypasses subscriptions
or DRM encryption.
"""

from .catalog import CatalogManager
from .client import LyudskoeApiError, LyudskoeClient
from .models import (
    ALL_CODECS,
    LOSSLESS_CODECS,
    CatalogSource,
    CatalogTrack,
    Codec,
    LyricsInfo,
    ProbeMetadata,
    Quality,
    R128Info,
    StreamInfo,
    TrackMetadata,
)
from .probe import detect_audio_header, probe_audio_url
from .signing import sign_file_info

__all__ = [
    "ALL_CODECS",
    "LOSSLESS_CODECS",
    "CatalogManager",
    "CatalogSource",
    "CatalogTrack",
    "Codec",
    "LyudskoeApiError",
    "LyudskoeClient",
    "LyricsInfo",
    "ProbeMetadata",
    "Quality",
    "R128Info",
    "StreamInfo",
    "TrackMetadata",
    "detect_audio_header",
    "probe_audio_url",
    "sign_file_info",
]

__version__ = "1.0.0"
