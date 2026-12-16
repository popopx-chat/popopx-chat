#!/usr/bin/env bash
#
# device-test-guard.sh — mutex device lock and external-kill guard for real-device test runs.
#
# The lock is an atomic lock directory under ${POPOPX_DEVICE_GUARD_DIR:-${TMPDIR:-/tmp}/popopx-device-guard},
# owned by PID + host + acquisition token. A stale owner (dead local PID, reused PID start time, or an
# ownerless directory older than POPOPX_DEVICE_GUARD_STALE_SECONDS) is reclaimed under a short reaper
# lock. The device id is sanitized into the directory name; the lock is per platform + device.
#
# Commands:
#   lock <ios|android> <device-id> [--owner LABEL]
#       Print the acquisition token on stdout and exit 0. Exit 1 when already held (holder on stderr).
#       The standalone lock records the invoking shell PID as liveness owner so it survives this
#       process exiting; `run` holds the lock with this guard process PID instead.
#   release <ios|android> <device-id> --token TOKEN
#       Release only when TOKEN matches the lock owner (POPOPX_DEVICE_GUARD_TOKEN is also accepted).
#   status <ios|android> <device-id>
#       Print UNLOCKED (exit 0) or LOCKED ... (exit 1).
#   check-log <ios|android> <log-file>
#       Exit 1 when the log shows external kill evidence (SIGKILL / Signal 9 / am_kill / am force-stop /
#       Killing <pid>: / has died for android); exit 0 when clean; exit 2 when the log cannot be read.
#   run <ios|android> <device-id> [--log FILE] [--owner LABEL] -- <command...>
#       Hold the device lock for the lifetime of <command>, tee its output to FILE (or a temp log),
#       scan it for external kill evidence afterwards, and always release the lock via an EXIT trap.
#       Exit codes: 0/child status on clean runs; 4 when kill evidence is found; 1 when the lock is held.
#
# Example:
#   scripts/ios/device-test-guard.sh run ios 00008130-001828283698001C --log /tmp/device-test.log -- \
#     xcodebuild test-without-building ...
#
set -u

SCRIPT_NAME="$(basename "$0")"
STALE_SECONDS="${POPOPX_DEVICE_GUARD_STALE_SECONDS:-30}"

GUARD_LOCK_HELD=0
GUARD_TEMP_LOG=""
GUARD_CLEANUP_PLATFORM=""
GUARD_CLEANUP_DEVICE=""
GUARD_CLEANUP_TOKEN=""

usage() {
  cat <<'EOF'
Usage:
  device-test-guard.sh lock <ios|android> <device-id> [--owner LABEL]
  device-test-guard.sh release <ios|android> <device-id> --token TOKEN
  device-test-guard.sh status <ios|android> <device-id>
  device-test-guard.sh check-log <ios|android> <log-file>
  device-test-guard.sh run <ios|android> <device-id> [--log FILE] [--owner LABEL] -- <command...>

Environment:
  POPOPX_DEVICE_GUARD_DIR             lock root (default ${TMPDIR:-/tmp}/popopx-device-guard)
  POPOPX_DEVICE_GUARD_STALE_SECONDS   ownerless stale lock threshold (default 30)
  POPOPX_DEVICE_GUARD_TOKEN           token for `release` when --token is omitted
EOF
}

usage_error() {
  printf '%s: %s\n' "$SCRIPT_NAME" "$*" >&2
  usage >&2
  exit 2
}

guard_root() {
  local root
  if [ -n "${POPOPX_DEVICE_GUARD_DIR:-}" ]; then
    root="$POPOPX_DEVICE_GUARD_DIR"
  else
    root="${TMPDIR:-/tmp}/popopx-device-guard"
  fi
  printf '%s' "${root%/}"
}

normalize_platform() {
  printf '%s' "$1" | tr '[:upper:]' '[:lower:]'
}

validate_platform() {
  case "$(normalize_platform "$1")" in
    ios|android) return 0 ;;
    *)
      printf '%s: unsupported platform %s (expected ios or android)\n' "$SCRIPT_NAME" "$1" >&2
      return 1
      ;;
  esac
}

