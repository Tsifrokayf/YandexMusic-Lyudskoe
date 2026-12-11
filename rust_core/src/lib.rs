//! ЛЮДСКОЕ Rust Native Core v3 (`liblyudskoe_hires.so`)
//!
//! 100% Pure Rust native core:
//! - Direct Hi-Res AudioTrack (`audio_direct.rs` + `elf_resolver.rs`)
//! - ARM64 NEON f64x2 DSP: Catmull-Rom 4-tap + Kaiser Windowed-Sinc 16-tap + 10-band EQ + Limiter (`dsp.rs`)
//! - ISO/IEC 14496-12 fMP4 `mfro`/`mfra`/`tfra` Seek Parser (`fmp4_seek.rs`)
//! - Off-heap FxHash u64 Uncensored Catalog (`catalog.rs`)
//! - Off-heap Playlist Metadata, JSON Catalog v2 & Lyrics Extractor (`tracks_meta.rs`)

mod audio_direct;
mod catalog;
mod dsp;
mod elf_resolver;
mod fmp4_seek;
mod jni_abi;
mod tracks_meta;

use jni_abi::*;

fn arch_label() -> &'static str {
    #[cfg(all(target_arch = "arm", target_feature = "neon"))]
    {
        "armv7-neon"
    }
    #[cfg(not(all(target_arch = "arm", target_feature = "neon")))]
    {
        std::env::consts::ARCH
    }
}

#[no_mangle]
pub unsafe extern "C" fn Java_ru_yandex_music_uncensored_LyudskoeRustBridge_nativeGetEngineInfo(
    env: *mut JNIEnv,
    _cls: jclass,
) -> jstring {
    let arch = arch_label();
    let direct_ready = audio_direct::is_ready();
    let api_var = audio_direct::api_variant();
    let opens = audio_direct::direct_open_count();
    let frames = dsp::total_frames();
    let peak_db = dsp::last_peak_db();
    let resamp = dsp::resampler_mode_name();
    let eq_str = if dsp::eq_active() { "EQ ON" } else { "EQ OFF" };
    let fmp4_cnt = fmp4_seek::seek_maps_built();
    let (tracks, removed) = catalog::stats();
    let meta_cnt = tracks_meta::meta_count();

    let frames_str = if frames >= 1_000_000 {
        format!("{:.2}M", frames as f64 / 1_000_000.0)
    } else if frames >= 1_000 {
        format!("{:.1}K", frames as f64 / 1_000.0)
    } else {
        format!("{}", frames)
    };

    let summary = format!(
        "Rust v4 ({}) • DIRECT {} (API {}, {}x) • {} {} ({} frames, {:.1} dBFS, GR {:.1} dB) • fMP4 {} • Catalog {}/{} (meta {})",
        arch,
        if direct_ready { "OK" } else { "OFF" },
        api_var,
        opens,
        resamp,
        eq_str,
        frames_str,
        peak_db,
        dsp::last_gr_db(),
        fmp4_cnt,
        tracks,
        removed,
        meta_cnt
    );
    new_string_utf(env, &summary)
}

#[no_mangle]
pub unsafe extern "C" fn Java_ru_yandex_music_uncensored_LyudskoeRustBridge_nativeGetShortBadge(
    env: *mut JNIEnv,
    _cls: jclass,
) -> jstring {
    let (tracks, _) = catalog::stats();
    let resamp = dsp::resampler_mode_name();
    let eq = if dsp::eq_active() { " + Pro EQ" } else { "" };
    let badge = format!(
        "Rust v4 ({}) • NEON {}{} • {} треков",
        arch_label(),
        resamp,
        eq,
        tracks
    );
    new_string_utf(env, &badge)
}
