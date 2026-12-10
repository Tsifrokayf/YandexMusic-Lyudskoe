#!/usr/bin/env python3
"""
Builds a copyright-clean binary-delta patch bundle (.lyud) for ЛЮДСКОЕ Manager.

The .lyud bundle NEVER contains Yandex Music's proprietary APK or raw proprietary files:
  - manifest.json: target official base.apk SHA-256, version metadata, per-entry delta checksums
  - deltas/*.zst:  zstd --patch-from binary deltas computed against official base.apk entries
                   (mathematically unusable without the user's own official Yandex Music APK)
  - add/*:         100% original ЛЮДСКОЕ assets & icons (covers, track lists, star badge)

Usage:
  python3 patch-builder/build_patch.py \
      --official-base /path/to/official_base.apk \
      --mod-apk /path/to/Яндекс.Музыка_2026.11.4_ЛЮДСКОЕ.apk \
      --out /path/to/lyudskoe-patch-2026.11.4.lyud
"""

import argparse
import hashlib
import json
import os
import shutil
import struct
import subprocess
import tempfile
import zipfile
from pathlib import Path

TARGET_VERSION_NAME = "2026.11.4"
TARGET_VERSION_CODE = 24026592
TARGET_DRAWABLE_ID = 0x7F08087C  # drawable/ic_uncensored_star_16
ZSTD_WINDOW_LOG = 25             # 32 MB window: fits every dex + dictionary safely on Android

# Entries whose modified dex comes from our rebuilt mod APK (classes2.dex is untouched!)
PATCHED_DEX_NAMES = [
    "classes.dex",
    "classes3.dex",
    "classes4.dex",
    "classes5.dex",
    "classes6.dex",
    "classes7.dex",
]

# Components in AndroidManifest.xml whose android:exported must be flipped to false
# so ЛЮДСКОЕ coexists cleanly with other installed Yandex apps.
EXPORTED_FALSE_COMPONENTS = {
    "com.yandex.passport.internal.authsdk.AuthSdkProvider",
    "com.yandex.passport.internal.sso.SsoContentProvider",
    "com.yandex.passport.internal.sso.announcing.SsoAnnouncingReceiver",
    "io.appmetrica.analytics.internal.PreloadInfoContentProvider",
}

# Our 100% original files to bundle under add/ inside the .lyud archive
OWN_ASSET_ENTRIES = [
    "assets/cover_lyudskoe.jpg",
    "assets/cover_shaurma.jpg",
    "assets/uncensored_db.tsv",
    "assets/uncensored_tracks.tsv",
    "assets/uncensored_removed.txt",
    "assets/lyudskoe_patch_rev.txt",
    "lib/arm64-v8a/liblyudskoe_hires.so",
    "lib/armeabi-v7a/liblyudskoe_hires.so",
    "lib/x86_64/liblyudskoe_hires.so",
    "lib/x86/liblyudskoe_hires.so",
]

# Custom ЛЮДСКОЕ launcher icon overrides (base_apk_entry -> mod_apk_entry, store_uncompressed)
LAUNCHER_ICON_OVERRIDES = [
    ("res/drawable/ic_launcher_foreground.png", "res/drawable-xxxhdpi/ic_launcher_foreground.png", True),
    ("res/mipmap-anydpi-v26/ic_launcher.xml", "res/mipmap-anydpi-v26/ic_launcher.xml", False),
    ("res/mipmap-anydpi-v26/ic_launcher_round.xml", "res/mipmap-anydpi-v26/ic_launcher_round.xml", False),
    ("res/mipmap-mdpi-v4/ic_launcher.webp", "res/mipmap-mdpi/ic_launcher.webp", True),
    ("res/mipmap-mdpi-v4/ic_launcher_round.webp", "res/mipmap-mdpi/ic_launcher_round.webp", True),
    ("res/mipmap-hdpi-v4/ic_launcher.webp", "res/mipmap-hdpi/ic_launcher.webp", True),
    ("res/mipmap-hdpi-v4/ic_launcher_round.webp", "res/mipmap-hdpi/ic_launcher_round.webp", True),
    ("res/mipmap-xhdpi-v4/ic_launcher.webp", "res/mipmap-xhdpi/ic_launcher.webp", True),
    ("res/mipmap-xhdpi-v4/ic_launcher_round.webp", "res/mipmap-xhdpi/ic_launcher_round.webp", True),
    ("res/mipmap-xxhdpi-v4/ic_launcher.webp", "res/mipmap-xxhdpi/ic_launcher.webp", True),
    ("res/mipmap-xxhdpi-v4/ic_launcher_round.webp", "res/mipmap-xxhdpi/ic_launcher_round.webp", True),
    ("res/mipmap-xxxhdpi-v4/ic_launcher.webp", "res/mipmap-xxxhdpi/ic_launcher.webp", True),
    ("res/mipmap-xxxhdpi-v4/ic_launcher_round.webp", "res/mipmap-xxxhdpi/ic_launcher_round.webp", True),
]


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


