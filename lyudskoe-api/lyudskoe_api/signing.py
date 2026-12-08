"""Request signing helpers for Yandex Music /resources/v2/file-info and /get-file-info.

Matches the request-integrity HMAC-SHA256 parameter computation used by the official
Yandex Music client alongside the user's own OAuth token (Authorization: OAuth <token>).
"""

from __future__ import annotations

import base64
import hashlib
import hmac
import time
from typing import Sequence, Tuple

# Public request-integrity HMAC salt used by Yandex Music API clients for file-info queries.
FILE_INFO_SIGN_KEY = b"p93jhgh689SBReK6ghtw62"


def sign_file_info(
    track_id: str,
    quality: str,
    codecs: Sequence[str],
    transport: str = "raw",
    ts: int | None = None,
) -> Tuple[int, str]:
    """Compute (unix_ts, signature) for /resources/v2/file-info and /get-file-info.

    Matches:
        payload = f"{ts}{track_id}{quality}{''.join(codecs)}{transport}"
        sign = base64(HMAC_SHA256(FILE_INFO_SIGN_KEY, payload)).rstrip('=')
    """
    timestamp = int(time.time()) if ts is None else int(ts)
    codecs_joined = "".join(c.strip() for c in codecs if c and c.strip())
    payload = f"{timestamp}{track_id}{quality}{codecs_joined}{transport}".encode("utf-8")
    digest = hmac.new(FILE_INFO_SIGN_KEY, payload, hashlib.sha256).digest()
    signature = base64.b64encode(digest).decode("ascii").rstrip("=")
    return timestamp, signature
