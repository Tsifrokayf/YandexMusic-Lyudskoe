//! Pure Rust Direct Hi-Res AudioTrack backend (replaces C++ `lyudskoe_hires.cpp`).
//! Interoperates directly with Android's loaded `libaudioclient.so` (`android::AudioTrack`)
//! using `AUDIO_OUTPUT_FLAG_DIRECT` (0x0001) and `AUDIO_FLAG_NEVER_SPATIALIZE` (0x8000).

#![allow(non_camel_case_types, dead_code)]

use crate::elf_resolver::find_loaded_sym;
use crate::jni_abi::*;
use crate::{log_e, log_i};
use std::ffi::{c_int, c_void};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Mutex, OnceLock};

const LOG_TAG: &str = "LyudskoeRustDirect";

#[repr(C)]
struct Timespec {
    tv_sec: isize,
    tv_nsec: isize,
}

#[repr(C)]
struct AttributionSourceStateBuf {
    vtable: *mut c_void,
    pid: i32,
    uid: i32,
    device_id: i32,
    #[cfg(target_pointer_width = "64")]
    _pad: i32,
    rest: [u8; 0x100],
}

#[repr(C)]
struct AudioAttributesT {
    content_type: i32,
    usage: i32,
    source: i32,
    flags: u32,
    tags: [u8; 256],
}

#[repr(C)]
struct NativeAudioTimestamp {
    m_position: u32,
    m_time: Timespec,
}

#[repr(C)]
struct WpDummy {
    ptr: *mut c_void,
    refs: *mut c_void,
}

#[repr(C)]
struct SpDummy {
    ptr: *mut c_void,
}

#[repr(C)]
struct EmptyStdString {
    words: [usize; 3],
}

type OpNewFn = unsafe extern "C" fn(usize) -> *mut c_void;
type OpDeleteFn = unsafe extern "C" fn(*mut c_void);
type CtorAttrFn = unsafe extern "C" fn(*mut c_void, *const AttributionSourceStateBuf);
type CtorEmptyFn = unsafe extern "C" fn(*mut c_void);
type IncDecStrongFn = unsafe extern "C" fn(*const c_void, *const c_void);

type SetV36Fn = unsafe extern "C" fn(
    *mut c_void, i32, u32, u32, u32, usize, u32,
    *const WpDummy, i32, *const SpDummy, bool, i32, i32,
    *const c_void, *const AttributionSourceStateBuf, *const AudioAttributesT,
    bool, f32, i32, *const EmptyStdString,
) -> c_int;

type SetV34Fn = unsafe extern "C" fn(
    *mut c_void, i32, u32, u32, u32, usize, u32,
    *const WpDummy, i32, *const SpDummy, bool, i32, i32,
    *const c_void, *const AttributionSourceStateBuf, *const AudioAttributesT,
    bool, f32, i32,
) -> c_int;

type SetV31Fn = unsafe extern "C" fn(
    *mut c_void, i32, u32, u32, u32, usize, u32,
    *mut c_void, *mut c_void, i32, *const SpDummy, bool, i32, i32,
    *const c_void, *const AttributionSourceStateBuf, *const AudioAttributesT,
    bool, f32, i32,
) -> c_int;

type SetV28Fn = unsafe extern "C" fn(
    *mut c_void, i32, u32, u32, u32, usize, u32,
    *mut c_void, *mut c_void, i32, *const SpDummy, bool, i32, i32,
    *const c_void, u32, i32, *const AudioAttributesT,
    bool, f32, i32,
) -> c_int;

