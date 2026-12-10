//! ISO/IEC 14496-12 `mfro`/`mfra`/`tfra` binary random-access parser in Rust.
//! Replaces Java byte parsing in `LyudskoeFmp4SeekHelper` with zero-copy slice parsing.

use crate::jni_abi::*;
use std::sync::atomic::{AtomicU64, Ordering};

const BOX_MFRO: u32 = 0x6D66_726F; // 'mfro'
const BOX_MFRA: u32 = 0x6D66_7261; // 'mfra'
const BOX_TFRA: u32 = 0x7466_7261; // 'tfra'
const MAX_MFRA_BYTES: i64 = 2 * 1024 * 1024;
const TRACK_TYPE_AUDIO: i32 = 1;
const TIME_UNSET: i64 = -9_223_372_036_854_775_807;

static FMP4_SEEK_MAPS_BUILT: AtomicU64 = AtomicU64::new(0);

#[inline]
fn read_u32_be(b: &[u8], o: usize) -> Option<u32> {
    let s = b.get(o..o + 4)?;
    Some(u32::from_be_bytes([s[0], s[1], s[2], s[3]]))
}

#[inline]
fn read_i64_be(b: &[u8], o: usize) -> Option<i64> {
    let s = b.get(o..o + 8)?;
    Some(i64::from_be_bytes([s[0], s[1], s[2], s[3], s[4], s[5], s[6], s[7]]))
}

#[inline]
fn scale_to_us(value: i64, timescale: i64) -> i64 {
    if value <= 0 || timescale <= 0 {
        return 0;
    }
    let secs = value / timescale;
    let rem = value % timescale;
    secs.saturating_mul(1_000_000)
        .saturating_add((rem.saturating_mul(1_000_000)) / timescale)
}

pub fn seek_maps_built() -> u64 {
    FMP4_SEEK_MAPS_BUILT.load(Ordering::Relaxed)
}

#[no_mangle]
pub unsafe extern "C" fn Java_ru_yandex_music_uncensored_LyudskoeRustBridge_nativeParseMfro(
    env: *mut JNIEnv,
    _cls: jclass,
    mfro_arr: jbyteArray,
    total_len: jlong,
    first_moof_pos: jlong,
) -> jint {
    let mfro = copy_byte_array(env, mfro_arr);
    if mfro.len() < 16 || total_len <= first_moof_pos {
        return 0;
    }
    let Some(box_size) = read_u32_be(&mfro, 0) else { return 0; };
    let Some(box_type) = read_u32_be(&mfro, 4) else { return 0; };
    let Some(mfra_size_u) = read_u32_be(&mfro, 12) else { return 0; };
    let mfra_size = mfra_size_u as i64;
    if box_size == 16
        && box_type == BOX_MFRO
        && mfra_size >= 32
        && mfra_size <= MAX_MFRA_BYTES
        && mfra_size <= (total_len - first_moof_pos)
    {
        mfra_size as jint
    } else {
        0
    }
}

