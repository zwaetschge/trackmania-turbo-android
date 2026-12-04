/*
 * tm_jit.h - C <-> Rust FFI boundary for the clean-room on-device Lazy JIT (TM_LAZY_JIT).
 */
#ifndef TM_JIT_H
#define TM_JIT_H

#include <stdint.h>
#include <stddef.h>

#ifdef __cplusplus
extern "C" {
#endif

/* Exported by Rust staticlib libtmjit.a */
int  tm_jit_init(const char *cache_dir, uint32_t exe_base, const uint8_t *exe_ptr,
                 uint32_t exe_size, const uint32_t *eh_vas, uint32_t eh_count,
                 const uint32_t *hook_vas, uint32_t hook_count);
int  tm_jit_add_image(uint32_t base, const uint8_t *ptr, uint32_t size);
void tm_jit_call(void *cpu, uintptr_t mem_base, uint32_t target_va, uint32_t expected_ret);
void tm_jit_run_unwrapped(void *cpu, uintptr_t mem_base, uint32_t target_va, uint32_t expected_ret);
void tm_jit_stats(uint64_t *compiled_out, uint64_t *cached_out);
int  tm_jit_clear_cache(const char *cache_dir);

/* Exported by C runtime for Rust JIT callbacks */
int  tm_jit_try_host(uint32_t va, uint32_t expected_ret, uint32_t *next_va);
int  tm_jit_is_eh_va(uint32_t va);
void tm_jit_fatal_unresolved(uint32_t va, uint32_t from) __attribute__((noreturn));
void tm_jit_fatal_unimpl(uint32_t va, const char *desc) __attribute__((noreturn));
int  tm_machine_yield(void);

/* Helpers for runtime hooks / overrides / C++ EH in Lazy JIT mode */
void     tm_jit_call_original(uint32_t va);
void     tm_eh_wrap_jit(uint32_t va, uint32_t expected_ret);
uint32_t tm_eh_fill_vas(uint32_t *out, uint32_t cap);
uint32_t tm_hook_fill_vas(uint32_t *out, uint32_t cap);

#ifdef __cplusplus
}
#endif

#endif /* TM_JIT_H */