type StartFn = unsafe extern "C" fn(*mut c_void) -> c_int;
type PauseFn = unsafe extern "C" fn(*mut c_void);
type StopFn = unsafe extern "C" fn(*mut c_void);
type FlushFn = unsafe extern "C" fn(*mut c_void);
type WriteFn = unsafe extern "C" fn(*mut c_void, *const c_void, usize, bool) -> isize;
type SetVol1Fn = unsafe extern "C" fn(*mut c_void, f32) -> c_int;
type SetVol2Fn = unsafe extern "C" fn(*mut c_void, f32, f32) -> c_int;
type GetPosFn = unsafe extern "C" fn(*mut c_void, *mut u32) -> c_int;
type GetTsFn = unsafe extern "C" fn(*mut c_void, *mut NativeAudioTimestamp) -> c_int;
type IsDirectFn = unsafe extern "C" fn(*const c_void) -> bool;
type GetOutputFn = unsafe extern "C" fn(*const c_void) -> i32;
type GetSampleRateFn = unsafe extern "C" fn(*const c_void) -> u32;
type GetBufFramesFn = unsafe extern "C" fn(*mut c_void) -> usize;
type LatencyFn = unsafe extern "C" fn(*mut c_void) -> u32;
type SetOutDevFn = unsafe extern "C" fn(*mut c_void, i32) -> c_int;

extern "C" {
    fn getpid() -> i32;
    fn getuid() -> u32;
    fn malloc(size: usize) -> *mut c_void;
    fn free(ptr: *mut c_void);
}

#[cfg(target_pointer_width = "64")]
const SIZE_T_MANGLE: &str = "m";
#[cfg(target_pointer_width = "32")]
const SIZE_T_MANGLE: &str = "j";

struct AudioClientSyms {
    ready: bool,
    api_variant: i32,
    op_new: Option<OpNewFn>,
    op_delete: Option<OpDeleteFn>,
    attr_vtable: *mut c_void,
    ctor_attr: Option<CtorAttrFn>,
    ctor_empty: Option<CtorEmptyFn>,
    inc_strong: Option<IncDecStrongFn>,
    dec_strong: Option<IncDecStrongFn>,
    set_v36: Option<SetV36Fn>,
    set_v34: Option<SetV34Fn>,
    set_v31: Option<SetV31Fn>,
    set_v28: Option<SetV28Fn>,
    start: Option<StartFn>,
    pause: Option<PauseFn>,
    stop: Option<StopFn>,
    flush: Option<FlushFn>,
    write: Option<WriteFn>,
    set_vol1: Option<SetVol1Fn>,
    set_vol2: Option<SetVol2Fn>,
    get_pos: Option<GetPosFn>,
    get_ts: Option<GetTsFn>,
    is_direct: Option<IsDirectFn>,
    get_output: Option<GetOutputFn>,
    get_sample_rate: Option<GetSampleRateFn>,
    get_buf_frames: Option<GetBufFramesFn>,
    latency: Option<LatencyFn>,
    set_out_dev: Option<SetOutDevFn>,
}

unsafe impl Send for AudioClientSyms {}
unsafe impl Sync for AudioClientSyms {}

static SYMS: OnceLock<AudioClientSyms> = OnceLock::new();
static DIRECT_OPENS: AtomicU64 = AtomicU64::new(0);

#[inline]
unsafe fn opt_fn<F: Copy>(p: *mut c_void) -> Option<F> {
    if p.is_null() {
        None
    } else {
        Some(std::mem::transmute_copy(&p))
    }
}