validate_device() {
  if [ -z "$1" ]; then
    printf '%s: device id must not be empty\n' "$SCRIPT_NAME" >&2
    return 1
  fi
  return 0
}

lock_key() {
  local platform device
  platform="$(normalize_platform "$1")"
  device="$(printf '%s' "$2" | LC_ALL=C tr -c 'A-Za-z0-9._-' '_')"
  printf '%s-%s' "$platform" "$device"
}

new_token() {
  if command -v uuidgen >/dev/null 2>&1; then
    uuidgen | tr '[:upper:]' '[:lower:]'
    return 0
  fi
  if [ -r /proc/sys/kernel/random/uuid ]; then
    cat /proc/sys/kernel/random/uuid
    return 0
  fi
  printf '%s-%s-%s-%s' "$$" "$(date +%s)" "$RANDOM" "$RANDOM"
}

file_mtime() {
  case "$(uname -s)" in
    Darwin) stat -f %m "$1" 2>/dev/null ;;
    *) stat -c %Y "$1" 2>/dev/null ;;
  esac
}

now_epoch() {
  date +%s
}

dir_is_old() {
  local mtime now
  mtime="$(file_mtime "$1")" || return 1
  now="$(now_epoch)"
  [ $((now - mtime)) -ge "$STALE_SECONDS" ]
}

owner_value() {
  local file="$1" wanted="$2" line key val
  [ -f "$file" ] || return 1
  while IFS='=' read -r key val; do
    if [ "$key" = "$wanted" ]; then
      printf '%s' "$val"
      return 0
    fi
  done < "$file"
  return 1
}

write_owner() {
  local lockdir="$1" platform="$2" device="$3" owner="$4" token="$5" owner_pid="$6"
  local pid_start tmp
  [ -n "$owner_pid" ] || owner_pid=$$
  pid_start="$(ps -o lstart= -p "$owner_pid" 2>/dev/null | sed 's/^[[:space:]]*//')"
  tmp="$lockdir/.owner.$$"
  {
    printf 'platform=%s\n' "$platform"
    printf 'device=%s\n' "$device"
    printf 'owner=%s\n' "$owner"
    printf 'token=%s\n' "$token"
    printf 'pid=%s\n' "$owner_pid"
    printf 'pid_start=%s\n' "$pid_start"
    printf 'host=%s\n' "$(hostname)"
    printf 'acquired_at=%s\n' "$(date -u '+%Y-%m-%dT%H:%M:%SZ')"
  } > "$tmp" || return 1
  mv "$tmp" "$lockdir/owner" || { rm -f "$tmp"; return 1; }
}

lock_is_stale() {
  local lockdir="$1" owner="$lockdir/owner"
  local pid host pid_start local_host current_start
  if [ ! -f "$owner" ]; then
    dir_is_old "$lockdir"
    return $?
  fi
  pid="$(owner_value "$owner" pid 2>/dev/null)" || pid=""
  host="$(owner_value "$owner" host 2>/dev/null)" || host=""
  pid_start="$(owner_value "$owner" pid_start 2>/dev/null)" || pid_start=""
  local_host="$(hostname)"
  if [ -n "$host" ] && [ "$host" != "$local_host" ]; then
    return 1
  fi
  if [ -z "$pid" ]; then
    return 1
  fi
  if ! kill -0 "$pid" 2>/dev/null; then
    return 0
  fi
  if [ -n "$pid_start" ]; then
    current_start="$(ps -o lstart= -p "$pid" 2>/dev/null | sed 's/^[[:space:]]*//')"
    if [ -n "$current_start" ] && [ "$current_start" != "$pid_start" ]; then
      return 0
    fi
  fi
  return 1
}

reap_stale_lock() {
  local root="$1" key="$2" lockdir="$3"
  local reapdir="$root/$key.reap"
  if ! mkdir "$reapdir" 2>/dev/null; then
    if dir_is_old "$reapdir"; then
      rm -rf "$reapdir" 2>/dev/null || return 1
      mkdir "$reapdir" 2>/dev/null || return 1
    else
      return 1
    fi
  fi
  local reaped=1
  if lock_is_stale "$lockdir"; then
    rm -rf "$lockdir" 2>/dev/null && reaped=0
  fi
  rmdir "$reapdir" 2>/dev/null || rm -rf "$reapdir" 2>/dev/null || true
  return "$reaped"
}

