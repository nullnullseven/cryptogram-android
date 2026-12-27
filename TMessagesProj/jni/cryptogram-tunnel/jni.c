#include <jni.h>
#include <stdlib.h>
#include <string.h>

extern char *cgCheck(char *text);
extern int cgOpen(char *user, char *pass);
extern char *cgUp(char *text);
extern char *cgRefresh(void);
extern long long cgAge(void);
extern void cgShut(void);

static void forget(char *s) {
    volatile char *p = s;
    while (*p) *p++ = 0;
}

static jstring answer(JNIEnv *env, char *s) {
    jstring result = (*env)->NewStringUTF(env, s);
    free(s);
    return result;
}

/* the text has keys in it: the copy is wiped */
static jstring with(JNIEnv *env, jstring text, char *(*call)(char *)) {
    const char *chars = (*env)->GetStringUTFChars(env, text, NULL);
    if (chars == NULL) return NULL;
    char *copy = strdup(chars);
    (*env)->ReleaseStringUTFChars(env, text, chars);
    if (copy == NULL) return NULL;
    char *result = call(copy);
    forget(copy);
    free(copy);
    return answer(env, result);
}

JNIEXPORT jstring JNICALL Java_org_cryptogram_Tunnel_nCheck(JNIEnv *env, jclass c, jstring text) {
    return with(env, text, cgCheck);
}

JNIEXPORT jstring JNICALL Java_org_cryptogram_Tunnel_nUp(JNIEnv *env, jclass c, jstring text) {
    return with(env, text, cgUp);
}

JNIEXPORT jint JNICALL Java_org_cryptogram_Tunnel_nOpen(JNIEnv *env, jclass c, jstring user, jstring pass) {
    const char *u = (*env)->GetStringUTFChars(env, user, NULL);
    if (u == NULL) return 0;
    const char *p = (*env)->GetStringUTFChars(env, pass, NULL);
    jint port = 0;
    if (p != NULL) {
        port = cgOpen((char *) u, (char *) p);
        (*env)->ReleaseStringUTFChars(env, pass, p);
    }
    (*env)->ReleaseStringUTFChars(env, user, u);
    return port;
}

JNIEXPORT jstring JNICALL Java_org_cryptogram_Tunnel_nRefresh(JNIEnv *env, jclass c) {
    return answer(env, cgRefresh());
}

JNIEXPORT jlong JNICALL Java_org_cryptogram_Tunnel_nAge(JNIEnv *env, jclass c) {
    return cgAge();
}

JNIEXPORT void JNICALL Java_org_cryptogram_Tunnel_nShut(JNIEnv *env, jclass c) {
    cgShut();
}
