#!/bin/sh
# Read-only release-readiness checks for the iOS app. Nothing here writes to the tree or to git.
#
# Usage (from the repo root):
#   scripts/ios/verify-release-readiness.sh                    # release build: TURN credentials required
#   scripts/ios/verify-release-readiness.sh --allow-stun-only  # QA build: missing credentials warn instead of fail
#
# Checks:
#   1. apps/ios/Local.xcconfig — the file that holds the TURN credentials — is untracked and ignored,
#      so it cannot be committed by accident (the tracked-file equivalent of skip-worktree).
#   2. TURN credentials are present, from the environment or from Local.xcconfig, and actually expanded
#      (a literal "$(POPOPX_TURN_USERNAME)" is not a credential).
#   3. No TURN credential is committed: no turn/turns URL in the tree carries userinfo, and no tracked
#      xcconfig assigns POPOPX_TURN_* a literal value.
#   4. The app target's version settings agree between Debug and Release and are well-formed.
#   5. The injection chain is intact: both xcconfigs include Local.xcconfig, and Info.plist still wires
#      POPOPX_TURN_* through $(...) placeholders.
#
# Credential values are never printed — only whether each one is present and where it came from.

set -u

cd "$(dirname "$0")/../.." || exit 1

ALLOW_STUN_ONLY=0
for arg in "$@"; do
    case "$arg" in
        --allow-stun-only) ALLOW_STUN_ONLY=1 ;;
        -h|--help) sed -n '2,24p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
        *) echo "unknown argument: $arg (try --help)" >&2; exit 2 ;;
    esac
done

PBXPROJ="apps/ios/POPOPX.xcodeproj/project.pbxproj"
INFO_PLIST="apps/ios/POPOPX--iOS--Info.plist"
LOCAL_XCCONFIG="apps/ios/Local.xcconfig"

FAILURES=0
WARNINGS=0

ok()   { printf 'PASS  %s\n' "$1"; }
warn() { printf 'WARN  %s\n' "$1"; WARNINGS=$((WARNINGS + 1)); }
fail() { printf 'FAIL  %s\n' "$1"; FAILURES=$((FAILURES + 1)); }

for f in "$PBXPROJ" "$INFO_PLIST"; do
    if [ ! -f "$f" ]; then
        printf 'FAIL  %s not found — run from the repository\n' "$f"
        exit 1
    fi
done

printf '== 1. Local.xcconfig must stay out of git ==\n'
if git ls-files --error-unmatch "$LOCAL_XCCONFIG" >/dev/null 2>&1; then
    fail "$LOCAL_XCCONFIG is tracked — it holds secrets; remove it with: git rm --cached $LOCAL_XCCONFIG"
else
    ok "$LOCAL_XCCONFIG is not tracked"
fi
if git check-ignore -q "$LOCAL_XCCONFIG"; then
    ok "$LOCAL_XCCONFIG is ignored by .gitignore"
else
    fail "$LOCAL_XCCONFIG is not ignored — add it to apps/ios/.gitignore"
fi

printf '\n== 2. TURN credentials ==\n'
env_user="${POPOPX_TURN_USERNAME:-}"
env_cred="${POPOPX_TURN_CREDENTIAL:-}"
cfg_user=""
cfg_cred=""
if [ -f "$LOCAL_XCCONFIG" ]; then
    cfg_user=$(sed -n -E 's/^[[:space:]]*POPOPX_TURN_USERNAME[[:space:]]*=[[:space:]]*([^[:space:]]+).*/\1/p' "$LOCAL_XCCONFIG" | tail -1)
    cfg_cred=$(sed -n -E 's/^[[:space:]]*POPOPX_TURN_CREDENTIAL[[:space:]]*=[[:space:]]*([^[:space:]]+).*/\1/p' "$LOCAL_XCCONFIG" | tail -1)
fi

valid_secret() {
    # non-empty and not an unexpanded $(...) reference
    [ -n "$1" ] && ! printf '%s' "$1" | grep -q '^\$('
}

turn_user=""
turn_cred=""
user_src=""
cred_src=""
if valid_secret "$env_user"; then turn_user="$env_user"; user_src="environment"; fi
if valid_secret "$env_cred"; then turn_cred="$env_cred"; cred_src="environment"; fi
if [ -z "$user_src" ] && valid_secret "$cfg_user"; then turn_user="$cfg_user"; user_src="$LOCAL_XCCONFIG"; fi
if [ -z "$cred_src" ] && valid_secret "$cfg_cred"; then turn_cred="$cfg_cred"; cred_src="$LOCAL_XCCONFIG"; fi

missing=""
[ -z "$turn_user" ] && missing="username"
[ -z "$turn_cred" ] && missing="${missing:+$missing and }credential"

if [ -z "$missing" ]; then
    ok "TURN username present ($user_src)"
    ok "TURN credential present ($cred_src)"
elif [ "$ALLOW_STUN_ONLY" -eq 1 ]; then
    warn "TURN $missing missing — this build will be STUN-only (allowed by --allow-stun-only)"
else
    fail "TURN $missing missing (env or $LOCAL_XCCONFIG) — calls will fail on networks that block direct peer traffic"
    printf '      A QA build may proceed with --allow-stun-only; an App Store build should carry a working relay.\n'
fi

