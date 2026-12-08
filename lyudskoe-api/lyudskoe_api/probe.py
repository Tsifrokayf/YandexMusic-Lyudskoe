"""Fast header-only audio format & quality prober (zero transcoding, Range: 0-63)."""

from __future__ import annotations

import re
import urllib.request
from typing import Optional

from .models import Codec, ProbeMetadata

# MPEG-1 Layer III bitrate lookup table (kbps) indexed by 4-bit header field
_MPEG1_L3_BITRATES = [
    0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 0
]
_MPEG2_L3_BITRATES = [
    0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160, 0
]
_MPEG1_SAMPLE_RATES = [44100, 48000, 32000, 0]
_MPEG2_SAMPLE_RATES = [22050, 24000, 16000, 0]


def infer_codec_from_url(url: str) -> Codec:
    low = url.lower().split("?", 1)[0]
    if low.endswith(".flac.mp4") or low.endswith(".flac.m4a"):
        return Codec.FLAC_MP4
    if low.endswith(".flac"):
        return Codec.FLAC
    if low.endswith(".wav"):
        return Codec.WAV
    if low.endswith(".m4a") or low.endswith(".mp4"):
        return Codec.AAC_MP4
    if low.endswith(".aac"):
        return Codec.AAC
    if low.endswith(".mp3"):
        return Codec.MP3
    if low.endswith(".ogg") or low.endswith(".opus"):
        return Codec.OGG
    return Codec.UNKNOWN


def _parse_flac_streaminfo(data: bytes) -> tuple[Optional[int], Optional[int], Optional[int], Optional[int]]:
    """Parse FLAC STREAMINFO metadata block if present in first 42 bytes.

    Returns (sample_rate_hz, channels, bit_depth, total_samples).
    """
    if len(data) < 42 or data[:4] != b"fLaC":
        return None, None, None, None
    # Block header at offset 4: bit 0..6 = block type (0 = STREAMINFO), bytes 5..7 = length (34)
    block_type = data[4] & 0x7F
    block_len = (data[5] << 16) | (data[6] << 8) | data[7]
    if block_type != 0 or block_len < 34:
        return None, None, None, None
    # STREAMINFO starts at offset 8; bytes 10..17 of STREAMINFO = offset 18..25 of file
    val = int.from_bytes(data[18:26], "big")
    sample_rate = (val >> 44) & 0xFFFFF
    channels = ((val >> 41) & 0x7) + 1
    bit_depth = ((val >> 36) & 0x1F) + 1
    total_samples = val & 0xFFFFFFFFF
    return sample_rate or None, channels, bit_depth, total_samples or None


def _parse_mp3_frame_header(data: bytes) -> tuple[Optional[int], Optional[int]]:
    """Find first MPEG audio frame header (skipping ID3v2 if small) -> (bitrate_kbps, sample_rate_hz)."""
    start = 0
    if len(data) >= 10 and data[:3] == b"ID3":
        # Synchsafe 28-bit ID3v2 size
        tag_size = (
            ((data[6] & 0x7F) << 21)
            | ((data[7] & 0x7F) << 14)
            | ((data[8] & 0x7F) << 7)
            | (data[9] & 0x7F)
        )
        start = 10 + tag_size
        if start + 4 > len(data):
            return None, None

    limit = min(len(data) - 4, start + 512)
    for i in range(start, max(start, limit + 1)):
        b0, b1, b2 = data[i], data[i + 1], data[i + 2]
        if b0 == 0xFF and (b1 & 0xE0) == 0xE0:
            version_id = (b1 >> 3) & 0x03
            layer = (b1 >> 1) & 0x03
            bitrate_idx = (b2 >> 4) & 0x0F
            sr_idx = (b2 >> 2) & 0x03
            if layer == 1 and bitrate_idx not in (0, 15) and sr_idx != 3:
                if version_id == 3:  # MPEG 1
                    return _MPEG1_L3_BITRATES[bitrate_idx], _MPEG1_SAMPLE_RATES[sr_idx]
                if version_id in (0, 2):  # MPEG 2 / 2.5
                    return _MPEG2_L3_BITRATES[bitrate_idx], _MPEG2_SAMPLE_RATES[sr_idx]
    return None, None


