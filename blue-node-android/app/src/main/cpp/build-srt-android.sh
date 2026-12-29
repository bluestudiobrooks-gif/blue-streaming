#!/usr/bin/env bash
#
# build-srt-android.sh — Compilación autoritativa de libsrt para Blue Node.
#
# Cruza-compila Haivision/SRT (con cifrado AES vía mbedTLS, enlazado ESTÁTICO para
# que libsrt.so sea autocontenido) contra el Android NDK y deja los prebuilts
# EXACTAMENTE donde los espera nuestro CMakeLists.txt y el empaquetado de AGP:
#
#   • headers  →  app/src/main/cpp/srt/include/srt/*.h
#   • librería →  app/src/main/jniLibs/<ABI>/libsrt.so   (AGP la mete en el APK)
#
# Cero fricción: solo necesitas el NDK (variable ANDROID_NDK_HOME o ANDROID_NDK_ROOT,
# o pásalo como --ndk <ruta>) y herramientas estándar (git, cmake, make/ninja).
#
# Uso:
#   ./build-srt-android.sh                       # arm64-v8a (por defecto)
#   ./build-srt-android.sh --abi arm64-v8a,armeabi-v7a
#   ANDROID_NDK_HOME=/opt/ndk ./build-srt-android.sh
#
set -euo pipefail

# ── Versiones FIJADAS (reproducibilidad: nada de "latest" caprichoso) ─────────
SRT_VERSION="${SRT_VERSION:-v1.5.3}"          # release estable de Haivision/srt
MBEDTLS_VERSION="${MBEDTLS_VERSION:-v2.28.8}" # LTS 2.28: API que SRT 1.5.x consume sin parches
ANDROID_API="${ANDROID_API:-24}"              # ≤ minSdk(26); las .so corren en 26+

# ── ABIs objetivo (solo teléfono real; el bonding no corre en x86) ────────────
ABIS_DEFAULT="arm64-v8a"

# ── Resolución de rutas (todo relativo a ESTE script) ─────────────────────────
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"     # app/src/main/cpp
MAIN_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"                      # app/src/main
SRT_HEADERS_DST="${SCRIPT_DIR}/srt/include"                     # ← CMake include dir
JNILIBS_DST="${MAIN_DIR}/jniLibs"                               # ← AGP packaging dir
WORK_DIR="${SCRIPT_DIR}/.srt-build"                             # scratch (git + objetos)

ABIS="${ABIS_DEFAULT}"

# ── Parseo de argumentos ──────────────────────────────────────────────────────
NDK_ARG=""
while [[ $# -gt 0 ]]; do
    case "$1" in
        --abi)  ABIS="${2//,/ }"; shift 2 ;;
        --ndk)  NDK_ARG="$2"; shift 2 ;;
        --clean) rm -rf "${WORK_DIR}"; echo "scratch limpiado."; exit 0 ;;
        -h|--help)
            grep '^#' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
        *) echo "Argumento desconocido: $1" >&2; exit 1 ;;
    esac
done

# ── Localización del NDK ──────────────────────────────────────────────────────
NDK="${NDK_ARG:-${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}}"
if [[ -z "${NDK}" || ! -d "${NDK}" ]]; then
    echo "ERROR: NDK no encontrado. Exporta ANDROID_NDK_HOME o usa --ndk <ruta>." >&2
    exit 1
fi
TOOLCHAIN_FILE="${NDK}/build/cmake/android.toolchain.cmake"
if [[ ! -f "${TOOLCHAIN_FILE}" ]]; then
    echo "ERROR: toolchain del NDK ausente: ${TOOLCHAIN_FILE}" >&2
    exit 1
fi

# ── Generador: Ninja si está, si no Unix Makefiles ────────────────────────────
if command -v ninja >/dev/null 2>&1; then
    GEN=(-G Ninja)
    BUILD_TOOL_MSG="ninja"
else
    GEN=(-G "Unix Makefiles")
    BUILD_TOOL_MSG="make"
fi
JOBS="$(getconf _NPROCESSORS_ONLN 2>/dev/null || sysctl -n hw.ncpu 2>/dev/null || echo 4)"

echo "═══════════════════════════════════════════════════════════════════════"
echo " Blue Node · build de libsrt para Android"
echo "   NDK         : ${NDK}"
echo "   SRT         : ${SRT_VERSION}"
echo "   mbedTLS     : ${MBEDTLS_VERSION} (cifrado AES, estático)"
echo "   API level   : ${ANDROID_API}"
echo "   ABIs        : ${ABIS}"
echo "   generador   : ${BUILD_TOOL_MSG} (-j${JOBS})"
echo "═══════════════════════════════════════════════════════════════════════"

mkdir -p "${WORK_DIR}" "${SRT_HEADERS_DST}" "${JNILIBS_DST}"

# ── Clonado superficial (idempotente) ─────────────────────────────────────────
clone_pinned() {
    local url="$1" tag="$2" dst="$3"
    if [[ -d "${dst}/.git" ]]; then
        echo "→ ${dst} ya clonado; fetch del tag ${tag}"
        git -C "${dst}" fetch --depth 1 origin "refs/tags/${tag}:refs/tags/${tag}" 2>/dev/null || true
        git -C "${dst}" checkout -q "${tag}"
    else
        echo "→ clonando ${url} @ ${tag}"
        git clone --depth 1 --branch "${tag}" "${url}" "${dst}"
    fi
}

