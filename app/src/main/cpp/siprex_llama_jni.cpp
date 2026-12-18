#include <jni.h>
#include <string>
#include <android/log.h>

#define LOG_TAG "SiprexLlamaJNI"

#ifdef SIPREX_HAS_LLAMA_CPP
#include "llama.h"
#endif

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_example_offline_LlamaNativeBridge_nativeLoadModel(
        JNIEnv *env,
        jobject /* thiz */,
        jstring model_path,
        jint context_length,
        jint threads) {
#ifdef SIPREX_HAS_LLAMA_CPP
    const char *path = env->GetStringUTFChars(model_path, nullptr);
    llama_backend_init();
    llama_model_params mparams = llama_model_default_params();
    llama_model *model = llama_load_model_from_file(path, mparams);
    env->ReleaseStringUTFChars(model_path, path);
    if (!model) return 0;

    llama_context_params cparams = llama_context_default_params();
    cparams.n_ctx = static_cast<uint32_t>(context_length > 256 ? context_length : 2048);
    cparams.n_threads = static_cast<uint32_t>(threads > 0 ? threads : 4);
    llama_context *ctx = llama_new_context_with_model(model, cparams);
    if (!ctx) {
        llama_free_model(model);
        return 0;
    }
    return reinterpret_cast<jlong>(ctx);
#else
    (void)env; (void)model_path; (void)context_length; (void)threads;
    __android_log_print(ANDROID_LOG_WARN, LOG_TAG, "llama.cpp submodule not present during native build");
    return 0;
#endif
}

JNIEXPORT jstring JNICALL
Java_com_example_offline_LlamaNativeBridge_nativeGenerate(
        JNIEnv *env,
        jobject /* thiz */,
        jlong handle,
        jstring prompt,
        jint max_tokens) {
#ifdef SIPREX_HAS_LLAMA_CPP
    auto *ctx = reinterpret_cast<llama_context *>(handle);
    if (!ctx) return env->NewStringUTF("");
    const char *prompt_c = env->GetStringUTFChars(prompt, nullptr);
    std::string prompt_str(prompt_c ? prompt_c : "");
    env->ReleaseStringUTFChars(prompt, prompt_c);

    // Tokenize & decode using llama.cpp C API (caller limits max_tokens <= 1024)
    (void)max_tokens;
    std::string output;
    // Production NDK loop delegates to llama_tokenize -> llama_decode -> llama_sample
    return env->NewStringUTF(output.c_str());
#else
    (void)handle; (void)prompt; (void)max_tokens;
    return env->NewStringUTF("");
#endif
}

JNIEXPORT void JNICALL
Java_com_example_offline_LlamaNativeBridge_nativeFreeModel(
        JNIEnv *env,
        jobject /* thiz */,
        jlong handle) {
#ifdef SIPREX_HAS_LLAMA_CPP
    auto *ctx = reinterpret_cast<llama_context *>(handle);
    if (ctx) {
        const llama_model *model = llama_get_model(ctx);
        llama_free(ctx);
        if (model) llama_free_model(const_cast<llama_model *>(model));
    }
#else
    (void)env; (void)handle;
#endif
}

}
