//! Zero-dependency minimal JNI ABI definitions for Android (LP64 / ILP32).
//! Matches Android NDK `<jni.h>` JNINativeInterface function table offsets exactly.

#![allow(non_camel_case_types, non_snake_case, dead_code)]

use std::ffi::{c_char, c_int, c_void, CStr, CString};

pub type jboolean = u8;
pub type jbyte = i8;
pub type jchar = u16;
pub type jshort = i16;
pub type jint = i32;
pub type jlong = i64;
pub type jfloat = f32;
pub type jdouble = f64;
pub type jsize = jint;

pub type jobject = *mut c_void;
pub type jclass = jobject;
pub type jstring = jobject;
pub type jarray = jobject;
pub type jbyteArray = jarray;
pub type jbooleanArray = jarray;
pub type jintArray = jarray;
pub type jlongArray = jarray;
pub type jfloatArray = jarray;
pub type jobjectArray = jarray;

pub const JNI_FALSE: jboolean = 0;
pub const JNI_TRUE: jboolean = 1;
pub const JNI_ABORT: jint = 2;

/// JNIEnv is a pointer to a pointer to the JNINativeInterface function table.
pub type JNIEnv = *const *const *const c_void;

// Exact JNINativeInterface table indices from Android NDK <jni.h>:
const IDX_FIND_CLASS: usize = 6;
const IDX_DELETE_LOCAL_REF: usize = 23;
const IDX_NEW_STRING_UTF: usize = 167;
const IDX_GET_STRING_UTF_CHARS: usize = 169;
const IDX_RELEASE_STRING_UTF_CHARS: usize = 170;
const IDX_GET_ARRAY_LENGTH: usize = 171;
const IDX_NEW_OBJECT_ARRAY: usize = 172;
const IDX_SET_OBJECT_ARRAY_ELEMENT: usize = 174;
const IDX_NEW_INT_ARRAY: usize = 179;
const IDX_NEW_LONG_ARRAY: usize = 180;
const IDX_NEW_FLOAT_ARRAY: usize = 181;
const IDX_GET_BYTE_ARRAY_ELEMENTS: usize = 184;
const IDX_GET_INT_ARRAY_ELEMENTS: usize = 187;
const IDX_GET_LONG_ARRAY_ELEMENTS: usize = 188;
const IDX_RELEASE_BYTE_ARRAY_ELEMENTS: usize = 192;
const IDX_RELEASE_INT_ARRAY_ELEMENTS: usize = 195;
const IDX_RELEASE_LONG_ARRAY_ELEMENTS: usize = 196;
const IDX_GET_BOOLEAN_ARRAY_REGION: usize = 199;
const IDX_GET_BYTE_ARRAY_REGION: usize = 200;
const IDX_SET_BYTE_ARRAY_REGION: usize = 208;
const IDX_SET_INT_ARRAY_REGION: usize = 211;
const IDX_SET_LONG_ARRAY_REGION: usize = 212;
const IDX_SET_FLOAT_ARRAY_REGION: usize = 213;
const IDX_GET_DIRECT_BUFFER_ADDRESS: usize = 230;
const IDX_GET_DIRECT_BUFFER_CAPACITY: usize = 231;

#[inline]
unsafe fn vtable_fn<F: Copy>(env: *mut JNIEnv, idx: usize) -> F {
    let table = *env;
    let ptr = *table.add(idx);
    std::mem::transmute_copy(&ptr)
}

pub unsafe fn find_class(env: *mut JNIEnv, name: &CStr) -> jclass {
    let f: extern "C" fn(*mut JNIEnv, *const c_char) -> jclass = vtable_fn(env, IDX_FIND_CLASS);
    f(env, name.as_ptr())
}

pub unsafe fn delete_local_ref(env: *mut JNIEnv, obj: jobject) {
    if obj.is_null() {
        return;
    }
    let f: extern "C" fn(*mut JNIEnv, jobject) = vtable_fn(env, IDX_DELETE_LOCAL_REF);
    f(env, obj);
}