fn syms() -> &'static AudioClientSyms {
    SYMS.get_or_init(|| unsafe {
        let ac = "/libaudioclient.so";
        let ut = "/libutils.so";
        let fp = "/framework-permission-aidl-cpp.so";
        let cpp = "/libc++.so";

        let op_new_sym = format!("_Znw{}", SIZE_T_MANGLE);
        let mut op_new_p = find_loaded_sym(cpp, &op_new_sym);
        if op_new_p.is_null() {
            op_new_p = find_loaded_sym(ac, &op_new_sym);
        }
        let mut op_del_p = find_loaded_sym(cpp, "_ZdlPv");
        if op_del_p.is_null() {
            op_del_p = find_loaded_sym(ac, "_ZdlPv");
        }

        let inc_strong = opt_fn(find_loaded_sym(ut, "_ZNK7android7RefBase9incStrongEPKv"));
        let dec_strong = opt_fn(find_loaded_sym(ut, "_ZNK7android7RefBase9decStrongEPKv"));
        let ctor_attr = opt_fn(find_loaded_sym(
            ac,
            "_ZN7android10AudioTrackC1ERKNS_7content22AttributionSourceStateE",
        ));
        let ctor_empty = opt_fn(find_loaded_sym(ac, "_ZN7android10AudioTrackC1Ev"));
        let attr_vtable = find_loaded_sym(fp, "_ZTVN7android7content22AttributionSourceStateE");

        let s36 = format!(
            "_ZN7android10AudioTrack3setE19audio_stream_type_tj14audio_format_t20audio_channel_mask_t{}20audio_output_flags_tRKNS_2wpINS0_19IAudioTrackCallbackEEEiRKNS_2spINS_7IMemoryEEEb15audio_session_tNS0_13transfer_typeEPK20audio_offload_info_tRKNS_7content22AttributionSourceStateEPK18audio_attributes_tbfiRKNSt3__112basic_stringIcNSR_11char_traitsIcEENSR_9allocatorIcEEEE",
            SIZE_T_MANGLE
        );
        let s34 = format!(
            "_ZN7android10AudioTrack3setE19audio_stream_type_tj14audio_format_t20audio_channel_mask_t{}20audio_output_flags_tRKNS_2wpINS0_19IAudioTrackCallbackEEEiRKNS_2spINS_7IMemoryEEEb15audio_session_tNS0_13transfer_typeEPK20audio_offload_info_tRKNS_7content22AttributionSourceStateEPK18audio_attributes_tbfi",
            SIZE_T_MANGLE
        );
        let s31 = format!(
            "_ZN7android10AudioTrack3setE19audio_stream_type_tj14audio_format_t20audio_channel_mask_t{}20audio_output_flags_tPFviPvS4_ES4_iRKNS_2spINS_7IMemoryEEEb15audio_session_tNS0_13transfer_typeEPK20audio_offload_info_tRKNS_7content22AttributionSourceStateEPK18audio_attributes_tbfi",
            SIZE_T_MANGLE
        );
        let s28 = format!(
            "_ZN7android10AudioTrack3setE19audio_stream_type_tj14audio_format_tj{}20audio_output_flags_tPFviPvS4_ES4_iRKNS_2spINS_7IMemoryEEEb15audio_session_tNS0_13transfer_typeEPK20audio_offload_info_tjiPK18audio_attributes_tbfi",
            SIZE_T_MANGLE
        );
        let w_sym = format!("_ZN7android10AudioTrack5writeEPKv{}b", SIZE_T_MANGLE);

        let set_v36 = opt_fn(find_loaded_sym(ac, &s36));
        let set_v34 = opt_fn(find_loaded_sym(ac, &s34));
        let set_v31 = opt_fn(find_loaded_sym(ac, &s31));
        let set_v28 = opt_fn(find_loaded_sym(ac, &s28));

        let start = opt_fn(find_loaded_sym(ac, "_ZN7android10AudioTrack5startEv"));
        let pause = opt_fn(find_loaded_sym(ac, "_ZN7android10AudioTrack5pauseEv"));
        let stop = opt_fn(find_loaded_sym(ac, "_ZN7android10AudioTrack4stopEv"));
        let flush = opt_fn(find_loaded_sym(ac, "_ZN7android10AudioTrack5flushEv"));
        let write = opt_fn(find_loaded_sym(ac, &w_sym));
        let set_vol1 = opt_fn(find_loaded_sym(ac, "_ZN7android10AudioTrack9setVolumeEf"));
        let set_vol2 = opt_fn(find_loaded_sym(ac, "_ZN7android10AudioTrack9setVolumeEff"));
        let get_pos = opt_fn(find_loaded_sym(ac, "_ZN7android10AudioTrack11getPositionEPj"));
        let get_ts = opt_fn(find_loaded_sym(ac, "_ZN7android10AudioTrack12getTimestampERNS_14AudioTimestampE"));
        let is_direct = opt_fn(find_loaded_sym(ac, "_ZNK7android10AudioTrack8isDirectEv"));
        let get_output = opt_fn(find_loaded_sym(ac, "_ZNK7android10AudioTrack9getOutputEv"));
        let get_sample_rate = opt_fn(find_loaded_sym(ac, "_ZNK7android10AudioTrack13getSampleRateEv"));
        let get_buf_frames = opt_fn(find_loaded_sym(ac, "_ZN7android10AudioTrack21getBufferSizeInFramesEv"));
        let latency = opt_fn(find_loaded_sym(ac, "_ZN7android10AudioTrack7latencyEv"));
        let set_out_dev = opt_fn(find_loaded_sym(ac, "_ZN7android10AudioTrack15setOutputDeviceEi"));

        let api_variant = if set_v36.is_some() && ctor_attr.is_some() && !attr_vtable.is_null() {
            36
        } else if set_v34.is_some() && ctor_attr.is_some() && !attr_vtable.is_null() {
            34
        } else if set_v31.is_some() && ctor_attr.is_some() && !attr_vtable.is_null() {
            31
        } else if set_v28.is_some() && ctor_empty.is_some() {
            28
        } else {
            0
        };

        let ready = api_variant != 0
            && inc_strong.is_some()
            && dec_strong.is_some()
            && start.is_some()
            && pause.is_some()
            && stop.is_some()
            && flush.is_some()
            && write.is_some();

        log_i!(
            LOG_TAG,
            "Rust Direct init: ready={} variant={} opNew={}",
            ready,
            api_variant,
            !op_new_p.is_null()
        );

        AudioClientSyms {
            ready,
            api_variant,
            op_new: opt_fn(op_new_p),
            op_delete: opt_fn(op_del_p),
            attr_vtable,
            ctor_attr,
            ctor_empty,
            inc_strong,
            dec_strong,
            set_v36,
            set_v34,
            set_v31,
            set_v28,
            start,
            pause,
            stop,
            flush,
            write,
            set_vol1,
            set_vol2,
            get_pos,
            get_ts,
            is_direct,
            get_output,
            get_sample_rate,
            get_buf_frames,
            latency,
            set_out_dev,
        }
    })
}