# ---------------------------------------------------------------------------
# Android ResStringPool binary encoder / decoder (UTF-8 and UTF-16LE)
# ---------------------------------------------------------------------------

def _read_utf8_len(buf: bytes, pos: int) -> tuple[int, int]:
    b = buf[pos]
    if b & 0x80:
        return ((b & 0x7F) << 8) | buf[pos + 1], pos + 2
    return b, pos + 1


def _write_utf8_len(val: int) -> bytes:
    if val > 0x7F:
        return bytes([0x80 | ((val >> 8) & 0x7F), val & 0xFF])
    return bytes([val])


def _read_utf16_len(buf: bytes, pos: int) -> tuple[int, int]:
    val, = struct.unpack_from("<H", buf, pos)
    if val & 0x8000:
        low, = struct.unpack_from("<H", buf, pos + 2)
        return ((val & 0x7FFF) << 16) | low, pos + 4
    return val, pos + 2


def _write_utf16_len(val: int) -> bytes:
    if val > 0x7FFF:
        return struct.pack("<HH", 0x8000 | ((val >> 16) & 0x7FFF), val & 0xFFFF)
    return struct.pack("<H", val)


def parse_string_pool(chunk: bytes) -> dict:
    ct, chs, csz = struct.unpack_from("<HHI", chunk, 0)
    assert ct == 0x0001 and chs == 28 and csz == len(chunk)
    str_count, style_count, flags, strings_start, styles_start = struct.unpack_from("<IIIII", chunk, 8)
    is_utf8 = bool(flags & 0x100)

    offsets = list(struct.unpack_from(f"<{str_count}I", chunk, 28))
    style_offsets = list(struct.unpack_from(f"<{style_count}I", chunk, 28 + str_count * 4))

    # Preserve exact raw bytes (Android uses Modified UTF-8 / CESU-8 for emoji surrogates)
    strings = []
    for off in offsets:
        p = strings_start + off
        if is_utf8:
            utf16_len, p = _read_utf8_len(chunk, p)
            byte_len, p = _read_utf8_len(chunk, p)
            raw = chunk[p : p + byte_len]
            strings.append((utf16_len, raw))
        else:
            char_len, p = _read_utf16_len(chunk, p)
            raw = chunk[p : p + char_len * 2]
            strings.append((char_len, raw))

    styles_blob = chunk[styles_start:] if style_count > 0 else b""
    return {
        "flags": flags,
        "is_utf8": is_utf8,
        "strings": strings,
        "style_count": style_count,
        "style_offsets": style_offsets,
        "styles_blob": styles_blob,
    }


def pool_decode(pool: dict, item: tuple[int, bytes]) -> str:
    _, raw = item
    if pool["is_utf8"]:
        return raw.decode("utf-8", errors="surrogateescape")
    return raw.decode("utf-16le")


