#include <jni.h>
#include <stdio.h>
#include <string.h>

#include "agb_client.h"
#include "agb_host.h"
#include "agb_triangle.h"

static void copy_string(JNIEnv *env, jstring value, char *out, size_t cap) {
    const char *utf;
    if (!out || !cap) return;
    out[0] = 0;
    if (!value) return;
    utf = (*env)->GetStringUTFChars(env, value, NULL);
    if (!utf) return;
    snprintf(out, cap, "%s", utf);
    (*env)->ReleaseStringUTFChars(env, value, utf);
}

JNIEXPORT jint JNICALL
Java_com_harvey_pcruntimeparaandroid_data_graphics_AgbBridge_startHost(
        JNIEnv *env, jobject receiver, jstring socket_path) {
    char path[256];
    (void) receiver;
    copy_string(env, socket_path, path, sizeof(path));
    return (jint) agb_host_start(path);
}

JNIEXPORT jint JNICALL
Java_com_harvey_pcruntimeparaandroid_data_graphics_AgbBridge_stopHost(
        JNIEnv *env, jobject receiver) {
    (void) env;
    (void) receiver;
    agb_host_stop();
    return 0;
}

JNIEXPORT jint JNICALL
Java_com_harvey_pcruntimeparaandroid_data_graphics_AgbBridge_hostRunning(
        JNIEnv *env, jobject receiver) {
    (void) env;
    (void) receiver;
    return agb_host_running();
}

JNIEXPORT jstring JNICALL
Java_com_harvey_pcruntimeparaandroid_data_graphics_AgbBridge_selfTestNative(
        JNIEnv *env, jobject receiver, jstring socket_path, jstring ppm_path) {
    char socket[256];
    char ppm[512];
    char report[1024];
    agb_client client;
    int rc;
    (void) receiver;

    copy_string(env, socket_path, socket, sizeof(socket));
    copy_string(env, ppm_path, ppm, sizeof(ppm));
    memset(&client, 0, sizeof(client));
    client.fd = -1;
    client.shm_fd = -1;
    client.log = 1;

    rc = agb_client_connect(&client, socket);
    if (rc != AGB_OK) {
        snprintf(report, sizeof(report), "AGB|fail=connect|socket=%s|status=%d", socket, rc);
        return (*env)->NewStringUTF(env, report);
    }
    rc = agb_render_triangle(&client, 128, 128, ppm, report, sizeof(report));
    if (rc != 0 && report[0] == 0) {
        snprintf(report, sizeof(report), "AGB|fail=render|status=%d", rc);
    }
    agb_client_close(&client);
    return (*env)->NewStringUTF(env, report);
}

JNIEXPORT jstring JNICALL
Java_com_harvey_pcruntimeparaandroid_data_graphics_AgbBridge_physicalSummary(
        JNIEnv *env, jobject receiver) {
    agb_physical_info info;
    char report[512];
    int rc;
    (void) receiver;
    memset(&info, 0, sizeof(info));
    rc = agb_host_physical_info(&info);
    if (rc != AGB_OK) {
        snprintf(report, sizeof(report), "AGB|fail=physical|status=%d", rc);
    } else {
        snprintf(report, sizeof(report),
                 "AGB|device=%s|vendor=0x%04X|deviceId=0x%04X|api=%u.%u.%u|queues=%u",
                 info.name, (unsigned) info.vendor_id, (unsigned) info.device_id,
                 (unsigned) (info.api_version >> 22),
                 (unsigned) ((info.api_version >> 12) & 0x3FFu),
                 (unsigned) (info.api_version & 0xFFFu),
                 (unsigned) info.queue_family_count);
    }
    return (*env)->NewStringUTF(env, report);
}
