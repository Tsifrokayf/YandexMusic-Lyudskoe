"""CLI entrypoint for ЛЮДСКОЕ Lossless API (SDK commands + HTTP REST server)."""

from __future__ import annotations

import argparse
import json
import sys
from typing import List, Optional

from .catalog import CatalogManager
from .client import LyudskoeApiError, LyudskoeClient
from .server import create_server


def build_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(
        prog="lyudskoe-api",
        description="ЛЮДСКОЕ Lossless API for Yandex Music (/resources/v2/file-info + multi-quality catalog)",
    )
    p.add_argument("--token", default=None, help="Yandex Plus OAuth token (or set YANDEX_MUSIC_TOKEN)")
    p.add_argument(
        "--catalog",
        action="append",
        default=[],
        help="Path to local multi-quality catalog_v2.json (can be passed multiple times)",
    )
    p.add_argument(
        "--no-community",
        action="store_true",
        help="Disable fetching community uncensored feeds",
    )

    sub = p.add_subparsers(dest="cmd", required=True)

    s_serve = sub.add_parser("serve", help="Start local HTTP REST API & lossless proxy server")
    s_serve.add_argument("--host", default="127.0.0.1", help="Bind address (default: 127.0.0.1)")
    s_serve.add_argument("--port", type=int, default=8765, help="Port (default: 8765)")
    s_serve.add_argument("--preload", action="store_true", help="Preload uncensored catalog on startup")

    s_stream = sub.add_parser("stream", help="Resolve highest-quality stream URL JSON for a track")
    s_stream.add_argument("track_id", help="Yandex Music track ID")
    s_stream.add_argument("--quality", default="lossless", help="lossless | hq | nq | lq | auto")
    s_stream.add_argument("--lossless-only", action="store_true", help="Fail if lossless FLAC is unavailable")
    s_stream.add_argument("--no-uncensored", action="store_true", help="Bypass ЛЮДСКОЕ catalog")

    s_dl = sub.add_parser("download", help="Download byte-exact lossless/original audio file")
    s_dl.add_argument("track_id", help="Yandex Music track ID")
    s_dl.add_argument("-o", "--out", default=".", help="Output directory")
    s_dl.add_argument("--quality", default="lossless", help="lossless | hq | nq | lq | auto")
    s_dl.add_argument("--lossless-only", action="store_true", help="Fail if lossless FLAC is unavailable")
    s_dl.add_argument("--no-uncensored", action="store_true", help="Bypass ЛЮДСКОЕ catalog")

    s_info = sub.add_parser("info", help="Fetch track metadata & uncensored status")
    s_info.add_argument("track_id", help="Yandex Music track ID")

    s_lyrics = sub.add_parser("lyrics", help="Fetch original uncensored lyrics (LRCLIB)")
    s_lyrics.add_argument("track_id", help="Yandex Music track ID")

    s_search = sub.add_parser("search", help="Search Yandex Music tracks")
    s_search.add_argument("query", help="Search query")
    s_search.add_argument("--page", type=int, default=0)

    s_cat = sub.add_parser("catalog", help="Export unified multi-quality Catalog v2 JSON")
    s_cat.add_argument("--track-id", default=None, help="Filter to a single track ID")
    s_cat.add_argument("--limit", type=int, default=None, help="Limit number of tracks printed")

    return p


def main(argv: Optional[List[str]] = None) -> int:
    args = build_parser().parse_args(argv)
    cat = CatalogManager(
        custom_catalog_paths=args.catalog,
        enable_community_feeds=not args.no_community,
    )

    try:
        if args.cmd == "serve":
            if args.preload:
                n = cat.ensure_loaded(force=True)
                print(f"[lyudskoe-api] Loaded {n} tracks into multi-quality catalog", file=sys.stderr)
            srv = create_server(host=args.host, port=args.port, token=args.token, catalog=cat)
            print(f"[lyudskoe-api] Listening on http://{args.host}:{args.port} (lossless transport=raw)", file=sys.stderr)
            try:
                srv.serve_forever()
            except KeyboardInterrupt:
                pass
            finally:
                srv.server_close()
            return 0

        client = LyudskoeClient(token=args.token, catalog=cat)

        if args.cmd == "stream":
            st = client.get_track_stream(
                args.track_id,
                quality=args.quality,
                prefer_uncensored=not args.no_uncensored,
                lossless_only=args.lossless_only,
            )
            print(json.dumps(st.to_dict(), ensure_ascii=False, indent=2))
            return 0

        if args.cmd == "download":
            path, st = client.download_track(
                args.track_id,
                output_dir=args.out,
                quality=args.quality,
                prefer_uncensored=not args.no_uncensored,
                lossless_only=args.lossless_only,
            )
            print(json.dumps({"savedTo": str(path), "stream": st.to_dict()}, ensure_ascii=False, indent=2))
            return 0

        if args.cmd == "info":
            meta = client.get_track_info(args.track_id)
            print(json.dumps(meta.to_dict(), ensure_ascii=False, indent=2))
            return 0

        if args.cmd == "lyrics":
            lyr = client.get_lyrics(args.track_id)
            if not lyr:
                print(json.dumps({"error": "Lyrics not found"}, ensure_ascii=False))
                return 1
            print(json.dumps(lyr.to_dict(), ensure_ascii=False, indent=2))
            return 0

        if args.cmd == "search":
            res = client.search(args.query, page=args.page)
            print(json.dumps(res, ensure_ascii=False, indent=2))
            return 0

        if args.cmd == "catalog":
            cat.ensure_loaded(force=True)
            print(json.dumps(cat.export_catalog_v2(track_id=args.track_id, limit=args.limit), ensure_ascii=False, indent=2))
            return 0

    except LyudskoeApiError as e:
        print(f"Error: {e}", file=sys.stderr)
        return 2

    return 0


if __name__ == "__main__":
    raise SystemExit(main())
