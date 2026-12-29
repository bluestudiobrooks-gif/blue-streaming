# CMakeLists.txt — Motor nativo de bonding SRTLA (Blue Node).
#
# Produce libsrtla_node.so, cargada por SrtlaNative.kt (System.loadLibrary).
# Enlaza el log de Android; SRT se añade como dependencia prebuilt cuando la
# integración real aterrice (ver bloque comentado).

cmake_minimum_required(VERSION 3.22.1)
project(srtla_node LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

add_library(srtla_node SHARED
    srtla_jni.cpp
)

# Cabeceras del propio módulo.
target_include_directories(srtla_node PRIVATE ${CMAKE_CURRENT_SOURCE_DIR})

# Log de Android (siempre disponible en el NDK).
find_library(log-lib log)
target_link_libraries(srtla_node ${log-lib})

# ── Integración con libsrt (prebuilt por ABI vía build-srt-android.sh) ────────
# El enlace es AUTOMÁTICO y condicional. build-srt-android.sh deja:
#   • cabeceras → cpp/srt/include/srt/*.h
#   • librería  → src/main/jniLibs/<ABI>/libsrt.so   (AGP la empaqueta en el APK)
# Si la .so existe para esta ABI, CMake la enlaza y define BLUENODE_WITH_LIBSRT →
# se compila el ciclo de vida SRT real (srt_connect + AES + bonding/failover). Sin
# el prebuilt, el build sigue VERDE sobre el esqueleto de sendto crudo: nada rompe.
set(SRT_HEADERS ${CMAKE_CURRENT_SOURCE_DIR}/srt/include)
set(SRT_SO ${CMAKE_CURRENT_SOURCE_DIR}/../jniLibs/${ANDROID_ABI}/libsrt.so)
if(EXISTS ${SRT_SO} AND EXISTS ${SRT_HEADERS}/srt/srt.h)
    add_library(srt SHARED IMPORTED)
    set_target_properties(srt PROPERTIES IMPORTED_LOCATION ${SRT_SO})
    target_include_directories(srtla_node PRIVATE ${SRT_HEADERS})
    target_link_libraries(srtla_node srt)
    target_compile_definitions(srtla_node PRIVATE BLUENODE_WITH_LIBSRT=1)
    message(STATUS "libsrt enlazado para ${ANDROID_ABI}: transporte SRT real ACTIVO")
else()
    message(WARNING
        "libsrt ausente para ${ANDROID_ABI}: build OK sobre el esqueleto de sendto; "
        "ejecuta build-srt-android.sh para activar el transporte SRT + cifrado E2E.")
endif()
