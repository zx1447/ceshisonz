#include <jni.h>
#include <dlfcn.h>
#include <stdlib.h>
#include <string.h>
typedef int (*start_fn)(char*,char*,int,char*,int);
typedef int (*stop_fn)(void);
static void* handle;
static start_fn start_fn_ptr;
static stop_fn stop_fn_ptr;
JNIEXPORT jint JNICALL Java_com_example_essentialsx_NativeBridge_start(JNIEnv* env, jclass cls, jstring path, jstring server, jstring secret, jint tls, jstring uuid, jint allow) {
    const char* p = (*env)->GetStringUTFChars(env, path, NULL);
    if (!handle) {
        handle = dlopen(p, RTLD_NOW | RTLD_GLOBAL);
        if (!handle) { (*env)->ReleaseStringUTFChars(env, path, p); return -100; }
        start_fn_ptr = (start_fn)dlsym(handle, "StartNezha");
        stop_fn_ptr = (stop_fn)dlsym(handle, "StopNezha");
        if (!start_fn_ptr || !stop_fn_ptr) { (*env)->ReleaseStringUTFChars(env, path, p); return -101; }
    }
    (*env)->ReleaseStringUTFChars(env, path, p);
    const char* s = (*env)->GetStringUTFChars(env, server, NULL);
    const char* k = (*env)->GetStringUTFChars(env, secret, NULL);
    const char* u = (*env)->GetStringUTFChars(env, uuid, NULL);
    int code = start_fn_ptr((char*)s, (char*)k, tls, (char*)u, allow);
    (*env)->ReleaseStringUTFChars(env, server, s);
    (*env)->ReleaseStringUTFChars(env, secret, k);
    (*env)->ReleaseStringUTFChars(env, uuid, u);
    return code;
}
JNIEXPORT jint JNICALL Java_com_example_essentialsx_NativeBridge_stop(JNIEnv* env, jclass cls) {
    if (!stop_fn_ptr) return -102;
    return stop_fn_ptr();
}
