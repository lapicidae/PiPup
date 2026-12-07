#!/bin/bash
#
# PiPup RTSP Resilience & Popup Scenario Test Runner.
# Launches the local RTSP chaos server and runs automated RTSP fault-injection
# and popup UI lifecycle scenarios against PiPup's /notify, /state, and /cancel
# APIs.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=/dev/null
source "${SCRIPT_DIR}/common.sh"

readonly CHAOS_SERVER="${SCRIPT_DIR}/rtsp_chaos_server.py"
readonly DEFAULT_RTSP_PORT="18554"
readonly DEFAULT_WAKEUP_DELAY="12"
readonly SERVER_LOG="/tmp/pipup_rtsp_chaos_server.log"

SERVER_PID=""
ADB_CMD="adb"
ADB_AVAILABLE="false"
PASS_COUNT=0
FAIL_COUNT=0
SKIP_COUNT=0
RESULTS=()

#######################################
# Prints an error message to STDERR.
# Globals:
#   CLR_ERROR
#   CLR_RESET
# Arguments:
#   $1: Error message string.
# Outputs:
#   Writes formatted error message to STDERR.
# Returns:
#   None.
#######################################
err() {
  printf "%b[ERROR] %s%b\n" "${CLR_ERROR}" "${1}" "${CLR_RESET}" >&2
}