/// Returns packed `long[]`: `[count, sizes[0..n], offsets[0..n], durationsUs[0..n], timesUs[0..n]]`
/// or `null` if no valid `tfra` table exists.
#[no_mangle]
pub unsafe extern "C" fn Java_ru_yandex_music_uncensored_LyudskoeRustBridge_nativeParseMfraTfra(
    env: *mut JNIEnv,
    _cls: jclass,
    mfra_arr: jbyteArray,
    track_ids_arr: jintArray,
    track_timescales_arr: jlongArray,
    track_types_arr: jintArray,
    movie_duration_us: jlong,
    first_moof_pos: jlong,
    mfra_offset: jlong,
) -> jlongArray {
    if mfra_arr.is_null() {
        return std::ptr::null_mut();
    }
    let mfra_len = get_array_length(env, mfra_arr);
    if mfra_len < 32 {
        return std::ptr::null_mut();
    }
    let elems = get_byte_array_elements(env, mfra_arr);
    if elems.is_null() {
        return std::ptr::null_mut();
    }
    let buf = std::slice::from_raw_parts(elems as *const u8, mfra_len as usize);
    if read_u32_be(buf, 4) != Some(BOX_MFRA) {
        release_byte_array_elements(env, mfra_arr, elems, JNI_ABORT);
        return std::ptr::null_mut();
    }

    let track_ids = copy_int_array(env, track_ids_arr);
    let track_scales = copy_long_array(env, track_timescales_arr);
    let track_types = copy_int_array(env, track_types_arr);
    let n_tracks = track_ids.len().min(track_scales.len()).min(track_types.len());

    let mut best_score: i32 = -1;
    let mut best_packed: Option<Vec<i64>> = None;

    let mut off = 8usize;
    while off + 8 <= buf.len() {
        let Some(bsz_u) = read_u32_be(buf, off) else { break; };
        let Some(btype) = read_u32_be(buf, off + 4) else { break; };
        let bsz = bsz_u as usize;
        if bsz < 8 || off.saturating_add(bsz) > buf.len() {
            break;
        }
        if btype == BOX_TFRA && bsz >= 24 {
            let version = buf[off + 8];
            let track_id = read_u32_be(buf, off + 12).unwrap_or(0) as i32;
            let lengths = read_u32_be(buf, off + 16).unwrap_or(0);
            let entry_count = read_u32_be(buf, off + 20).unwrap_or(0) as usize;
            if (1..=200_000).contains(&entry_count) {
                let len_traf = (((lengths >> 4) & 0x3) + 1) as usize;
                let len_trun = (((lengths >> 2) & 0x3) + 1) as usize;
                let len_sample = ((lengths & 0x3) + 1) as usize;
                let tail_len = len_traf + len_trun + len_sample;
                let entry_size = (if version == 1 { 16 } else { 8 }) + tail_len;
                let needed_bytes = entry_count.saturating_mul(entry_size);
                if 24usize.saturating_add(needed_bytes) <= bsz {
                    let mut chosen_scale = 44_100i64;
                    let mut score = 1i32;
                    let mut fallback_idx: Option<usize> = None;
                    let mut exact_idx: Option<usize> = None;
                    for ti in 0..n_tracks {
                        if track_ids[ti] == track_id {
                            exact_idx = Some(ti);
                            break;
                        }
                        if track_types[ti] == TRACK_TYPE_AUDIO && fallback_idx.is_none() {
                            fallback_idx = Some(ti);
                        } else if fallback_idx.is_none() {
                            fallback_idx = Some(ti);
                        }
                    }
                    if let Some(ti) = exact_idx.or(fallback_idx) {
                        if track_scales[ti] > 0 {
                            chosen_scale = track_scales[ti];
                        }
                        score = (if track_ids[ti] == track_id { 10 } else { 5 })
                            + (if track_types[ti] == TRACK_TYPE_AUDIO { 20 } else { 0 });
                    }

                    if score > best_score {
                        if let Some(packed) = build_packed_chunk_index(
                            &buf[off + 24..off + bsz],
                            version,
                            entry_count,
                            tail_len,
                            chosen_scale,
                            movie_duration_us,
                            first_moof_pos,
                            mfra_offset,
                        ) {
                            best_score = score;
                            best_packed = Some(packed);
                        }
                    }
                }
            }
        }
        off += bsz;
    }

    release_byte_array_elements(env, mfra_arr, elems, JNI_ABORT);

    match best_packed {
        Some(packed) => {
            FMP4_SEEK_MAPS_BUILT.fetch_add(1, Ordering::Relaxed);
            new_long_array_from_slice(env, &packed)
        }
        None => std::ptr::null_mut(),
    }
}

fn build_packed_chunk_index(
    entries: &[u8],
    version: u8,
    entry_count: usize,
    tail_len: usize,
    timescale: i64,
    movie_duration_us: i64,
    first_moof_pos: i64,
    mfra_offset: i64,
) -> Option<Vec<i64>> {
    let mut raw_times = Vec::with_capacity(entry_count.min(4096));
    let mut raw_offsets = Vec::with_capacity(entry_count.min(4096));
    let mut p = 0usize;
    let mut prev_offset = -1i64;
    let mut prev_time = -1i64;

    for _ in 0..entry_count {
        let (t, moof_off) = if version == 1 {
            let t = read_i64_be(entries, p)?;
            let o = read_i64_be(entries, p + 8)?;
            p += 16 + tail_len;
            (t, o)
        } else {
            let t = read_u32_be(entries, p)? as i64;
            let o = read_u32_be(entries, p + 4)? as i64;
            p += 8 + tail_len;
            (t, o)
        };
        if moof_off < first_moof_pos || moof_off >= mfra_offset {
            continue;
        }
        let t_us = scale_to_us(t, timescale);
        if !raw_times.is_empty() && (moof_off <= prev_offset || t_us < prev_time) {
            continue;
        }
        raw_times.push(t_us);
        raw_offsets.push(moof_off);
        prev_offset = moof_off;
        prev_time = t_us;
    }

    let valid = raw_times.len();
    if valid < 1 {
        return None;
    }

    let mut packed = Vec::with_capacity(1 + valid * 4);
    packed.push(valid as i64);

    // sizes
    for i in 0..valid {
        let next_off = if i + 1 < valid { raw_offsets[i + 1] } else { mfra_offset };
        let sz = (next_off - raw_offsets[i]).max(1).min(i32::MAX as i64);
        packed.push(sz);
    }
    // offsets
    packed.extend_from_slice(&raw_offsets);
    // durationsUs
    for i in 0..valid {
        let dur = if i + 1 < valid {
            (raw_times[i + 1] - raw_times[i]).max(1)
        } else if movie_duration_us > raw_times[i] && movie_duration_us != TIME_UNSET {
            (movie_duration_us - raw_times[i]).max(1)
        } else if valid >= 2 {
            (raw_times[i] - raw_times[i - 1]).max(1)
        } else {
            10_000_000
        };
        packed.push(dur);
    }
    // timesUs
    packed.extend_from_slice(&raw_times);
    Some(packed)
}
