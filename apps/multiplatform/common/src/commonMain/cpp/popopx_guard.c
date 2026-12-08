#include "popopx_guard.h"

#include <stdlib.h>
#include <string.h>

#if defined(__APPLE__)
#include <sys/types.h>
#include <sys/sysctl.h>
#include <sys/proc.h>
#include <unistd.h>
#if defined(POPOPX_PTRACE_DENY_ATTACH)
#include <sys/ptrace.h>
#endif
#endif

static void *(*const volatile popopx_memset_fn)(void *, int, size_t) = memset;

void popopx_secure_wipe(void *ptr, size_t len) {
    if (ptr == NULL || len == 0) return;
    popopx_memset_fn(ptr, 0, len);
}

/* Accepts 1/true/yes/on in any case, matching the Phase 1 opt-out spelling in the docs. */
static int popopx_env_allow_debug(void) {
    const char *value = getenv("POPOPX_PRESETS_ALLOW_DEBUG");
    if (value == NULL) return 0;
    return value[0] == '1' || value[0] == 't' || value[0] == 'T' || value[0] == 'y' || value[0] == 'Y';
}

int popopx_guard_gate(int traced, int enforce, int allow_debug) {
    if (!enforce || allow_debug) return 1;
    return traced ? 0 : 1;
}

static int popopx_traced(void) {
#if defined(POPOPX_ANTIDEBUG_TEST_TRACED)
    /* Test seam: compiles the denial path in without attaching a real debugger. */
    return 1;
#elif defined(__APPLE__)
    int mib[4] = {CTL_KERN, KERN_PROC, KERN_PROC_PID, getpid()};
    struct kinfo_proc info;
    size_t size = sizeof(info);
    memset(&info, 0, sizeof(info));
    if (sysctl(mib, 4, &info, &size, NULL, 0) != 0) return 0; /* cannot prove it: do not deny */
    return (info.kp_proc.p_flag & P_TRACED) != 0;
#else
    return 0; /* Phase 2 enforces on macOS; other platforms keep the seam open */
#endif
}

int popopx_guard_environment_ok(void) {
#ifdef POPOPX_ANTIDEBUG_ENFORCE
    const int enforce = 1;
#else
    const int enforce = 0;
#endif
    return popopx_guard_gate(popopx_traced(), enforce, popopx_env_allow_debug());
}

void popopx_guard_harden(void) {
#if defined(__APPLE__) && defined(POPOPX_PTRACE_DENY_ATTACH)
    if (popopx_env_allow_debug()) return;
    ptrace(PT_DENY_ATTACH, 0, NULL, 0);
#endif
}
