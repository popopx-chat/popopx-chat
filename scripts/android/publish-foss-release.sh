#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
GRADLE_PROPS="$REPO_ROOT/apps/multiplatform/gradle.properties"
DEFAULT_APK="$REPO_ROOT/apps/multiplatform/android/build/intermediates/apk/foss/release/android-foss-arm64-v8a-release.apk"
SSH_TARGET="root@popopx.chat"

APK_PATH="${APK_PATH:-}"
OUT_DIR="${OUTPUT_DIR:-$REPO_ROOT/build/publish-foss}"
OVERRIDE_VERSION_NAME="${VERSION_NAME:-}"
OVERRIDE_VERSION_CODE="${VERSION_CODE:-}"
FORCE_UPDATE="${FORCE_UPDATE:-false}"
CHANGELOG_ZH="${CHANGELOG_ZH:-修复与改进}"
CHANGELOG_EN="${CHANGELOG_EN:-Bug fixes and improvements}"
DRY_RUN=false
WEB_DIR_OVERRIDE="${POPOPX_WEB_DIR:-}"

usage() {
  cat <<'USAGE'
Usage: scripts/android/publish-foss-release.sh [options]
  --apk PATH                    FOSS arm64 release APK (default: Gradle release output)
  --output-dir DIR              Local staging directory for version.json
  --force-update[=true|false]   Mark this release as mandatory (default: false)
  --changelog-zh TEXT           Chinese (zh-Hans) changelog
  --changelog-en TEXT           English changelog
  --version-name VALUE          Override extracted versionName
  --version-code VALUE          Override extracted versionCode
  --dry-run                     Generate and validate version.json locally only
  -h, --help                    Show this help
Environment: APK_PATH, OUTPUT_DIR, VERSION_NAME, VERSION_CODE, FORCE_UPDATE,
CHANGELOG_ZH, CHANGELOG_EN, POPOPX_WEB_DIR, ANDROID_HOME/ANDROID_SDK_ROOT
USAGE
}

while [ $# -gt 0 ]; do
  case "$1" in
    --apk)
      [ $# -ge 2 ] || { echo "error: --apk needs a path" >&2; exit 2; }
      APK_PATH="$2"; shift 2 ;;
    --apk=*) APK_PATH="${1#*=}"; shift ;;
    --output-dir)
      [ $# -ge 2 ] || { echo "error: --output-dir needs a path" >&2; exit 2; }
      OUT_DIR="$2"; shift 2 ;;
    --output-dir=*) OUT_DIR="${1#*=}"; shift ;;
    --force-update)
      FORCE_UPDATE=true; shift ;;
    --force-update=*)
      case "${1#*=}" in
        true|TRUE|1|yes|YES) FORCE_UPDATE=true ;;
        false|FALSE|0|no|NO) FORCE_UPDATE=false ;;
        *) echo "error: invalid --force-update value" >&2; exit 2 ;;
      esac
      shift ;;
    --changelog-zh)
      [ $# -ge 2 ] || { echo "error: --changelog-zh needs text" >&2; exit 2; }
      CHANGELOG_ZH="$2"; shift 2 ;;
    --changelog-zh=*) CHANGELOG_ZH="${1#*=}"; shift ;;
    --changelog-en)
      [ $# -ge 2 ] || { echo "error: --changelog-en needs text" >&2; exit 2; }
      CHANGELOG_EN="$2"; shift 2 ;;
    --changelog-en=*) CHANGELOG_EN="${1#*=}"; shift ;;
    --version-name)
      [ $# -ge 2 ] || { echo "error: --version-name needs a value" >&2; exit 2; }
      OVERRIDE_VERSION_NAME="$2"; shift 2 ;;
    --version-name=*) OVERRIDE_VERSION_NAME="${1#*=}"; shift ;;
    --version-code)
      [ $# -ge 2 ] || { echo "error: --version-code needs a value" >&2; exit 2; }
      OVERRIDE_VERSION_CODE="$2"; shift 2 ;;
    --version-code=*) OVERRIDE_VERSION_CODE="${1#*=}"; shift ;;
    --dry-run) DRY_RUN=true; shift ;;
    -h|--help) usage; exit 0 ;;
    *) echo "error: unknown argument: $1" >&2; exit 2 ;;
  esac
done

force_update_lower="$(printf '%s' "$FORCE_UPDATE" | tr 'A-Z' 'a-z')"
case "$force_update_lower" in
  true|1|yes) FORCE_UPDATE_JSON=true ;;
  false|0|no|"") FORCE_UPDATE_JSON=false ;;
  *) echo "error: invalid FORCE_UPDATE value" >&2; exit 2 ;;
