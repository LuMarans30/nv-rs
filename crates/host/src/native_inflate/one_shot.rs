//! Opt-in Android experiment for `TESFile::DecompressCurrentForm` (`004740a0`): it provides a
//! complete zlib stream, unlike `CompressedArchiveFile::ReadF`. Fall back to the streaming decoder
//! unless the whole input was consumed and produced exactly the declared output size.

use engine::Engine;
use std::cell::RefCell;
use std::ffi::c_void;
use std::ptr::NonNull;
use std::sync::{Once, OnceLock};

// TESFile's allocator pair in the original executable, set on its stream before inflateInit_.
const ALLOC: u32 = 0x0047_4460;
const FREE: u32 = 0x0047_4480;

pub(super) fn is_record(e: &Engine, stream: u32) -> bool {
    static ON: OnceLock<bool> = OnceLock::new();
    *ON.get_or_init(|| std::env::var("NV_LIBDEFLATE").as_deref() == Ok("1"))
        && e.mem.u32(stream + 0x20) == ALLOC
        && e.mem.u32(stream + 0x24) == FREE
}

extern "C" {
    fn libdeflate_alloc_decompressor() -> *mut c_void;
    fn libdeflate_free_decompressor(decompressor: *mut c_void);
    fn libdeflate_zlib_decompress_ex(
        decompressor: *mut c_void,
        input: *const u8,
        input_size: usize,
        output: *mut u8,
        output_size: usize,
        consumed: *mut usize,
        written: *mut usize,
    ) -> i32;
}

struct Decoder(NonNull<c_void>);

impl Drop for Decoder {
    fn drop(&mut self) {
        // SAFETY: this is the live decoder this thread allocated, with no pending call.
        unsafe { libdeflate_free_decompressor(self.0.as_ptr()) };
    }
}

thread_local! {
    static DECODER: RefCell<Option<Decoder>> = const { RefCell::new(None) };
}

pub(super) fn decode_exact(input: &[u8], output: &mut [u8]) -> bool {
    DECODER.with(|slot| {
        let mut slot = slot.borrow_mut();
        if slot.is_none() {
            // SAFETY: no arguments, and null is checked before caching the decoder.
            *slot = NonNull::new(unsafe { libdeflate_alloc_decompressor() }).map(Decoder);
        }
        let Some(decoder) = &mut *slot else {
            return false;
        };
        let (mut consumed, mut written) = (0, 0);
        // SAFETY: libdeflate is called with an exclusive thread-local decoder, disjoint slices
        // valid for their lengths and two writable size_t out parameters.
        let status = unsafe {
            libdeflate_zlib_decompress_ex(
                decoder.0.as_ptr(),
                input.as_ptr(),
                input.len(),
                output.as_mut_ptr(),
                output.len(),
                &mut consumed,
                &mut written,
            )
        };
        if status != 0 || consumed != input.len() || written != output.len() {
            return false;
        }
        static FIRST: Once = Once::new();
        FIRST.call_once(|| eprintln!("NV_LIBDEFLATE: decoded the first whole plugin record"));
        true
    })
}
