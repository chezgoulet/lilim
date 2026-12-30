#!/usr/bin/env bash
# Verify that a llama.cpp build output, jniLibs directory, or built APK carries
# the complete native library set required by Lilim AI.
#
#   app/verify-native-libs.sh --source BUILD_BIN_DIR
#   app/verify-native-libs.sh LIB_DIR
#   app/verify-native-libs.sh --apk APK
#   app/verify-native-libs.sh --self-test
#
# Required names live in app/native-libs.required so the build, sync script,
# APK guard and documentation stay in lockstep.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
REQUIRED_FILE="$HERE/native-libs.required"

if [[ ! -f "$REQUIRED_FILE" ]]; then
  echo "error: required native library manifest not found: $REQUIRED_FILE" >&2
  exit 1
fi

mapfile -t REQUIRED < <(
  sed -e 's/#.*//' -e 's/^[[:space:]]*//' -e 's/[[:space:]]*$//' "$REQUIRED_FILE" |
    sed '/^$/d'
)

if [[ ${#REQUIRED[@]} -eq 0 ]]; then
  echo "error: $REQUIRED_FILE lists no required libraries" >&2
  exit 1
fi

usage() {
  cat <<'EOF'
Usage:
  app/verify-native-libs.sh --source BUILD_BIN_DIR   check llama.cpp build outputs
  app/verify-native-libs.sh LIB_DIR                  check jniLibs/arm64-v8a
  app/verify-native-libs.sh --apk APK                check lib/arm64-v8a in an APK
  app/verify-native-libs.sh --self-test              exercise pass/fail cases
EOF
}

missing=()
verify_dir() {
  local dir="$1"
  local mode="$2"
  local name path
  missing=()
  if [[ ! -d "$dir" ]]; then
    echo "error: native library directory not found: $dir" >&2
    echo "$REQUIRED_FILE lists ${#REQUIRED[@]} required libraries" >&2
    return 1
  fi
  for name in "${REQUIRED[@]}"; do
    if [[ "$mode" == "source" && "$name" == "libllama-server.so" ]]; then
      # The llama.cpp build names the executable llama-server; sync-native.sh
      # renames it to libllama-server.so for Android.
      if [[ ! -f "$dir/llama-server" && ! -f "$dir/libllama-server.so" ]]; then
        missing+=("$name (llama-server)")
      fi
      continue
    fi
    if [[ ! -f "$dir/$name" ]]; then
      missing+=("$name")
    fi
  done
  if [[ ${#missing[@]} -gt 0 ]]; then
    echo "error: $dir is missing required llama.cpp native libraries:" >&2
    printf '  - %s\n' "${missing[@]}" >&2
    if [[ "$mode" == "source" ]]; then
      echo "hint: run ./app/build-native.sh (or ./app/sync-native.sh /path/to/build/bin)" >&2
    else
      echo "hint: run ./app/sync-native.sh into a complete build before packaging" >&2
    fi
    return 1
  fi
  echo "ok: $dir contains all ${#REQUIRED[@]} required native libraries"
}

verify_apk() {
  local apk="$1"
  local entries name entry
  missing=()
  if [[ ! -f "$apk" ]]; then
    echo "error: APK not found: $apk" >&2
    return 1
  fi
  if ! entries="$(unzip -Z1 "$apk" 2>/dev/null)"; then
    echo "error: not a readable APK/zip archive: $apk" >&2
    return 1
  fi
  for name in "${REQUIRED[@]}"; do
    entry="lib/arm64-v8a/$name"
    if ! grep -Fxq "$entry" <<<"$entries"; then
      missing+=("$entry")
    fi
  done
  if [[ ${#missing[@]} -gt 0 ]]; then
    echo "error: $apk is missing required native libraries:" >&2
    printf '  - %s\n' "${missing[@]}" >&2
    echo "hint: build with ./app/build-native.sh before ./app/gradlew -p app :app:assembleRelease" >&2
    return 1
  fi
  echo "ok: $apk contains all ${#REQUIRED[@]} required native libraries under lib/arm64-v8a"
}

self_test() {
  local tmp checks=0
  tmp="$(mktemp -d)"
  trap 'rm -rf "$tmp"' RETURN

  local src="$tmp/build-bin"
  mkdir -p "$src"
  local name
  for name in "${REQUIRED[@]}"; do
    if [[ "$name" == "libllama-server.so" ]]; then
      printf '#!/bin/sh\nexit 0\n' > "$src/llama-server"
      chmod +x "$src/llama-server"
    else
      printf 'fixture %s\n' "$name" > "$src/$name"
    fi
  done

  "$0" --source "$src" >/dev/null
  checks=$((checks + 1))

  local dest="$tmp/jniLibs/arm64-v8a"
  mkdir -p "$dest"
  install -m 0755 "$src/llama-server" "$dest/libllama-server.so"
  for name in "${REQUIRED[@]}"; do
    [[ "$name" == "libllama-server.so" ]] && continue
    install -m 0755 "$src/$name" "$dest/$name"
  done
  "$0" "$dest" >/dev/null
  checks=$((checks + 1))

  # Optional library is allowed alongside the required set.
  printf 'optional\n' > "$dest/libggml-opencl.so"
  "$0" "$dest" >/dev/null
  checks=$((checks + 1))

  # Missing core library is rejected with its name.
  rm "$dest/libllama.so"
  if "$0" "$dest" >"$tmp/out" 2>"$tmp/err"; then
    echo "self-test FAIL: missing libllama.so was accepted" >&2
    exit 1
  fi
  grep -q 'libllama.so' "$tmp/err"
  checks=$((checks + 1))
  install -m 0755 "$src/libllama.so" "$dest/libllama.so"

  # Missing CPU variant is rejected (the regression that shipped a broken APK).
  rm "$dest/libggml-cpu-android_armv8.0_1.so"
  if "$0" "$dest" >"$tmp/out" 2>"$tmp/err"; then
    echo "self-test FAIL: missing CPU variant was accepted" >&2
    exit 1
  fi
  grep -q 'libggml-cpu-android_armv8.0_1.so' "$tmp/err"
  checks=$((checks + 1))
  install -m 0755 "$src/libggml-cpu-android_armv8.0_1.so" "$dest/libggml-cpu-android_armv8.0_1.so"

  # Missing libllama-server.so in a source build.
  rm "$src/llama-server"
  if "$0" --source "$src" >"$tmp/out" 2>"$tmp/err"; then
    echo "self-test FAIL: missing llama-server was accepted" >&2
    exit 1
  fi
  grep -q 'libllama-server.so' "$tmp/err"
  checks=$((checks + 1))
  printf '#!/bin/sh\nexit 0\n' > "$src/llama-server"
  chmod +x "$src/llama-server"

  # APK fixture with the complete set passes.
  local apkdir="$tmp/apkdir" apk="$tmp/good.apk"
  mkdir -p "$apkdir/lib/arm64-v8a"
  for name in "${REQUIRED[@]}"; do
    printf 'so\n' > "$apkdir/lib/arm64-v8a/$name"
  done
  (cd "$apkdir" && zip -qr "$apk" .)
  "$0" --apk "$apk" >/dev/null
  checks=$((checks + 1))

  # APK with only two libs (the release-0.3.0 failure) is rejected.
  rm "$apkdir/lib/arm64-v8a/libllama-server.so"
  for name in "${REQUIRED[@]}"; do
    [[ "$name" == "libllama-server.so" ]] && continue
    if [[ "$name" != "libggml-base.so" ]]; then
      rm -f "$apkdir/lib/arm64-v8a/$name"
    fi
  done
  local bad="$tmp/bad.apk"
  (cd "$apkdir" && zip -qr "$bad" .)
  if "$0" --apk "$bad" >"$tmp/out" 2>"$tmp/err"; then
    echo "self-test FAIL: APK missing llama libraries was accepted" >&2
    exit 1
  fi
  grep -q 'lib/arm64-v8a/libllama-server.so' "$tmp/err"
  checks=$((checks + 1))

  echo "verify-native-libs self-test passed ($checks checks)"
}

case "${1:-}" in
  --source)
    [[ $# -eq 2 ]] || { usage >&2; exit 2; }
    verify_dir "$2" source
    ;;
  --apk)
    [[ $# -eq 2 ]] || { usage >&2; exit 2; }
    verify_apk "$2"
    ;;
  --self-test)
    [[ $# -eq 1 ]] || { usage >&2; exit 2; }
    self_test
    ;;
  --help|-h)
    usage
    ;;
  "")
    usage >&2
    exit 2
    ;;
  *)
    [[ $# -eq 1 ]] || { usage >&2; exit 2; }
    verify_dir "$1" dest
    ;;
esac