#######################################
# Displays CLI usage instructions and exits with status 1.
# Globals:
#   DEFAULT_IP
#   DEFAULT_RTSP_PORT
#   DEFAULT_WAKEUP_DELAY
# Arguments:
#   None.
# Outputs:
#   Writes usage text to STDOUT.
# Returns:
#   Exits with status 1.
#######################################
usage() {
  cat <<EOF
Usage: ${0##*/} [-d tv_ip] [-H media_host] [-P rtsp_port]
         [-s scenario] [-D wakeup_s] [-c] [-v] [-h]
Options:
  -d    Target PiPup IP (default: ${DEFAULT_IP})
  -H    Host/IP the TV uses to reach this machine's RTSP server
        (default: 127.0.0.1 via adb reverse when -d is localhost, else LAN IP)
  -P    RTSP chaos server TCP port (default: ${DEFAULT_RTSP_PORT})
  -s    Scenario to run (default: all):
          all, healthy, wakeup, coldstart-404, audio-eof, reject-tcp-461,
          midstream-eof, blackhole-rtp, auth-401, popup-ui
  -D    Wake-up pause (s) for wakeup/popup-ui (default: ${DEFAULT_WAKEUP_DELAY})
  -c    Cancel active popups before starting
  -v    Verbose output (prints server and logcat excerpts)
  -h    Show this help
EOF
  exit 1
}

#######################################
# Stops the background RTSP chaos server.
# Globals:
#   SERVER_PID
# Arguments:
#   None.
# Outputs:
#   None.
# Returns:
#   0 always.
#######################################
# shellcheck disable=SC2329
cleanup_rtsp_test() {
  if [[ -n "${SERVER_PID:-}" ]]; then
    kill "${SERVER_PID}" 2>/dev/null || true
    wait "${SERVER_PID}" 2>/dev/null || true
    SERVER_PID=""
  fi
  return 0
}

#######################################
# Determines the local IPv4 source address used to reach the target TV.
# Globals:
#   None.
# Arguments:
#   $1: Target IPv4 address.
# Outputs:
#   Writes the detected source IPv4 address to STDOUT, or nothing on failure.
# Returns:
#   0 always.
#######################################
detect_lan_ip() {
  local target_ip="${1}"
  ip -4 route get "${target_ip}" 2>/dev/null \
    | awk '{for (i=1; i<=NF; i++) if ($i=="src") {print $(i+1); exit}}' || true
}

#######################################
# Checks whether an ADB device is connected and updates ADB globals.
# Globals:
#   ANDROID_SERIAL
#   ADB_CMD
#   ADB_AVAILABLE
# Arguments:
#   None.
# Outputs:
#   None.
# Returns:
#   0 always.
#######################################
check_adb_available() {
  if [[ -n "${ANDROID_SERIAL:-}" ]]; then
    ADB_CMD="adb -s ${ANDROID_SERIAL}"
  fi
  if command -v adb >/dev/null 2>&1 \
    && ${ADB_CMD} get-state >/dev/null 2>&1; then
    ADB_AVAILABLE="true"
  else
    ADB_AVAILABLE="false"
  fi
  return 0
}

#######################################
# Clears the device logcat buffer when ADB is available.
# Globals:
#   ADB_AVAILABLE
#   ADB_CMD
# Arguments:
#   None.
# Outputs:
#   None.
# Returns:
#   0 always.
#######################################
clear_logcat() {
  if [[ "${ADB_AVAILABLE}" == "true" ]]; then
    ${ADB_CMD} logcat -c >/dev/null 2>&1 || true
  fi
  return 0
}

#######################################
# Dumps PiPup media and popup view logcat entries when ADB is available.
# Globals:
#   ADB_AVAILABLE
#   ADB_CMD
# Arguments:
#   None.
# Outputs:
#   Writes filtered logcat lines to STDOUT.
# Returns:
#   0 always.
#######################################
dump_media_logcat() {
  if [[ "${ADB_AVAILABLE}" == "true" ]]; then
    ${ADB_CMD} logcat -d -s PiPup-Media:V PopupView:V 2>/dev/null || true
  fi
  return 0
}

#######################################
# Polls device logcat until an expected substring appears or timeout expires.
# Globals:
#   ADB_AVAILABLE
# Arguments:
#   $1: Expected log substring.
#   $2: Maximum wait time in seconds.
# Outputs:
#   Writes the captured logcat output to STDOUT.
# Returns:
#   0 if found (or ADB unavailable / empty needle), 1 on timeout.
#######################################
wait_for_logcat_match() {
  local needle="${1}"
  local max_wait="${2}"
  local elapsed=0
  local logs=""

  if [[ "${ADB_AVAILABLE}" != "true" || -z "${needle}" ]]; then
    sleep 2
    dump_media_logcat
    return 0
  fi

  while (( elapsed <= max_wait )); do
    logs=$(dump_media_logcat)
    if [[ "${logs}" == *"${needle}"* ]]; then
      printf "%s" "${logs}"
      return 0
    fi
    if (( elapsed == max_wait )); then
      break
    fi
    sleep 1
    elapsed=$((elapsed + 1))
  done

  printf "%s" "${logs}"
  return 1
}

#######################################
# Queries GET /state and evaluates a Python snippet against the parsed JSON.
# Globals:
#   None.
# Arguments:
#   $1: PiPup HTTP endpoint base URL.
#   $2: Python snippet operating on dictionary `d`.
# Outputs:
#   Writes Python stdout output to STDOUT.
# Returns:
#   0 always.
#######################################
fetch_state_field() {
  local endpoint_base="${1}"
  local expr="${2}"
  curl -sf --connect-timeout 3 --max-time 5 \
    "${endpoint_base}/state" 2>/dev/null \
    | python3 -c "
import json, sys
try:
    d = json.load(sys.stdin)
except Exception:
    sys.exit(0)
${expr}
" 2>/dev/null || true
}

#######################################
# Polls GET /state until a popup with the given ID appears in `popups`.
# Globals:
#   None.
# Arguments:
#   $1: PiPup HTTP endpoint base URL.
#   $2: Expected popup ID.
#   $3: Maximum wait time in seconds.
# Outputs:
#   None.
# Returns:
#   0 if the popup became visible within timeout, 1 otherwise.
#######################################
wait_for_popup_visible() {
  local endpoint_base="${1}"
  local popup_id="${2}"
  local max_wait="${3}"
  local elapsed=0
  local found

  while (( elapsed < max_wait )); do
    found=$(fetch_state_field "${endpoint_base}" "
popups = d.get('popups') or []
ids = [p.get('id') for p in popups if isinstance(p, dict)]
if '${popup_id}' in ids:
    print('yes')
")
    if [[ "${found}" == "yes" ]]; then
      return 0
    fi
    sleep 1
    elapsed=$((elapsed + 1))
  done
  return 1
}

#######################################
# Polls GET /state until `lastPopup.mediaError` contains the expected text.
# Globals:
#   None.
# Arguments:
#   $1: PiPup HTTP endpoint base URL.
#   $2: Substring expected inside `lastPopup.mediaError`.
#   $3: Maximum wait time in seconds.
# Outputs:
#   Writes the matched `mediaError` string to STDOUT on success.
# Returns:
#   0 if a matching error was observed, 1 on timeout.
#######################################
wait_for_media_error() {
  local endpoint_base="${1}"
  local needle="${2}"
  local max_wait="${3}"
  local elapsed=0
  local media_err

  while (( elapsed < max_wait )); do
    media_err=$(fetch_state_field "${endpoint_base}" "
lp = d.get('lastPopup') or {}
print(lp.get('mediaError') or '')
")
    if [[ -n "${media_err}" && "${media_err}" == *"${needle}"* ]]; then
      printf "%s" "${media_err}"
      return 0
    fi
    sleep 1
    elapsed=$((elapsed + 1))
  done
  return 1
}

#######################################
# Records and prints the outcome of a single test scenario.
# Globals:
#   RESULTS
#   PASS_COUNT
#   FAIL_COUNT
#   SKIP_COUNT
#   CLR_SUCCESS
#   CLR_ERROR
#   CLR_WARNING
#   CLR_RESET
# Arguments:
#   $1: Scenario name.
#   $2: Status string (PASS, FAIL, or SKIP).
#   $3: Detail message.
# Outputs:
#   Writes formatted status line to STDOUT.
# Returns:
#   0 always.
#######################################
record_result() {
  local name="${1}"
  local status="${2}"
  local detail="${3}"
  RESULTS+=("${status}|${name}|${detail}")
  case "${status}" in
    PASS)
      PASS_COUNT=$((PASS_COUNT + 1))
      printf "%b  [PASS] %s - %s%b\n" \
        "${CLR_SUCCESS}" "${name}" "${detail}" "${CLR_RESET}"
      ;;
    FAIL)
      FAIL_COUNT=$((FAIL_COUNT + 1))
      printf "%b  [FAIL] %s - %s%b\n" \
        "${CLR_ERROR}" "${name}" "${detail}" "${CLR_RESET}"
      ;;
    SKIP)
      SKIP_COUNT=$((SKIP_COUNT + 1))
      printf "%b  [SKIP] %s - %s%b\n" \
        "${CLR_WARNING}" "${name}" "${detail}" "${CLR_RESET}"
      ;;
  esac
  return 0
}