esac

if [ -z "$APK_PATH" ]; then
  APK_PATH="$DEFAULT_APK"
fi
if [ ! -f "$APK_PATH" ]; then
  echo "error: APK not found: $APK_PATH" >&2
  exit 1
fi
if [ ! -f "$GRADLE_PROPS" ]; then
  echo "error: gradle.properties not found" >&2
  exit 1
fi

sha256_file() {
  local file="$1"
  if command -v shasum >/dev/null 2>&1; then
    shasum -a 256 "$file" | awk '{print $1}' | tr 'A-F' 'a-f'
  elif command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$file" | awk '{print $1}' | tr 'A-F' 'a-f'
  else
    python3 - "$file" <<'PY'
import hashlib, sys
h = hashlib.sha256()
with open(sys.argv[1], 'rb') as f:
    for chunk in iter(lambda: f.read(1 << 16), b''):
        h.update(chunk)
print(h.hexdigest())
PY
  fi
}

candidate_version_name=""
candidate_version_code=""
if [ -n "$APK_PATH" ] && [ "${APK_PATH##*.}" = "apk" ]; then
  sdk_home="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
  if [ -z "$sdk_home" ] && [ -d "$HOME/Library/Android/sdk" ]; then
    sdk_home="$HOME/Library/Android/sdk"
  fi
  if [ -n "$sdk_home" ]; then
    aapt2_path="$(find "$sdk_home/build-tools" -maxdepth 2 -type f -name aapt2 2>/dev/null | sort | tail -n 1 || true)"
    if [ -n "$aapt2_path" ] && [ -x "$aapt2_path" ]; then
      badging="$("$aapt2_path" dump badging "$APK_PATH" 2>/dev/null || true)"
      first_line="${badging%%$'\n'*}"
      candidate_version_code="$(printf '%s\n' "$first_line" | sed -n "s/.*versionCode='\([0-9][0-9]*\)'.*/\1/p")"
      candidate_version_name="$(printf '%s\n' "$first_line" | sed -n "s/.*versionName='\([^']*\)'.*/\1/p")"
    fi
  fi
fi

gradle_version_name="$(awk -F= '$1=="android.version_name" {print $2; exit}' "$GRADLE_PROPS" | tr -d '\r')"
gradle_version_code="$(awk -F= '$1=="android.version_code" {print $2; exit}' "$GRADLE_PROPS" | tr -d '\r')"
VERSION_NAME_RESOLVED="${OVERRIDE_VERSION_NAME:-${candidate_version_name:-$gradle_version_name}}"
VERSION_CODE_RESOLVED="${OVERRIDE_VERSION_CODE:-${candidate_version_code:-$gradle_version_code}}"

if [ -z "$VERSION_NAME_RESOLVED" ] || [ -z "$VERSION_CODE_RESOLVED" ]; then
  echo "error: could not determine versionName/versionCode" >&2
  exit 1
fi
case "$VERSION_CODE_RESOLVED" in
  ''|*[!0-9]*) echo "error: versionCode must be an integer" >&2; exit 1 ;;
esac
if ! printf '%s' "$VERSION_NAME_RESOLVED" | grep -Eq '^[A-Za-z0-9._-]+$'; then
  echo "error: versionName contains unsupported characters" >&2
  exit 1
fi

APK_SHA256="$(sha256_file "$APK_PATH")"
if ! printf '%s' "$APK_SHA256" | grep -Eq '^[0-9a-f]{64}$'; then
  echo "error: computed SHA-256 is malformed" >&2
  exit 1
fi

mkdir -p "$OUT_DIR"
VERSION_JSON="$OUT_DIR/version.json"
APK_URL="https://popopx.chat/android/popopx-${VERSION_NAME_RESOLVED}-arm64-v8a.apk"

VERSION_NAME="$VERSION_NAME_RESOLVED" \
VERSION_CODE="$VERSION_CODE_RESOLVED" \
FORCE_UPDATE="$FORCE_UPDATE_JSON" \
SHA256="$APK_SHA256" \
APK_URL="$APK_URL" \
CHANGELOG_ZH="$CHANGELOG_ZH" \
CHANGELOG_EN="$CHANGELOG_EN" \
python3 - "$VERSION_JSON" <<'PY'
import json, os, sys
payload = {
    "versionCode": int(os.environ["VERSION_CODE"]),
    "versionName": os.environ["VERSION_NAME"],
    "forceUpdate": os.environ["FORCE_UPDATE"] == "true",
    "sha256": os.environ["SHA256"],
    "apkUrl": os.environ["APK_URL"],
    "changelog": {
        "zh-Hans": os.environ["CHANGELOG_ZH"],
        "en": os.environ["CHANGELOG_EN"],
    },
}
with open(sys.argv[1], "w", encoding="utf-8") as f:
    json.dump(payload, f, ensure_ascii=False, indent=2)
    f.write("\n")