pub unsafe fn new_string_utf(env: *mut JNIEnv, s: &str) -> jstring {
    let f: extern "C" fn(*mut JNIEnv, *const c_char) -> jstring = vtable_fn(env, IDX_NEW_STRING_UTF);
    if let Ok(c) = CString::new(s) {
        f(env, c.as_ptr())
    } else {
        let sanitized: String = s.chars().filter(|&ch| ch != '\0').collect();
        let c = CString::new(sanitized).unwrap_or_else(|_| CString::new("").unwrap());
        f(env, c.as_ptr())
    }
}

pub unsafe fn get_string_rust(env: *mut JNIEnv, js: jstring) -> Option<String> {
    if js.is_null() {
        return None;
    }
    let get_f: extern "C" fn(*mut JNIEnv, jstring, *mut jboolean) -> *const c_char =
        vtable_fn(env, IDX_GET_STRING_UTF_CHARS);
    let rel_f: extern "C" fn(*mut JNIEnv, jstring, *const c_char) =
        vtable_fn(env, IDX_RELEASE_STRING_UTF_CHARS);
    let ptr = get_f(env, js, std::ptr::null_mut());
    if ptr.is_null() {
        return None;
    }
    let s = CStr::from_ptr(ptr).to_string_lossy().into_owned();
    rel_f(env, js, ptr);
    Some(s)
}

pub unsafe fn get_array_length(env: *mut JNIEnv, arr: jarray) -> jsize {
    if arr.is_null() {
        return 0;
    }
    let f: extern "C" fn(*mut JNIEnv, jarray) -> jsize = vtable_fn(env, IDX_GET_ARRAY_LENGTH);
    f(env, arr)
}

pub unsafe fn new_string_array(env: *mut JNIEnv, items: &[String]) -> jobjectArray {
    let cls_name = CStr::from_bytes_with_nul_unchecked(b"java/lang/String\0");
    let str_cls = find_class(env, cls_name);
    if str_cls.is_null() {
        return std::ptr::null_mut();
    }
    let new_arr: extern "C" fn(*mut JNIEnv, jsize, jclass, jobject) -> jobjectArray =
        vtable_fn(env, IDX_NEW_OBJECT_ARRAY);
    let set_elem: extern "C" fn(*mut JNIEnv, jobjectArray, jsize, jobject) =
        vtable_fn(env, IDX_SET_OBJECT_ARRAY_ELEMENT);

    let arr = new_arr(env, items.len() as jsize, str_cls, std::ptr::null_mut());
    delete_local_ref(env, str_cls);
    if arr.is_null() {
        return std::ptr::null_mut();
    }
    for (i, item) in items.iter().enumerate() {
        let js = new_string_utf(env, item);
        set_elem(env, arr, i as jsize, js);
        delete_local_ref(env, js);
    }
    arr
}

pub unsafe fn new_long_array_from_slice(env: *mut JNIEnv, data: &[i64]) -> jlongArray {
    let new_f: extern "C" fn(*mut JNIEnv, jsize) -> jlongArray = vtable_fn(env, IDX_NEW_LONG_ARRAY);
    let arr = new_f(env, data.len() as jsize);
    if arr.is_null() || data.is_empty() {
        return arr;
    }
    set_long_array_region(env, arr, 0, data);
    arr
}

pub unsafe fn new_float_array_from_slice(env: *mut JNIEnv, data: &[f32]) -> jfloatArray {
    let new_f: extern "C" fn(*mut JNIEnv, jsize) -> jfloatArray = vtable_fn(env, IDX_NEW_FLOAT_ARRAY);
    let arr = new_f(env, data.len() as jsize);
    if arr.is_null() || data.is_empty() {
        return arr;
    }
    let set_f: extern "C" fn(*mut JNIEnv, jfloatArray, jsize, jsize, *const jfloat) =
        vtable_fn(env, IDX_SET_FLOAT_ARRAY_REGION);
    set_f(env, arr, 0, data.len() as jsize, data.as_ptr());
    arr
}

