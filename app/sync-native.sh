#!/usr/bin/env bash
# Copy an arm64 llama.cpp build into the app's jniLibs.
#
#   app/sync-native.sh [BUILD_DIR]
#   app/sync-native.sh --self-test
#
# BUILD_DIR must contain llama-server and every libggml*/libllama*.so the build
# produced. With GGML_BACKEND_DL that includes the per-ISA CPU backends
# (libggml-cpu-android_armv8.0_1.so and friends): llama.cpp dlopens the best one
# for the running CPU at load time, so every variant must ship in the APK.
#
# Defaults to the output of app/build-native.sh: $PHONON_NATIVE_BUILD/bin when
# PHONON_NATIVE_BUILD is set (a build root or a bin directory both work), else
# <repo>/.native-build/bin. The old $HOME/llama.cpp/... default was a stale
# single-ISA build with no CPU variants and is no longer used.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"
DEST="${PHONON_SYNC_DEST:-$HERE/app/src/main/jniLibs/arm64-v8a}"
VERIFY="$HERE/verify-native-libs.sh"
REQUIRED_FILE="$HERE/native-libs.required"

default_build_dir() {
  local override="${PHONON_NATIVE_BUILD:-}"
  if [[ -n "$override" ]]; then
    if [[ -f "$override/llama-server" || "$(basename "$override")" == "bin" ]]; then
      printf '%s\n' "$override"
    else
      printf '%s\n' "$override/bin"
    fi
  else
    printf '%s\n' "$ROOT/.native-build/bin"
  fi
}

sync_build() {
  local build_dir="$1"
  local name

  if [[ ! -d "$build_dir" ]]; then
    echo "error: llama.cpp build directory not found: $build_dir" >&2
    echo "       run ./app/build-native.sh first (or pass BUILD_DIR / set PHONON_NATIVE_BUILD)" >&2
    exit 1
  fi

  # Validate the complete build output BEFORE touching DEST. A failed sync must
  # not delete a previously good jniLibs directory.
  "$VERIFY" --source "$build_dir"

  shopt -s nullglob
  local libs=("$build_dir"/lib*.so)
  if [[ ${#libs[@]} -eq 0 ]]; then
    echo "error: no shared libraries in $build_dir" >&2
    exit 1
  fi

  local cpu_variants=("$build_dir"/libggml-cpu-*.so)
  if [[ ${#cpu_variants[@]} -eq 0 ]]; then
    echo "error: no CPU backend variants in $build_dir (libggml-cpu-*.so);" >&2
    echo "       rebuild with app/build-native.sh (GGML_CPU_ALL_VARIANTS + GGML_BACKEND_DL)" >&2
    exit 1
  fi

  mkdir -p "$DEST"
  # Clear stale libraries so a removed variant cannot be served from a leftover
  # file, but keep the directory itself (the models live elsewhere).
  rm -f "$DEST"/*.so

  # Android only extracts lib*.so. The executable keeps its ELF type; only the
  # file name is changed.
  install -m 0755 "$build_dir/llama-server" "$DEST/libllama-server.so"

  for lib in "${libs[@]}"; do
    name="$(basename "$lib")"
    [[ "$name" == "libllama-server.so" ]] && continue
    install -m 0755 "$lib" "$DEST/"
  done

  # Verify the destination as well, so a short copy cannot go unnoticed.
  "$VERIFY" "$DEST"

  echo "synced ${#libs[@]} shared libraries (${#cpu_variants[@]} CPU variants) + libllama-server.so into $DEST"
  du -sh "$DEST"
  ls -l "$DEST"
}

self_test() {
  local tmp checks=0
  tmp="$(mktemp -d)"
  trap 'rm -rf "$tmp"' RETURN

  local required=()
  mapfile -t required < <(
    sed -e 's/#.*//' -e 's/^[[:space:]]*//' -e 's/[[:space:]]*$//' "$REQUIRED_FILE" |
      sed '/^$/d'
  )

  local fixtures=()
  make_fixture() {
    local dir="$1"
    local name
    mkdir -p "$dir"
    for name in "${required[@]}"; do
      if [[ "$name" == "libllama-server.so" ]]; then
        printf '#!/bin/sh\nexit 0\n' > "$dir/llama-server"
        chmod +x "$dir/llama-server"
      else
        printf 'fixture %s\n' "$name" > "$dir/$name"
      fi
    done
  }

  # Default source selection: PHONON_NATIVE_BUILD is a build root, so it resolves
  # to $PHONON_NATIVE_BUILD/bin, including every CPU variant.
  local root="$tmp/build-root" dest="$tmp/dest1"
  make_fixture "$root/bin"
  fixtures+=("$root")
  PHONON_NATIVE_BUILD="$root" PHONON_SYNC_DEST="$dest" "$0" >"$tmp/out"
  [[ -f "$dest/libllama-server.so" && -x "$dest/libllama-server.so" ]]
  [[ $(find "$dest" -maxdepth 1 -type f -name '*.so' | wc -l) -eq ${#required[@]} ]]
  grep -q 'libggml-cpu-android_armv8.0_1.so' <(ls "$dest")
  checks=$((checks + 1))

  # Explicit BUILD_DIR argument still works.
  local dest_explicit="$tmp/dest-explicit"
  env -u PHONON_NATIVE_BUILD PHONON_SYNC_DEST="$dest_explicit" "$0" "$root/bin" >"$tmp/out"
  [[ -f "$dest_explicit/libllama-server.so" ]]
  checks=$((checks + 1))

  # Missing core library fails before DEST is cleared.
  local root2="$tmp/build-root2" dest2="$tmp/dest2"
  make_fixture "$root2/bin"
  rm "$root2/bin/libllama.so"
  fixtures+=("$root2")
  mkdir -p "$dest2"
  printf 'keep\n' > "$dest2/libkeep.so"
  if PHONON_NATIVE_BUILD="$root2" PHONON_SYNC_DEST="$dest2" "$0" >"$tmp/out" 2>"$tmp/err"; then
    echo "self-test FAIL: build missing libllama.so was accepted" >&2
    exit 1
  fi
  grep -q 'libllama.so' "$tmp/err"
  [[ -f "$dest2/libkeep.so" ]]
  checks=$((checks + 1))

  # Missing CPU variant fails (the old default source did this).
  local root3="$tmp/build-root3" dest3="$tmp/dest3"
  make_fixture "$root3/bin"
  rm "$root3/bin/libggml-cpu-android_armv8.0_1.so"
  fixtures+=("$root3")
  if PHONON_NATIVE_BUILD="$root3" PHONON_SYNC_DEST="$dest3" "$0" >"$tmp/out" 2>"$tmp/err"; then
    echo "self-test FAIL: build missing a CPU variant was accepted" >&2
    exit 1
  fi
  grep -q 'libggml-cpu-android_armv8.0_1.so' "$tmp/err"
  checks=$((checks + 1))

  echo "sync-native self-test passed ($checks checks)"
  rm -rf "${fixtures[@]}" "$tmp"
}

case "${1:-}" in
  --self-test)
    [[ $# -eq 1 ]] || { echo "usage: $0 [BUILD_DIR] | --self-test" >&2; exit 2; }
    self_test
    ;;
  --help|-h)
    echo "usage: $0 [BUILD_DIR] | --self-test"
    ;;
  *)
    if [[ $# -gt 1 ]]; then
      echo "usage: $0 [BUILD_DIR] | --self-test" >&2
      exit 2
    fi
    BUILD_DIR="${1:-$(default_build_dir)}"
    sync_build "$BUILD_DIR"
    ;;
esac
