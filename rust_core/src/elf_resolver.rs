//! In-memory ELF dynamic symbol resolver via `dl_iterate_phdr` on Android Bionic.
//! Resolves already-mapped system symbols (`libaudioclient.so`, `libutils.so`,
//! `framework-permission-aidl-cpp.so`, `libc++.so`) without triggering linker namespace blocks.

#![allow(non_camel_case_types, dead_code)]

use std::ffi::{c_char, c_int, c_void, CStr};

const PT_DYNAMIC: u32 = 2;
const DT_NULL: isize = 0;
const DT_HASH: isize = 4;
const DT_STRTAB: isize = 5;
const DT_SYMTAB: isize = 6;
const DT_GNU_HASH: isize = 0x6ffffef5_u32 as isize;
const SHN_UNDEF: u16 = 0;

#[cfg(target_pointer_width = "64")]
#[repr(C)]
struct ElfPhdr {
    p_type: u32,
    p_flags: u32,
    p_offset: u64,
    p_vaddr: u64,
    p_paddr: u64,
    p_filesz: u64,
    p_memsz: u64,
    p_align: u64,
}

#[cfg(target_pointer_width = "32")]
#[repr(C)]
struct ElfPhdr {
    p_type: u32,
    p_offset: u32,
    p_vaddr: u32,
    p_paddr: u32,
    p_filesz: u32,
    p_memsz: u32,
    p_flags: u32,
    p_align: u32,
}

#[repr(C)]
struct ElfDyn {
    d_tag: isize,
    d_val: usize,
}

#[cfg(target_pointer_width = "64")]
#[repr(C)]
struct ElfSym {
    st_name: u32,
    st_info: u8,
    st_other: u8,
    st_shndx: u16,
    st_value: u64,
    st_size: u64,
}

#[cfg(target_pointer_width = "32")]
#[repr(C)]
struct ElfSym {
    st_name: u32,
    st_value: u32,
    st_size: u32,
    st_info: u8,
    st_other: u8,
    st_shndx: u16,
}

#[repr(C)]
struct DlPhdrInfo {
    dlpi_addr: usize,
    dlpi_name: *const c_char,
    dlpi_phdr: *const ElfPhdr,
    dlpi_phnum: u16,
}

type DlIterateCb = extern "C" fn(*mut DlPhdrInfo, usize, *mut c_void) -> c_int;

extern "C" {
    fn dl_iterate_phdr(cb: DlIterateCb, data: *mut c_void) -> c_int;
}

struct LookupCtx<'a> {
    lib_suffix: &'a [u8],
    sym_name: &'a [u8],
    result: *mut c_void,
}

#[inline]
fn gnu_hash_bytes(s: &[u8]) -> u32 {
    let mut h: u32 = 5381;
    for &b in s {
        h = h.wrapping_shl(5).wrapping_add(h).wrapping_add(b as u32);
    }
    h
}

#[inline]
fn sysv_hash_bytes(s: &[u8]) -> u32 {
    let mut h: u32 = 0;
    for &b in s {
        h = h.wrapping_shl(4).wrapping_add(b as u32);
        let g = h & 0xf000_0000;
        if g != 0 {
            h ^= g >> 24;
        }
        h &= !g;
    }
    h
}

#[inline]
fn fix_dyn_ptr(base: usize, val: usize) -> usize {
    if val == 0 {
        0
    } else if val < base {
        base.wrapping_add(val)
    } else {
        val
    }
}