printf '\n== 3. No committed TURN credentials ==\n'
if git grep -nE 'turns?://[^ "]+@' -- . >/dev/null 2>&1; then
    fail "a turn/turns URL with userinfo is committed:"
    git grep -nE 'turns?://[^ "]+@' -- . | sed 's/^/      /'
else
    ok "no turn/turns URL in the tree carries userinfo"
fi
xcconfig_hits=$(git grep -nE '^[[:space:]]*POPOPX_TURN_(USERNAME|CREDENTIAL)[[:space:]]*\??=[[:space:]]*[^$[:space:]]' -- '*.xcconfig' 2>/dev/null || true)
if [ -n "$xcconfig_hits" ]; then
    fail "a tracked xcconfig assigns POPOPX_TURN_* a literal value:"
    printf '%s\n' "$xcconfig_hits" | sed 's/^/      /'
else
    ok "no tracked xcconfig assigns POPOPX_TURN_* a literal"
fi

printf '\n== 4. Version consistency (app target) ==\n'
# Collect MARKETING_VERSION / CURRENT_PROJECT_VERSION from the XCBuildConfiguration blocks that build
# the app (identified by INFOPLIST_FILE), one line per configuration: "name marketing_version build".
app_configs=$(awk '
    /isa = XCBuildConfiguration;/ { in_cfg = 1; app = 0; mv = ""; cpv = ""; name = "" }
    in_cfg && /INFOPLIST_FILE = "POPOPX--iOS--Info.plist";/ { app = 1 }
    in_cfg && /MARKETING_VERSION = [^;]+;/ {
        v = $0; sub(/^.*MARKETING_VERSION = /, "", v); sub(/;.*$/, "", v); mv = v
    }
    in_cfg && /CURRENT_PROJECT_VERSION = [^;]+;/ {
        v = $0; sub(/^.*CURRENT_PROJECT_VERSION = /, "", v); sub(/;.*$/, "", v); cpv = v
    }
    in_cfg && /^[[:space:]]*name = [A-Za-z0-9 ()]+;/ {
        n = $0; sub(/^[[:space:]]*name = /, "", n); sub(/;.*$/, "", n); name = n
        if (app) print name "|" mv "|" cpv
        in_cfg = 0
    }
' "$PBXPROJ")

if [ -z "$app_configs" ]; then
    fail "no build configuration for the app target found in $PBXPROJ (INFOPLIST_FILE marker missing)"
else
    cfg_count=$(printf '%s\n' "$app_configs" | wc -l | tr -d ' ')
    distinct_mv=$(printf '%s\n' "$app_configs" | awk -F'|' '{print $2}' | sort -u)
    distinct_cpv=$(printf '%s\n' "$app_configs" | awk -F'|' '{print $3}' | sort -u)
    names=$(printf '%s\n' "$app_configs" | awk -F'|' '{print $1}' | sort -u | tr '\n' ' ')

    if [ "$cfg_count" -ne 2 ] || ! printf '%s' "$names" | grep -q 'Debug' || ! printf '%s' "$names" | grep -q 'Release'; then
        fail "expected exactly one Debug and one Release configuration for the app target, found: $names"
    else
        ok "Debug and Release configurations present"
    fi
    if [ "$(printf '%s\n' "$distinct_mv" | wc -l | tr -d ' ')" -eq 1 ] && [ "$(printf '%s\n' "$distinct_cpv" | wc -l | tr -d ' ')" -eq 1 ]; then
        mv=$(printf '%s\n' "$distinct_mv")
        cpv=$(printf '%s\n' "$distinct_cpv")
        if printf '%s' "$mv" | grep -qE '^[0-9]+(\.[0-9]+)+$'; then
            ok "MARKETING_VERSION is $mv in both configurations"
        else
            fail "MARKETING_VERSION '$mv' is not of the form X.Y[.Z]"
        fi
        if printf '%s' "$cpv" | grep -qE '^[0-9]+$'; then
            ok "CURRENT_PROJECT_VERSION is $cpv in both configurations"
        else
            fail "CURRENT_PROJECT_VERSION '$cpv' is not an integer"
        fi
    else
        fail "version settings disagree between configurations:"
        printf '%s\n' "$app_configs" | sed 's/^/      /'
    fi
fi

printf '\n== 5. TURN injection chain ==\n'
for f in apps/ios/Debug.xcconfig apps/ios/Release.xcconfig; do
    if grep -q '^#include? "Local.xcconfig"' "$f"; then
        ok "$f includes Local.xcconfig"
    else
        fail "$f does not include Local.xcconfig"
    fi
done
for key in POPOPX_TURN_USERNAME POPOPX_TURN_CREDENTIAL; do
    if grep -A1 "<key>$key</key>" "$INFO_PLIST" | grep -q "\$($key)"; then
        ok "Info.plist wires $key through \$($key)"
    else
        fail "Info.plist does not wire $key through \$($key)"
    fi
done

printf '\n== Summary ==\n'
if [ "$FAILURES" -eq 0 ]; then
    if [ "$WARNINGS" -eq 0 ]; then
        printf 'All checks passed.\n'
    else
        printf 'All checks passed with %d warning(s).\n' "$WARNINGS"
    fi
    exit 0
fi
printf '%d check(s) failed, %d warning(s).\n' "$FAILURES" "$WARNINGS"
exit 1