#######################################
# Sends an RTSP video notification payload to POST /notify.
# Globals:
#   None.
# Arguments:
#   $1: PiPup HTTP endpoint base URL.
#   $2: Popup ID.
#   $3: Popup title.
#   $4: Popup message.
#   $5: RTSP stream URI.
#   $6: Muted boolean string (`true` or `false`).
#   $7: Display duration in seconds.
# Outputs:
#   Writes API request status via send_api_request.
# Returns:
#   0 on HTTP 200, 1 on failure.
#######################################
send_rtsp_popup() {
  local endpoint_base="${1}"
  local popup_id="${2}"
  local title="${3}"
  local msg="${4}"
  local rtsp_uri="${5}"
  local muted="${6}"
  local duration="${7}"
  local payload

  payload=$(cat <<EOF
{
  "id": "${popup_id}",
  "overwrite": true,
  "duration": ${duration},
  "position": 0,
  "title": "${title}",
  "message": "${msg}",
  "liveBadge": true,
  "showProgress": true,
  "media": {
    "video": {
      "uri": "${rtsp_uri}",
      "width": 480,
      "muted": ${muted}
    }
  }
}
EOF
)
  send_api_request "${endpoint_base}/notify" "${payload}" \
    "Notify '${popup_id}' -> ${rtsp_uri}"
}

