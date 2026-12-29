#!/usr/bin/env bash
# build-native.sh — Compila SOLO el motor nativo (libsrtla_node.so) con el NDK,
# aislado de Gradle. Es la validación autoritativa del cambio en C++: si esto
# enlaza, el parche por-enlace (sendto al destino propio) está bien formado.
#
# Requisitos: tener el NDK instalado y exportar ANDROID_NDK (o ANDROID_NDK_HOME).
#   export ANDROID_NDK=$HOME/Library/Android/sdk/ndk/26.3.11579264
#
# Uso:  ./tools/build-native.sh [ABI]   (ABI por defecto: arm64-v8a)
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SRC="$ROOT/app/src/main/cpp"
ABI="${1:-arm64-v8a}"
API="${ANDROID_API:-26}"
OUT="$ROOT/.native-build/$ABI"

NDK="${ANDROID_NDK:-${ANDROID_NDK_HOME:-}}"
if [ -z "$NDK" ] || [ ! -d "$NDK" ]; then
  echo "✗ Define ANDROID_NDK apuntando a tu NDK instalado."
  echo "  p.ej: export ANDROID_NDK=\$HOME/Library/Android/sdk/ndk/26.3.11579264"
  exit 2
fi

TOOLCHAIN="$NDK/build/cmake/android.toolchain.cmake"
[ -f "$TOOLCHAIN" ] || { echo "✗ No encuentro el toolchain CMake del NDK: $TOOLCHAIN"; exit 2; }

echo "==> Configurando ($ABI, android-$API)"
cmake -S "$SRC" -B "$OUT" \
  -DCMAKE_TOOLCHAIN_FILE="$TOOLCHAIN" \
  -DANDROID_ABI="$ABI" \
  -DANDROID_PLATFORM="android-$API" \
  -DCMAKE_BUILD_TYPE=Debug

echo "==> Compilando"
cmake --build "$OUT" -- -j"$(getconf _NPROCESSORS_ONLN 2>/dev/null || echo 4)"

SO="$OUT/libsrtla_node.so"
[ -f "$SO" ] || { echo "✗ No se generó $SO"; exit 1; }
echo "✓ Compilado: $SO"

# Confirma que los símbolos JNI realmente quedaron exportados en el .so.
NM="$(find "$NDK/toolchains/llvm/prebuilt" -name 'llvm-nm' 2>/dev/null | head -n1)"
if [ -n "$NM" ]; then
  echo "==> Símbolos JNI exportados en el .so:"
  "$NM" -D --defined-only "$SO" | grep -o 'Java_com_bluestudio_bluenode_SrtlaNative_[A-Za-z0-9_]*' | sort -u | sed 's/^/  /'
fi
echo "✓ Build nativo OK — el cambio por-enlace no rompe la compilación."
