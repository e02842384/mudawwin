#include <jni.h>
#include <string.h>
#include <stdio.h>
#include <stdlib.h>
#include "tinyasr.h"
#include "tinylid.h"
#define F(r,n) JNIEXPORT r JNICALL Java_app_mudawwin_Engine_##n
#define P(x) ((void*)(intptr_t)(x))
static jbyteArray bytes(JNIEnv *e, const char *s) {
  if (!s) return NULL;
  jsize n = strlen(s); jbyteArray a = (*e)->NewByteArray(e, n);
  (*e)->SetByteArrayRegion(e, a, 0, n, (const jbyte*)s); return a;
}
F(jlong,load)(JNIEnv *e, jclass c, jstring a, jstring v, jstring p) {
  char err[512] = "";
  const char *as = (*e)->GetStringUTFChars(e,a,0), *vs = (*e)->GetStringUTFChars(e,v,0), *ps = (*e)->GetStringUTFChars(e,p,0);
  tinyasr_models *m = tinyasr_load_file(as, vs, err, sizeof err);
  if (m) { tinyasr_set_para_file(m, ps, err, sizeof err); tinyasr_set_threads(m, 2); }
  (*e)->ReleaseStringUTFChars(e,a,as); (*e)->ReleaseStringUTFChars(e,v,vs); (*e)->ReleaseStringUTFChars(e,p,ps);
  return (intptr_t)m;
}
static uint8_t *slurp(const char *p, size_t *n) {
  FILE *f = fopen(p, "rb"); if (!f) return NULL;
  fseek(f, 0, SEEK_END); *n = ftell(f); rewind(f);
  uint8_t *b = malloc(*n); if (b && fread(b, 1, *n, f) != *n) { free(b); b = NULL; }
  fclose(f); return b;
}
F(jlong,lidLoad)(JNIEnv *e, jclass c, jstring p, jstring v) {
  const char *ps = (*e)->GetStringUTFChars(e,p,0), *vs = (*e)->GetStringUTFChars(e,v,0);
  size_t n = 0, vn = 0; uint8_t *b = slurp(ps,&n), *vb = slurp(vs,&vn);
  TinylidModel *m = b ? tinylid_load(b, n) : NULL;
  if (m && vb) tinylid_set_vad(m, vb, vn);
  free(b); free(vb);
  (*e)->ReleaseStringUTFChars(e,p,ps); (*e)->ReleaseStringUTFChars(e,v,vs);
  return (intptr_t)m;
}
F(jstring,detect)(JNIEnv *e, jclass c, jlong m, jfloatArray a, jint n, jstring cand) {
  char out[32] = ""; const char *cs = (*e)->GetStringUTFChars(e,cand,0);
  jfloat *d = (*e)->GetFloatArrayElements(e,a,0);
  int r = tinylid_detect(P(m), d, n, cs, out, sizeof out, NULL);
  (*e)->ReleaseFloatArrayElements(e,a,d,JNI_ABORT); (*e)->ReleaseStringUTFChars(e,cand,cs);
  return r == 1 ? (*e)->NewStringUTF(e, out) : NULL;
}
static void fail(JNIEnv *e, const char *m) { if (!m[0]) m = "engine could not start"; (*e)->ThrowNew(e, (*e)->FindClass(e, "java/lang/RuntimeException"), m); }
F(void,free)(JNIEnv *e, jclass c, jlong m) { tinyasr_free(P(m)); }
F(jlong,fileNew)(JNIEnv *e, jclass c, jlong m, jstring l) {
  char err[256] = ""; const char *ls = (*e)->GetStringUTFChars(e,l,0);
  tinyasr_file *f = tinyasr_file_new(P(m), ls, 0, err, sizeof err);
  (*e)->ReleaseStringUTFChars(e,l,ls); if (!f) fail(e, err); return (intptr_t)f;
}
F(void,filePush)(JNIEnv *e, jclass c, jlong f, jfloatArray a, jint n) {
  jfloat *d = (*e)->GetFloatArrayElements(e,a,0); tinyasr_file_push(P(f), d, n);
  (*e)->ReleaseFloatArrayElements(e,a,d,JNI_ABORT);
}
F(void,fileFinish)(JNIEnv *e, jclass c, jlong f) { tinyasr_file_finish(P(f)); }
F(jbyteArray,fileNext)(JNIEnv *e, jclass c, jlong f) { return bytes(e, tinyasr_file_next(P(f))); }
F(void,fileFree)(JNIEnv *e, jclass c, jlong f) { tinyasr_file_free(P(f)); }
F(jlong,sessNew)(JNIEnv *e, jclass c, jlong m, jstring l) {
  char err[256] = ""; const char *ls = (*e)->GetStringUTFChars(e,l,0);
  tinyasr_session *s = tinyasr_session_new(P(m), ls, NULL, 0, 0, err, sizeof err);
  (*e)->ReleaseStringUTFChars(e,l,ls); if (!s) fail(e, err); return (intptr_t)s;
}
F(jbyteArray,sessPush)(JNIEnv *e, jclass c, jlong s, jfloatArray a, jint n) {
  jfloat *d = (*e)->GetFloatArrayElements(e,a,0); const char *r = tinyasr_session_push(P(s), d, n);
  (*e)->ReleaseFloatArrayElements(e,a,d,JNI_ABORT); return bytes(e, r);
}
F(jbyteArray,sessFinish)(JNIEnv *e, jclass c, jlong s) { return bytes(e, tinyasr_session_finish(P(s))); }
F(void,sessFree)(JNIEnv *e, jclass c, jlong s) { tinyasr_session_free(P(s)); }
