//! Off-heap Playlist Track Metadata (`uncensored_tracks.tsv`), zero-dependency JSON Catalog v2
//! parser (`catalog.json`), and Lyrics JSON/LRC extractor (`lrclib.net`) in pure Rust.

use crate::catalog::{parse_track_id_bytes, FxHasher};
use crate::jni_abi::*;
use std::collections::HashMap;
use std::hash::BuildHasherDefault;
use std::sync::{OnceLock, RwLock};

type FxMap<K, V> = HashMap<K, V, BuildHasherDefault<FxHasher>>;

struct TrackMeta {
    id: u64,
    id_str: String,
    title: String,
    artists_display: String,
    artist_ids_joined: String,   // separated by \x1e
    artist_names_joined: String, // separated by \x1e
    duration_ms_str: String,
    cover_uri: String,
    genre: String,
}

impl TrackMeta {
    fn to_strings(&self) -> [String; 8] {
        [
            self.id_str.clone(),
            self.title.clone(),
            self.artists_display.clone(),
            self.artist_ids_joined.clone(),
            self.artist_names_joined.clone(),
            self.duration_ms_str.clone(),
            self.cover_uri.clone(),
            self.genre.clone(),
        ]
    }
}

struct MetaStore {
    entries: Vec<TrackMeta>,
    by_id: FxMap<u64, usize>,
}

impl MetaStore {
    fn new() -> Self {
        Self {
            entries: Vec::with_capacity(3000),
            by_id: FxMap::with_capacity_and_hasher(3000, Default::default()),
        }
    }
}

static META_STORE: OnceLock<RwLock<MetaStore>> = OnceLock::new();

fn store() -> &'static RwLock<MetaStore> {
    META_STORE.get_or_init(|| RwLock::new(MetaStore::new()))
}

pub fn meta_count() -> usize {
    store().read().map(|s| s.entries.len()).unwrap_or(0)
}

fn parse_artists_field(raw: &str) -> (String, String, String) {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return (String::new(), String::new(), String::new());
    }
    let mut ids = Vec::new();
    let mut names = Vec::new();
    if trimmed.contains('\u{001f}') || trimmed.contains('\u{001e}') {
        for pair in trimmed.split('\u{001e}') {
            if let Some(sep) = pair.find('\u{001f}') {
                let aid = pair[..sep].trim();
                let aname = pair[sep + 1..].trim();
                if !aname.is_empty() {
                    ids.push(aid);
                    names.push(aname);
                }
            } else {
                let p = pair.trim();
                if !p.is_empty() {
                    ids.push("");
                    names.push(p);
                }
            }
        }
    } else {
        for part in trimmed.split(',') {
            let p = part.trim();
            if !p.is_empty() {
                ids.push("");
                names.push(p);
            }
        }
    }
    let display = if names.is_empty() {
        trimmed.to_owned()
    } else {
        names.join(", ")
    };
    (display, ids.join("\u{001e}"), names.join("\u{001e}"))
}

#[no_mangle]
pub unsafe extern "C" fn Java_ru_yandex_music_uncensored_LyudskoeRustBridge_nativeMetaClear(
    _env: *mut JNIEnv,
    _cls: jclass,
) {
    if let Ok(mut s) = store().write() {
        s.entries.clear();
        s.by_id.clear();
    }
}