PY

APK_FOR_VALIDATION="$APK_PATH" VERSION_JSON="$VERSION_JSON" \
VERSION_NAME="$VERSION_NAME_RESOLVED" VERSION_CODE="$VERSION_CODE_RESOLVED" \
FORCE_UPDATE="$FORCE_UPDATE_JSON" APK_URL="$APK_URL" \
python3 - <<'PY'
import hashlib, json, os, re, sys
with open(os.environ["VERSION_JSON"], encoding="utf-8") as f:
    data = json.load(f)
assert data["versionCode"] == int(os.environ["VERSION_CODE"]), "versionCode mismatch"
assert data["versionName"] == os.environ["VERSION_NAME"], "versionName mismatch"
assert isinstance(data["forceUpdate"], bool), "forceUpdate must be bool"
assert data["forceUpdate"] == (os.environ["FORCE_UPDATE"] == "true"), "forceUpdate mismatch"
assert re.fullmatch(r"[0-9a-f]{64}", data["sha256"]), "sha256 must be 64 lowercase hex"
assert data["apkUrl"] == os.environ["APK_URL"], "apkUrl mismatch"
assert isinstance(data["changelog"], dict), "changelog must be object"
assert isinstance(data["changelog"].get("zh-Hans"), str), "changelog.zh-Hans missing"
assert isinstance(data["changelog"].get("en"), str), "changelog.en missing"
h = hashlib.sha256()
with open(os.environ["APK_FOR_VALIDATION"], "rb") as f:
    for chunk in iter(lambda: f.read(1 << 16), b""):
        h.update(chunk)
actual = h.hexdigest()
assert actual == data["sha256"], "sha256 does not match APK digest"
PY

echo "version.json generated: versionName=$VERSION_NAME_RESOLVED versionCode=$VERSION_CODE_RESOLVED forceUpdate=$FORCE_UPDATE_JSON sha256=$APK_SHA256"
echo "local output: $VERSION_JSON"

if [ "$DRY_RUN" = true ]; then
  echo "dry-run validation OK"
  exit 0
fi

REMOTE_DIR="$(ssh -o BatchMode=yes "$SSH_TARGET" bash -s -- "$WEB_DIR_OVERRIDE" <<'REMOTE'
set -euo pipefail
web_override="${1:-}"
if [ -n "$web_override" ]; then
  if [ -d "$web_override/android" ]; then printf '%s' "$web_override/android"; exit 0; fi
  if [ "$(basename "$web_override")" = "android" ] || [ -f "$web_override/version.json" ]; then printf '%s' "$web_override"; exit 0; fi
  printf '%s' "$web_override/android"; exit 0