print_locked_error() {
  local lockdir="$1" platform="$2" device="$3"
  local owner="$lockdir/owner"
  local holder_owner="" holder_pid="" holder_host="" holder_since=""
  holder_owner="$(owner_value "$owner" owner 2>/dev/null)" || holder_owner="-"
  holder_pid="$(owner_value "$owner" pid 2>/dev/null)" || holder_pid="-"
  holder_host="$(owner_value "$owner" host 2>/dev/null)" || holder_host="-"
  holder_since="$(owner_value "$owner" acquired_at 2>/dev/null)" || holder_since="-"
  printf '%s: device locked platform=%s device=%s owner=%s pid=%s host=%s since=%s lock=%s\n' \
    "$SCRIPT_NAME" "$platform" "$device" "$holder_owner" "$holder_pid" "$holder_host" \
    "$holder_since" "$lockdir" >&2
}

acquire_lock() {
  local platform="$1" device="$2" owner_label="$3" owner_pid="${4:-$$}"
  local root key lockdir token attempts
  root="$(guard_root)"
  mkdir -p "$root" || return 1
  chmod 700 "$root" 2>/dev/null || true
  key="$(lock_key "$platform" "$device")"
  lockdir="$root/$key.lock"
  token="$(new_token)"
  attempts=0
  while [ "$attempts" -lt 5 ]; do
    attempts=$((attempts + 1))
    if mkdir "$lockdir" 2>/dev/null; then
      chmod 700 "$lockdir" 2>/dev/null || true
      if ! write_owner "$lockdir" "$platform" "$device" "$owner_label" "$token" "$owner_pid"; then
        rm -rf "$lockdir"
        printf '%s: failed to write lock metadata\n' "$SCRIPT_NAME" >&2
        return 1
      fi
      printf '%s\n' "$token"
      return 0
    fi
    if lock_is_stale "$lockdir" && reap_stale_lock "$root" "$key" "$lockdir"; then
      continue
    fi
    print_locked_error "$lockdir" "$platform" "$device"
    return 1
  done
  printf '%s: could not acquire lock after stale recovery attempts\n' "$SCRIPT_NAME" >&2
  return 1
}

release_lock() {
  local platform="$1" device="$2" token="$3"
  local root key lockdir current
  root="$(guard_root)"
  key="$(lock_key "$platform" "$device")"
  lockdir="$root/$key.lock"
  if [ ! -d "$lockdir" ]; then
    printf '%s: no lock held platform=%s device=%s\n' "$SCRIPT_NAME" "$platform" "$device" >&2
    return 1
  fi
  current="$(owner_value "$lockdir/owner" token 2>/dev/null)" || current=""
  if [ -z "$token" ] || [ "$current" != "$token" ]; then
    printf '%s: refusing to release lock with a mismatched token (lock kept)\n' "$SCRIPT_NAME" >&2
    return 1
  fi
  rm -rf "$lockdir"
  return 0
}

lock_status() {
  local platform="$1" device="$2"
  local root key lockdir owner
  local holder_owner="" holder_pid="" holder_host="" holder_since=""
  root="$(guard_root)"
  key="$(lock_key "$platform" "$device")"
  lockdir="$root/$key.lock"
  if [ ! -d "$lockdir" ]; then
    printf 'UNLOCKED platform=%s device=%s\n' "$platform" "$device"
    return 0
  fi
  owner="$lockdir/owner"
  holder_owner="$(owner_value "$owner" owner 2>/dev/null)" || holder_owner="-"
  holder_pid="$(owner_value "$owner" pid 2>/dev/null)" || holder_pid="-"
  holder_host="$(owner_value "$owner" host 2>/dev/null)" || holder_host="-"
  holder_since="$(owner_value "$owner" acquired_at 2>/dev/null)" || holder_since="-"
  printf 'LOCKED platform=%s device=%s owner=%s pid=%s host=%s since=%s\n' \
    "$platform" "$device" "$holder_owner" "$holder_pid" "$holder_host" "$holder_since"
  return 1
}