MBEDTLS_SRC="${WORK_DIR}/mbedtls"
SRT_SRC="${WORK_DIR}/srt"
clone_pinned "https://github.com/Mbed-TLS/mbedtls.git" "${MBEDTLS_VERSION}" "${MBEDTLS_SRC}"
clone_pinned "https://github.com/Haivision/srt.git"     "${SRT_VERSION}"     "${SRT_SRC}"

# ── Build por ABI ─────────────────────────────────────────────────────────────
build_abi() {
    local ABI="$1"
    echo
    echo "──────────────────────────────────────────────────────────────────────"
    echo " Compilando para ${ABI}"
    echo "──────────────────────────────────────────────────────────────────────"

    local PREFIX="${WORK_DIR}/install/${ABI}"      # raíz de instalación intermedia
    rm -rf "${PREFIX}"
    mkdir -p "${PREFIX}"

    local COMMON_ARGS=(
        "${GEN[@]}"
        -DCMAKE_TOOLCHAIN_FILE="${TOOLCHAIN_FILE}"
        -DANDROID_ABI="${ABI}"
        -DANDROID_PLATFORM="android-${ANDROID_API}"
        -DCMAKE_BUILD_TYPE=Release
        -DCMAKE_INSTALL_PREFIX="${PREFIX}"
    )

    # 1) mbedTLS — ESTÁTICO (se absorbe dentro de libsrt.so; sin .so extra que empaquetar).
    local MBED_BUILD="${WORK_DIR}/build/${ABI}/mbedtls"
    rm -rf "${MBED_BUILD}"; mkdir -p "${MBED_BUILD}"
    cmake -S "${MBEDTLS_SRC}" -B "${MBED_BUILD}" "${COMMON_ARGS[@]}" \
        -DENABLE_TESTING=OFF \
        -DENABLE_PROGRAMS=OFF \
        -DUSE_SHARED_MBEDTLS_LIBRARY=OFF \
        -DUSE_STATIC_MBEDTLS_LIBRARY=ON \
        -DCMAKE_POSITION_INDEPENDENT_CODE=ON
    cmake --build "${MBED_BUILD}" --target install -j"${JOBS}"

    # 2) SRT — COMPARTIDO, cifrado ON, backend mbedTLS apuntado al install de arriba.
    local SRT_BUILD="${WORK_DIR}/build/${ABI}/srt"
    rm -rf "${SRT_BUILD}"; mkdir -p "${SRT_BUILD}"
    cmake -S "${SRT_SRC}" -B "${SRT_BUILD}" "${COMMON_ARGS[@]}" \
        -DENABLE_SHARED=ON \
        -DENABLE_STATIC=OFF \
        -DENABLE_APPS=OFF \
        -DENABLE_ENCRYPTION=ON \
        -DUSE_ENCLIB=mbedtls \
        -DENABLE_STDCXX_SYNC=ON \
        -DUSE_OPENSSL_PC=OFF \
        -DCMAKE_PREFIX_PATH="${PREFIX}" \
        -DMBEDTLS_PREFIX="${PREFIX}" \
        -DMBEDTLS_INCLUDE_DIR="${PREFIX}/include" \
        -DMBEDTLS_LIBRARY_DIR="${PREFIX}/lib" \
        -DSSL_INCLUDE_DIRS="${PREFIX}/include" \
        -DSSL_LIBRARY_DIRS="${PREFIX}/lib"
    cmake --build "${SRT_BUILD}" --target install -j"${JOBS}"

    # 3) Colocación de artefactos donde el árbol Android los espera.
    local OUT_SO="${JNILIBS_DST}/${ABI}"
    mkdir -p "${OUT_SO}"
    # libsrt.so puede instalarse como libsrt.so o con SONAME versionado; tomamos el real.
    local built_so
    built_so="$(find "${PREFIX}" "${SRT_BUILD}" -name 'libsrt.so*' -type f 2>/dev/null | head -n1)"
    if [[ -z "${built_so}" ]]; then
        echo "ERROR: no se encontró libsrt.so tras compilar ${ABI}" >&2
        exit 1
    fi
    cp -f "${built_so}" "${OUT_SO}/libsrt.so"
    echo "✓ ${OUT_SO}/libsrt.so"

    # Headers: solo una vez (son ABI-agnósticos), desde el primer ABI.
    if [[ ! -f "${SRT_HEADERS_DST}/srt/srt.h" ]]; then
        mkdir -p "${SRT_HEADERS_DST}/srt"
        cp -f "${PREFIX}/include/srt/"*.h "${SRT_HEADERS_DST}/srt/"
        echo "✓ headers → ${SRT_HEADERS_DST}/srt/"
    fi
}

for abi in ${ABIS}; do
    build_abi "${abi}"
done

echo
echo "═══════════════════════════════════════════════════════════════════════"
echo " LISTO. Prebuilts colocados:"
echo "   ${SRT_HEADERS_DST}/srt/srt.h"
for abi in ${ABIS}; do
    echo "   ${JNILIBS_DST}/${abi}/libsrt.so"
done
echo
echo " Reconstruye el APK: CMake detectará libsrt y definirá BLUENODE_WITH_LIBSRT,"
echo " activando el ciclo de vida SRT real (srt_connect + AES + bonding)."
echo "═══════════════════════════════════════════════════════════════════════"
