#!/usr/bin/env bash
#
# Fetches the vendored sherpa-onnx native libraries and ONNX Runtime Java bridge used by
# on-device STT (issue #104) and Smart Turn v3 (issue #170).
#
# These .so/.jar are reproducible build artifacts from the pinned sherpa-onnx GitHub release, so
# they are NOT committed to git (see .gitignore). Run this once after cloning (and whenever VERSION
# below changes) to populate:
#
#   app/libs/sherpa-onnx-<VERSION>.jar          – the Kotlin/JNI API
#   app/libs/onnxruntime-android-<VERSION>.jar   – the generic ONNX Runtime Java API
#   app/src/main/jniLibs/arm64-v8a/*.so         – the native runtime + JNI bridges
#
# Usage:  tools/fetch-sherpa-onnx.sh [--force]
#
# ORT_VERSION ideally matches the exact ONNX Runtime that sherpa-onnx ships, patch level included: the
# runtime versions its symbols (e.g. OrtGetApiBase@@VERS_1.24.3), and a bridge built for another release
# fails to load, which Smart Turn handles by logging in SmartTurnModel and falling back to silence VAD.
# This fork intentionally pins sherpa-onnx 1.13.8 (which ships ORT 1.28.2, for which Maven publishes no
# Android bridge) alongside onnxruntime-android 1.24.3 for NeMo/Qwen3/Moonshine/Cohere/Canary fixes.
# The check at the end warns on that known fork pair and refuses any other runtime/bridge mismatch.
#
set -euo pipefail

VERSION="1.13.8"
ORT_VERSION="1.24.3"
# sha256 of sherpa-onnx-<VERSION>.aar from the GitHub release (verified 2026-10-19).
AAR_SHA256="633c24321e06b1fe79feafa03ea16cbc0f8a286641e2da3559bac91bdb13bd96"
URL="https://github.com/k2-fsa/sherpa-onnx/releases/download/v${VERSION}/sherpa-onnx-${VERSION}.aar"
ORT_AAR_SHA256="67397e4a970e75617f765d2015ceaf911917e1d822276cfb5792744e8085cbce"
ORT_URL="https://repo1.maven.org/maven2/com/microsoft/onnxruntime/onnxruntime-android/${ORT_VERSION}/onnxruntime-android-${ORT_VERSION}.aar"

# Native libs the Kotlin/JNI path actually needs. c-api/cxx-api are for native C/C++ consumers and
# are intentionally omitted (saves ~4.6 MB; verified working without them in the Phase 0 spike).
SO_FILES=("libonnxruntime.so" "libsherpa-onnx-jni.so")
# ABIs we ship: arm64 (modern phones), armeabi-v7a (older 32-bit devices) and x86_64.
#
# x86_64 is not for phones — there are effectively none — but for emulators, which is where a Play
# purchase can be rehearsed on a throwaway account without touching a real device. It costs users
# nothing: Play splits the bundle per architecture, so nobody downloads a library their CPU cannot
# run. 32-bit x86 is deliberately left out; Play has required 64-bit for years and the emulator
# images that need it are long obsolete.
ABIS=("arm64-v8a" "armeabi-v7a" "x86_64")

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
JAR_DST="$REPO_ROOT/app/libs/sherpa-onnx-${VERSION}.jar"
ORT_JAR_DST="$REPO_ROOT/app/libs/onnxruntime-android-${ORT_VERSION}.jar"
JNI_ROOT="$REPO_ROOT/app/src/main/jniLibs"
if python3 -c 'import sys' >/dev/null 2>&1; then
  PYTHON_BIN="python3"
elif python -c 'import sys' >/dev/null 2>&1; then
  PYTHON_BIN="python"
else
  echo "Python 3 is required to extract the AAR files." >&2
  exit 1
fi

verify_ort_bridge() {
  local target_jni_root="$1"
  echo "· Checking that the runtime and the bridge are the same ONNX Runtime release …"
  "$PYTHON_BIN" - "$target_jni_root" "$VERSION" "$ORT_VERSION" "${ABIS[@]}" <<'PY'
import re, sys
jni_root, sherpa_ver, ort_ver, *abis = sys.argv[1:]
def versions(path):
    return set(re.findall(rb"VERS_\d+\.\d+\.\d+", open(path, "rb").read()))
# Known fork-pinned mismatch: sherpa-onnx 1.13.8 bundles ORT 1.28.2 (no Maven Android bridge published),
# paired intentionally with onnxruntime-android 1.24.3; SmartTurnModel logs and falls back to silence VAD.
known_fork_pair = (sherpa_ver == "1.13.8" and ort_ver == "1.24.3")
bad = []
warned = []
for abi in abis:
    runtime = versions(f"{jni_root}/{abi}/libonnxruntime.so")
    bridge = versions(f"{jni_root}/{abi}/libonnxruntime4j_jni.so")
    if not bridge or not bridge <= runtime:
        detail = f"{abi}: runtime {sorted(v.decode() for v in runtime)}, bridge needs {sorted(v.decode() for v in bridge)}"
        if known_fork_pair and runtime == {b"VERS_1.28.2"} and bridge == {b"VERS_1.24.3"}:
            warned.append(detail)
        else:
            bad.append(detail)
if bad:
    print("✗ The ONNX Runtime bridge would not load against sherpa-onnx's runtime, and Smart Turn would quietly")
    print("  switch itself off. Set ORT_VERSION to the release sherpa-onnx ships:")
    print("\n".join("    " + b for b in bad))
    sys.exit(1)
if warned:
    print("⚠ Known fork ORT/JNI version mismatch (sherpa-onnx 1.13.8 ships ORT 1.28.2; no Maven Android bridge):")
    print("\n".join("    " + w for w in warned))
    print("  SmartTurnModel will log this and fall back to silence-based auto-split.")
else:
    print("  same release on every ABI")
PY
}