#[no_mangle]
pub unsafe extern "C" fn Java_ru_yandex_music_uncensored_LyudskoeRustBridge_nativeMetaLoadTsv(
    env: *mut JNIEnv,
    _cls: jclass,
    data_arr: jbyteArray,
    replace: jboolean,
) -> jint {
    if data_arr.is_null() {
        return 0;
    }
    let len = get_array_length(env, data_arr);
    if len <= 0 {
        return 0;
    }
    let elems = get_byte_array_elements(env, data_arr);
    if elems.is_null() {
        return 0;
    }
    let bytes = std::slice::from_raw_parts(elems as *const u8, len as usize);

    let added = if let Ok(mut s) = store().write() {
        if replace == JNI_TRUE {
            s.entries.clear();
            s.by_id.clear();
        }
        let mut cnt: i32 = 0;
        for line_bytes in bytes.split(|&b| b == b'\n') {
            let line_bytes = if line_bytes.last() == Some(&b'\r') {
                &line_bytes[..line_bytes.len() - 1]
            } else {
                line_bytes
            };
            if line_bytes.is_empty() {
                continue;
            }
            let Ok(line) = std::str::from_utf8(line_bytes) else { continue; };
            let mut cols = line.split('\t');
            let Some(c0) = cols.next() else { continue; };
            let Some(tid) = parse_track_id_bytes(c0.as_bytes()) else { continue; };
            if s.by_id.contains_key(&tid) {
                continue;
            }
            let title = cols.next().unwrap_or("").trim().to_owned();
            let raw_artists = cols.next().unwrap_or("");
            let dur_raw = cols.next().unwrap_or("0").trim();
            let dur_ms: i64 = dur_raw.parse().unwrap_or(0);
            let cover = cols.next().unwrap_or("").trim().to_owned();
            let genre = cols.next().unwrap_or("").trim().to_owned();
            let (artists_display, artist_ids_joined, artist_names_joined) = parse_artists_field(raw_artists);

            let idx = s.entries.len();
            s.entries.push(TrackMeta {
                id: tid,
                id_str: tid.to_string(),
                title,
                artists_display,
                artist_ids_joined,
                artist_names_joined,
                duration_ms_str: dur_ms.to_string(),
                cover_uri: cover,
                genre,
            });
            s.by_id.insert(tid, idx);
            cnt += 1;
        }
        cnt
    } else {
        0
    };

    release_byte_array_elements(env, data_arr, elems, JNI_ABORT);
    added
}

#[no_mangle]
pub unsafe extern "C" fn Java_ru_yandex_music_uncensored_LyudskoeRustBridge_nativeMetaCount(
    _env: *mut JNIEnv,
    _cls: jclass,
) -> jint {
    meta_count() as jint
}

