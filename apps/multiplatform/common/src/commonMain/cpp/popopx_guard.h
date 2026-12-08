#ifndef POPOPX_GUARD_H
#define POPOPX_GUARD_H

#include <stddef.h>

#ifdef __cplusplus
extern "C" {
#endif

/*
 * Zero-after-use for native scratch buffers. The volatile-store loop is the portable form:
 * the compiler cannot elide it as a dead store, and it does not depend on explicit_bzero or
 * memset_s being exposed under every dialect and C level the sources compile with.
 */
void popopx_secure_wipe(void *ptr, size_t len);

/*
 * Pure decision table, exported for tests: 1 when the environment may decode preset nodes.
 * Decoding is refused only when a debugger is attached, enforcement is compiled in, and the
 * development opt-out was not requested.
 */
int popopx_guard_gate(int traced, int enforce, int allow_debug);

/*
 * The live check in front of every preset decode: P_TRACED via sysctl on macOS (STATUS=allow on
 * platforms Phase 2 does not cover), the POPOPX_ANTIDEBUG_ENFORCE compile-time default, and the
 * POPOPX_PRESETS_ALLOW_DEBUG=1 development opt-out.
 */
int popopx_guard_environment_ok(void);

/*
 * One-shot hardening at library load: ptrace(PT_DENY_ATTACH) when POPOPX_PTRACE_DENY_ATTACH is
 * compiled in and the development opt-out is not set; a no-op everywhere else.
 */
void popopx_guard_harden(void);

#ifdef __cplusplus
}
#endif

#endif
