#!/usr/bin/env bash
# Builds libmoonshine.so from the Moonshine release the app depends on, plus
# the patches in patches/, into app/src/main/jniLibs, where it replaces the
# copy in the moonshine-voice AAR. Run once before building, and again after
# changing the Moonshine version or a patch. Without this the app still works,
# but uses the stock library, which is slower.
#
# Requires git-lfs, unzip, cmake, ninja and the Android NDK ($NDK_VERSION below), found
# through ANDROID_NDK_HOME, ANDROID_HOME or sdk.dir in local.properties.
set -euo pipefail

VERSION=0.0.63
COMMIT=f19812695d9f67a794f8240a2890ac86b07d0c7a
AAR_SHA256=a1472588457d358c6ef5ab720ccc2902bcdb1d6e455199fd57e689e4321ed7fd
NDK_VERSION=28.2.13676358 # what upstream builds this release with

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SRC="$ROOT/build/moonshine"
OUT="$ROOT/app/src/main/jniLibs/arm64-v8a"

if ! grep -qx "moonshineVoice = \"$VERSION\"" "$ROOT/gradle/libs.versions.toml"; then
  echo "error: libs.versions.toml does not use moonshine-voice $VERSION; update the pins here to match" >&2
  exit 1
fi

SDK="${ANDROID_HOME:-$(sed -n 's/^sdk\.dir=//p' "$ROOT/local.properties" 2>/dev/null || true)}"
NDK="${ANDROID_NDK_HOME:-$SDK/ndk/$NDK_VERSION}"
if ! grep -qs "^Pkg.Revision = $NDK_VERSION" "$NDK/source.properties"; then
  echo "error: Android NDK $NDK_VERSION not found at '$NDK'" >&2
  exit 1
fi

# The repository is several GB with its LFS files; fetch only what is compiled.
export GIT_LFS_SKIP_SMUDGE=1
if [[ ! -d "$SRC/.git" ]]; then
  git -c advice.detachedHead=false clone --depth 1 --branch "v$VERSION" \
    --filter=blob:none --sparse https://github.com/moonshine-ai/moonshine.git "$SRC"
fi
if [[ "$(git -C "$SRC" rev-parse HEAD)" != "$COMMIT" ]]; then
  echo "error: $SRC is not at $COMMIT (v$VERSION); delete it and rerun" >&2
  exit 1
fi
git -C "$SRC" sparse-checkout set core android/moonshine-jni
# Undo the patches and library swap of a previous run.
git -C "$SRC" reset -q --hard
git -C "$SRC" clean -fdq core
git -C "$SRC" lfs pull --include 'core/moonshine-tts/src/*'

# Link against the ONNX Runtime that ships in the AAR. The repository's copy is
# the same release with 700 MB of debug info.
AAR="$ROOT/build/moonshine-voice-$VERSION.aar"
if ! sha256sum --check --status <<<"$AAR_SHA256  $AAR" 2>/dev/null; then
  curl -fL --retry 3 -o "$AAR" \
    "https://repo1.maven.org/maven2/ai/moonshine/moonshine-voice/$VERSION/moonshine-voice-$VERSION.aar"
  sha256sum --check <<<"$AAR_SHA256  $AAR"
fi
unzip -qoj "$AAR" jni/arm64-v8a/libonnxruntime.so \
  -d "$SRC/core/third-party/onnxruntime/lib/android/arm64"

for patch in "$ROOT"/patches/moonshine-*.patch; do
  git -C "$SRC" apply "$patch"
done

cmake -G Ninja -S "$SRC/core" -B "$SRC/build-android" \
  -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
  -DCMAKE_BUILD_TYPE=Release \
  -DANDROID_ABI=arm64-v8a \
  -DANDROID_PLATFORM=android-35 \
  -DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON
cmake --build "$SRC/build-android" --target moonshine

mkdir -p "$OUT"
"$NDK"/toolchains/llvm/prebuilt/*/bin/llvm-strip --strip-unneeded \
  "$SRC/build-android/libmoonshine.so" -o "$OUT/libmoonshine.so"
echo "Built $OUT/libmoonshine.so"