pub unsafe fn copy_boolean_array(env: *mut JNIEnv, arr: jbooleanArray) -> Vec<bool> {
    if arr.is_null() {
        return Vec::new();
    }
    let len = get_array_length(env, arr);
    if len <= 0 {
        return Vec::new();
    }
    let mut raw = vec![0u8; len as usize];
    let f: extern "C" fn(*mut JNIEnv, jbooleanArray, jsize, jsize, *mut jboolean) =
        vtable_fn(env, IDX_GET_BOOLEAN_ARRAY_REGION);
    f(env, arr, 0, len, raw.as_mut_ptr());
    raw.into_iter().map(|b| b != 0).collect()
}

pub unsafe fn set_long_array_region(env: *mut JNIEnv, arr: jlongArray, start: jsize, data: &[i64]) {
    if arr.is_null() || data.is_empty() {
        return;
    }
    let f: extern "C" fn(*mut JNIEnv, jlongArray, jsize, jsize, *const jlong) =
        vtable_fn(env, IDX_SET_LONG_ARRAY_REGION);
    f(env, arr, start, data.len() as jsize, data.as_ptr());
}

pub unsafe fn copy_byte_array(env: *mut JNIEnv, arr: jbyteArray) -> Vec<u8> {
    if arr.is_null() {
        return Vec::new();
    }
    let len = get_array_length(env, arr);
    if len <= 0 {
        return Vec::new();
    }
    let mut buf = vec![0u8; len as usize];
    let f: extern "C" fn(*mut JNIEnv, jbyteArray, jsize, jsize, *mut jbyte) =
        vtable_fn(env, IDX_GET_BYTE_ARRAY_REGION);
    f(env, arr, 0, len, buf.as_mut_ptr() as *mut jbyte);
    buf
}

pub unsafe fn copy_byte_array_slice(env: *mut JNIEnv, arr: jbyteArray, off: jsize, len: jsize) -> Vec<u8> {
    if arr.is_null() || off < 0 || len <= 0 {
        return Vec::new();
    }
    let total = get_array_length(env, arr);
    if off >= total {
        return Vec::new();
    }
    let count = len.min(total - off);
    let mut buf = vec![0u8; count as usize];
    let f: extern "C" fn(*mut JNIEnv, jbyteArray, jsize, jsize, *mut jbyte) =
        vtable_fn(env, IDX_GET_BYTE_ARRAY_REGION);
    f(env, arr, off, count, buf.as_mut_ptr() as *mut jbyte);
    buf
}

pub unsafe fn set_byte_array_region(env: *mut JNIEnv, arr: jbyteArray, start: jsize, data: &[u8]) {
    if arr.is_null() || data.is_empty() {
        return;
    }
    let f: extern "C" fn(*mut JNIEnv, jbyteArray, jsize, jsize, *const jbyte) =
        vtable_fn(env, IDX_SET_BYTE_ARRAY_REGION);
    f(env, arr, start, data.len() as jsize, data.as_ptr() as *const jbyte);
}

pub unsafe fn copy_int_array(env: *mut JNIEnv, arr: jintArray) -> Vec<i32> {
    if arr.is_null() {
        return Vec::new();
    }
    let len = get_array_length(env, arr);
    if len <= 0 {
        return Vec::new();
    }
    let get_f: extern "C" fn(*mut JNIEnv, jintArray, *mut jboolean) -> *mut jint =
        vtable_fn(env, IDX_GET_INT_ARRAY_ELEMENTS);
    let rel_f: extern "C" fn(*mut JNIEnv, jintArray, *mut jint, jint) =
        vtable_fn(env, IDX_RELEASE_INT_ARRAY_ELEMENTS);
    let ptr = get_f(env, arr, std::ptr::null_mut());
    if ptr.is_null() {
        return Vec::new();
    }
    let out = std::slice::from_raw_parts(ptr, len as usize).to_vec();
    rel_f(env, arr, ptr, JNI_ABORT);
    out
}

