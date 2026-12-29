#!/usr/bin/env bash
# check-jni-symbols.sh — Validación RÁPIDA de la frontera JNI, SIN NDK.
#
# El error más común y silencioso al tocar el puente Kotlin↔C++ es que una firma
# `external fun` deje de tener su export `Java_..._` correspondiente (o al revés):
# compila, instala, y revienta en runtime con UnsatisfiedLinkError. Este script
# compara los DOS conjuntos de nombres y falla si no están en paridad.
#
# NO sustituye al build del NDK (eso valida tipos y C++ real); es el primer filtro
# barato que corres en segundos antes de invocar Gradle.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
KT="$ROOT/app/src/main/java/com/bluestudio/bluenode/SrtlaNative.kt"
CPP="$ROOT/app/src/main/cpp/srtla_jni.cpp"
PREFIX="Java_com_bluestudio_bluenode_SrtlaNative_"

[ -f "$KT" ]  || { echo "No encuentro $KT";  exit 2; }
[ -f "$CPP" ] || { echo "No encuentro $CPP"; exit 2; }

# Nombres declarados `external fun` en el object SrtlaNative.
kotlin_syms() { grep -oE 'external fun [A-Za-z0-9_]+' "$KT" | awk '{print $3}' | sort -u; }
# Nombres realmente exportados como funciones JNI en el .cpp.
cpp_syms()    { grep -oE "${PREFIX}[A-Za-z0-9_]+" "$CPP" | sed "s/${PREFIX}//" | sort -u; }

echo "── external fun (Kotlin) ──"; kotlin_syms | sed 's/^/  /'
echo "── exports JNI (C++) ──";     cpp_syms    | sed 's/^/  /'
echo

missing_in_cpp="$(comm -23 <(kotlin_syms) <(cpp_syms) || true)"
missing_in_kt="$(comm -13 <(kotlin_syms) <(cpp_syms) || true)"

rc=0
if [ -n "$missing_in_cpp" ]; then
  echo "✗ Declaradas en Kotlin SIN export en C++ (UnsatisfiedLinkError en runtime):"
  echo "$missing_in_cpp" | sed 's/^/    /'; rc=1
fi
if [ -n "$missing_in_kt" ]; then
  echo "✗ Exportadas en C++ SIN declaración Kotlin (código muerto / firma colgada):"
  echo "$missing_in_kt" | sed 's/^/    /'; rc=1
fi

if [ $rc -eq 0 ]; then
  n="$(kotlin_syms | wc -l | tr -d ' ')"
  echo "✓ Paridad JNI correcta: $n funciones casan en ambos lados."
fi
exit $rc
