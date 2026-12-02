#!/bin/bash
#
# PiPup Audio & Text-to-Speech Tester.
# Verifies notification chimes, volume scaling, Text-to-Speech (system default and
# explicit BCP-47 language), sound-to-TTS chaining, in-place update audio semantics,
# multipart /notify fields, and /state audio reporting.

set -euo pipefail

# --- Source Shared Common Library ---
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=/dev/null
source "${SCRIPT_DIR}/common.sh"

# --- Defaults ---
readonly DEFAULT_VOLUME='0.8'
readonly DEFAULT_TTS_LANG='en-US'
readonly DEFAULT_STEP_WAIT='5'

#######################################
# Displays usage information and exits.
# Globals:
#   DEFAULT_IP
#   DEFAULT_VOLUME
#   DEFAULT_TTS_LANG
#   DEFAULT_STEP_WAIT
# Arguments:
#   None.
# Outputs:
#   Writes usage guide to stdout.
# Returns:
#   Exits with status 1.
#######################################
usage() {
  cat <<EOF
Usage: ${0##*/} [-d target_ip] [-v volume] [-l lang] [-u url] [-w sec] [-a] [-c] [-C id] [mode]
Modes (default: all):
  all        Run the full audio & TTS test suite sequentially
  chime      Test bundled "default" chime with soundVolume
  tts        Test Text-to-Speech using the device's default TTS language
  lang       Test Text-to-Speech with explicit ttsLanguage (-l)
  chain      Test combined sound -> TTS sequential chaining
  update     Test in-place popup update audio rules (no chime replay; TTS only on change)
  multipart  Test multipart/form-data /notify with sound, soundVolume, tts, ttsLanguage
  url        Test external sound URL playback (requires -u <url>)
  status     Inspect /state audio module status and lastPopup audio flags

Options:
  -d    Target IP (default: ${DEFAULT_IP})
  -v    Sound volume 0.0..1.0 (default: ${DEFAULT_VOLUME})
  -l    BCP-47 ttsLanguage tag for 'lang' and 'multipart' tests (default: ${DEFAULT_TTS_LANG})
  -u    External audio URL for the 'url' test
  -w    Wait time in seconds between suite steps (default: ${DEFAULT_STEP_WAIT})
  -a    Cancel audio/TTS playback only (/cancel?audio=true)
  -c    Cancel all active popups (/cancel?all=true)
  -C    Cancel a specific popup by ID (/cancel?id=<id>)
  -h    Show this help
EOF
  exit 1
}

#######################################
# Extracts a JSON value for a given key from a flat JSON object fragment.
# Arguments:
#   $1: JSON string
#   $2: Key name
# Outputs:
#   Writes matched value to stdout (empty if missing).
#######################################
extract_json_val() {
  local json="${1:-}"
  local key="${2:-}"
  [[ -z "${json}" || -z "${key}" ]] && return 0
  printf '%s\n' "${json}" | sed -n "s/.*\"${key}\"[[:space:]]*:[[:space:]]*\"\?\([^\",}]*\)\"\?.*/\1/p"
}

#######################################
# Fetches /state JSON from the PiPup server.
# Arguments:
#   $1: Endpoint base URL (e.g. http://127.0.0.1:7979)
# Outputs:
#   Writes raw /state JSON to stdout.
#######################################
fetch_state_json() {
  local endpoint_base="${1}"
  curl -s --connect-timeout 3 --max-time 5 "${endpoint_base}/state" || printf "{}"
}

#######################################
# Verifies expected lastPopup.sound and lastPopup.tts booleans in /state.
# Arguments:
#   $1: Endpoint base URL
#   $2: Expected sound flag ("true" or "false")
#   $3: Expected tts flag ("true" or "false")
# Outputs:
#   Writes verification status to stdout.
#######################################
verify_last_popup_audio_state() {
  local endpoint_base="${1}"
  local expected_sound="${2}"
  local expected_tts="${3}"
  local state_json last_block actual_sound actual_tts

  state_json=$(fetch_state_json "${endpoint_base}")
  last_block=$(printf '%s' "${state_json}" | sed -n 's/.*"lastPopup":{\([^}]*\)}.*/\1/p')
  actual_sound=$(extract_json_val "${last_block}" "sound")
  actual_tts=$(extract_json_val "${last_block}" "tts")

  if [[ "${actual_sound}" == "${expected_sound}" && "${actual_tts}" == "${expected_tts}" ]]; then
    printf "%b  [OK] /state lastPopup verified (sound=%s, tts=%s).%b\n" \
      "${CLR_SUCCESS}" "${actual_sound}" "${actual_tts}" "${CLR_RESET}"
  else
    printf "%b  [WARNING] /state lastPopup mismatch (expected sound=%s, tts=%s; got sound=%s, tts=%s).%b\n" \
      "${CLR_WARNING}" "${expected_sound}" "${expected_tts}" "${actual_sound:-n/a}" "${actual_tts:-n/a}" "${CLR_RESET}"
  fi
}

#######################################
# Prints a formatted summary of /state audio module status and lastPopup flags.
# Arguments:
#   $1: Endpoint base URL
# Outputs:
#   Writes formatted status summary to stdout.
#######################################
show_audio_status() {
  local endpoint_base="${1}"
  local body audio_block last_block active tts_ready last_sound last_tts

  printf "%b[AUDIO] Requesting current state from %s...%b\n" "${CLR_HEADER}" "${endpoint_base}" "${CLR_RESET}"
  body=$(fetch_state_json "${endpoint_base}")
  if [[ -z "${body}" || "${body}" == "{}" ]]; then
    printf "%b[ERROR] Could not connect to PiPup server.%b\n" "${CLR_ERROR}" "${CLR_RESET}"
    exit 1
  fi

  audio_block=$(printf '%s' "${body}" | sed -n 's/.*"audio":{\([^}]*\)}.*/\1/p')
  last_block=$(printf '%s' "${body}" | sed -n 's/.*"lastPopup":{\([^}]*\)}.*/\1/p')

  active=$(extract_json_val "${audio_block}" "active")
  tts_ready=$(extract_json_val "${audio_block}" "ttsReady")
  last_sound=$(extract_json_val "${last_block}" "sound")
  last_tts=$(extract_json_val "${last_block}" "tts")

  printf "\n%bAudio Module State:%b\n" "${CLR_HEADER}" "${CLR_RESET}"
  if [[ -z "${audio_block}" ]]; then
    printf "  Module Status:    %bOFF / Disabled%b\n" "${CLR_WARNING}" "${CLR_RESET}"
  else
    printf "  Active:           %s\n" "${active:-false}"
    printf "  TTS Engine Warm:  %s\n" "${tts_ready:-false}"
  fi

  printf "\n%bLast Popup Audio Flags:%b\n" "${CLR_HEADER}" "${CLR_RESET}"
  printf "  lastPopup.sound:  %s\n" "${last_sound:-false}"
  printf "  lastPopup.tts:    %s\n\n" "${last_tts:-false}"
}

#######################################
# Test 1: Bundled default chime with explicit soundVolume.
# Arguments:
#   $1: Endpoint base URL
#   $2: Sound volume (0.0..1.0)
#######################################
test_chime() {
  local endpoint_base="${1}"
  local volume="${2}"
  local payload

  printf "%b[CHIME] Testing bundled \"default\" chime at volume %s...%b\n" \
    "${CLR_HEADER}" "${volume}" "${CLR_RESET}"
  payload=$(cat <<EOF
{
  "id": "audio_test_chime",
  "title": "Audio Test: Chime",
  "message": "Playing bundled default chime (volume=${volume}).",
  "duration": 4,
  "sound": "default",
  "soundVolume": ${volume}
}
EOF
  )
  send_api_request "${endpoint_base}/notify" "${payload}" "Bundled chime popup sent."
  sleep 1
  verify_last_popup_audio_state "${endpoint_base}" "true" "false"
}

#######################################
# Test 2: TTS using the Android device's default TTS language.
# Arguments:
#   $1: Endpoint base URL
#######################################
test_tts_default() {
  local endpoint_base="${1}"
  local payload

  printf "%b[TTS] Testing Text-to-Speech (system default TTS language)...%b\n" \
    "${CLR_HEADER}" "${CLR_RESET}"
  payload=$(cat <<EOF
{
  "id": "audio_test_tts_default",
  "title": "Audio Test: TTS (Default)",
  "message": "Speaking with Android system TTS default language.",
  "duration": 6,
  "tts": "PiPup speech synthesis test successful."
}
EOF
  )
  send_api_request "${endpoint_base}/notify" "${payload}" "Default-language TTS popup sent."
  sleep 1
  verify_last_popup_audio_state "${endpoint_base}" "false" "true"
}

#######################################
# Test 3: TTS with explicit BCP-47 ttsLanguage override.
# Arguments:
#   $1: Endpoint base URL
#   $2: BCP-47 language tag
#######################################
test_tts_language() {
  local endpoint_base="${1}"
  local tts_lang="${2}"
  local payload

  printf "%b[TTS-LANG] Testing Text-to-Speech with ttsLanguage='%s'...%b\n" \
    "${CLR_HEADER}" "${tts_lang}" "${CLR_RESET}"
  payload=$(cat <<EOF
{
  "id": "audio_test_tts_lang",
  "title": "Audio Test: TTS (${tts_lang})",
  "message": "Explicit BCP-47 language override: ${tts_lang}.",
  "duration": 6,
  "tts": "Front door motion detected.",
  "ttsLanguage": "${tts_lang}"
}
EOF
  )
  send_api_request "${endpoint_base}/notify" "${payload}" "Explicit-language TTS popup sent."
  sleep 1
  verify_last_popup_audio_state "${endpoint_base}" "false" "true"
}

#######################################
# Test 4: Combined sound -> TTS sequential chaining under one focus session.
# Arguments:
#   $1: Endpoint base URL
#   $2: Sound volume (0.0..1.0)
#   $3: BCP-47 language tag
#######################################
test_chain() {
  local endpoint_base="${1}"
  local volume="${2}"
  local tts_lang="${3}"
  local payload

  printf "%b[CHAIN] Testing sequential sound -> TTS chaining (chime first, then speech)...%b\n" \
    "${CLR_HEADER}" "${CLR_RESET}"
  payload=$(cat <<EOF
{
  "id": "audio_test_chain",
  "title": "Audio Test: Chime + TTS",
  "message": "Default chime plays first, followed immediately by TTS.",
  "duration": 8,
  "sound": "default",
  "soundVolume": ${volume},
  "tts": "Doorbell pressed at the front entrance.",
  "ttsLanguage": "${tts_lang}"
}
EOF
  )
  send_api_request "${endpoint_base}/notify" "${payload}" "Chained chime + TTS popup sent."
  sleep 1
  verify_last_popup_audio_state "${endpoint_base}" "true" "true"
}

#######################################
# Test 5: In-place update semantics (no chime replay; TTS only when text changes).
# Arguments:
#   $1: Endpoint base URL
#   $2: Sound volume (0.0..1.0)
#   $3: Wait time in seconds between steps
#######################################
test_inplace_update() {
  local endpoint_base="${1}"
  local volume="${2}"
  local wait_sec="${3}"
  local payload

  printf "%b[UPDATE] Testing in-place update audio semantics (ID: audio_test_update)...%b\n" \
    "${CLR_HEADER}" "${CLR_RESET}"

  payload=$(cat <<EOF
{
  "id": "audio_test_update",
  "title": "Update Test (1/3 - Initial)",
  "message": "Initial popup: chime + TTS should both play.",
  "duration": 15,
  "sound": "default",
  "soundVolume": ${volume},
  "tts": "Initial status message.",
  "ttsLanguage": "en-US"
}
EOF
  )
  send_api_request "${endpoint_base}/notify" "${payload}" "Step 1/3: Initial popup (chime + TTS)."
  sleep "${wait_sec}"

  payload=$(cat <<EOF
{
  "id": "audio_test_update",
  "title": "Update Test (2/3 - Same TTS)",
  "message": "In-place update with same TTS: should stay completely SILENT.",
  "duration": 15,
  "sound": "default",
  "soundVolume": ${volume},
  "tts": "Initial status message.",
  "ttsLanguage": "en-US"
}
EOF
  )
  send_api_request "${endpoint_base}/notify" "${payload}" "Step 2/3: Same ID + same TTS (expect silence)."
  sleep 3

  payload=$(cat <<EOF
{
  "id": "audio_test_update",
  "title": "Update Test (3/3 - Changed TTS)",
  "message": "In-place update with new TTS: NO chime replay, only new TTS spoken.",
  "duration": 8,
  "sound": "default",
  "soundVolume": ${volume},
  "tts": "Status updated.",
  "ttsLanguage": "en-US"
}
EOF
  )
  send_api_request "${endpoint_base}/notify" "${payload}" "Step 3/3: Same ID + changed TTS (expect TTS only)."
}

#######################################
# Test 6: Multipart form-data /notify with audio & TTS form fields.
# Arguments:
#   $1: Endpoint base URL
#   $2: Sound volume (0.0..1.0)
#   $3: BCP-47 language tag
#######################################
test_multipart() {
  local endpoint_base="${1}"
  local volume="${2}"
  local tts_lang="${3}"
  local response body code

  printf "%b[MULTIPART] Testing multipart/form-data /notify with sound + tts fields...%b\n" \
    "${CLR_HEADER}" "${CLR_RESET}"

  response=$(curl -s --connect-timeout 3 --max-time 5 -w "|%{http_code}" \
    -X POST "${endpoint_base}/notify" \
    -F "id=audio_test_multipart" \
    -F "title=Audio Test: Multipart" \
    -F "message=Sent via multipart/form-data with chime and TTS." \
    -F "duration=7" \
    -F "sound=default" \
    -F "soundVolume=${volume}" \
    -F "tts=Multipart audio notification received." \
    -F "ttsLanguage=${tts_lang}" || printf "Error|000")

  body="${response%|*}"
  code="${response##*|}"

  if [[ "${code}" == "200" ]]; then
    printf "%b  [OK] Multipart audio + TTS popup sent.%b\n" "${CLR_SUCCESS}" "${CLR_RESET}"
    sleep 1
    verify_last_popup_audio_state "${endpoint_base}" "true" "true"
  else
    printf "%b  [ERROR] Multipart request failed (HTTP %s): %s%b\n" \
      "${CLR_ERROR}" "${code}" "${body}" "${CLR_RESET}"
    return 1
  fi
}

#######################################
# Test 7: External sound URL playback.
# Arguments:
#   $1: Endpoint base URL
#   $2: Sound URL
#   $3: Sound volume (0.0..1.0)
#######################################
test_external_url() {
  local endpoint_base="${1}"
  local sound_url="${2}"
  local volume="${3}"
  local payload

  if [[ -z "${sound_url}" ]]; then
    printf "%b[ERROR] Mode 'url' requires -u <sound_url>.%b\n" "${CLR_ERROR}" "${CLR_RESET}"
    exit 1
  fi

  printf "%b[URL] Testing external sound URL '%s' (volume=%s)...%b\n" \
    "${CLR_HEADER}" "${sound_url}" "${volume}" "${CLR_RESET}"
  payload=$(cat <<EOF
{
  "id": "audio_test_url",
  "title": "Audio Test: External URL",
  "message": "Playing external sound URL.",
  "duration": 6,
  "sound": "${sound_url}",
  "soundVolume": ${volume}
}
EOF
  )
  send_api_request "${endpoint_base}/notify" "${payload}" "External sound URL popup sent."
  sleep 1
  verify_last_popup_audio_state "${endpoint_base}" "true" "false"
}

#######################################
# Cancels active audio/TTS playback only via POST /cancel?audio=true.
# Arguments:
#   $1: Endpoint base URL (e.g. http://127.0.0.1:7979)
# Outputs:
#   Writes status to stdout.
# Returns:
#   0 on HTTP 200, 1 on failure.
#######################################
cancel_audio_only() {
  local endpoint_base="${1}"
  local response body code

  printf "%b[*] Cancelling active audio/TTS playback only...%b\n" "${CLR_HEADER}" "${CLR_RESET}"
  response=$(curl -s --connect-timeout 3 --max-time 5 -w "|%{http_code}" \
    -X POST "${endpoint_base}/cancel?audio=true" || printf "Error|000")
  body="${response%|*}"
  code="${response##*|}"

  if [[ "${code}" == "200" ]]; then
    printf "%b  [OK] %s%b\n" "${CLR_SUCCESS}" "${body}" "${CLR_RESET}"
    return 0
  else
    printf "%b  [ERROR] Cancel audio failed (HTTP %s): %s%b\n" "${CLR_ERROR}" "${code}" "${body}" "${CLR_RESET}"
    return 1
  fi
}

#######################################
# Validates numeric CLI option values.
# Arguments:
#   $1: Sound volume string
#   $2: Wait seconds string
#######################################
validate_args() {
  local volume="${1}"
  local wait_sec="${2}"

  if ! [[ "${volume}" =~ ^(0(\.[0-9]+)?|1(\.0+)?)$ ]]; then
    printf "%b[ERROR] Invalid volume '%s'. Must be a float between 0.0 and 1.0.%b\n" \
      "${CLR_ERROR}" "${volume}" "${CLR_RESET}"
    exit 1
  fi

  if ! [[ "${wait_sec}" =~ ^[0-9]+$ ]]; then
    printf "%b[ERROR] Invalid wait time '%s'. Must be a non-negative integer.%b\n" \
      "${CLR_ERROR}" "${wait_sec}" "${CLR_RESET}"
    exit 1
  fi
}

#######################################
# Main execution logic.
# Globals:
#   DEFAULT_IP
#   PORT
#   DEFAULT_VOLUME
#   DEFAULT_TTS_LANG
#   DEFAULT_STEP_WAIT
#   CLR_HEADER
#   CLR_SUCCESS
# Arguments:
#   @: Command-line arguments passed to the script.
# Outputs:
#   Writes progress and execution results to stdout.
# Returns:
#   0 on success, non-zero on error.
#######################################
main() {
  local target_ip="${DEFAULT_IP}"
  local volume="${DEFAULT_VOLUME}"
  local tts_lang="${DEFAULT_TTS_LANG}"
  local sound_url=""
  local wait_sec="${DEFAULT_STEP_WAIT}"
  local cancel_audio="false"
  local cancel_all="false"
  local cancel_id=""
  local mode="all"
  local endpoint_base

  while getopts "d:v:l:u:w:acC:h" opt; do
    case "${opt}" in
      d) target_ip="${OPTARG}" ;;
      v) volume="${OPTARG}" ;;
      l) tts_lang="${OPTARG}" ;;
      u) sound_url="${OPTARG}" ;;
      w) wait_sec="${OPTARG}" ;;
      a) cancel_audio="true" ;;
      c) cancel_all="true" ;;
      C) cancel_id="${OPTARG}" ;;
      h|?) usage ;;
    esac
  done
  shift $((OPTIND - 1))

  [[ $# -gt 0 ]] && mode="${1}"
  validate_args "${volume}" "${wait_sec}"

  setup_adb_forwarding "${target_ip}"
  endpoint_base="http://${target_ip}:${PORT}"

  if [[ "${cancel_audio}" == "true" ]]; then
    cancel_audio_only "${endpoint_base}"
    exit $?
  fi

  if [[ "${cancel_all}" == "true" ]]; then
    cancel_all_popups "${endpoint_base}"
    exit $?
  fi

  if [[ -n "${cancel_id}" ]]; then
    cancel_popup_by_id "${endpoint_base}" "${cancel_id}"
    exit $?
  fi

  case "${mode}" in
    status|state)
      show_audio_status "${endpoint_base}"
      ;;
    chime)
      test_chime "${endpoint_base}" "${volume}"
      ;;
    tts)
      test_tts_default "${endpoint_base}"
      ;;
    lang)
      test_tts_language "${endpoint_base}" "${tts_lang}"
      ;;
    chain)
      test_chain "${endpoint_base}" "${volume}" "${tts_lang}"
      ;;
    update)
      test_inplace_update "${endpoint_base}" "${volume}" "${wait_sec}"
      ;;
    multipart)
      test_multipart "${endpoint_base}" "${volume}" "${tts_lang}"
      ;;
    url)
      test_external_url "${endpoint_base}" "${sound_url}" "${volume}"
      ;;
    all)
      show_audio_status "${endpoint_base}"
      test_chime "${endpoint_base}" "${volume}"
      sleep "${wait_sec}"
      printf "\n"
      test_tts_default "${endpoint_base}"
      sleep "${wait_sec}"
      printf "\n"
      test_tts_language "${endpoint_base}" "${tts_lang}"
      sleep "${wait_sec}"
      printf "\n"
      test_chain "${endpoint_base}" "${volume}" "${tts_lang}"
      sleep "${wait_sec}"
      printf "\n"
      test_inplace_update "${endpoint_base}" "${volume}" "${wait_sec}"
      sleep "${wait_sec}"
      printf "\n"
      test_multipart "${endpoint_base}" "${volume}" "${tts_lang}"
      if [[ -n "${sound_url}" ]]; then
        sleep "${wait_sec}"
        printf "\n"
        test_external_url "${endpoint_base}" "${sound_url}" "${volume}"
      fi
      sleep "${wait_sec}"
      printf "\n"
      show_audio_status "${endpoint_base}"
      printf "%b[SUCCESS] Audio & TTS test suite completed!%b\n" "${CLR_SUCCESS}" "${CLR_RESET}"
      ;;
    *)
      printf "%b[ERROR] Unknown mode: %s%b\n" "${CLR_ERROR}" "${mode}" "${CLR_RESET}"
      usage
      ;;
  esac
}

main "$@"