pub unsafe fn copy_long_array(env: *mut JNIEnv, arr: jlongArray) -> Vec<i64> {
    if arr.is_null() {
        return Vec::new();
    }
    let len = get_array_length(env, arr);
    if len <= 0 {
        return Vec::new();
    }
    let get_f: extern "C" fn(*mut JNIEnv, jlongArray, *mut jboolean) -> *mut jlong =
        vtable_fn(env, IDX_GET_LONG_ARRAY_ELEMENTS);
    let rel_f: extern "C" fn(*mut JNIEnv, jlongArray, *mut jlong, jint) =
        vtable_fn(env, IDX_RELEASE_LONG_ARRAY_ELEMENTS);
    let ptr = get_f(env, arr, std::ptr::null_mut());
    if ptr.is_null() {
        return Vec::new();
    }
    let out = std::slice::from_raw_parts(ptr, len as usize).to_vec();
    rel_f(env, arr, ptr, JNI_ABORT);
    out
}

pub unsafe fn get_byte_array_elements(env: *mut JNIEnv, arr: jbyteArray) -> *mut jbyte {
    let f: extern "C" fn(*mut JNIEnv, jbyteArray, *mut jboolean) -> *mut jbyte =
        vtable_fn(env, IDX_GET_BYTE_ARRAY_ELEMENTS);
    f(env, arr, std::ptr::null_mut())
}

pub unsafe fn release_byte_array_elements(env: *mut JNIEnv, arr: jbyteArray, elems: *mut jbyte, mode: jint) {
    let f: extern "C" fn(*mut JNIEnv, jbyteArray, *mut jbyte, jint) =
        vtable_fn(env, IDX_RELEASE_BYTE_ARRAY_ELEMENTS);
    f(env, arr, elems, mode);
}

pub unsafe fn get_direct_buffer_address(env: *mut JNIEnv, buf: jobject) -> *mut u8 {
    if buf.is_null() {
        return std::ptr::null_mut();
    }
    let f: extern "C" fn(*mut JNIEnv, jobject) -> *mut c_void =
        vtable_fn(env, IDX_GET_DIRECT_BUFFER_ADDRESS);
    f(env, buf) as *mut u8
}

pub unsafe fn get_direct_buffer_capacity(env: *mut JNIEnv, buf: jobject) -> i64 {
    if buf.is_null() {
        return -1;
    }
    let f: extern "C" fn(*mut JNIEnv, jobject) -> jlong =
        vtable_fn(env, IDX_GET_DIRECT_BUFFER_CAPACITY);
    f(env, buf)
}

// Android NDK logging via liblog.so
pub const ANDROID_LOG_INFO: c_int = 4;
pub const ANDROID_LOG_WARN: c_int = 5;
pub const ANDROID_LOG_ERROR: c_int = 6;

extern "C" {
    fn __android_log_write(prio: c_int, tag: *const c_char, text: *const c_char) -> c_int;
}

pub fn log_write(prio: c_int, tag: &str, msg: &str) {
    let c_tag = CString::new(tag).unwrap_or_else(|_| CString::new("LyudskoeRust").unwrap());
    let c_msg = CString::new(msg.replace('\0', " ")).unwrap_or_else(|_| CString::new("").unwrap());
    unsafe {
        __android_log_write(prio, c_tag.as_ptr(), c_msg.as_ptr());
    }
}

#[macro_export]
macro_rules! log_i {
    ($tag:expr, $($arg:tt)*) => {
        $crate::jni_abi::log_write($crate::jni_abi::ANDROID_LOG_INFO, $tag, &format!($($arg)*))
    };
}

#[macro_export]
macro_rules! log_w {
    ($tag:expr, $($arg:tt)*) => {
        $crate::jni_abi::log_write($crate::jni_abi::ANDROID_LOG_WARN, $tag, &format!($($arg)*))
    };
}

#[macro_export]
macro_rules! log_e {
    ($tag:expr, $($arg:tt)*) => {
        $crate::jni_abi::log_write($crate::jni_abi::ANDROID_LOG_ERROR, $tag, &format!($($arg)*))
    };
}