def pool_encode(pool: dict, text: str) -> tuple[int, bytes]:
    if pool["is_utf8"]:
        enc = text.encode("utf-8")
        utf16_len = len(text.encode("utf-16le")) // 2
        return (utf16_len, enc)
    enc = text.encode("utf-16le")
    return (len(enc) // 2, enc)


def build_string_pool(pool: dict) -> bytes:
    strings = pool["strings"]
    is_utf8 = pool["is_utf8"]
    flags = pool["flags"]
    style_count = pool["style_count"]
    style_offsets = pool["style_offsets"]
    styles_blob = pool["styles_blob"]

    str_data = bytearray()
    offsets = []
    for char_len, raw in strings:
        offsets.append(len(str_data))
        if is_utf8:
            str_data.extend(_write_utf8_len(char_len))
            str_data.extend(_write_utf8_len(len(raw)))
            str_data.extend(raw)
            str_data.append(0)
        else:
            str_data.extend(_write_utf16_len(char_len))
            str_data.extend(raw)
            str_data.extend(b"\x00\x00")

    while len(str_data) % 4 != 0:
        str_data.append(0)

    header_size = 28
    strings_start = header_size + len(strings) * 4 + style_count * 4
    styles_start = (strings_start + len(str_data)) if style_count > 0 else 0
    total_size = strings_start + len(str_data) + len(styles_blob)
    pad = (4 - (total_size % 4)) % 4
    total_size += pad

    out = bytearray()
    out.extend(struct.pack("<HHIIIIII", 0x0001, header_size, total_size, len(strings), style_count, flags, strings_start, styles_start))
    if offsets:
        out.extend(struct.pack(f"<{len(offsets)}I", *offsets))
    if style_offsets:
        out.extend(struct.pack(f"<{len(style_offsets)}I", *style_offsets))
    out.extend(str_data)
    out.extend(styles_blob)
    if pad:
        out.extend(b"\x00" * pad)
    return bytes(out)


# ---------------------------------------------------------------------------
# Binary AndroidManifest.xml (AXML) surgical patcher
# ---------------------------------------------------------------------------

def patch_manifest_axml(orig_manifest: bytes) -> bytes:
    top_type, top_hdr, top_sz = struct.unpack_from("<HHI", orig_manifest, 0)
    assert top_type == 0x0003 and top_hdr == 8 and top_sz == len(orig_manifest)

    # Chunk 0: string pool
    sp_off = 8
    sp_type, sp_hdr, sp_sz = struct.unpack_from("<HHI", orig_manifest, sp_off)
    assert sp_type == 0x0001
    pool = parse_string_pool(orig_manifest[sp_off : sp_off + sp_sz])

    replaced_perm = 0
    for idx, item in enumerate(pool["strings"]):
        if pool_decode(pool, item) == "com.yandex.permission.READ_CREDENTIALS":
            pool["strings"][idx] = pool_encode(pool, "com.yandex.permission.READ_CREDENTIALS.uncensored")
            replaced_perm += 1
    assert replaced_perm == 1, f"Expected 1 READ_CREDENTIALS string, got {replaced_perm}"

    new_sp = build_string_pool(pool)
    rest = bytearray(orig_manifest[sp_off + sp_sz :])

    # Parse XML_RESOURCE_MAP to locate android:name (0x01010003) and android:exported (0x01010010)
    name_str_idx = None
    exported_str_idx = None
    pos = 0
    flipped_components = set()
    while pos < len(rest):
        ct, chs, csz = struct.unpack_from("<HHI", rest, pos)
        if ct == 0x0180:  # RES_XML_RESOURCE_MAP_TYPE
            count = (csz - chs) // 4
            res_ids = struct.unpack_from(f"<{count}I", rest, pos + chs)
            for i, rid in enumerate(res_ids):
                if rid == 0x01010003:
                    name_str_idx = i
                elif rid == 0x01010010:
                    exported_str_idx = i
        elif ct == 0x0102:  # RES_XML_START_ELEMENT_TYPE
            attr_start, attr_size, attr_count = struct.unpack_from("<HHH", rest, pos + 24)
            base_attr = pos + chs + attr_start
            comp_name = None
            exported_attr_off = None
            for ai in range(attr_count):
                aoff = base_attr + ai * attr_size
                _ns, a_name, a_raw, _vsz, _v0, a_type, a_data = struct.unpack_from("<iiiHBBI", rest, aoff)
                if a_name == name_str_idx and 0 <= a_raw < len(pool["strings"]):
                    comp_name = pool_decode(pool, pool["strings"][a_raw])
                elif a_name == exported_str_idx:
                    exported_attr_off = aoff
            if comp_name in EXPORTED_FALSE_COMPONENTS and exported_attr_off is not None:
                # Set typed value data (bool) to 0 (false)
                struct.pack_into("<I", rest, exported_attr_off + 16, 0)
                flipped_components.add(comp_name)
        pos += csz

    assert flipped_components == EXPORTED_FALSE_COMPONENTS, (
        f"Expected to flip {EXPORTED_FALSE_COMPONENTS}, flipped {flipped_components}"
    )

    new_total = 8 + len(new_sp) + len(rest)
    return struct.pack("<HHI", 0x0003, 8, new_total) + new_sp + bytes(rest)


# ---------------------------------------------------------------------------
# Binary resources.arsc surgical patcher (preserves all split tables intact!)
# ---------------------------------------------------------------------------

def patch_resources_arsc(orig_arsc: bytes) -> bytes:
    t, hs, sz, pkg_count = struct.unpack_from("<HHII", orig_arsc, 0)
    assert t == 0x0002 and hs == 12 and sz == len(orig_arsc) and pkg_count == 1

    # 1. Global string pool
    gsp_off = 12
    gsp_t, gsp_hs, gsp_sz = struct.unpack_from("<HHI", orig_arsc, gsp_off)
    assert gsp_t == 0x0001
    gpool = parse_string_pool(orig_arsc[gsp_off : gsp_off + gsp_sz])

    replaced_passport = 0
    replaced_launcher_fg = 0
    for idx, item in enumerate(gpool["strings"]):
        decoded = pool_decode(gpool, item)
        if decoded == "com.yandex.passport":
            gpool["strings"][idx] = pool_encode(gpool, "com.yandex.passport.wl.lyudskoe")
            replaced_passport += 1
        elif decoded == "res/drawable/ic_launcher_foreground.xml":
            gpool["strings"][idx] = pool_encode(gpool, "res/drawable/ic_launcher_foreground.png")
            replaced_launcher_fg += 1
    assert replaced_passport == 1, f"Expected 1 com.yandex.passport string, got {replaced_passport}"
    assert replaced_launcher_fg == 1, f"Expected 1 ic_launcher_foreground.xml string, got {replaced_launcher_fg}"

    star_path = "res/drawable/ic_uncensored_star_16.png"
    star_path_idx = len(gpool["strings"])
    gpool["strings"].append(pool_encode(gpool, star_path))
    new_gsp = build_string_pool(gpool)

    # 2. Package chunk (0x7f ru.yandex.music)
    pkg_off = gsp_off + gsp_sz
    pkg_t, pkg_hs, pkg_sz = struct.unpack_from("<HHI", orig_arsc, pkg_off)
    assert pkg_t == 0x0200
    pkg_chunk = orig_arsc[pkg_off : pkg_off + pkg_sz]
    pkg_header = bytearray(pkg_chunk[:pkg_hs])

    # Walk sub-chunks inside package
    target_type_id = (TARGET_DRAWABLE_ID >> 16) & 0xFF   # 8 (drawable)
    target_entry_id = TARGET_DRAWABLE_ID & 0xFFFF        # 0x087c = 2172
    new_entry_count = target_entry_id + 1                # 2173

    type_strings_off, last_pub_type, key_strings_off, last_pub_key = struct.unpack_from("<IIII", pkg_header, 268)

    new_pkg_body = bytearray()
    star_key_idx = None
    pos = pkg_hs
    new_type_strings_off = None
    new_key_strings_off = None
    patched_default_drawable = False

    while pos < len(pkg_chunk):
        ct, chs, csz = struct.unpack_from("<HHI", pkg_chunk, pos)
        sub = pkg_chunk[pos : pos + csz]

        if pos == type_strings_off:
            new_type_strings_off = pkg_hs + len(new_pkg_body)
            new_pkg_body.extend(sub)
        elif pos == key_strings_off:
            new_key_strings_off = pkg_hs + len(new_pkg_body)
            kpool = parse_string_pool(sub)
            star_key_idx = len(kpool["strings"])
            kpool["strings"].append(pool_encode(kpool, "ic_uncensored_star_16"))
            new_pkg_body.extend(build_string_pool(kpool))
        elif ct == 0x0202 and sub[8] == target_type_id:
            # RES_TABLE_TYPE_SPEC_TYPE for drawable
            old_ec, = struct.unpack_from("<I", sub, 12)
            assert old_ec <= target_entry_id, f"Unexpected drawable entryCount={old_ec}"
            extra = new_entry_count - old_ec
            new_sub = bytearray(sub)
            new_sub.extend(b"\x00\x00\x00\x00" * extra)
            struct.pack_into("<I", new_sub, 4, len(new_sub))
            struct.pack_into("<I", new_sub, 12, new_entry_count)
            new_pkg_body.extend(new_sub)
        elif ct == 0x0201 and sub[8] == target_type_id:
            # RES_TABLE_TYPE_TYPE for drawable
            flags = sub[9]
            assert flags == 0, f"Expected non-sparse drawable type chunk, got flags=0x{flags:x}"
            old_ec, entries_start = struct.unpack_from("<II", sub, 12)
            assert entries_start == chs + old_ec * 4
            cfg_sz, = struct.unpack_from("<I", sub, 20)
            cfg_bytes = sub[20 : 20 + cfg_sz]
            is_default = all(b == 0 for b in cfg_bytes[4:])

            extra = new_entry_count - old_ec
            old_offsets = sub[chs : entries_start]
            old_entries = sub[entries_start:]

            if is_default:
                assert not patched_default_drawable
                patched_default_drawable = True
                new_offsets = bytearray(old_offsets)
                # Fill 0x879..0x87b with NO_ENTRY (supplied by density split APKs)
                for _ in range(extra - 1):
                    new_offsets.extend(struct.pack("<I", 0xFFFFFFFF))
                # Entry 0x87c points to the appended ResTable_entry + Res_value
                new_offsets.extend(struct.pack("<I", len(old_entries)))
                # ResTable_entry (size=8, flags=0, key=star_key_idx) + Res_value (size=8, res0=0, type=STRING(3), data=star_path_idx)
                entry_blob = struct.pack("<HHIHBBI", 8, 0, star_key_idx, 8, 0, 0x03, star_path_idx)
                new_entries = old_entries + entry_blob
            else:
                new_offsets = bytearray(old_offsets)
                for _ in range(extra):
                    new_offsets.extend(struct.pack("<I", 0xFFFFFFFF))
                new_entries = old_entries

            new_entries_start = chs + len(new_offsets)
            new_hdr = bytearray(sub[:chs])
            new_sz = new_entries_start + len(new_entries)
            struct.pack_into("<I", new_hdr, 4, new_sz)
            struct.pack_into("<II", new_hdr, 12, new_entry_count, new_entries_start)
            new_pkg_body.extend(new_hdr)
            new_pkg_body.extend(new_offsets)
            new_pkg_body.extend(new_entries)
        else:
            new_pkg_body.extend(sub)

        pos += csz

    assert patched_default_drawable and star_key_idx is not None
    assert new_type_strings_off is not None and new_key_strings_off is not None

    new_pkg_sz = len(pkg_header) + len(new_pkg_body)
    struct.pack_into("<I", pkg_header, 4, new_pkg_sz)
    struct.pack_into("<IIII", pkg_header, 268, new_type_strings_off, last_pub_type, new_key_strings_off, star_key_idx + 1)
    new_pkg = bytes(pkg_header) + bytes(new_pkg_body)

    new_total = 12 + len(new_gsp) + len(new_pkg)
    return struct.pack("<HHII", 0x0002, 12, new_total, 1) + new_gsp + new_pkg


# ---------------------------------------------------------------------------
# Zstd --patch-from builder & verifier
# ---------------------------------------------------------------------------

def make_zstd_delta(zstd_bin: str, orig_bytes: bytes, target_bytes: bytes, workdir: Path, name: str) -> bytes:
    orig_f = workdir / f"orig_{name.replace('/', '_')}"
    targ_f = workdir / f"targ_{name.replace('/', '_')}"
    out_f = workdir / f"delta_{name.replace('/', '_')}.zst"
    orig_f.write_bytes(orig_bytes)
    targ_f.write_bytes(target_bytes)
    subprocess.run(
        [
            zstd_bin,
            "-19",
            f"--long={ZSTD_WINDOW_LOG}",
            f"--patch-from={orig_f}",
            str(targ_f),
            "-o",
            str(out_f),
            "-f",
            "-q",
        ],
        check=True,
    )
    delta = out_f.read_bytes()

    # Immediate roundtrip verification!
    verify_f = workdir / f"verify_{name.replace('/', '_')}"
    subprocess.run(
        [
            zstd_bin,
            "-d",
            f"--long={ZSTD_WINDOW_LOG}",
            f"--patch-from={orig_f}",
            str(out_f),
            "-o",
            str(verify_f),
            "-f",
            "-q",
        ],
        check=True,
    )
    assert verify_f.read_bytes() == target_bytes, f"Roundtrip mismatch for {name}!"
    return delta


def main():
    parser = argparse.ArgumentParser(description="Build ЛЮДСКОЕ binary-delta .lyud patch bundle")
    parser.add_argument("--official-base", required=True, help="Path to official ru.yandex.music base.apk")
    parser.add_argument("--mod-apk", required=True, help="Path to rebuilt ЛЮДСКОЕ APK")
    parser.add_argument("--star-png", required=True, help="Path to our ic_uncensored_star_16.png")
    parser.add_argument("--out", required=True, help="Output .lyud bundle path")
    parser.add_argument("--test-patched-base", default=None, help="Optional path to write patched base.apk for aapt2 validation")
    parser.add_argument("--zstd", default="/opt/homebrew/bin/zstd", help="Path to zstd binary")
    args = parser.parse_args()

    official_base_path = Path(args.official_base)
    mod_apk_path = Path(args.mod_apk)
    star_png_path = Path(args.star_png)
    out_path = Path(args.out)

    base_bytes = official_base_path.read_bytes()
    base_sha256 = sha256_bytes(base_bytes)
    print(f"[*] Official base.apk: {len(base_bytes):,} bytes, SHA-256={base_sha256}")

    with zipfile.ZipFile(official_base_path, "r") as zb, zipfile.ZipFile(mod_apk_path, "r") as zm:
        orig_manifest = zb.read("AndroidManifest.xml")
        orig_arsc = zb.read("resources.arsc")

        patched_manifest = patch_manifest_axml(orig_manifest)
        patched_arsc = patch_resources_arsc(orig_arsc)
        print(f"[*] Patched AndroidManifest.xml: {len(orig_manifest):,} -> {len(patched_manifest):,} bytes")
        print(f"[*] Patched resources.arsc:      {len(orig_arsc):,} -> {len(patched_arsc):,} bytes")

        targets: dict[str, tuple[bytes, bytes, bool]] = {
            # zip_entry: (orig_bytes, target_bytes, store_uncompressed)
            "AndroidManifest.xml": (orig_manifest, patched_manifest, False),
            "resources.arsc": (orig_arsc, patched_arsc, True),
        }
        for dex_name in PATCHED_DEX_NAMES:
            targets[dex_name] = (zb.read(dex_name), zm.read(dex_name), False)

        added_files: dict[str, tuple[bytes, bool]] = {
            "res/drawable/ic_uncensored_star_16.png": (star_png_path.read_bytes(), True),
        }
        for target_entry, mod_entry, store in LAUNCHER_ICON_OVERRIDES:
            added_files[target_entry] = (zm.read(mod_entry), store)
        for asset in OWN_ASSET_ENTRIES:
            # Store .jpg/.png/.so uncompressed (16 KB aligned by AlignedApkWriter for .so)
            store = asset.endswith(".jpg") or asset.endswith(".png") or asset.endswith(".so")
            added_files[asset] = (zm.read(asset), store)

        with tempfile.TemporaryDirectory() as td:
            td_path = Path(td)
            manifest_deltas = []
            delta_blobs: dict[str, bytes] = {}

            for entry_name, (orig_b, targ_b, store) in targets.items():
                delta = make_zstd_delta(args.zstd, orig_b, targ_b, td_path, entry_name)
                delta_zip_path = f"deltas/{entry_name}.zst"
                delta_blobs[delta_zip_path] = delta
                manifest_deltas.append(
                    {
                        "entry": entry_name,
                        "delta": delta_zip_path,
                        "origSha256": sha256_bytes(orig_b),
                        "origSize": len(orig_b),
                        "targetSha256": sha256_bytes(targ_b),
                        "targetSize": len(targ_b),
                        "store": store,
                    }
                )
                print(
                    f"    delta {entry_name:22s}: {len(delta):10,} bytes "
                    f"(target {len(targ_b):10,} bytes, verified OK)"
                )

            manifest_adds = []
            for entry_name, (blob, store) in added_files.items():
                add_zip_path = f"add/{entry_name}"
                manifest_adds.append(
                    {
                        "entry": entry_name,
                        "source": add_zip_path,
                        "sha256": sha256_bytes(blob),
                        "size": len(blob),
                        "store": store,
                    }
                )

            patch_manifest = {
                "formatVersion": 1,
                "name": "ЛЮДСКОЕ",
                "author": "Tsifrokayf",
                "targetPackage": "ru.yandex.music",
                "targetVersionName": TARGET_VERSION_NAME,
                "targetVersionCode": TARGET_VERSION_CODE,
                "baseApkSha256": base_sha256,
                "zstdWindowLog": ZSTD_WINDOW_LOG,
                "donateUrl": "https://pay.cloudtips.ru/p/d783fec6",
                "changelog": (
                    "• Полный перевод аудиоядра, кэша треков и DSP на нативный Rust (liblyudskoe_hires.so) — ускоренная загрузка главной и мгновенный старт\n"
                    "• Pro 10-полосный параметрический эквалайзер с нативным look-ahead лимитером (анти-клиппинг без искажений на пиках)\n"
                    "• Нативная тема Apple Music / ColorOS 16 / OxygenOS 16: полноширинная обложка с зеркальным прогрессивным размытием и коническое свечение полосы прогресса (ConicLight)\n"
                    "• Жидкое стекло (AGSL Liquid Glass): линза под пальцем без ореола, стеклянная капсула нижней панели с динамической каплей для всех экранов, iOS overscroll\n"
                    "• Настраиваемый тактильный отклик (Haptics) с привязкой к реальному движению скролла и перемотки\n"
                    "• Бесшовное обновление 1-в-1 поверх старой ЛЮДСКОЕ без потери аккаунта и локальной базы лайков"
                ),
                "deltas": manifest_deltas,
                "adds": manifest_adds,
            }

            out_path.parent.mkdir(parents=True, exist_ok=True)
            with zipfile.ZipFile(out_path, "w", compression=zipfile.ZIP_DEFLATED) as zout:
                zout.writestr("manifest.json", json.dumps(patch_manifest, ensure_ascii=False, indent=2))
                for dpath, dbytes in delta_blobs.items():
                    # Already zstd-compressed -> store in zip
                    zout.writestr(dpath, dbytes, compress_type=zipfile.ZIP_STORED)
                for entry_name, (blob, _store) in added_files.items():
                    ctype = zipfile.ZIP_STORED if entry_name.endswith((".jpg", ".png")) else zipfile.ZIP_DEFLATED
                    zout.writestr(f"add/{entry_name}", blob, compress_type=ctype)

            print(f"[+] Wrote {out_path} ({out_path.stat().st_size / 1024 / 1024:.2f} MB)")

            if args.test_patched_base:
                test_out = Path(args.test_patched_base)
                with zipfile.ZipFile(test_out, "w") as zt:
                    skip_names = set(targets.keys()) | set(added_files.keys())
                    for info in zb.infolist():
                        if info.filename.startswith("META-INF/") and info.filename.endswith((".SF", ".RSA", ".DSA", ".EC", "MANIFEST.MF")):
                            continue
                        if info.filename in skip_names:
                            continue
                        data = zb.read(info.filename)
                        zi = zipfile.ZipInfo(info.filename)
                        zi.compress_type = info.compress_type
                        zt.writestr(zi, data)
                    for entry_name, (_orig_b, targ_b, store) in targets.items():
                        zi = zipfile.ZipInfo(entry_name)
                        zi.compress_type = zipfile.ZIP_STORED if store else zipfile.ZIP_DEFLATED
                        zt.writestr(zi, targ_b)
                    for entry_name, (blob, store) in added_files.items():
                        zi = zipfile.ZipInfo(entry_name)
                        zi.compress_type = zipfile.ZIP_STORED if store else zipfile.ZIP_DEFLATED
                        zt.writestr(zi, blob)
                print(f"[+] Wrote test patched base APK: {test_out}")


if __name__ == "__main__":
    main()
