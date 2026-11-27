cmake_minimum_required(VERSION 3.22.1)

project("pcan")

# PCAN-Basic native library: minimal JNI bridge for Android.
# Most PCAN protocol encoding/decoding has been moved to pure Java
# implementation in PCANUSB.java. This library now primarily provides
# the JNI_OnLoad hook and minimal native utilities.

add_library(
        pcanbasic
        SHARED

        native-lib.cpp
        pcan_protocol.cpp
)

find_library(
        log-lib
        log
)

target_link_libraries(
        pcanbasic
        ${log-lib}
)