check_log() {
  local platform="$1" logfile="$2" pattern hits count line
  if [ ! -f "$logfile" ] || [ ! -r "$logfile" ]; then
    printf '%s: cannot read log file %s\n' "$SCRIPT_NAME" "$logfile" >&2
    return 2
  fi
  case "$platform" in
    ios)
      pattern='SIGKILL|Signal[[:space:]]*9|Killed:[[:space:]]*9|terminated by signal 9|killed by signal 9'
      ;;
    android)
      pattern='SIGKILL|Signal[[:space:]]*9|Killed:[[:space:]]*9|am_kill|am[[:space:]]+force-stop|Killing[[:space:]]+[0-9]+:|has died'
      ;;
    *)
      printf '%s: unsupported platform %s (expected ios or android)\n' "$SCRIPT_NAME" "$platform" >&2
      return 2
      ;;
  esac
  hits="$(grep -nEi "$pattern" "$logfile" 2>/dev/null || true)"
  if [ -z "$hits" ]; then
    printf '%s: clean platform=%s file=%s lines=%s\n' \
      "$SCRIPT_NAME" "$platform" "$logfile" "$(wc -l < "$logfile" | tr -d ' ')"
    return 0
  fi
  count=0
  while IFS= read -r line; do
    [ -n "$line" ] || continue
    count=$((count + 1))
    printf '%s: external kill evidence platform=%s line=%s\n' \
      "$SCRIPT_NAME" "$platform" "$(printf '%s' "$line" | cut -c1-260)"
  done <<< "$hits"
  printf '%s: EXTERNAL_KILL_DETECTED platform=%s file=%s count=%s\n' \
    "$SCRIPT_NAME" "$platform" "$logfile" "$count" >&2
  return 1
}

cleanup_guard() {
  if [ "${GUARD_LOCK_HELD:-0}" = "1" ]; then
    release_lock "$GUARD_CLEANUP_PLATFORM" "$GUARD_CLEANUP_DEVICE" "$GUARD_CLEANUP_TOKEN" >/dev/null 2>&1 || true
    GUARD_LOCK_HELD=0
  fi
  if [ -n "${GUARD_TEMP_LOG:-}" ]; then
    rm -f "$GUARD_TEMP_LOG"
    GUARD_TEMP_LOG=""
  fi
}

run_guarded() {
  local platform="$1" device="$2"
  shift 2
  local log_file="" owner_label="device-guard"
  while [ "$#" -gt 0 ]; do
    case "$1" in
      --log)
        [ "$#" -ge 2 ] || usage_error "--log needs a file path"
        log_file="$2"
        shift 2
        ;;
      --owner)
        [ "$#" -ge 2 ] || usage_error "--owner needs a label"
        owner_label="$2"
        shift 2
        ;;
      --)
        shift
        break
        ;;
      *)
        usage_error "unknown run option: $1"
        ;;
    esac
  done
  [ "$#" -gt 0 ] || usage_error "run needs a command after --"

  local token
  token="$(acquire_lock "$platform" "$device" "$owner_label" "$$")" || return 1
  GUARD_CLEANUP_PLATFORM="$platform"
  GUARD_CLEANUP_DEVICE="$device"
  GUARD_CLEANUP_TOKEN="$token"
  GUARD_LOCK_HELD=1
  trap cleanup_guard EXIT
  trap 'exit 130' INT
  trap 'exit 143' TERM

  if [ -z "$log_file" ]; then
    log_file="$(mktemp "${TMPDIR:-/tmp}/popopx-device-guard.XXXXXX")" || {
      printf '%s: could not create temporary log\n' "$SCRIPT_NAME" >&2
      exit 2
    }
    GUARD_TEMP_LOG="$log_file"
  else
    mkdir -p "$(dirname "$log_file")" || {
      printf '%s: could not create log directory for %s\n' "$SCRIPT_NAME" "$log_file" >&2
      exit 2
    }
    : > "$log_file" || {
      printf '%s: could not write log file %s\n' "$SCRIPT_NAME" "$log_file" >&2
      exit 2
    }
  fi

  local -a statuses
  local cmd_status tee_status scan_status=0
  "$@" 2>&1 | tee "$log_file"
  statuses=("${PIPESTATUS[@]}")
  cmd_status="${statuses[0]:-0}"
  tee_status="${statuses[1]:-0}"
  if [ "$tee_status" -ne 0 ]; then
    printf '%s: tee failed while writing %s (status=%s)\n' "$SCRIPT_NAME" "$log_file" "$tee_status" >&2
  fi
  check_log "$platform" "$log_file" || scan_status=$?
  if [ "$scan_status" -eq 1 ]; then
    printf '%s: guarded run aborted by external kill evidence platform=%s device=%s child_status=%s\n' \
      "$SCRIPT_NAME" "$platform" "$device" "$cmd_status" >&2
    exit 4
  fi
  if [ "$scan_status" -ne 0 ]; then
    exit 2
  fi
  exit "$cmd_status"
}