pub fn is_ready() -> bool {
    syms().ready
}

pub fn api_variant() -> i32 {
    syms().api_variant
}

pub fn direct_open_count() -> u64 {
    DIRECT_OPENS.load(Ordering::Relaxed)
}

unsafe fn track_to_refbase(track: *mut c_void) -> *mut c_void {
    let vptr = *(track as *const *const isize);
    let vbase_offset = *vptr.offset(-3);
    if vbase_offset <= 0 || vbase_offset > 0x1800 {
        log_e!(LOG_TAG, "Unexpected RefBase vbase_offset={}", vbase_offset);
        return std::ptr::null_mut();
    }
    (track as *mut u8).offset(vbase_offset) as *mut c_void
}

fn java_encoding_to_native(enc: jint) -> u32 {
    match enc {
        2 => 0x1,  // ENCODING_PCM_16BIT
        4 => 0x5,  // ENCODING_PCM_FLOAT
        21 => 0x6, // ENCODING_PCM_24BIT_PACKED
        22 => 0x3, // ENCODING_PCM_32BIT
        _ => 0x0,
    }
}

fn java_channel_mask_to_native(mask: jint) -> u32 {
    match mask {
        4 => 0x1,
        12 => 0x3,
        _ => (mask as u32) >> 2,
    }
}

struct TrackInner {
    track: *mut c_void,
    ref_base: *mut c_void,
}

unsafe impl Send for TrackInner {}

struct DirectTrackHolder {
    inner: Mutex<Option<TrackInner>>,
    sample_rate: u32,
    output_handle: i32,
}