#######################################
# Runs a positive RTSP resilience scenario expecting successful visibility.
# Globals:
#   ADB_AVAILABLE
#   CLR_HEADER
#   CLR_RESET
# Arguments:
#   $1: Scenario name.
#   $2: PiPup HTTP endpoint base URL.
#   $3: RTSP stream URI.
#   $4: Muted boolean string (`true` or `false`).
#   $5: Max wait time in seconds for popup visibility.
#   $6: Max post-visibility wait time in seconds for expected logcat event.
#   $7: Popup display duration in seconds.
#   $8: Expected logcat substring (or empty string to skip check).
#   $9: Verbose flag (`true` or `false`).
# Outputs:
#   Writes progress, optional logcat excerpts, and result to STDOUT.
# Returns:
#   0 always (results tracked via record_result).
#######################################
run_positive_rtsp_case() {
  local name="${1}"
  local endpoint_base="${2}"
  local rtsp_uri="${3}"
  local muted="${4}"
  local wait_sec="${5}"
  local post_wait_sec="${6}"
  local duration="${7}"
  local expected_log="${8}"
  local verbose="${9}"
  local popup_id="rtsp_${name}"
  local last_err logs="" log_found="true" state_pair=""
  local first_frame="" media_err=""

  printf "\n%b=== Scenario: %s ===%b\n" \
    "${CLR_HEADER}" "${name}" "${CLR_RESET}"
  cancel_all_popups "${endpoint_base}" >/dev/null 2>&1 || true
  clear_logcat

  if ! send_rtsp_popup "${endpoint_base}" "${popup_id}" "RTSP: ${name}" \
    "Testing ${name}" "${rtsp_uri}" "${muted}" "${duration}"; then
    record_result "${name}" "FAIL" "POST /notify failed"
    return 0
  fi

  if ! wait_for_popup_visible \
    "${endpoint_base}" "${popup_id}" "${wait_sec}"; then
    last_err=$(fetch_state_field "${endpoint_base}" \
      "print((d.get('lastPopup') or {}).get('mediaError') or 'none')")
    record_result "${name}" "FAIL" \
      "Popup not visible within ${wait_sec}s (lastError=${last_err})"
    return 0
  fi

  if ! logs=$(wait_for_logcat_match "${expected_log}" "${post_wait_sec}"); then
    log_found="false"
  fi
  if [[ "${verbose}" == "true" && -n "${logs}" ]]; then
    printf "%s\n" "${logs}" | tail -n 20
  fi
  state_pair=$(fetch_state_field "${endpoint_base}" "
lp = d.get('lastPopup') or {}
ff = lp.get('firstFrameMs')
me = lp.get('mediaError') or ''
print(f'{ff if ff is not None else \"\"}\t{me}')
")
  first_frame="${state_pair%%$'\t'*}"
  if [[ "${state_pair}" == *$'\t'* ]]; then
    media_err="${state_pair#*$'\t'}"
  fi

  if [[ -n "${expected_log}" && "${ADB_AVAILABLE}" == "true" \
    && "${log_found}" != "true" ]]; then
    record_result "${name}" "FAIL" \
      "Missing log '${expected_log}' (firstFrameMs=${first_frame:-n/a})"
    return 0
  fi

  if [[ "${name}" == "healthy" && -n "${media_err}" ]]; then
    record_result "${name}" "FAIL" \
      "Unexpected mediaError on healthy stream: ${media_err}"
    return 0
  fi

  record_result "${name}" "PASS" "visible (firstFrameMs=${first_frame:-n/a})"
  return 0
}

#######################################
# Runs a negative RTSP scenario expecting a specific diagnostic `mediaError`.
# Globals:
#   CLR_HEADER
#   CLR_RESET
# Arguments:
#   $1: Scenario name.
#   $2: PiPup HTTP endpoint base URL.
#   $3: RTSP stream URI.
#   $4: Expected substring in `lastPopup.mediaError`.
#   $5: Max wait time in seconds for the error.
#   $6: Verbose flag (`true` or `false`).
# Outputs:
#   Writes progress, optional logcat excerpts, and result to STDOUT.
# Returns:
#   0 always (results tracked via record_result).
#######################################
run_negative_rtsp_case() {
  local name="${1}"
  local endpoint_base="${2}"
  local rtsp_uri="${3}"
  local expected_err="${4}"
  local wait_sec="${5}"
  local verbose="${6}"
  local popup_id="rtsp_${name}"
  local matched_err logs actual_err

  printf "\n%b=== Scenario: %s ===%b\n" \
    "${CLR_HEADER}" "${name}" "${CLR_RESET}"
  cancel_all_popups "${endpoint_base}" >/dev/null 2>&1 || true
  clear_logcat

  if ! send_rtsp_popup "${endpoint_base}" "${popup_id}" "RTSP: ${name}" \
    "Expecting error containing '${expected_err}'" "${rtsp_uri}" "true" 12; then
    record_result "${name}" "FAIL" "POST /notify failed"
    return 0
  fi

  if matched_err=$(wait_for_media_error \
    "${endpoint_base}" "${expected_err}" "${wait_sec}"); then
    if [[ "${name}" == "auth-401" && "${matched_err}" == *"secretpass"* ]]; then
      record_result "${name}" "FAIL" \
        "Credentials leaked in mediaError: ${matched_err}"
      return 0
    fi
    logs=$(dump_media_logcat)
    if [[ "${verbose}" == "true" && -n "${logs}" ]]; then
      printf "%s\n" "${logs}" | tail -n 15
    fi
    if [[ "${name}" == "auth-401" && "${logs}" == *"secretpass"* ]]; then
      record_result "${name}" "FAIL" "Credentials leaked in logcat"
      return 0
    fi
    record_result "${name}" "PASS" "mediaError='${matched_err}'"
  else
    actual_err=$(fetch_state_field "${endpoint_base}" \
      "print((d.get('lastPopup') or {}).get('mediaError') or 'none')")
    record_result "${name}" "FAIL" \
      "Expected '${expected_err}' within ${wait_sec}s, got '${actual_err}'"
  fi
  return 0
}

#######################################
# Exercises popup UI features (urgency, badges, buttons, in-place update,
# stacking, and selective cancel) combined with RTSP wake-up streams.
# Globals:
#   CLR_HEADER
#   CLR_RESET
# Arguments:
#   $1: PiPup HTTP endpoint base URL.
#   $2: Host/IP used in RTSP URIs.
#   $3: RTSP chaos server TCP port.
#   $4: Wake-up pause duration in seconds.
#   $5: Unique run token isolating chaos server counters.
# Outputs:
#   Writes scenario progress and result to STDOUT.
# Returns:
#   0 always (results tracked via record_result).
#######################################
run_popup_ui_scenario() {
  local endpoint_base="${1}"
  local media_host="${2}"
  local rtsp_port="${3}"
  local wakeup_delay="${4}"
  local run_id="${5}"
  local cam_uri side_uri payload_1 payload_update payload_2
  local active_count remaining_ids

  printf "\n%b=== Scenario: popup-ui (RTSP + UI Lifecycle) ===%b\n" \
    "${CLR_HEADER}" "${CLR_RESET}"

  ensure_min_max_popups "${endpoint_base}" 2
  cancel_all_popups "${endpoint_base}" >/dev/null 2>&1 || true
  clear_logcat

  cam_uri="rtsp://${media_host}:${rtsp_port}/wakeup-${wakeup_delay}s"
  cam_uri="${cam_uri}?run=${run_id}_ui1"
  side_uri="rtsp://${media_host}:${rtsp_port}/healthy?run=${run_id}_ui2"

  payload_1=$(cat <<EOF
{
  "id": "rtsp_popup_demo",
  "overwrite": true,
  "duration": 25,
  "position": "TopRight",
  "stack": "vertical",
  "urgency": "warning",
  "title": "Front Door Motion",
  "message": "Camera waking up (${wakeup_delay}s pre-roll -> live)...",
  "icon": "📹",
  "liveBadge": true,
  "liveBadgePosition": "top_left",
  "showProgress": true,
  "mediaFullBleed": true,
  "closeButton": "top_right",
  "buttonsInline": true,
  "buttons": [
    {"id": "unlock", "label": "Unlock"},
    {"id": "dismiss", "label": "Ignore"}
  ],
  "media": {
    "video": {
      "uri": "${cam_uri}",
      "width": 480,
      "muted": true
    }
  }
}
EOF
)
  if ! send_api_request \
    "${endpoint_base}/notify" "${payload_1}" "Primary RTSP alert popup"; then
    record_result "popup-ui" "FAIL" "Failed to enqueue primary popup"
    return 0
  fi

  if ! wait_for_popup_visible "${endpoint_base}" "rtsp_popup_demo" 12; then
    record_result "popup-ui" "FAIL" \
      "Primary pre-roll RTSP popup did not appear within 12s"
    return 0
  fi

  # Update the active popup in-place while keeping the RTSP stream running.
  sleep 2
  payload_update=$(cat <<EOF
{
  "id": "rtsp_popup_demo",
  "duration": 20,
  "position": "TopRight",
  "stack": "vertical",
  "urgency": "critical",
  "bringToFront": true,
  "title": "Front Door: Person Detected",
  "message": "Updated in-place without restarting RTSP stream",
  "icon": "🚨",
  "liveBadge": true,
  "liveBadgePosition": "top_left",
  "showProgress": true,
  "mediaFullBleed": true,
  "closeButton": "top_right",
  "buttonsInline": true,
  "buttons": [
    {"id": "unlock", "label": "Unlock"},
    {"id": "dismiss", "label": "Ignore"}
  ],
  "media": {
    "video": {
      "uri": "${cam_uri}",
      "width": 480,
      "muted": true
    }
  }
}
EOF
)
  send_api_request \
    "${endpoint_base}/notify" "${payload_update}" "In-place update demo" || true

  # Stack a second RTSP popup alongside the first one at TopLeft.
  payload_2=$(cat <<EOF
{
  "id": "rtsp_popup_side",
  "duration": 15,
  "position": "TopLeft",
  "urgency": "info",
  "title": "Backyard Cam",
  "message": "Simultaneous secondary RTSP stream",
  "liveBadge": true,
  "media": {
    "video": {
      "uri": "${side_uri}",
      "width": 320,
      "muted": true
    }
  }
}
EOF
)
  send_api_request \
    "${endpoint_base}/notify" "${payload_2}" "Stacked RTSP popup" || true
  if ! wait_for_popup_visible "${endpoint_base}" "rtsp_popup_side" 10; then
    record_result "popup-ui" "FAIL" "Secondary stacked RTSP popup failed"
    return 0
  fi

  active_count=$(fetch_state_field "${endpoint_base}" \
    "print(len(d.get('popups') or []))")

  # Verify selective cancel-by-ID leaves the primary popup visible.
  sleep 2
  cancel_popup_by_id "${endpoint_base}" "rtsp_popup_side" >/dev/null 2>&1 \
    || true
  sleep 1
  remaining_ids=$(fetch_state_field "${endpoint_base}" \
    "print(','.join(p.get('id','') for p in (d.get('popups') or [])))")

  cancel_popup_by_id "${endpoint_base}" "rtsp_popup_demo" >/dev/null 2>&1 \
    || true

  if (( ${active_count:-0} >= 2 )) \
    && [[ "${remaining_ids}" == *"rtsp_popup_demo"* ]] \
    && [[ "${remaining_ids}" != *"rtsp_popup_side"* ]]; then
    record_result "popup-ui" "PASS" \
      "stacked=${active_count}, in-place update + selective cancel verified"
  else
    record_result "popup-ui" "FAIL" \
      "active=${active_count:-0}, remaining='${remaining_ids}'"
  fi
  return 0
}

#######################################
# Checks whether a local TCP port can be bound on all interfaces.
# Globals:
#   None.
# Arguments:
#   $1: TCP port number.
# Outputs:
#   None.
# Returns:
#   0 if the port is free, 1 if already in use.
#######################################
is_port_free() {
  local tcp_port="${1}"
  python3 -c "
import socket, sys
s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
try:
    s.bind(('0.0.0.0', int(sys.argv[1])))
except OSError:
    sys.exit(1)
finally:
    s.close()
" "${tcp_port}" 2>/dev/null
}

#######################################
# Picks an available RTSP TCP port, falling back to an ephemeral port if the
# default port is occupied (e.g. Android Emulator gRPC on 8554).
# Globals:
#   CLR_WARNING
#   CLR_RESET
# Arguments:
#   $1: Candidate TCP port.
#   $2: Whether the user explicitly passed -P (`true` or `false`).
# Outputs:
#   Writes the selected TCP port to STDOUT.
# Returns:
#   0 on success, 1 if an explicitly requested port is already in use.
#######################################
select_rtsp_port() {
  local candidate="${1}"
  local explicit="${2}"
  local free_port

  if is_port_free "${candidate}"; then
    printf "%s" "${candidate}"
    return 0
  fi

  if [[ "${explicit}" == "true" ]]; then
    err "Port ${candidate} is already in use. Omit -P or choose a free port."
    return 1
  fi

  free_port=$(python3 -c "
import socket
s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
s.bind(('0.0.0.0', 0))
print(s.getsockname()[1])
s.close()
")
  printf "%b[WARNING] Port %s busy; using free port %s.%b\n" \
    "${CLR_WARNING}" "${candidate}" "${free_port}" "${CLR_RESET}" >&2
  printf "%s" "${free_port}"
  return 0
}

#######################################
# Resolves the host IP/address reachable from the TV for RTSP playback.
# Globals:
#   None.
# Arguments:
#   $1: Target PiPup IP.
#   $2: Explicit media host override (empty for auto-detection).
# Outputs:
#   Writes the resolved media host to STDOUT.
# Returns:
#   0 on success, 1 if LAN IP detection failed.
#######################################
resolve_media_host() {
  local target_ip="${1}"
  local media_host="${2}"

  if [[ -n "${media_host}" ]]; then
    printf "%s" "${media_host}"
    return 0
  fi

  if [[ "${target_ip}" == "127.0.0.1" || "${target_ip}" == "localhost" ]]; then
    printf "127.0.0.1"
    return 0
  fi

  media_host=$(detect_lan_ip "${target_ip}")
  if [[ -z "${media_host}" ]]; then
    err "Could not detect local LAN IP for ${target_ip}. Pass -H <host_ip>."
    return 1
  fi
  printf "%s" "${media_host}"
  return 0
}

#######################################
# Configures ADB reverse forwarding for localhost RTSP playback.
# Globals:
#   ADB_AVAILABLE
#   ADB_CMD
# Arguments:
#   $1: Resolved media host.
#   $2: RTSP server TCP port.
# Outputs:
#   None.
# Returns:
#   0 always.
#######################################
setup_adb_reverse_if_needed() {
  local media_host="${1}"
  local rtsp_port="${2}"

  if [[ "${ADB_AVAILABLE}" == "true" \
    && ( "${media_host}" == "127.0.0.1" || "${media_host}" == "localhost" ) \
    ]]; then
    ${ADB_CMD} reverse "tcp:${rtsp_port}" "tcp:${rtsp_port}" >/dev/null 2>&1 \
      || true
  fi
  return 0
}

#######################################
# Starts the Python RTSP chaos server and waits for readiness.
# Globals:
#   CHAOS_SERVER
#   SERVER_LOG
#   SERVER_PID
#   CLR_HEADER
#   CLR_RESET
# Arguments:
#   $1: Media host label for status output.
#   $2: RTSP server TCP port.
#   $3: Default wake-up pause in seconds.
#   $4: Verbose flag (`true` or `false`).
# Outputs:
#   Writes startup banner to STDOUT; server logs go to SERVER_LOG.
# Returns:
#   0 on success, 1 if the server process failed to start.
#######################################
start_chaos_server() {
  local media_host="${1}"
  local rtsp_port="${2}"
  local wakeup_delay="${3}"
  local verbose="${4}"
  local server_args=(
    --host 0.0.0.0
    --port "${rtsp_port}"
    --wakeup-delay "${wakeup_delay}"
  )

  if [[ "${verbose}" == "true" ]]; then
    server_args+=(-v)
  fi

  printf "%b[*] Starting RTSP chaos server on port %s (host: %s)...%b\n" \
    "${CLR_HEADER}" "${rtsp_port}" "${media_host}" "${CLR_RESET}"
  python3 -u "${CHAOS_SERVER}" "${server_args[@]}" >"${SERVER_LOG}" 2>&1 &
  SERVER_PID="$!"
  register_cleanup_hook cleanup_rtsp_test
  sleep 1

  if ! kill -0 "${SERVER_PID}" 2>/dev/null; then
    err "RTSP chaos server failed to start. Log follows:"
    cat "${SERVER_LOG}" >&2 || true
    return 1
  fi
  return 0
}

#######################################
# Dispatches a single named RTSP or popup UI scenario.
# Globals:
#   None.
# Arguments:
#   $1: Scenario identifier.
#   $2: PiPup HTTP endpoint base URL.
#   $3: Media host IP/address.
#   $4: RTSP server TCP port.
#   $5: Wake-up pause duration in seconds.
#   $6: Unique run token.
#   $7: Verbose flag (`true` or `false`).
# Outputs:
#   Writes scenario output via the invoked test runner.
# Returns:
#   0 on known scenario, exits via usage on unknown scenario.
#######################################
dispatch_scenario() {
  local sc="${1}"
  local endpoint_base="${2}"
  local media_host="${3}"
  local rtsp_port="${4}"
  local wakeup_delay="${5}"
  local run_id="${6}"
  local verbose="${7}"
  local base_rtsp="rtsp://${media_host}:${rtsp_port}"
  local auth_uri

  case "${sc}" in
    healthy)
      run_positive_rtsp_case "healthy" "${endpoint_base}" \
        "${base_rtsp}/healthy?run=${run_id}" \
        "true" 10 4 12 "RTSP instant-start LoadControl" "${verbose}"
      ;;
    wakeup)
      run_positive_rtsp_case "wakeup" "${endpoint_base}" \
        "${base_rtsp}/wakeup-${wakeup_delay}s?run=${run_id}" \
        "true" 10 $((wakeup_delay + 6)) $((wakeup_delay + 12)) \
        "onRenderedFirstFrame" "${verbose}"
      ;;
    coldstart-404)
      run_positive_rtsp_case "coldstart-404" "${endpoint_base}" \
        "${base_rtsp}/coldstart-404?run=${run_id}" \
        "true" 15 4 12 "Scheduling video retry" "${verbose}"
      ;;
    audio-eof)
      run_positive_rtsp_case "audio-eof" "${endpoint_base}" \
        "${base_rtsp}/audio-eof?run=${run_id}" \
        "false" 12 8 15 "retrying with audio disabled" "${verbose}"
      ;;
    reject-tcp-461)
      if [[ "${media_host}" == "127.0.0.1" \
        || "${media_host}" == "localhost" ]]; then
        record_result "reject-tcp-461" "SKIP" \
          "UDP requires LAN IP (-d <tv_ip> -H <lan_ip>; adb reverse is TCP)"
      else
        run_positive_rtsp_case "reject-tcp-461" "${endpoint_base}" \
          "${base_rtsp}/reject-tcp-461?run=${run_id}" \
          "true" 15 4 12 "falling back to UDP" "${verbose}"
      fi
      ;;
    midstream-eof)
      run_positive_rtsp_case "midstream-eof" "${endpoint_base}" \
        "${base_rtsp}/midstream-eof?run=${run_id}" \
        "true" 12 28 35 "Scheduling video retry" "${verbose}"
      ;;
    blackhole-rtp)
      run_negative_rtsp_case "blackhole-rtp" "${endpoint_base}" \
        "${base_rtsp}/blackhole-rtp?run=${run_id}" \
        "RTSP timeout after 20s" 26 "${verbose}"
      ;;
    auth-401)
      auth_uri="rtsp://testuser:secretpass@${media_host}:${rtsp_port}"
      auth_uri="${auth_uri}/auth-401?run=${run_id}"
      run_negative_rtsp_case "auth-401" "${endpoint_base}" \
        "${auth_uri}" "RTSP (TCP) 401" 10 "${verbose}"
      ;;
    popup-ui)
      run_popup_ui_scenario "${endpoint_base}" "${media_host}" \
        "${rtsp_port}" "${wakeup_delay}" "${run_id}"
      ;;
    *)
      err "Unknown scenario: ${sc}"
      usage
      ;;
  esac
  return 0
}

