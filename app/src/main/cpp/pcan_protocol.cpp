// SPDX-License-Identifier: LGPL-2.1-only
/*
 * pcan_protocol.cpp
 *
 * PCAN-USB protocol constants.
 *
 * This file previously contained JNI bindings for the legacy PCANBasic class,
 * which has been replaced by the pure-Java PCANUSB implementation.
 * The JNI methods have been removed to eliminate JNI critical lock warnings.
 *
 * Protocol reference: peak-linux-driver-9.1.0/driver/src/pcan_usb.c
 */

#include <jni.h>
#include <string.h>
#include <stdint.h>

#include <android/log.h>

#define LOG_TAG "pcan_native"
#define LOGD(...) __android_log_print(ANDROID_LOG_DEBUG, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)

/* ------------------------------------------------------------------ */
/* Protocol constants from pcan_usb.c                                  */
/* ------------------------------------------------------------------ */

#define PCAN_USB_CMD_SIZE       16

#define PCAN_USB_CMD_BITRATE    1
#define PCAN_USB_CMD_BUS        3
#define PCAN_USB_CMD_REGISTER   9

#define PCAN_USB_CMD_GET        1
#define PCAN_USB_CMD_SET        2

#define STLN_EXTENDED_ID        0x20
#define STLN_RTR                0x10
#define STLN_DATA_LENGTH        0x0F
#define MSG_FORMAT_CODE          0x02

/* ------------------------------------------------------------------ */
/* Native version info (kept for compatibility)                       */
/* ------------------------------------------------------------------ */

extern "C" JNIEXPORT jstring JNICALL
Java_com_smalleryuan_pcan_PCANBasic_nativeVersion(JNIEnv *env, jobject thiz)
{
    return env->NewStringUTF("pcanbasic-android-2.0-protocol");
}