unsafe fn try_open_with_flags(
    sample_rate: u32,
    native_format: u32,
    native_channel_mask: u32,
    frame_count: usize,
    session_id: i32,
    output_flags: u32,
    attr_flags: u32,
    selected_device_id: i32,
) -> Option<Box<DirectTrackHolder>> {
    let s = syms();
    let raw = if let Some(op_new) = s.op_new {
        op_new(0x2000)
    } else {
        malloc(0x2000)
    };
    if raw.is_null() {
        return None;
    }
    std::ptr::write_bytes(raw as *mut u8, 0, 0x2000);

    let mut attr_src = AttributionSourceStateBuf {
        vtable: std::ptr::null_mut(),
        pid: getpid(),
        uid: getuid() as i32,
        device_id: 0,
        #[cfg(target_pointer_width = "64")]
        _pad: 0,
        rest: [0u8; 0x100],
    };
    if !s.attr_vtable.is_null() {
        attr_src.vtable = (s.attr_vtable as *mut u8).add(2 * std::mem::size_of::<*mut c_void>()) as *mut c_void;
    }

    if s.api_variant >= 31 {
        (s.ctor_attr?)(raw, &attr_src);
    } else {
        (s.ctor_empty?)(raw);
    }

    let rb = track_to_refbase(raw);
    if rb.is_null() {
        if let Some(op_del) = s.op_delete {
            op_del(raw);
        } else {
            free(raw);
        }
        return None;
    }

    (s.inc_strong?)(rb, raw);

    let aa = AudioAttributesT {
        content_type: 2, // AUDIO_CONTENT_TYPE_MUSIC
        usage: 1,        // AUDIO_USAGE_MEDIA
        source: 0,
        flags: attr_flags,
        tags: [0u8; 256],
    };
    let cb = WpDummy {
        ptr: std::ptr::null_mut(),
        refs: std::ptr::null_mut(),
    };
    let shmem = SpDummy {
        ptr: std::ptr::null_mut(),
    };
    let empty_log_id = EmptyStdString { words: [0, 0, 0] };

    let status = match s.api_variant {
        36 => (s.set_v36?)(
            raw, 3, sample_rate, native_format, native_channel_mask, frame_count, output_flags,
            &cb, 0, &shmem, false, session_id, 3, std::ptr::null(), &attr_src, &aa, false, 1.0,
            selected_device_id, &empty_log_id,
        ),
        34 => (s.set_v34?)(
            raw, 3, sample_rate, native_format, native_channel_mask, frame_count, output_flags,
            &cb, 0, &shmem, false, session_id, 3, std::ptr::null(), &attr_src, &aa, false, 1.0,
            selected_device_id,
        ),
        31 => (s.set_v31?)(
            raw, 3, sample_rate, native_format, native_channel_mask, frame_count, output_flags,
            std::ptr::null_mut(), std::ptr::null_mut(), 0, &shmem, false, session_id, 3,
            std::ptr::null(), &attr_src, &aa, false, 1.0, selected_device_id,
        ),
        28 => (s.set_v28?)(
            raw, 3, sample_rate, native_format, native_channel_mask, frame_count, output_flags,
            std::ptr::null_mut(), std::ptr::null_mut(), 0, &shmem, false, session_id, 3,
            std::ptr::null(), getuid(), getpid(), &aa, false, 1.0, selected_device_id,
        ),
        _ => -1,
    };

    let direct = if status == 0 {
        s.is_direct.map(|f| f(raw)).unwrap_or(false)
    } else {
        false
    };
    let out_handle = if status == 0 {
        s.get_output.map(|f| f(raw)).unwrap_or(-1)
    } else {
        -1
    };
    let actual_rate = if status == 0 {
        s.get_sample_rate.map(|f| f(raw)).unwrap_or(sample_rate)
    } else {
        sample_rate
    };

    log_i!(
        LOG_TAG,
        "Rust open(rate={}, fmt=0x{:x}, ch=0x{:x}, flags=0x{:x}, dev={}) => status={} direct={} out={} actualRate={}",
        sample_rate, native_format, native_channel_mask, output_flags, selected_device_id,
        status, direct, out_handle, actual_rate
    );

    if status != 0 || !direct {
        (s.dec_strong?)(rb, raw);
        return None;
    }

    DIRECT_OPENS.fetch_add(1, Ordering::Relaxed);

    Some(Box::new(DirectTrackHolder {
        inner: Mutex::new(Some(TrackInner {
            track: raw,
            ref_base: rb,
        })),
        sample_rate: actual_rate,
        output_handle: out_handle,
    }))
}

