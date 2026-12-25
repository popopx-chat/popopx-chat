/* Runtime truth probe for the preset-node seam: what does the core consider its
 * effective operator hosts right now?
 *
 * Load order mirrors the app: libapp-lib.so first with RTLD_GLOBAL (the Activity calls
 * System.loadLibrary("app-lib"), whose DT_NEEDED pulls in the core), then hs_init via
 * RTLD_DEFAULT, then popopx_chat_preset_effective_hosts(0|1) from the core.
 *
 * Arguments: "app" (default, app load order) | "core" (core alone, negative control).
 * Output: one SYMS line with the provenance markers the core sees through RTLD_DEFAULT,
 * one ICE line with the decoded relay table's counts (never urls or credentials), then
 * "SMP rc=<rc>" and "XFTP rc=<rc>" headers each followed by one host per line.
 * The probe embeds no hostnames; everything printed comes from the libraries it loads.
 *
 * Built and run by scripts/android/run-preset-effective-hosts-probe.sh.
 */
#include <dlfcn.h>
#include <stdio.h>
#include <string.h>

typedef int (*probe_fn)(int, char *, unsigned long);

int main(int argc, char **argv) {
  int app_order = (argc > 1 && strcmp(argv[1], "core") != 0);
  const char *target = app_order ? "libapp-lib.so" : "libpopopx.so";
  void *h = dlopen(target, RTLD_NOW | RTLD_GLOBAL);
  if (!h) {
    fprintf(stderr, "dlopen(%s): %s\n", target, dlerror());
    return 2;
  }
  void (*hs_init)(int *, char ***) = (void (*)(int *, char ***))dlsym(RTLD_DEFAULT, "hs_init");
  if (!hs_init) {
    fprintf(stderr, "hs_init missing: %s\n", dlerror());
    return 4;
  }
  int hs_argc = 1;
  char *hs_argv0[] = {(char *)"probe", 0};
  char **hs_argv = hs_argv0;
  hs_init(&hs_argc, &hs_argv);
  probe_fn probe = (probe_fn)dlsym(RTLD_DEFAULT, "popopx_chat_preset_effective_hosts");
  if (!probe) {
    fprintf(stderr, "dlsym: %s\n", dlerror());
    return 3;
  }
  {
    const int *smp_marker = (const int *)dlsym(RTLD_DEFAULT, "popopx_preset_nodes_smp_injected");
    const int *xftp_marker = (const int *)dlsym(RTLD_DEFAULT, "popopx_preset_nodes_xftp_injected");
    int (*copy_fn)(int, char *, unsigned long) = (int (*)(int, char *, unsigned long))dlsym(RTLD_DEFAULT, "popopx_preset_nodes_copy");
    static char dbuf[65536];
    int d0 = copy_fn ? copy_fn(0, dbuf, sizeof dbuf) : -99;
    printf("SYMS smp_marker=%d xftp_marker=%d copy_rc=%d copy_len=%d\n",
           smp_marker ? *smp_marker : -1, xftp_marker ? *xftp_marker : -1,
           d0, d0 == 0 ? (int)strlen(dbuf) : -1);
  }
  {
    /* Relay table: decode through the same C runtime the app uses, then count record shapes.
     * Nothing but counts is printed - urls and TURN credentials stay inside this process. */
    const int *ice_marker = (const int *)dlsym(RTLD_DEFAULT, "popopx_ice_servers_injected");
    int (*ice_copy)(char *, unsigned long) = (int (*)(char *, unsigned long))dlsym(RTLD_DEFAULT, "popopx_ice_servers_copy");
    static char ibuf[65536];
    int irc = ice_copy ? ice_copy(ibuf, sizeof ibuf) : -99;
    int stun = 0, turn = 0, groups = 0, malformed = 0;
    if (irc == 0) {
      char *line_save = NULL;
      char *line = strtok_r(ibuf, "\n", &line_save);
      while (line) {
        if (*line) {
          int tabs = 0;
          char *pp;
          for (pp = line; *pp; pp++) if (*pp == '\t') tabs++;
          if (tabs != 2) {
            malformed++;
          } else {
            char *urls = strrchr(line, '\t') + 1;
            char *url_save = NULL;
            int has_turn = 0;
            char *tok = strtok_r(urls, " ", &url_save);
            while (tok) {
              if (strncmp(tok, "turn:", 5) == 0 || strncmp(tok, "turns:", 6) == 0) { turn++; has_turn = 1; }
              else if (strncmp(tok, "stun:", 5) == 0 || strncmp(tok, "stuns:", 6) == 0) { stun++; }
              else { malformed++; }
              tok = strtok_r(NULL, " ", &url_save);
            }
            if (has_turn) groups++;
          }
        }
        line = strtok_r(NULL, "\n", &line_save);
      }
    }
    printf("ICE marker=%d rc=%d stun_urls=%d turn_urls=%d turn_groups=%d malformed=%d\n",
           ice_marker ? *ice_marker : -1, irc, stun, turn, groups, malformed);
  }
  static char buf[65536];
  int rc = probe(0, buf, sizeof buf);
  printf("SMP rc=%d\n%s\n", rc, rc == 0 ? buf : "");
  rc = probe(1, buf, sizeof buf);
  printf("XFTP rc=%d\n%s\n", rc, rc == 0 ? buf : "");
  return 0;
}
