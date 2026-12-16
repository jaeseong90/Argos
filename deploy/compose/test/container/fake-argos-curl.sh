#!/bin/sh
# SPDX-License-Identifier: Apache-2.0
#
# Test double of curl for the one-command installation tests on images without curl (Ubuntu and
# Debian; never shipped). enroll-cases.sh and java-enroll-cases.sh install it as "curl". It answers
# from the control directory of fake-argos-server.py (FAKE_ARGOS, default /tmp/fake-argos) by the
# same rules, without a network, and adds:
#   curl.log      one line per call: its arguments (request bodies are @files, never inline)
#   down          every request fails as a refused connection (exit 7)
#   tls-ca        https: the certificate the server presents is trusted when --cacert names a file
#                 with this content, or without --cacert when the file tls-system exists (as a
#                 system trust store); otherwise exit 60
# Options: those of enroll.sh and of install.sh --download (-f -s -S -L --proto --tlsv1.2
# --connect-timeout --max-time -A --cacert -o -D -w -H --data-binary).

dir=${FAKE_ARGOS:-/tmp/fake-argos}
printf '%s\n' "$*" >>"$dir/curl.log"

out=
hdr=
wfmt=
fail_on_error=
proto=all
cacert=
ua=-
data=
url=
while [ $# -gt 0 ]; do
  case $1 in
    -fsSL | -fsS | -f) fail_on_error=1; shift ;;
    -s | -S | -sS | -L) shift ;;
    --tlsv1.2) shift ;;
    --proto) proto=$2; shift 2 ;;
    --connect-timeout | --max-time | -m) shift 2 ;;
    -A) ua=$2; shift 2 ;;
    --cacert) cacert=$2; shift 2 ;;
    -o) out=$2; shift 2 ;;
    -D) hdr=$2; shift 2 ;;
    -w) wfmt=$2; shift 2 ;;
    -H) shift 2 ;;
    --data-binary) data=$2; shift 2 ;;
    -*) echo "fake curl: unsupported option $1" >&2; exit 2 ;;
    *) url=$1; shift ;;
  esac
done

scheme=${url%%://*}
rest=${url#*://}
path=/${rest#*/}
[ "$rest" != "${rest#*/}" ] || path=/
path=${path%%\?*}

if [ "$proto" != all ]; then
  allowed=
  for p in $(printf '%s' "${proto#=}" | tr ',' ' '); do
    if [ "$p" = "$scheme" ]; then allowed=1; fi
  done
  if [ -z "$allowed" ]; then
    echo "curl: (1) Protocol \"$scheme\" not supported or disabled in libcurl" >&2
    [ -z "$wfmt" ] || printf '000'
    exit 1
  fi
fi
if [ -f "$dir/down" ]; then
  echo "curl: (7) Failed to connect to ${rest%%/*}: Connection refused" >&2
  [ -z "$wfmt" ] || printf '000'
  exit 7
fi
if [ "$scheme" = https ] && [ -f "$dir/tls-ca" ]; then
  trusted=
  if [ -n "$cacert" ]; then
    if [ -r "$cacert" ] && [ "$(cksum <"$cacert")" = "$(cksum <"$dir/tls-ca")" ]; then trusted=1; fi
  elif [ -f "$dir/tls-system" ]; then
    trusted=1
  fi
  if [ -z "$trusted" ]; then
    echo "curl: (60) SSL certificate problem: unable to get local issuer certificate" >&2
    [ -z "$wfmt" ] || printf '000'
    exit 60
  fi
fi

if [ -n "$data" ]; then
  printf 'POST %s ua=%s\n' "$path" "$ua" >>"$dir/requests.log"
else
  printf 'GET %s ua=%s\n' "$path" "$ua" >>"$dir/requests.log"
fi

# respond <status> <body file or ''> [<header line>...]
respond() {
  code=$1
  body=$2
  shift 2
  if [ -n "$hdr" ]; then
    {
      printf 'HTTP/1.0 %s X\r\n' "$code"
      for h in "$@"; do
        printf '%s\r\n' "$h"
      done
      printf '\r\n'
    } >"$hdr"
  fi
  if [ -n "$fail_on_error" ] && [ "$code" -ge 400 ]; then
    echo "curl: (22) The requested URL returned error: $code" >&2
    [ -z "$wfmt" ] || printf '%s' "$code"
    exit 22
  fi
  if [ -n "$out" ]; then
    if [ -n "$body" ]; then cat "$body" >"$out"; else : >"$out"; fi
  elif [ -n "$body" ]; then
    cat "$body"
  fi
  [ -z "$wfmt" ] || printf '%s' "$code"
  exit 0
}
error_body() {
  printf '{"error":{"code":"%s","message":"fake","details":{}}}' "$1" >"$dir/.error-body.$$"
  printf '%s' "$dir/.error-body.$$"
}

if [ -n "$data" ]; then
  if [ "$path" != /api/v1/enroll ]; then
    respond 404 "$(error_body not_found)"
  fi
  case $data in
    @*) tr '\n' ' ' <"${data#@}" | sed 's/ *$//' >>"$dir/enroll-requests.log" ;;
    *) printf '%s' "$data" >>"$dir/enroll-requests.log" ;;
  esac
  echo >>"$dir/enroll-requests.log"
  status=$(cat "$dir/enroll.status" 2>/dev/null || true)
  [ -n "$status" ] || status=200
  respond "$status" "$dir/enroll.json" "Content-Type: application/json" "Cache-Control: no-store"
fi

name=${path##*/}
local_file=$dir/files$path
case "/$path/" in
  */../*) respond 404 "$(error_body not_found)" ;;
esac
if [ ! -f "$local_file" ]; then
  respond 404 "$(error_body not_found)"
fi
busy=$(cat "$dir/busy/$name" 2>/dev/null || true)
case $busy in
  '' | *[!0-9]*) busy=0 ;;
esac
if [ "$busy" -gt 0 ]; then
  echo $((busy - 1)) >"$dir/busy/$name"
  respond 429 "$(error_body rate_limited)" "Retry-After: 1"
fi
if [ -f "$dir/noetag" ]; then
  respond 200 "$local_file"
fi
etag=$(cat "$dir/etag/$name" 2>/dev/null || true)
[ -n "$etag" ] || etag="\"sha256-$(sha256sum "$local_file" | awk '{print $1}')\""
respond 200 "$local_file" "ETag: $etag"