#[inline]
fn map_write_ret(ret: isize) -> jint {
    if ret >= 0 {
        ret as jint
    } else if ret == -11 {
        0 // -EAGAIN -> WOULD_BLOCK
    } else if ret == -32 || ret == -19 {
        -6 // -EPIPE / -ENODEV -> AudioTrack.ERROR_DEAD_OBJECT
    } else {
        -3 // ERROR_INVALID_OPERATION
    }
}

#[no_mangle]
pub unsafe extern "C" fn Java_ru_yandex_music_uncensored_LyudskoeDirectAudioTrack_nativeIsAvailable(
    _env: *mut JNIEnv,
    _cls: jclass,
) -> jboolean {
    if is_ready() { JNI_TRUE } else { JNI_FALSE }
}

#[no_mangle]
pub unsafe extern "C" fn Java_ru_yandex_music_uncensored_LyudskoeDirectAudioTrack_nativeCreate(
    _env: *mut JNIEnv,
    _cls: jclass,
    sample_rate: jint,
    java_channel_mask: jint,
    java_encoding: jint,
    _frame_count: jint,
    session_id: jint,
    selected_device_id: jint,
) -> jlong {
    if !is_ready() {
        return 0;
    }
    let native_fmt = java_encoding_to_native(java_encoding);
    let native_ch = java_channel_mask_to_native(java_channel_mask);
    if native_fmt == 0 || native_ch == 0 || !(8000..=384000).contains(&sample_rate) {
        return 0;
    }

    let sr = sample_rate as u32;
    let attr_flags: u32 = 0x8000; // AUDIO_FLAG_NEVER_SPATIALIZE
    let dev_id = if selected_device_id > 0 { selected_device_id } else { 0 };

    let mut holder: Option<Box<DirectTrackHolder>> = None;
    if dev_id > 0 {
        holder = try_open_with_flags(sr, native_fmt, native_ch, 0, session_id, 0x0001, attr_flags, dev_id);
    }
    if holder.is_none() {
        holder = try_open_with_flags(sr, native_fmt, native_ch, 0, session_id, 0x0001, attr_flags, 0);
    }
    if holder.is_none() && dev_id > 0 {
        holder = try_open_with_flags(sr, native_fmt, native_ch, 0, session_id, 0x2001, attr_flags, dev_id);
    }
    if holder.is_none() {
        holder = try_open_with_flags(sr, native_fmt, native_ch, 0, session_id, 0x2001, attr_flags, 0);
    }
    if holder.is_none() {
        holder = try_open_with_flags(sr, native_fmt, native_ch, 0, session_id, 0x0001, 0, 0);
    }

    match holder {
        Some(b) => Box::into_raw(b) as jlong,
        None => 0,
    }
}

#[no_mangle]
pub unsafe extern "C" fn Java_ru_yandex_music_uncensored_LyudskoeDirectAudioTrack_nativeStart(
    _env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
) -> jint {
    if handle == 0 {
        return -1;
    }
    let h = &*(handle as *const DirectTrackHolder);
    let guard = match h.inner.lock() {
        Ok(g) => g,
        Err(_) => return -1,
    };
    match (&*guard, syms().start) {
        (Some(inner), Some(f)) => f(inner.track),
        _ => -1,
    }
}

#[no_mangle]
pub unsafe extern "C" fn Java_ru_yandex_music_uncensored_LyudskoeDirectAudioTrack_nativePause(
    _env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
) {
    if handle == 0 {
        return;
    }
    let h = &*(handle as *const DirectTrackHolder);
    if let Ok(guard) = h.inner.lock() {
        if let (Some(inner), Some(f)) = (&*guard, syms().pause) {
            f(inner.track);
        }
    }
}

#[no_mangle]
pub unsafe extern "C" fn Java_ru_yandex_music_uncensored_LyudskoeDirectAudioTrack_nativeStop(
    _env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
) {
    if handle == 0 {
        return;
    }
    let h = &*(handle as *const DirectTrackHolder);
    if let Ok(guard) = h.inner.lock() {
        if let (Some(inner), Some(f)) = (&*guard, syms().stop) {
            f(inner.track);
        }
    }
}

