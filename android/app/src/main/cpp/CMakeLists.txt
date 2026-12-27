cmake_minimum_required(VERSION 3.22)
project(tailremote_android C CXX)

set(CMAKE_C_STANDARD 11)
set(CMAKE_CXX_STANDARD 17)

get_filename_component(REPO_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../../../../.." ABSOLUTE)
set(TR_DIR "${REPO_ROOT}/tailrtc")
set(MBEDTLS_DIR "${CMAKE_CURRENT_SOURCE_DIR}/third_party/mbedtls")
set(MBEDTLS_CONFIG_FILE "${TR_DIR}/third_party/mbedtls_tailrtc_config.h")

file(GLOB MBEDTLS_SOURCES ${MBEDTLS_DIR}/library/*.c)
add_library(mbedall STATIC ${MBEDTLS_SOURCES})
target_include_directories(mbedall PUBLIC ${MBEDTLS_DIR}/include PRIVATE ${MBEDTLS_DIR}/library)
target_compile_definitions(mbedall PRIVATE MBEDTLS_CONFIG_FILE="${MBEDTLS_CONFIG_FILE}")
target_compile_options(mbedall PRIVATE -O2 -Wno-everything)

set(TR_SOURCES
    slab.c sdp.c sdp_answer.c ice_stun.c srtp_wrap.c rtp_rtcp.c bwe.c
    sctp.c sctp_data.c tailrtc.c tailrtc_crypto.c tailrtc_send.c
    tailrtc_transport.c tailrtc_media.c dtls.c
)
list(TRANSFORM TR_SOURCES PREPEND "${TR_DIR}/src/")
add_library(tailrtc STATIC ${TR_SOURCES})
target_include_directories(tailrtc PUBLIC ${TR_DIR}/include PRIVATE ${TR_DIR}/src ${MBEDTLS_DIR}/include)
target_compile_definitions(tailrtc PRIVATE MBEDTLS_CONFIG_FILE="${MBEDTLS_CONFIG_FILE}")
target_compile_options(tailrtc PRIVATE -O3 -Wall -Wno-unused-parameter -Wno-sign-compare)
target_link_libraries(tailrtc PUBLIC mbedall)

add_library(tailremote_jni SHARED jni_bridge.c)
target_include_directories(tailremote_jni PRIVATE ${TR_DIR}/include)
target_link_libraries(tailremote_jni PRIVATE tailrtc android log)
