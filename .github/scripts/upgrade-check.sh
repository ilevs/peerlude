#!/usr/bin/env bash
# Usage: upgrade-check.sh <tag of the last release> <new apk>...
# Each new APK must install over the last release's APK of the same ABI, as the installer demands: a valid
# signature, the same signing certificate and a higher versionCode. A user who updates sees "App not installed"
# otherwise (ilia, 2026-12-06).
set -eu
tag="$1"
shift
bt="$(ls -d "$ANDROID_HOME"/build-tools/* | sort -V | tail -1)"
code() { "$bt/aapt2" dump badging "$1" | sed -n "s/.*versionCode='\([0-9]*\)'.*/\1/p"; }
cert() { "$bt/apksigner" verify --print-certs "$1" | grep -m1 'certificate SHA-256 digest' | awk '{print $NF}'; }
old_version="${tag#v}"
for apk in "$@"; do
  # peerlude-<version>[-<abi>].apk: the same ABI suffix in the last release.
  suffix="$(basename "$apk" | sed -E 's/^peerlude-[0-9.]*[0-9]//')"
  old="$RUNNER_TEMP/peerlude-$old_version$suffix"
  curl -sSfL -o "$old" "https://github.com/$GITHUB_REPOSITORY/releases/download/$tag/peerlude-$old_version$suffix"
  "$bt/apksigner" verify "$apk" || { echo "::error::$apk has a broken signature"; exit 1; }
  [ "$(cert "$apk")" = "$(cert "$old")" ] || { echo "::error::$apk is signed by another key than $tag"; exit 1; }
  new_code="$(code "$apk")"
  old_code="$(code "$old")"
  [ "$new_code" -gt "$old_code" ] || { echo "::error::$apk versionCode $new_code is not above $tag's $old_code"; exit 1; }
  echo "$(basename "$apk"): versionCode $old_code -> $new_code, same certificate, signature valid"
done
