#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
APK="$ROOT/app/build/outputs/apk/release/app-release-unsigned.apk"
OUT="$ROOT/app/build/outputs/apk/release/ChromeFetch-arm64-v8a-unsigned.apk"

if [[ ! -f "$APK" ]]; then
  echo "error: release APK not found at $APK" >&2
  exit 1
fi

find_apkanalyzer() {
  if command -v apkanalyzer >/dev/null 2>&1; then
    command -v apkanalyzer
    return 0
  fi
  local sdk
  for sdk in "${ANDROID_HOME:-}" "${ANDROID_SDK_ROOT:-}"; do
    if [[ -n "$sdk" && -x "$sdk/cmdline-tools/latest/bin/apkanalyzer" ]]; then
      echo "$sdk/cmdline-tools/latest/bin/apkanalyzer"
      return 0
    fi
  done
  return 1
}

APKANALYZER="$(find_apkanalyzer || true)"
if [[ -z "$APKANALYZER" ]]; then
  echo "error: apkanalyzer not found" >&2
  exit 1
fi

JAVA_INIT="$(unzip -p "$APK" META-INF/xposed/java_init.list 2>/dev/null || true)"
if ! printf '%s\n' "$JAVA_INIT" | grep -qx 'com.zakir.chromefetch.MainHook'; then
  echo "error: META-INF/xposed/java_init.list missing MainHook" >&2
  exit 1
fi

MODULE_PROP="$(unzip -p "$APK" META-INF/xposed/module.prop 2>/dev/null || true)"
if ! printf '%s\n' "$MODULE_PROP" | grep -qx 'targetApiVersion=102'; then
  echo "error: module.prop does not target API 102" >&2
  exit 1
fi

"$APKANALYZER" dex code \
  --class com.zakir.chromefetch.MainHook \
  --method '<init>()V' \
  "$APK" >/dev/null

APP_ID="$("$APKANALYZER" manifest application-id "$APK")"
if [[ "$APP_ID" != "com.zakir.chromefetch" ]]; then
  echo "error: unexpected application id: $APP_ID" >&2
  exit 1
fi

cp "$APK" "$OUT"
echo "Verified $OUT"