#######################################
# Prints the final summary table of all executed scenarios.
# Globals:
#   RESULTS
#   PASS_COUNT
#   FAIL_COUNT
#   SKIP_COUNT
#   CLR_HEADER
#   CLR_RESET
# Arguments:
#   None.
# Outputs:
#   Writes formatted summary table to STDOUT.
# Returns:
#   0 if no tests failed, 1 otherwise.
#######################################
print_summary() {
  local row st nm dt
  printf "\n%b================ RTSP Test Summary ================%b\n" \
    "${CLR_HEADER}" "${CLR_RESET}"
  for row in "${RESULTS[@]}"; do
    IFS='|' read -r st nm dt <<< "${row}"
    printf "  %-4s  %-16s  %s\n" "${st}" "${nm}" "${dt}"
  done
  printf "%bTotals: %d passed, %d failed, %d skipped%b\n" \
    "${CLR_HEADER}" "${PASS_COUNT}" "${FAIL_COUNT}" "${SKIP_COUNT}" \
    "${CLR_RESET}"
  (( FAIL_COUNT == 0 ))
}

#######################################
# Main execution entry point.
# Globals:
#   DEFAULT_IP
#   PORT
#   DEFAULT_RTSP_PORT
#   DEFAULT_WAKEUP_DELAY
# Arguments:
#   @: Command-line flags and options.
# Outputs:
#   Writes test progress and summary report to STDOUT.
# Returns:
#   0 if all executed scenarios passed, 1 on failure.
#######################################
main() {
  local target_ip="${DEFAULT_IP}"
  local media_host=""
  local rtsp_port="${DEFAULT_RTSP_PORT}"
  local port_explicit="false"
  local scenario="all"
  local wakeup_delay="${DEFAULT_WAKEUP_DELAY}"
  local cancel_first="false"
  local verbose="false"
  local opt endpoint_base run_id sc
  local scenarios=()

  while getopts "d:H:P:s:D:cvh" opt; do
    case "${opt}" in
      d) target_ip="${OPTARG}" ;;
      H) media_host="${OPTARG}" ;;
      P)
        rtsp_port="${OPTARG}"
        port_explicit="true"
        ;;
      s) scenario="${OPTARG}" ;;
      D) wakeup_delay="${OPTARG}" ;;
      c) cancel_first="true" ;;
      v) verbose="true" ;;
      h|?) usage ;;
    esac
  done
  shift $((OPTIND - 1))

  endpoint_base="http://${target_ip}:${PORT}"
  check_adb_available
  setup_adb_forwarding "${target_ip}"

  rtsp_port=$(select_rtsp_port "${rtsp_port}" "${port_explicit}")
  media_host=$(resolve_media_host "${target_ip}" "${media_host}")
  setup_adb_reverse_if_needed "${media_host}" "${rtsp_port}"

  if [[ "${cancel_first}" == "true" ]]; then
    cancel_all_popups "${endpoint_base}"
  fi

  start_chaos_server "${media_host}" "${rtsp_port}" \
    "${wakeup_delay}" "${verbose}"

  # Ensure deterministic retry budget and timeout baseline; restored on exit.
  update_app_settings "${endpoint_base}" \
    '{"mediaRetries": 3, "mediaTimeout": 10}'

  run_id=$(date +%s)
  if [[ "${scenario}" == "all" ]]; then
    scenarios=(
      healthy
      wakeup
      coldstart-404
      audio-eof
      reject-tcp-461
      midstream-eof
      blackhole-rtp
      auth-401
      popup-ui
    )
  else
    scenarios=("${scenario}")
  fi

  for sc in "${scenarios[@]}"; do
    dispatch_scenario "${sc}" "${endpoint_base}" "${media_host}" \
      "${rtsp_port}" "${wakeup_delay}" "${run_id}" "${verbose}"
  done

  cancel_all_popups "${endpoint_base}" >/dev/null 2>&1 || true
  print_summary
}

main "$@"