#[no_mangle]
pub unsafe extern "C" fn Java_ru_yandex_music_uncensored_LyudskoeRustBridge_nativeMetaGetByIndex(
    env: *mut JNIEnv,
    _cls: jclass,
    index: jint,
) -> jobjectArray {
    if index < 0 {
        return std::ptr::null_mut();
    }
    let fields = {
        let Ok(s) = store().read() else { return std::ptr::null_mut(); };
        s.entries.get(index as usize).map(|m| m.to_strings())
    };
    match fields {
        Some(arr) => new_string_array(env, &arr),
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub unsafe extern "C" fn Java_ru_yandex_music_uncensored_LyudskoeRustBridge_nativeMetaGetByIdLong(
    env: *mut JNIEnv,
    _cls: jclass,
    track_id: jlong,
) -> jobjectArray {
    if track_id <= 0 {
        return std::ptr::null_mut();
    }
    let fields = {
        let Ok(s) = store().read() else { return std::ptr::null_mut(); };
        s.by_id
            .get(&(track_id as u64))
            .and_then(|&idx| s.entries.get(idx))
            .map(|m| m.to_strings())
    };
    match fields {
        Some(arr) => new_string_array(env, &arr),
        None => std::ptr::null_mut(),
    }
}

// ===========================================================================
// Zero-dependency Minimal Recursive-Descent JSON Parser in Rust
// ===========================================================================

enum JsonVal {
    Null,
    Bool(bool),
    Num(f64),
    Str(String),
    Arr(Vec<JsonVal>),
    Obj(Vec<(String, JsonVal)>),
}

impl JsonVal {
    fn get(&self, key: &str) -> Option<&JsonVal> {
        if let JsonVal::Obj(pairs) = self {
            for (k, v) in pairs {
                if k == key {
                    return Some(v);
                }
            }
        }
        None
    }
    fn as_str(&self) -> Option<&str> {
        if let JsonVal::Str(s) = self { Some(s.as_str()) } else { None }
    }
    fn as_bool(&self) -> Option<bool> {
        if let JsonVal::Bool(b) = self { Some(*b) } else { None }
    }
    fn as_i64(&self) -> Option<i64> {
        match self {
            JsonVal::Num(n) => Some(*n as i64),
            JsonVal::Str(s) => s.trim().parse::<i64>().ok(),
            _ => None,
        }
    }
    fn as_arr(&self) -> Option<&[JsonVal]> {
        if let JsonVal::Arr(v) = self { Some(v.as_slice()) } else { None }
    }
}

struct JsonParser<'a> {
    b: &'a [u8],
    pos: usize,
}

impl<'a> JsonParser<'a> {
    fn new(b: &'a [u8]) -> Self {
        Self { b, pos: 0 }
    }
    fn skip_ws(&mut self) {
        while self.pos < self.b.len() && matches!(self.b[self.pos], b' ' | b'\n' | b'\r' | b'\t') {
            self.pos += 1;
        }
    }
    fn peek(&mut self) -> Option<u8> {
        self.skip_ws();
        self.b.get(self.pos).copied()
    }
    fn parse_val(&mut self, depth: usize) -> Option<JsonVal> {
        if depth > 32 {
            return None;
        }
        match self.peek()? {
            b'{' => self.parse_obj(depth + 1),
            b'[' => self.parse_arr(depth + 1),
            b'"' => Some(JsonVal::Str(self.parse_str()?)),
            b't' => {
                if self.b[self.pos..].starts_with(b"true") {
                    self.pos += 4;
                    Some(JsonVal::Bool(true))
                } else {
                    None
                }
            }
            b'f' => {
                if self.b[self.pos..].starts_with(b"false") {
                    self.pos += 5;
                    Some(JsonVal::Bool(false))
                } else {
                    None
                }
            }
            b'n' => {
                if self.b[self.pos..].starts_with(b"null") {
                    self.pos += 4;
                    Some(JsonVal::Null)
                } else {
                    None
                }
            }
            c if c == b'-' || c.is_ascii_digit() => self.parse_num(),
            _ => None,
        }
    }
    fn parse_obj(&mut self, depth: usize) -> Option<JsonVal> {
        self.pos += 1; // '{'
        let mut pairs = Vec::new();
        if self.peek()? == b'}' {
            self.pos += 1;
            return Some(JsonVal::Obj(pairs));
        }
        loop {
            if self.peek()? != b'"' {
                return None;
            }
            let k = self.parse_str()?;
            if self.peek()? != b':' {
                return None;
            }
            self.pos += 1;
            let v = self.parse_val(depth)?;
            pairs.push((k, v));
            match self.peek()? {
                b',' => self.pos += 1,
                b'}' => {
                    self.pos += 1;
                    break;
                }
                _ => return None,
            }
        }
        Some(JsonVal::Obj(pairs))
    }
    fn parse_arr(&mut self, depth: usize) -> Option<JsonVal> {
        self.pos += 1; // '['
        let mut items = Vec::new();
        if self.peek()? == b']' {
            self.pos += 1;
            return Some(JsonVal::Arr(items));
        }
        loop {
            items.push(self.parse_val(depth)?);
            match self.peek()? {
                b',' => self.pos += 1,
                b']' => {
                    self.pos += 1;
                    break;
                }
                _ => return None,
            }
        }
        Some(JsonVal::Arr(items))
    }
    fn parse_str(&mut self) -> Option<String> {
        if self.b.get(self.pos) != Some(&b'"') {
            return None;
        }
        self.pos += 1;
        let start = self.pos;
        // Fast scan if no escape chars
        while self.pos < self.b.len() {
            let c = self.b[self.pos];
            if c == b'"' {
                let s = std::str::from_utf8(&self.b[start..self.pos]).ok()?.to_owned();
                self.pos += 1;
                return Some(s);
            }
            if c == b'\\' {
                break;
            }
            self.pos += 1;
        }
        let mut out = String::from_utf8_lossy(&self.b[start..self.pos]).into_owned();
        while self.pos < self.b.len() {
            let c = self.b[self.pos];
            self.pos += 1;
            if c == b'"' {
                return Some(out);
            }
            if c == b'\\' {
                let esc = *self.b.get(self.pos)?;
                self.pos += 1;
                match esc {
                    b'"' => out.push('"'),
                    b'\\' => out.push('\\'),
                    b'/' => out.push('/'),
                    b'b' => out.push('\u{0008}'),
                    b'f' => out.push('\u{000C}'),
                    b'n' => out.push('\n'),
                    b'r' => out.push('\r'),
                    b't' => out.push('\t'),
                    b'u' => {
                        let hex = std::str::from_utf8(self.b.get(self.pos..self.pos + 4)?).ok()?;
                        let code = u16::from_str_radix(hex, 16).ok()?;
                        self.pos += 4;
                        if (0xD800..=0xDBFF).contains(&code)
                            && self.b.get(self.pos..self.pos + 2) == Some(b"\\u")
                        {
                            let hex2 = std::str::from_utf8(self.b.get(self.pos + 2..self.pos + 6)?).ok()?;
                            if let Ok(low) = u16::from_str_radix(hex2, 16) {
                                if (0xDC00..=0xDFFF).contains(&low) {
                                    self.pos += 6;
                                    let cp = 0x10000
                                        + (((code as u32 - 0xD800) << 10) | (low as u32 - 0xDC00));
                                    if let Some(ch) = char::from_u32(cp) {
                                        out.push(ch);
                                        continue;
                                    }
                                }
                            }
                        }
                        if let Some(ch) = char::from_u32(code as u32) {
                            out.push(ch);
                        }
                    }
                    _ => out.push(esc as char),
                }
            } else {
                // Copy UTF-8 chunk up to next quote or backslash
                let chunk_start = self.pos - 1;
                while self.pos < self.b.len() && self.b[self.pos] != b'"' && self.b[self.pos] != b'\\' {
                    self.pos += 1;
                }
                out.push_str(&String::from_utf8_lossy(&self.b[chunk_start..self.pos]));
            }
        }
        None
    }
    fn parse_num(&mut self) -> Option<JsonVal> {
        let start = self.pos;
        while self.pos < self.b.len()
            && matches!(self.b[self.pos], b'0'..=b'9' | b'-' | b'+' | b'.' | b'e' | b'E')
        {
            self.pos += 1;
        }
        let s = std::str::from_utf8(&self.b[start..self.pos]).ok()?;
        Some(JsonVal::Num(s.parse::<f64>().ok()?))
    }
}

fn source_obj_rank(so: &JsonVal) -> i32 {
    let codec = so.get("codec").and_then(|v| v.as_str()).unwrap_or("").to_ascii_lowercase();
    let br = so.get("bitrate").and_then(|v| v.as_i64()).unwrap_or(0) as i32;
    let base = if codec.contains("flac") && codec.contains("mp4") {
        95
    } else if codec.contains("flac") || codec.contains("wav") {
        100
    } else if codec.contains("aac") && (codec.contains("mp4") || codec.contains("m4a")) {
        72
    } else if codec.contains("aac") || codec.contains("m4a") {
        65
    } else if codec.contains("opus") {
        60
    } else if codec.contains("mp3") {
        50
    } else {
        40
    };
    base * 1000 + br.min(999)
}

/// Parses Catalog v1/v2 JSON completely in Rust, returning flattened TSV lines:
/// `"id\turl1|url2\ttitle\tartist"` so Java can merge/save disk cache without `org.json.JSONObject`.
#[no_mangle]
pub unsafe extern "C" fn Java_ru_yandex_music_uncensored_LyudskoeRustBridge_nativeParseOwnCatalogJson(
    env: *mut JNIEnv,
    _cls: jclass,
    json_arr: jbyteArray,
) -> jobjectArray {
    if json_arr.is_null() {
        return std::ptr::null_mut();
    }
    let len = get_array_length(env, json_arr);
    if len <= 0 {
        return std::ptr::null_mut();
    }
    let elems = get_byte_array_elements(env, json_arr);
    if elems.is_null() {
        return std::ptr::null_mut();
    }
    let bytes = std::slice::from_raw_parts(elems as *const u8, len as usize);
    let parsed = JsonParser::new(bytes).parse_val(0);
    release_byte_array_elements(env, json_arr, elems, JNI_ABORT);

    let Some(root) = parsed else { return std::ptr::null_mut(); };
    let Some(tracks) = root.get("tracks").and_then(|v| v.as_arr()) else {
        return std::ptr::null_mut();
    };

    let mut rows: Vec<String> = Vec::with_capacity(tracks.len());
    for item in tracks {
        let status = item.get("status").and_then(|v| v.as_str()).unwrap_or("");
        if !status.is_empty() && status != "verified" {
            continue;
        }
        let tid = match item.get("id") {
            Some(JsonVal::Str(s)) => parse_track_id_bytes(s.as_bytes()),
            Some(JsonVal::Num(n)) if *n > 0.0 => Some(*n as u64),
            _ => None,
        };
        let Some(tid) = tid else { continue; };

        let mut urls: Vec<(i32, String)> = Vec::new();
        if let Some(sources) = item.get("sources").and_then(|v| v.as_arr()) {
            for so in sources {
                if let Some(u) = so.get("url").and_then(|v| v.as_str()) {
                    let u = u.trim();
                    if u.starts_with("http://") || u.starts_with("https://") {
                        urls.push((source_obj_rank(so), u.to_owned()));
                    }
                }
            }
            urls.sort_by(|a, b| b.0.cmp(&a.0));
        }
        let mut dedup_urls: Vec<String> = Vec::with_capacity(urls.len() + 1);
        for (_, u) in urls {
            if !dedup_urls.iter().any(|e| e == &u) {
                dedup_urls.push(u);
            }
        }
        if let Some(u) = item.get("url").and_then(|v| v.as_str()) {
            let u = u.trim();
            if (u.starts_with("http://") || u.starts_with("https://"))
                && !dedup_urls.iter().any(|e| e == u)
            {
                dedup_urls.push(u.to_owned());
            }
        }
        if dedup_urls.is_empty() {
            continue;
        }
        let title = item.get("title").and_then(|v| v.as_str()).unwrap_or("").trim().replace('\t', " ");
        let artist = item.get("artist").and_then(|v| v.as_str()).unwrap_or("").trim().replace('\t', " ");
        rows.push(format!("{}\t{}\t{}\t{}", tid, dedup_urls.join("|"), title, artist));
    }
    new_string_array(env, &rows)
}

fn extract_lyrics_obj(obj: &JsonVal, prefer_sync: bool) -> Option<[String; 2]> {
    if obj.get("instrumental").and_then(|v| v.as_bool()).unwrap_or(false) {
        return None;
    }
    let synced = obj.get("syncedLyrics").and_then(|v| v.as_str()).unwrap_or("").trim();
    let plain = obj.get("plainLyrics").and_then(|v| v.as_str()).unwrap_or("").trim();
    if prefer_sync && !synced.is_empty() {
        return Some(["LRC".to_owned(), normalize_lyrics_text(synced)]);
    }
    if !plain.is_empty() {
        return Some(["TEXT".to_owned(), normalize_lyrics_text(plain)]);
    }
    if !synced.is_empty() {
        return Some(["LRC".to_owned(), normalize_lyrics_text(synced)]);
    }
    None
}

fn normalize_lyrics_text(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    let mut prev_empty = false;
    for line in raw.lines() {
        let l = line.trim_end();
        if l.is_empty() {
            if !prev_empty && !out.is_empty() {
                out.push('\n');
                prev_empty = true;
            }
        } else {
            if !out.is_empty() {
                out.push('\n');
            }
            out.push_str(l);
            prev_empty = false;
        }
    }
    out
}

/// Extracts LRC or plain lyrics from an `lrclib.net` JSON object or array completely in Rust.
#[no_mangle]
pub unsafe extern "C" fn Java_ru_yandex_music_uncensored_LyudskoeRustBridge_nativeLyricsExtractJson(
    env: *mut JNIEnv,
    _cls: jclass,
    json_arr: jbyteArray,
    prefer_sync: jboolean,
) -> jobjectArray {
    if json_arr.is_null() {
        return std::ptr::null_mut();
    }
    let len = get_array_length(env, json_arr);
    if len <= 0 {
        return std::ptr::null_mut();
    }
    let elems = get_byte_array_elements(env, json_arr);
    if elems.is_null() {
        return std::ptr::null_mut();
    }
    let bytes = std::slice::from_raw_parts(elems as *const u8, len as usize);
    let parsed = JsonParser::new(bytes).parse_val(0);
    release_byte_array_elements(env, json_arr, elems, JNI_ABORT);

    let pref = prefer_sync == JNI_TRUE;
    let found = match parsed {
        Some(ref v @ JsonVal::Obj(_)) => extract_lyrics_obj(v, pref),
        Some(JsonVal::Arr(ref items)) => {
            let mut hit = None;
            for it in items {
                if let Some(res) = extract_lyrics_obj(it, pref) {
                    hit = Some(res);
                    break;
                }
            }
            hit
        }
        _ => None,
    };

    match found {
        Some(pair) => new_string_array(env, &pair),
        None => std::ptr::null_mut(),
    }
}
