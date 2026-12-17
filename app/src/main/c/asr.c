#include <dlfcn.h>
#include <jni.h>
#include <pthread.h>
#include <stdint.h>
#include <stdlib.h>
#include <math.h>

typedef struct {
    void *(*load)(const char *, int);
    void (*destroy)(void *);
    char *(*transcribe)(void *, const float *, int, const char *);
    int (*operations)(void *);
} runtime;

typedef struct {
    const runtime *api;
    void *model;
} recognizer;

static runtime cpu, htp;
static pthread_once_t cpu_once = PTHREAD_ONCE_INIT, htp_once = PTHREAD_ONCE_INIT;

static void init(runtime *r, const char *path, int accelerated) {
    void *lib = dlopen(path, RTLD_NOW | RTLD_LOCAL);
    if (!lib) return;
    r->load = dlsym(lib, "myrec_qwen_load");
    r->destroy = dlsym(lib, "myrec_qwen_free");
    r->transcribe = dlsym(lib, "myrec_qwen_transcribe");
    if (accelerated) r->operations = dlsym(lib, "myrec_qwen_operations");
    if (!r->load || !r->destroy || !r->transcribe || (accelerated && !r->operations)) {
        dlclose(lib);
        *r = (runtime){0};
    }
}

static void init_cpu(void) { init(&cpu, "libqwen_asr.so", 0); }
static void init_htp(void) { init(&htp, "libqwen_htp.so", 1); }

JNIEXPORT jboolean JNICALL Java_org_myrec_app_Native_asrAvailable(JNIEnv *env, jobject self) {
    (void)env;
    (void)self;
    pthread_once(&cpu_once, init_cpu);
    return cpu.load != NULL;
}

JNIEXPORT jlong JNICALL Java_org_myrec_app_Native_asrLoad(JNIEnv *env, jobject self, jstring path,
                                                           jint threads, jboolean hexagon) {
    (void)self;
    if (hexagon) pthread_once(&htp_once, init_htp);
    else pthread_once(&cpu_once, init_cpu);
    const runtime *api = hexagon ? &htp : &cpu;
    if (!api->load) return 0;
    const char *file = (*env)->GetStringUTFChars(env, path, NULL);
    if (!file) return 0;
    recognizer *ctx = malloc(sizeof(*ctx));
    if (ctx) {
        ctx->api = api;
        ctx->model = api->load(file, threads);
        if (!ctx->model) { free(ctx); ctx = NULL; }
    }
    (*env)->ReleaseStringUTFChars(env, path, file);
    return (jlong)(intptr_t)ctx;
}

JNIEXPORT jint JNICALL Java_org_myrec_app_Native_asrOperations(JNIEnv *env, jobject self, jlong handle) {
    (void)env;
    (void)self;
    recognizer *ctx = (recognizer *)(intptr_t)handle;
    return ctx && ctx->api->operations ? ctx->api->operations(ctx->model) : 0;
}

JNIEXPORT jbyteArray JNICALL Java_org_myrec_app_Native_asrTranscribe(JNIEnv *env, jobject self,
                                                                      jlong handle,
                                                                      jfloatArray audio,
                                                                      jstring language) {
    (void)self;
    recognizer *ctx = (recognizer *)(intptr_t)handle;
    if (!ctx)
        return NULL;
    int n = (*env)->GetArrayLength(env, audio);
    if (n <= 0 || n > 16000 * 12) return NULL;
    float *samples = malloc((size_t)n * sizeof(float));
    if (!samples)
        return NULL;
    (*env)->GetFloatArrayRegion(env, audio, 0, n, samples);
    if ((*env)->ExceptionCheck(env)) { free(samples); return NULL; }
    for (int i = 0; i < n; i++) if (!isfinite(samples[i])) { free(samples); return NULL; }
    const char *lang = language ? (*env)->GetStringUTFChars(env, language, NULL) : NULL;
    if (language && !lang) { free(samples); return NULL; }
    char *text = ctx->api->transcribe(ctx->model, samples, n, lang);
    if (lang) (*env)->ReleaseStringUTFChars(env, language, lang);
    free(samples);
    if (!text)
        return NULL;
    size_t len = 0;
    while (text[len])
        len++;
    jbyteArray out = (*env)->NewByteArray(env, (jsize)len);
    if (out)
        (*env)->SetByteArrayRegion(env, out, 0, (jsize)len, (const jbyte *)text);
    free(text);
    return out;
}
JNIEXPORT void JNICALL Java_org_myrec_app_Native_asrFree(JNIEnv *env, jobject self, jlong handle) {
    (void)env;
    (void)self;
    recognizer *ctx = (recognizer *)(intptr_t)handle;
    if (ctx) {
        ctx->api->destroy(ctx->model);
        free(ctx);
    }
}