#[no_mangle]
pub unsafe extern "C" fn Java_ru_yandex_music_uncensored_LyudskoeDirectAudioTrack_nativeFlush(
    _env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
) {
    if handle == 0 {
        return;
    }
    let h = &*(handle as *const DirectTrackHolder);
    if let Ok(guard) = h.inner.lock() {
        if let (Some(inner), Some(f)) = (&*guard, syms().flush) {
            f(inner.track);
        }
    }
}

#[no_mangle]
pub unsafe extern "C" fn Java_ru_yandex_music_uncensored_LyudskoeDirectAudioTrack_nativeRelease(
    _env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
) {
    if handle == 0 {
        return;
    }
    let boxed = Box::from_raw(handle as *mut DirectTrackHolder);
    let s = syms();
    if let Ok(mut guard) = boxed.inner.lock() {
        if let Some(inner) = guard.take() {
            if let Some(stop_f) = s.stop {
                stop_f(inner.track);
            }
            if let Some(dec_f) = s.dec_strong {
                dec_f(inner.ref_base, inner.track);
            }
        }
    }
    drop(boxed);
}

#[no_mangle]
pub unsafe extern "C" fn Java_ru_yandex_music_uncensored_LyudskoeDirectAudioTrack_nativeWriteDirectBuffer(
    env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
    direct_buf: jobject,
    offset: jint,
    size_in_bytes: jint,
    blocking: jboolean,
) -> jint {
    if handle == 0 || direct_buf.is_null() || size_in_bytes <= 0 || offset < 0 {
        return 0;
    }
    let ptr = get_direct_buffer_address(env, direct_buf);
    if ptr.is_null() {
        return -2;
    }
    let h = &*(handle as *const DirectTrackHolder);
    let guard = match h.inner.lock() {
        Ok(g) => g,
        Err(_) => return -6,
    };
    let (Some(inner), Some(write_f)) = (&*guard, syms().write) else {
        return -6;
    };
    let ret = write_f(
        inner.track,
        ptr.add(offset as usize) as *const c_void,
        size_in_bytes as usize,
        blocking == JNI_TRUE,
    );
    map_write_ret(ret)
}

#[no_mangle]
pub unsafe extern "C" fn Java_ru_yandex_music_uncensored_LyudskoeDirectAudioTrack_nativeWriteByteArray(
    env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
    arr: jbyteArray,
    offset: jint,
    size_in_bytes: jint,
    blocking: jboolean,
) -> jint {
    if handle == 0 || arr.is_null() || size_in_bytes <= 0 || offset < 0 {
        return 0;
    }
    let elems = get_byte_array_elements(env, arr);
    if elems.is_null() {
        return -2;
    }
    let ret = {
        let h = &*(handle as *const DirectTrackHolder);
        if let Ok(guard) = h.inner.lock() {
            match (&*guard, syms().write) {
                (Some(inner), Some(write_f)) => write_f(
                    inner.track,
                    elems.add(offset as usize) as *const c_void,
                    size_in_bytes as usize,
                    blocking == JNI_TRUE,
                ),
                _ => -32,
            }
        } else {
            -32
        }
    };
    release_byte_array_elements(env, arr, elems, JNI_ABORT);
    map_write_ret(ret)
}

#[no_mangle]
pub unsafe extern "C" fn Java_ru_yandex_music_uncensored_LyudskoeDirectAudioTrack_nativeSetVolume(
    _env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
    left: jfloat,
    right: jfloat,
) -> jint {
    if handle == 0 {
        return -1;
    }
    let h = &*(handle as *const DirectTrackHolder);
    let guard = match h.inner.lock() {
        Ok(g) => g,
        Err(_) => return -1,
    };
    let Some(inner) = &*guard else {
        return -1;
    };
    let s = syms();
    if let Some(f2) = s.set_vol2 {
        return f2(inner.track, left, right);
    }
    if let Some(f1) = s.set_vol1 {
        return f1(inner.track, left);
    }
    0
}