extern "C" fn phdr_cb(info: *mut DlPhdrInfo, _size: usize, data: *mut c_void) -> c_int {
    unsafe {
        if info.is_null() || data.is_null() {
            return 0;
        }
        let info = &*info;
        if info.dlpi_name.is_null() {
            return 0;
        }
        let name_bytes = CStr::from_ptr(info.dlpi_name).to_bytes();
        let ctx = &mut *(data as *mut LookupCtx<'_>);
        if !name_bytes.ends_with(ctx.lib_suffix) {
            return 0;
        }

        let base = info.dlpi_addr;
        if info.dlpi_phdr.is_null() || info.dlpi_phnum == 0 {
            return 0;
        }
        let phdrs = std::slice::from_raw_parts(info.dlpi_phdr, info.dlpi_phnum as usize);
        let mut dyn_ptr: *const ElfDyn = std::ptr::null();
        for ph in phdrs {
            if ph.p_type == PT_DYNAMIC {
                dyn_ptr = base.wrapping_add(ph.p_vaddr as usize) as *const ElfDyn;
                break;
            }
        }
        if dyn_ptr.is_null() {
            return 0;
        }

        let mut symtab: *const ElfSym = std::ptr::null();
        let mut strtab: *const c_char = std::ptr::null();
        let mut gnu_hash: *const u32 = std::ptr::null();
        let mut sysv_hash: *const u32 = std::ptr::null();

        let mut d = dyn_ptr;
        loop {
            let tag = (*d).d_tag;
            if tag == DT_NULL {
                break;
            }
            let val = (*d).d_val;
            if tag == DT_SYMTAB {
                symtab = fix_dyn_ptr(base, val) as *const ElfSym;
            } else if tag == DT_STRTAB {
                strtab = fix_dyn_ptr(base, val) as *const c_char;
            } else if tag == DT_GNU_HASH {
                gnu_hash = fix_dyn_ptr(base, val) as *const u32;
            } else if tag == DT_HASH {
                sysv_hash = fix_dyn_ptr(base, val) as *const u32;
            }
            d = d.add(1);
        }

        if symtab.is_null() || strtab.is_null() {
            return 0;
        }

        if !gnu_hash.is_null() {
            let nbuckets = *gnu_hash.add(0);
            let symoffset = *gnu_hash.add(1);
            let bloom_size = *gnu_hash.add(2);
            if nbuckets > 0 {
                let bloom = gnu_hash.add(4) as *const usize;
                let buckets = bloom.add(bloom_size as usize) as *const u32;
                let chain = buckets.add(nbuckets as usize);
                let h = gnu_hash_bytes(ctx.sym_name);
                let mut idx = *buckets.add((h % nbuckets) as usize);
                if idx >= symoffset {
                    loop {
                        let sym = &*symtab.add(idx as usize);
                        let ch = *chain.add((idx - symoffset) as usize);
                        if ((ch ^ h) & !1u32) == 0 {
                            let sname = CStr::from_ptr(strtab.add(sym.st_name as usize)).to_bytes();
                            if sname == ctx.sym_name && sym.st_shndx != SHN_UNDEF {
                                ctx.result = base.wrapping_add(sym.st_value as usize) as *mut c_void;
                                return 1;
                            }
                        }
                        if (ch & 1) != 0 {
                            break;
                        }
                        idx = idx.wrapping_add(1);
                    }
                }
            }
        }

        if !sysv_hash.is_null() {
            let nbuckets = *sysv_hash.add(0);
            if nbuckets > 0 {
                let buckets = sysv_hash.add(2);
                let chains = buckets.add(nbuckets as usize);
                let h = sysv_hash_bytes(ctx.sym_name);
                let mut idx = *buckets.add((h % nbuckets) as usize);
                while idx != 0 {
                    let sym = &*symtab.add(idx as usize);
                    let sname = CStr::from_ptr(strtab.add(sym.st_name as usize)).to_bytes();
                    if sname == ctx.sym_name && sym.st_shndx != SHN_UNDEF {
                        ctx.result = base.wrapping_add(sym.st_value as usize) as *mut c_void;
                        return 1;
                    }
                    idx = *chains.add(idx as usize);
                }
            }
        }

        0
    }
}

pub fn find_loaded_sym(lib_suffix: &str, sym_name: &str) -> *mut c_void {
    let mut ctx = LookupCtx {
        lib_suffix: lib_suffix.as_bytes(),
        sym_name: sym_name.as_bytes(),
        result: std::ptr::null_mut(),
    };
    unsafe {
        dl_iterate_phdr(phdr_cb, &mut ctx as *mut LookupCtx<'_> as *mut c_void);
    }
    ctx.result
}