fi
roots=""
for f in /etc/nginx/nginx.conf /etc/nginx/conf.d/*.conf /etc/nginx/sites-enabled/*; do
  [ -f "$f" ] || continue
  r="$(awk '
    $1 == "server_name" && $0 ~ /popopx[.]chat/ { found=1 }
    found && $1 == "server" { found=0 }
    found && $1 == "root" { gsub(";", "", $2); print $2; exit }
  ' "$f" 2>/dev/null || true)"
  [ -n "$r" ] && roots="$roots
$r"
done
for f in /etc/caddy/Caddyfile /etc/caddy/*.caddyfile; do
  [ -f "$f" ] || continue
  r="$(awk '
    tolower($0) ~ /popopx[.]chat/ { found=1 }
    found && $1 == "root" { gsub("[{}]", "", $2); print $2; exit }
    found && NF == 1 && $1 ~ /{$/ { found=0 }
  ' "$f" 2>/dev/null || true)"
  [ -n "$r" ] && roots="$roots
$r"
done
if [ -n "$roots" ]; then
  while IFS= read -r root; do
    [ -n "$root" ] || continue
    root="${root%\"}"
    root="${root#\"}"
    if [ -d "$root/android" ]; then printf '%s' "$root/android"; exit 0; fi
    if [ "$(basename "$root")" = "android" ] && [ -d "$root" ]; then printf '%s' "$root"; exit 0; fi
  done <<EOF_ROOTS
$roots
EOF_ROOTS
fi
for root in /var/www/popopx.chat /var/www/popopx /var/www/html /usr/share/nginx/html /srv/popopx.chat /srv/popopx /srv/www/popopx.chat; do
  if [ -d "$root/android" ]; then printf '%s' "$root/android"; exit 0; fi
done
found="$(find /var/www /srv /usr/share/nginx /opt -maxdepth 4 -type d -name android 2>/dev/null | sort | sed -n '1p' || true)"
if [ -n "$found" ] && [ -d "$found" ]; then printf '%s' "$found"; exit 0; fi
exit 1
REMOTE
)" || { echo "error: could not detect remote android web directory" >&2; exit 1; }

case "$REMOTE_DIR" in
  /*) ;;
  *) echo "error: remote web directory is not absolute" >&2; exit 1 ;;
esac
case "$REMOTE_DIR" in
  *$'\n'*|*' '*) echo "error: remote web directory contains unsafe characters" >&2; exit 1 ;;
esac

FINAL_NAME="popopx-${VERSION_NAME_RESOLVED}-arm64-v8a.apk"
ALIAS_NAME="popopx-arm64-v8a.apk"
REMOTE_TMP="$REMOTE_DIR/.${FINAL_NAME}.$$.tmp"
REMOTE_VERSION_TMP="$REMOTE_DIR/.version.json.$$.tmp"
REMOTE_ALIAS_TMP="$REMOTE_DIR/.${ALIAS_NAME}.$$.tmp"

cleanup_remote_tmp() {
  ssh -o BatchMode=yes "$SSH_TARGET" bash -s -- "$REMOTE_TMP" "$REMOTE_VERSION_TMP" "$REMOTE_ALIAS_TMP" >/dev/null 2>&1 <<'REMOTE' || true
for f in "$@"; do rm -f -- "$f" 2>/dev/null || true; done
REMOTE
}
trap cleanup_remote_tmp EXIT

ssh -o BatchMode=yes "$SSH_TARGET" bash -s -- "$REMOTE_DIR" <<'REMOTE'
mkdir -p -- "$1"
REMOTE

scp -q -o BatchMode=yes "$APK_PATH" "$SSH_TARGET:$REMOTE_TMP"

REMOTE_APK_SHA="$(ssh -o BatchMode=yes "$SSH_TARGET" bash -s -- "$REMOTE_TMP" <<'REMOTE'
if command -v sha256sum >/dev/null 2>&1; then sha256sum -- "$1" | awk '{print $1}'; else shasum -a 256 "$1" | awk '{print $1}'; fi
REMOTE
)"
REMOTE_APK_SHA="$(printf '%s' "$REMOTE_APK_SHA" | tr 'A-F' 'a-f' | tr -d '\r\n')"
if [ "$REMOTE_APK_SHA" != "$APK_SHA256" ]; then
  echo "error: remote APK digest verification failed" >&2
  exit 1
fi

ssh -o BatchMode=yes "$SSH_TARGET" bash -s -- "$REMOTE_DIR" "$REMOTE_TMP" "$FINAL_NAME" "$ALIAS_NAME" "$REMOTE_ALIAS_TMP" <<'REMOTE'
set -euo pipefail
dir="$1"; tmp="$2"; final_name="$3"; alias_name="$4"; alias_tmp="$5"
chmod 644 -- "$tmp"
mv -f -- "$tmp" "$dir/$final_name"
ln -sfn -- "$final_name" "$alias_tmp"
mv -f -- "$alias_tmp" "$dir/$alias_name"
REMOTE

scp -q -o BatchMode=yes "$VERSION_JSON" "$SSH_TARGET:$REMOTE_VERSION_TMP"
LOCAL_VERSION_SHA="$(sha256_file "$VERSION_JSON")"
REMOTE_VERSION_SHA="$(ssh -o BatchMode=yes "$SSH_TARGET" bash -s -- "$REMOTE_VERSION_TMP" <<'REMOTE'
if command -v sha256sum >/dev/null 2>&1; then sha256sum -- "$1" | awk '{print $1}'; else shasum -a 256 "$1" | awk '{print $1}'; fi
REMOTE
)"
REMOTE_VERSION_SHA="$(printf '%s' "$REMOTE_VERSION_SHA" | tr 'A-F' 'a-f' | tr -d '\r\n')"
if [ "$REMOTE_VERSION_SHA" != "$LOCAL_VERSION_SHA" ]; then
  echo "error: remote version.json digest verification failed" >&2
  exit 1
fi

ssh -o BatchMode=yes "$SSH_TARGET" bash -s -- "$REMOTE_DIR" "$REMOTE_VERSION_TMP" <<'REMOTE'
set -euo pipefail
dir="$1"; tmp="$2"
chmod 644 -- "$tmp"
mv -f -- "$tmp" "$dir/version.json"
REMOTE

trap - EXIT
echo "remote publish OK: $FINAL_NAME alias=$ALIAS_NAME version.json updated last"
