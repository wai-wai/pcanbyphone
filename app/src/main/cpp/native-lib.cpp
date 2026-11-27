// SPDX-License-Identifier: LGPL-2.1-only
/*
 * native-lib.cpp - PCAN-Basic for Android JNI entry point.
 *
 * The bulk of the PCAN protocol helpers previously lived in pcan_protocol.cpp,
 * but have been moved to pure Java implementation in PCANUSB.java.
 * This file now only provides the JNI_OnLoad hook for the runtime.
 */

#include <jni.h>
#include <string>

#include <android/log.h>

#define LOG_TAG "pcan_native"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)

jint JNI_OnLoad(JavaVM *vm, void *reserved)
{
    JNIEnv *env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK) {
        return JNI_ERR;
    }
    LOGI("JNI_OnLoad: PCAN-Basic native library loaded");
    return JNI_VERSION_1_6;
}