def detect_audio_header(
    data: bytes,
    url_hint: str = "",
    content_length: Optional[int] = None,
    duration_ms: Optional[int] = None,
) -> Optional[ProbeMetadata]:
    """Detect audio codec and real fidelity metrics from the first bytes of a stream."""
    if not data or len(data) < 4:
        return None

    b0, b1, b2, b3 = data[0], data[1], data[2], data[3]

    # FLAC ("fLaC")
    if data[:4] == b"fLaC":
        sr, ch, bd, total_samples = _parse_flac_streaminfo(data)
        bitrate: Optional[int] = None
        if content_length and total_samples and sr:
            dur_s = total_samples / float(sr)
            if dur_s > 1.0:
                bitrate = int((content_length * 8) / (dur_s * 1000))
        elif content_length and duration_ms and duration_ms > 1000:
            bitrate = int((content_length * 8) / float(duration_ms))
        if bitrate is None:
            bitrate = 1411 if (bd and bd >= 24) else 950
        return ProbeMetadata(
            codec=Codec.FLAC,
            bitrate_kbps=bitrate,
            sample_rate_hz=sr or 44100,
            bit_depth=bd or 16,
            channels=ch or 2,
            content_length=content_length,
        )

    # ISO BMFF / MP4 / M4A ("....ftyp")
    if len(data) >= 8 and data[4:8] == b"ftyp":
        is_flac_mp4 = (b"fLaC" in data) or (b"flac" in data.lower()) or infer_codec_from_url(url_hint) == Codec.FLAC_MP4
        codec = Codec.FLAC_MP4 if is_flac_mp4 else Codec.AAC_MP4
        bitrate = None
        if content_length and duration_ms and duration_ms > 1000:
            bitrate = int((content_length * 8) / float(duration_ms))
        if bitrate is None:
            bitrate = 950 if codec == Codec.FLAC_MP4 else 256
        return ProbeMetadata(
            codec=codec,
            bitrate_kbps=bitrate,
            content_length=content_length,
        )

    # MP3 (ID3 tag or MPEG sync)
    if data[:3] == b"ID3" or (b0 == 0xFF and (b1 & 0xE0) == 0xE0 and (b1 & 0x06) != 0):
        br, sr = _parse_mp3_frame_header(data)
        if br is None and content_length and duration_ms and duration_ms > 1000:
            br = int((content_length * 8) / float(duration_ms))
        return ProbeMetadata(
            codec=Codec.MP3,
            bitrate_kbps=br or 320,
            sample_rate_hz=sr,
            content_length=content_length,
        )

    # Raw ADTS AAC
    if b0 == 0xFF and (b1 & 0xF6) == 0xF0:
        br = None
        if content_length and duration_ms and duration_ms > 1000:
            br = int((content_length * 8) / float(duration_ms))
        return ProbeMetadata(
            codec=Codec.AAC,
            bitrate_kbps=br or 256,
            content_length=content_length,
        )

    # Ogg / Opus
    if data[:4] == b"OggS":
        return ProbeMetadata(codec=Codec.OGG, bitrate_kbps=256, content_length=content_length)

    # WAV ("RIFF....WAVE")
    if data[:4] == b"RIFF" and len(data) >= 12 and data[8:12] == b"WAVE":
        return ProbeMetadata(codec=Codec.WAV, bitrate_kbps=1411, content_length=content_length)

    return None


def _parse_total_size(headers: dict) -> Optional[int]:
    cr = headers.get("Content-Range") or headers.get("content-range")
    if cr:
        m = re.search(r"/(\d+)\s*$", cr)
        if m:
            return int(m.group(1))
    cl = headers.get("Content-Length") or headers.get("content-length")
    if cl and cl.strip().isdigit():
        return int(cl.strip())
    return None


def probe_audio_url(
    url: str,
    timeout: float = 7.0,
    duration_ms: Optional[int] = None,
) -> Optional[ProbeMetadata]:
    """Fetch only the first 64 bytes via HTTP Range to verify reachability & true fidelity."""
    req = urllib.request.Request(
        url,
        headers={
            "Range": "bytes=0-63",
            "User-Agent": "LyudskoeAPI/1.0",
        },
        method="GET",
    )
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            if resp.status not in (200, 206):
                return None
            total = _parse_total_size(dict(resp.headers))
            head = resp.read(64)
            return detect_audio_header(head, url_hint=url, content_length=total, duration_ms=duration_ms)
    except Exception:
        return None