#[no_mangle]
pub unsafe extern "C" fn Java_ru_yandex_music_uncensored_LyudskoeDirectAudioTrack_nativeGetPosition(
    _env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
) -> jint {
    if handle == 0 {
        return 0;
    }
    let Some(f) = syms().get_pos else { return 0; };
    let h = &*(handle as *const DirectTrackHolder);
    if let Ok(guard) = h.inner.lock() {
        if let Some(inner) = &*guard {
            let mut pos: u32 = 0;
            if f(inner.track, &mut pos) == 0 {
                return pos as jint;
            }
        }
    }
    0
}

#[no_mangle]
pub unsafe extern "C" fn Java_ru_yandex_music_uncensored_LyudskoeDirectAudioTrack_nativeGetTimestamp(
    env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
    out_pos_and_nano: jlongArray,
) -> jboolean {
    if handle == 0 || out_pos_and_nano.is_null() {
        return JNI_FALSE;
    }
    let Some(f) = syms().get_ts else { return JNI_FALSE; };
    let mut ts = NativeAudioTimestamp {
        m_position: 0,
        m_time: Timespec { tv_sec: 0, tv_nsec: 0 },
    };
    let rc = {
        let h = &*(handle as *const DirectTrackHolder);
        if let Ok(guard) = h.inner.lock() {
            if let Some(inner) = &*guard {
                f(inner.track, &mut ts)
            } else {
                -1
            }
        } else {
            -1
        }
    };
    if rc != 0 {
        return JNI_FALSE;
    }
    let pair = [
        ts.m_position as i64,
        (ts.m_time.tv_sec as i64)
            .saturating_mul(1_000_000_000)
            .saturating_add(ts.m_time.tv_nsec as i64),
    ];
    set_long_array_region(env, out_pos_and_nano, 0, &pair);
    JNI_TRUE
}

#[no_mangle]
pub unsafe extern "C" fn Java_ru_yandex_music_uncensored_LyudskoeDirectAudioTrack_nativeGetOutputHandle(
    _env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
) -> jint {
    if handle == 0 {
        -1
    } else {
        (&*(handle as *const DirectTrackHolder)).output_handle
    }
}

#[no_mangle]
pub unsafe extern "C" fn Java_ru_yandex_music_uncensored_LyudskoeDirectAudioTrack_nativeGetSampleRate(
    _env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
) -> jint {
    if handle == 0 {
        0
    } else {
        (&*(handle as *const DirectTrackHolder)).sample_rate as jint
    }
}

#[no_mangle]
pub unsafe extern "C" fn Java_ru_yandex_music_uncensored_LyudskoeDirectAudioTrack_nativeGetBufferSizeInFrames(
    _env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
) -> jint {
    if handle == 0 {
        return 0;
    }
    let Some(f) = syms().get_buf_frames else { return 0; };
    let h = &*(handle as *const DirectTrackHolder);
    if let Ok(guard) = h.inner.lock() {
        if let Some(inner) = &*guard {
            return f(inner.track) as jint;
        }
    }
    0
}

#[no_mangle]
pub unsafe extern "C" fn Java_ru_yandex_music_uncensored_LyudskoeDirectAudioTrack_nativeGetLatency(
    _env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
) -> jint {
    if handle == 0 {
        return 0;
    }
    let Some(f) = syms().latency else { return 0; };
    let h = &*(handle as *const DirectTrackHolder);
    if let Ok(guard) = h.inner.lock() {
        if let Some(inner) = &*guard {
            return f(inner.track) as jint;
        }
    }
    0
}

#[no_mangle]
pub unsafe extern "C" fn Java_ru_yandex_music_uncensored_LyudskoeDirectAudioTrack_nativeSetOutputDevice(
    _env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
    dev_id: jint,
) -> jboolean {
    if handle == 0 {
        return JNI_FALSE;
    }
    let Some(f) = syms().set_out_dev else { return JNI_FALSE; };
    let h = &*(handle as *const DirectTrackHolder);
    if let Ok(guard) = h.inner.lock() {
        if let Some(inner) = &*guard {
            return if f(inner.track, dev_id) == 0 { JNI_TRUE } else { JNI_FALSE };
        }
    }
    JNI_FALSE
}
