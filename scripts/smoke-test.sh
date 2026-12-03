#!/usr/bin/env bash
set -euo pipefail

base="${BASE_URL:-http://127.0.0.1:8080}"
base="${base%/}"
api=/api/v1
: "${SMOKE_USERNAME:?Set SMOKE_USERNAME to a test account}"
: "${SMOKE_PASSWORD:?Set SMOKE_PASSWORD to the test account password}"
export SMOKE_USERNAME SMOKE_PASSWORD
for tool in curl jq; do command -v "$tool" >/dev/null || { printf 'Missing command %s\n' "$tool" >&2; exit 1; }; done

umask 077
work="$(mktemp -d)"
body="$work/body"
auth="$work/auth"
cleanup() {
  if [[ -s "$auth" ]]; then
    curl --silent --max-time 5 -o /dev/null -H "@$auth" -X POST "$base$api/auth/logout" || true
  fi
  for file in "$work"/*; do
    if [[ -f "$file" ]]; then unlink "$file"; fi
  done
  rmdir "$work"
}
trap cleanup EXIT

fail() { printf 'FAIL %s\n' "$*" >&2; exit 1; }

request() {
  local expected="$1" method="$2" path="$3" status
  shift 3
  status="$(curl --silent --show-error --connect-timeout 3 --max-time 10 \
    -o "$body" -w '%{http_code}' -X "$method" "$@" "$base$path")" || fail "$method ${path%%\?*} transport"
  [[ "$status" == "$expected" ]] || fail "$method ${path%%\?*} expected $expected, got $status"
}

json_request() {
  local status="$1" path="$2" payload="$3"
  request "$status" POST "$path" -H 'Content-Type: application/json' --data-binary "@$payload"
}

protected_get() { request 200 GET "$1" -H "@$auth"; }

request 200 GET /health/live
jq -e '.status == "UP"' "$body" >/dev/null || fail 'Liveness status'
request 200 GET /health/ready
jq -e '.status == "UP"' "$body" >/dev/null || fail 'Readiness status'
request 401 GET "$api/auth/me"
request 200 GET "$api/configs/public"
jq -e 'type == "array" and any(.[]; .configKey == "site.name")' "$body" >/dev/null || fail 'Public configuration'
printf 'PASS probes, unauthorized request and public config\n'

request 200 GET "$api/auth/captcha"
if jq -e '.enabled == true' "$body" >/dev/null; then
  if [[ -n "${SMOKE_CAPTCHA_ID:-}" && -n "${SMOKE_CAPTCHA_CODE:-}" ]]; then
    captcha_id="$SMOKE_CAPTCHA_ID"
    captcha_code="$SMOKE_CAPTCHA_CODE"
  elif [[ -t 0 ]]; then
    captcha_id="$(jq -er '.captchaId' "$body")"
    jq -er '.imageDataUrl | split(",")[1]' "$body" | base64 -d > "$work/captcha.png"
    printf 'Open %s and enter the current CAPTCHA: ' "$work/captcha.png" >&2
    IFS= read -r captcha_code
  else
    fail 'CAPTCHA enabled. Provide SMOKE_CAPTCHA_ID and SMOKE_CAPTCHA_CODE from a fresh challenge, or use a TTY.'
  fi
  jq -n --arg id "$captcha_id" --arg code "$captcha_code" \
    '{username: env.SMOKE_USERNAME, password: env.SMOKE_PASSWORD, captchaId: $id, captchaCode: $code}' > "$work/login"
else
  jq -n '{username: env.SMOKE_USERNAME, password: env.SMOKE_PASSWORD}' > "$work/login"
fi

json_request 201 "$api/auth/login" "$work/login"
jq -er '"Authorization: Bearer " + (.accessToken | strings | select(length > 0))' "$body" > "$auth"
jq -e '{refreshToken: (.refreshToken | strings | select(length > 0))}' "$body" > "$work/refresh-old"
session="$(jq -er '.sessionId | strings | select(length > 0)' "$body")"
json_request 201 "$api/auth/refresh" "$work/refresh-old"
jq -er '"Authorization: Bearer " + (.accessToken | strings | select(length > 0))' "$body" > "$auth"
jq -e '{refreshToken: (.refreshToken | strings | select(length > 0))}' "$body" > "$work/refresh-new"
jq -e --arg session "$session" '.sessionId == $session' "$body" >/dev/null || fail 'Refresh changed session'
if cmp -s "$work/refresh-old" "$work/refresh-new"; then fail 'Refresh token did not rotate'; fi
json_request 401 "$api/auth/refresh" "$work/refresh-old"

for path in auth/me profile/audit-logs menus/nav dashboard/summary users depts/tree roles/options dicts audit-logs monitor/sessions monitor/events configs; do
  protected_get "$api/$path"
  jq -e 'type == "object" or type == "array"' "$body" >/dev/null || fail "$path JSON response"
done
printf 'PASS login, refresh rotation and core reads\n'

request 201 POST "$api/monitor/events/ticket" -H "@$auth"
ticket="$(jq -er '.ticket | strings | select(test("^[A-Za-z0-9_-]{32,256}$"))' "$body")"
stream="$api/monitor/events/stream?ticket=$ticket"
stream_result=0
curl --silent --no-buffer --connect-timeout 3 --max-time 5 -H 'Accept: text/event-stream' \
  -D "$work/stream-headers" -o "$work/stream-body" "$base$stream" || stream_result=$?
[[ "$stream_result" == 0 || "$stream_result" == 28 ]] || fail 'SSE transport'
grep -Eq '^HTTP/[^ ]+ 200([[:space:]]|$)' "$work/stream-headers" || fail 'SSE status'
grep -Eiq '^content-type:[[:space:]]*text/event-stream([;[:space:]]|$)' "$work/stream-headers" || fail 'SSE content type'
{ IFS= read -r first && IFS= read -r separator && [[ "$first" == ': connected' && -z "$separator" ]]; } \
  < "$work/stream-body" || fail 'SSE opening frame'
grep -qx ': heartbeat' "$work/stream-body" || fail 'SSE heartbeat was not delivered'
request 401 GET "$stream"
printf 'PASS SSE first frame, heartbeat and one-time ticket\n'

request 201 POST "$api/auth/logout" -H "@$auth"
jq -e '.revoked == true' "$body" >/dev/null || fail 'Logout did not revoke session'
request 401 GET "$api/auth/me" -H "@$auth"
json_request 401 "$api/auth/refresh" "$work/refresh-new"
: > "$auth"
printf 'PASS logout invalidated access and refresh tokens\n'