FORCE="${1:-}"
if [[ "$FORCE" != "--force" ]]; then
  have_all=true
  [[ -f "$JAR_DST" ]] || have_all=false
  [[ -f "$ORT_JAR_DST" ]] || have_all=false
  for abi in "${ABIS[@]}"; do
    for so in "${SO_FILES[@]}"; do [[ -f "$JNI_ROOT/$abi/$so" ]] || have_all=false; done
    [[ -f "$JNI_ROOT/$abi/libonnxruntime4j_jni.so" ]] || have_all=false
  done
  if $have_all; then
    verify_ort_bridge "$JNI_ROOT"
    echo "✓ sherpa-onnx $VERSION already present (use --force to re-fetch)."
    exit 0
  fi
fi

TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

echo "↓ Downloading sherpa-onnx $VERSION AAR …"
curl -fSL --retry 3 -o "$TMP/sherpa.aar" "$URL"

echo "· Verifying checksum …"
echo "$AAR_SHA256  $TMP/sherpa.aar" | sha256sum -c -

echo "↓ Downloading ONNX Runtime Android $ORT_VERSION AAR …"
curl -fSL --retry 3 -o "$TMP/onnxruntime.aar" "$ORT_URL"
echo "$ORT_AAR_SHA256  $TMP/onnxruntime.aar" | sha256sum -c -

STAGING_LIBS="$TMP/staging/libs"
STAGING_JNI="$TMP/staging/jniLibs"
mkdir -p "$STAGING_LIBS"
for abi in "${ABIS[@]}"; do mkdir -p "$STAGING_JNI/$abi"; done

echo "· Extracting jar + native libs (${ABIS[*]}) …"
"$PYTHON_BIN" - "$TMP/sherpa.aar" "$STAGING_LIBS/$(basename "$JAR_DST")" "$STAGING_JNI" "${#ABIS[@]}" "${ABIS[@]}" "${SO_FILES[@]}" <<'PY'
import sys, zipfile, shutil
aar, jar_dst, jni_root, n_abis = sys.argv[1:5]
n_abis = int(n_abis)
abis = sys.argv[5:5 + n_abis]
sos = sys.argv[5 + n_abis:]
z = zipfile.ZipFile(aar)
with z.open("classes.jar") as f, open(jar_dst, "wb") as o:
    shutil.copyfileobj(f, o)
for abi in abis:
    for so in sos:
        with z.open(f"jni/{abi}/{so}") as f, open(f"{jni_root}/{abi}/{so}", "wb") as o:
            shutil.copyfileobj(f, o)
print("  extracted: classes.jar +", ", ".join(f"{a}/{s}" for a in abis for s in sos))
PY

echo "· Extracting ONNX Runtime Java API + JNI bridge (${ABIS[*]}) …"
"$PYTHON_BIN" - "$TMP/onnxruntime.aar" "$STAGING_LIBS/$(basename "$ORT_JAR_DST")" "$STAGING_JNI" "${ABIS[@]}" <<'PY'
import sys, zipfile, shutil
aar, jar_dst, jni_root, *abis = sys.argv[1:]
z = zipfile.ZipFile(aar)
with z.open("classes.jar") as f, open(jar_dst, "wb") as o:
    shutil.copyfileobj(f, o)
for abi in abis:
    so = "libonnxruntime4j_jni.so"
    with z.open(f"jni/{abi}/{so}") as f, open(f"{jni_root}/{abi}/{so}", "wb") as o:
        shutil.copyfileobj(f, o)
print("  extracted: classes.jar +", ", ".join(f"{a}/libonnxruntime4j_jni.so" for a in abis))
PY

verify_ort_bridge "$STAGING_JNI"

mkdir -p "$REPO_ROOT/app/libs"
cp -f "$STAGING_LIBS/$(basename "$JAR_DST")" "$JAR_DST"
cp -f "$STAGING_LIBS/$(basename "$ORT_JAR_DST")" "$ORT_JAR_DST"
for abi in "${ABIS[@]}"; do
  mkdir -p "$JNI_ROOT/$abi"
  for so in "${SO_FILES[@]}"; do cp -f "$STAGING_JNI/$abi/$so" "$JNI_ROOT/$abi/$so"; done
  cp -f "$STAGING_JNI/$abi/libonnxruntime4j_jni.so" "$JNI_ROOT/$abi/libonnxruntime4j_jni.so"
done

echo "✓ sherpa-onnx $VERSION ready:"
echo "    $JAR_DST"
echo "    $ORT_JAR_DST"
for abi in "${ABIS[@]}"; do
  for so in "${SO_FILES[@]}"; do echo "    $JNI_ROOT/$abi/$so"; done
  echo "    $JNI_ROOT/$abi/libonnxruntime4j_jni.so"
done