main() {
  if [ "$#" -lt 1 ]; then
    usage >&2
    exit 2
  fi
  case "$STALE_SECONDS" in
    ''|*[!0-9]*)
      printf '%s: POPOPX_DEVICE_GUARD_STALE_SECONDS must be an integer\n' "$SCRIPT_NAME" >&2
      exit 2
      ;;
  esac

  local cmd="$1"
  shift
  case "$cmd" in
    -h|--help|help)
      usage
      exit 0
      ;;
    lock)
      [ "$#" -ge 2 ] || usage_error "lock needs <ios|android> <device-id>"
      local platform device owner_label="device-guard"
      platform="$1"
      device="$2"
      shift 2
      validate_platform "$platform" || exit 2
      validate_device "$device" || exit 2
      platform="$(normalize_platform "$platform")"
      while [ "$#" -gt 0 ]; do
        case "$1" in
          --owner)
            [ "$#" -ge 2 ] || usage_error "--owner needs a label"
            owner_label="$2"
            shift 2
            ;;
          *)
            usage_error "unknown lock option: $1"
            ;;
        esac
      done
      token="$(acquire_lock "$platform" "$device" "$owner_label" "${PPID:-$$}")" || exit 1
      printf '%s\n' "$token"
      exit 0
      ;;
    release|unlock)
      [ "$#" -ge 2 ] || usage_error "release needs <ios|android> <device-id> --token TOKEN"
      local platform device token="${POPOPX_DEVICE_GUARD_TOKEN:-}"
      platform="$1"
      device="$2"
      shift 2
      validate_platform "$platform" || exit 2
      validate_device "$device" || exit 2
      platform="$(normalize_platform "$platform")"
      while [ "$#" -gt 0 ]; do
        case "$1" in
          --token)
            [ "$#" -ge 2 ] || usage_error "--token needs a value"
            token="$2"
            shift 2
            ;;
          *)
            usage_error "unknown release option: $1"
            ;;
        esac
      done
      if [ -z "$token" ]; then
        printf '%s: release needs --token TOKEN or POPOPX_DEVICE_GUARD_TOKEN\n' "$SCRIPT_NAME" >&2
        exit 2
      fi
      release_lock "$platform" "$device" "$token" || exit 1
      exit 0
      ;;
    status)
      [ "$#" -eq 2 ] || usage_error "status needs <ios|android> <device-id>"
      local platform device
      platform="$1"
      device="$2"
      validate_platform "$platform" || exit 2
      validate_device "$device" || exit 2
      platform="$(normalize_platform "$platform")"
      lock_status "$platform" "$device"
      exit $?
      ;;
    check-log)
      [ "$#" -eq 2 ] || usage_error "check-log needs <ios|android> <log-file>"
      local platform
      platform="$1"
      validate_platform "$platform" || exit 2
      platform="$(normalize_platform "$platform")"
      check_log "$platform" "$2"
      exit $?
      ;;
    run)
      [ "$#" -ge 2 ] || usage_error "run needs <ios|android> <device-id> [options] -- <command...>"
      local platform device
      platform="$1"
      device="$2"
      validate_platform "$platform" || exit 2
      validate_device "$device" || exit 2
      platform="$(normalize_platform "$platform")"
      run_guarded "$platform" "$device" "${@:3}"
      exit $?
      ;;
    *)
      usage_error "unknown command: $cmd"
      ;;
  esac
}

main "$@"
