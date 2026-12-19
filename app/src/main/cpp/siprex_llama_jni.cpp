#include <jni.h>
#include <android/log.h>
#include <algorithm>
#include <atomic>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <sstream>
#include <string>
#include <thread>
#include <vector>

#include "llama.h"

#define LOG_TAG "SiprexLlamaJNI"

#ifndef SIPREX_LLAMA_CPP_TAG
#define SIPREX_LLAMA_CPP_TAG "unknown"
#endif

#ifndef SIPREX_LLAMA_CPP_COMMIT
#define SIPREX_LLAMA_CPP_COMMIT "unknown"
#endif

namespace {

std::mutex g_init_mutex;
std::atomic<bool> g_backend_initialized{false};

std::mutex g_error_mutex;
std::string g_last_error;

void set_last_error(const std::string &msg) {
    {
        std::lock_guard<std::mutex> lock(g_error_mutex);
        g_last_error = msg;
    }
    __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, "%s", msg.c_str());
}

std::string get_last_error() {
    std::lock_guard<std::mutex> lock(g_error_mutex);
    return g_last_error;
}

void android_llama_log_cb(enum ggml_log_level level, const char *text, void * /*user_data*/) {
    if (!text || text[0] == '\0') return;
    int prio = ANDROID_LOG_INFO;
    switch (level) {
        case GGML_LOG_LEVEL_ERROR: prio = ANDROID_LOG_ERROR; break;
        case GGML_LOG_LEVEL_WARN:  prio = ANDROID_LOG_WARN;  break;
        case GGML_LOG_LEVEL_DEBUG: prio = ANDROID_LOG_DEBUG; break;
        case GGML_LOG_LEVEL_INFO:
        default:                   prio = ANDROID_LOG_INFO;  break;
    }
    __android_log_write(prio, LOG_TAG, text);
}

bool is_valid_utf8(const std::string &s) {
    const auto *bytes = reinterpret_cast<const unsigned char *>(s.data());
    const size_t len = s.size();
    size_t i = 0;
    while (i < len) {
        unsigned char c = bytes[i];
        size_t seq_len = 0;
        if ((c & 0x80) == 0x00) seq_len = 1;
        else if ((c & 0xE0) == 0xC0) seq_len = 2;
        else if ((c & 0xF0) == 0xE0) seq_len = 3;
        else if ((c & 0xF8) == 0xF0) seq_len = 4;
        else return false;
        if (i + seq_len > len) return false;
        for (size_t j = 1; j < seq_len; ++j) {
            if ((bytes[i + j] & 0xC0) != 0x80) return false;
        }
        i += seq_len;
    }
    return true;
}

struct SiprexLlamaSession {
    llama_model *model = nullptr;
    llama_context *ctx = nullptr;
    const llama_vocab *vocab = nullptr;
    llama_batch_ext *batch = nullptr;
    uint32_t n_ctx = 2048;
    uint32_t n_batch = 256;
    int32_t n_threads = 2;
    llama_pos cur_pos = 0;
    std::atomic<bool> stop_requested{false};
    std::mutex op_mutex;
    std::string model_desc;
    std::string model_path;

    ~SiprexLlamaSession() {
        if (batch) {
            llama_batch_ext_free(batch);
            batch = nullptr;
        }
        if (ctx) {
            llama_free(ctx);
            ctx = nullptr;
        }
        if (model) {
            llama_model_free(model);
            model = nullptr;
        }
    }
};

bool abort_decode_callback(void *user_data) {
    auto *session = static_cast<SiprexLlamaSession *>(user_data);
    return session != nullptr && session->stop_requested.load(std::memory_order_relaxed);
}

std::string format_single_turn_prompt(
        const llama_model *model,
        const std::string &system_prompt,
        const std::string &user_prompt) {
    const char *tmpl = llama_model_chat_template(model, nullptr);
    const bool is_qwen3_thinking_tmpl = (tmpl != nullptr && std::strstr(tmpl, "enable_thinking") != nullptr);
    if (tmpl != nullptr && tmpl[0] != '\0') {
        std::vector<llama_chat_message> msgs;
        if (!system_prompt.empty()) {
            msgs.push_back({"system", system_prompt.c_str()});
        }
        msgs.push_back({"user", user_prompt.c_str()});

        int32_t needed = llama_chat_apply_template(tmpl, msgs.data(), msgs.size(), true, nullptr, 0);
        if (needed > 0) {
            std::string formatted(static_cast<size_t>(needed) + 1, '\0');
            int32_t written = llama_chat_apply_template(
                    tmpl, msgs.data(), msgs.size(), true, formatted.data(), static_cast<int32_t>(formatted.size()));
            if (written > 0) {
                formatted.resize(static_cast<size_t>(written));
                if (is_qwen3_thinking_tmpl && formatted.find("<think>") == std::string::npos) {
                    formatted += "<think>\n\n</think>\n\n";
                }
                return formatted;
            }
        }
    }

    // Fallback ChatML template compatible with Qwen2.5 / Qwen3 Instruct models
    std::ostringstream oss;
    if (!system_prompt.empty()) {
        oss << "<|im_start|>system\n" << system_prompt << "<|im_end|>\n";
    }
    oss << "<|im_start|>user\n" << user_prompt << "<|im_end|>\n<|im_start|>assistant\n";
    if (is_qwen3_thinking_tmpl) {
        oss << "<think>\n\n</think>\n\n";
    }
    return oss.str();
}

std::vector<llama_token> tokenize_string(
        const llama_vocab *vocab,
        const std::string &text,
        bool add_special,
        bool parse_special) {
    const int32_t text_len = static_cast<int32_t>(text.size());
    int32_t n_tokens = llama_tokenize(vocab, text.c_str(), text_len, nullptr, 0, add_special, parse_special);
    if (n_tokens == 0) return {};
    int32_t cap = n_tokens < 0 ? -n_tokens : n_tokens;
    std::vector<llama_token> tokens(static_cast<size_t>(cap));
    int32_t actual = llama_tokenize(vocab, text.c_str(), text_len, tokens.data(), cap, add_special, parse_special);
    if (actual < 0) return {};
    tokens.resize(static_cast<size_t>(actual));
    return tokens;
}

std::string token_to_piece(const llama_vocab *vocab, llama_token token) {
    char buf[256];
    int32_t n = llama_token_to_piece(vocab, token, buf, static_cast<int32_t>(sizeof(buf)), 0, false);
    if (n < 0) {
        std::vector<char> big(static_cast<size_t>(-n) + 1);
        int32_t n2 = llama_token_to_piece(vocab, token, big.data(), -n, 0, false);
        if (n2 <= 0) return "";
        return std::string(big.data(), static_cast<size_t>(n2));
    }
    if (n == 0) return "";
    return std::string(buf, static_cast<size_t>(n));
}

int32_t decode_prompt_tokens(
        SiprexLlamaSession *session,
        const std::vector<llama_token> &tokens) {
    const int32_t total = static_cast<int32_t>(tokens.size());
    const int32_t step = static_cast<int32_t>(session->n_batch);

    for (int32_t offset = 0; offset < total; offset += step) {
        if (session->stop_requested.load(std::memory_order_relaxed)) {
            return 1; // Stopped by caller
        }
        const int32_t chunk = std::min(total - offset, step);
        llama_batch_ext_clear(session->batch);

        for (int32_t j = 0; j < chunk; ++j) {
            const int32_t idx = llama_batch_ext_add_token(session->batch, 0, tokens[offset + j]);
            if (idx < 0) {
                set_last_error("llama_batch_ext_add_token failed with code " + std::to_string(idx));
                return -1;
            }
            const llama_pos pos = session->cur_pos + j;
            llama_batch_ext_set_pos(session->batch, idx, &pos);
            const bool want_logits = (offset + j == total - 1);
            llama_batch_ext_set_output_logits(session->batch, idx, want_logits);
        }

        const int32_t rc = llama_process(session->ctx, LLAMA_PROCESS_TYPE_DECODE, session->batch);
        if (rc != 0) {
            if (session->stop_requested.load(std::memory_order_relaxed)) {
                return 1;
            }
            set_last_error("llama_process(prompt) failed with code " + std::to_string(rc));
            return rc;
        }
        session->cur_pos += chunk;
    }
    return 0;
}

std::string format_assistant_suffix(const llama_model *model) {
    const char *tmpl = llama_model_chat_template(model, nullptr);
    const bool is_qwen3_thinking_tmpl = (tmpl != nullptr && std::strstr(tmpl, "enable_thinking") != nullptr);
    std::string suffix = "<|im_end|>\n<|im_start|>assistant\n";
    if (is_qwen3_thinking_tmpl) {
        suffix += "<think>\n\n</think>\n\n";
    }
    return suffix;
}

// Convert standard UTF-8 to JNI Modified UTF-8 so 4-byte codepoints (emojis) and NUL bytes
// never trigger Android ART CheckJNI aborts inside NewStringUTF.
std::string utf8_to_modified_utf8(const std::string &input) {
    std::string out;
    out.reserve(input.size() + 8);
    const auto *bytes = reinterpret_cast<const unsigned char *>(input.data());
    const size_t len = input.size();
    size_t i = 0;

    auto append_replacement = [&out]() {
        // U+FFFD in UTF-8 / Modified UTF-8
        out.push_back(static_cast<char>(0xEF));
        out.push_back(static_cast<char>(0xBF));
        out.push_back(static_cast<char>(0xBD));
    };

    while (i < len) {
        unsigned char c = bytes[i];
        if (c == 0x00) {
            out.push_back(static_cast<char>(0xC0));
            out.push_back(static_cast<char>(0x80));
            i += 1;
        } else if (c < 0x80) {
            out.push_back(static_cast<char>(c));
            i += 1;
        } else if ((c & 0xE0) == 0xC0 && i + 1 < len && (bytes[i + 1] & 0xC0) == 0x80) {
            uint32_t cp = ((c & 0x1Fu) << 6) | (bytes[i + 1] & 0x3Fu);
            if (cp < 0x80u) {
                append_replacement();
            } else {
                out.push_back(static_cast<char>(c));
                out.push_back(static_cast<char>(bytes[i + 1]));
            }
            i += 2;
        } else if ((c & 0xF0) == 0xE0 && i + 2 < len &&
                   (bytes[i + 1] & 0xC0) == 0x80 && (bytes[i + 2] & 0xC0) == 0x80) {
            uint32_t cp = ((c & 0x0Fu) << 12) | ((bytes[i + 1] & 0x3Fu) << 6) | (bytes[i + 2] & 0x3Fu);
            if (cp < 0x800u || (cp >= 0xD800u && cp <= 0xDFFFu)) {
                append_replacement();
            } else {
                out.push_back(static_cast<char>(c));
                out.push_back(static_cast<char>(bytes[i + 1]));
                out.push_back(static_cast<char>(bytes[i + 2]));
            }
            i += 3;
        } else if ((c & 0xF8) == 0xF0 && i + 3 < len &&
                   (bytes[i + 1] & 0xC0) == 0x80 &&
                   (bytes[i + 2] & 0xC0) == 0x80 &&
                   (bytes[i + 3] & 0xC0) == 0x80) {
            uint32_t cp = ((c & 0x07u) << 18) |
                          ((bytes[i + 1] & 0x3Fu) << 12) |
                          ((bytes[i + 2] & 0x3Fu) << 6) |
                          (bytes[i + 3] & 0x3Fu);
            if (cp < 0x10000u || cp > 0x10FFFFu) {
                append_replacement();
            } else {
                uint32_t adjusted = cp - 0x10000u;
                uint32_t high = 0xD800u + (adjusted >> 10);
                uint32_t low = 0xDC00u + (adjusted & 0x3FFu);
                out.push_back(static_cast<char>(0xE0u | ((high >> 12) & 0x0Fu)));
                out.push_back(static_cast<char>(0x80u | ((high >> 6) & 0x3Fu)));
                out.push_back(static_cast<char>(0x80u | (high & 0x3Fu)));
                out.push_back(static_cast<char>(0xE0u | ((low >> 12) & 0x0Fu)));
                out.push_back(static_cast<char>(0x80u | ((low >> 6) & 0x3Fu)));
                out.push_back(static_cast<char>(0x80u | (low & 0x3Fu)));
            }
            i += 4;
        } else {
            append_replacement();
            i += 1;
        }
    }
    return out;
}

jstring to_jstring_safe(JNIEnv *env, const std::string &s) {
    const std::string modified = utf8_to_modified_utf8(s);
    return env->NewStringUTF(modified.c_str());
}

} // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_example_offline_LlamaNativeBridge_nativeInitBackend(JNIEnv * /*env*/, jobject /*thiz*/) {
    std::lock_guard<std::mutex> lock(g_init_mutex);
    if (!g_backend_initialized.load()) {
        llama_log_set(android_llama_log_cb, nullptr);
        llama_backend_init();
        g_backend_initialized.store(true);
        __android_log_print(ANDROID_LOG_INFO, LOG_TAG,
                            "Initialized llama.cpp %s (%s)", SIPREX_LLAMA_CPP_TAG, SIPREX_LLAMA_CPP_COMMIT);
    }
    return JNI_TRUE;
}

JNIEXPORT jstring JNICALL
Java_com_example_offline_LlamaNativeBridge_nativeGetRevisionInfo(JNIEnv *env, jobject /*thiz*/) {
    std::ostringstream oss;
    oss << "llama.cpp " << SIPREX_LLAMA_CPP_TAG << " (" << SIPREX_LLAMA_CPP_COMMIT << ")";
    const char *sys_info = llama_print_system_info();
    if (sys_info) {
        oss << " | " << sys_info;
    }
    return to_jstring_safe(env, oss.str());
}

JNIEXPORT jstring JNICALL
Java_com_example_offline_LlamaNativeBridge_nativeGetLastError(JNIEnv *env, jobject /*thiz*/) {
    return to_jstring_safe(env, get_last_error());
}

JNIEXPORT jlong JNICALL
Java_com_example_offline_LlamaNativeBridge_nativeLoadModel(
        JNIEnv *env,
        jobject /*thiz*/,
        jstring j_model_path,
        jint context_length,
        jint threads) {
    if (!j_model_path) {
        set_last_error("Model path is null");
        return 0L;
    }

    Java_com_example_offline_LlamaNativeBridge_nativeInitBackend(env, nullptr);

    const char *path_c = env->GetStringUTFChars(j_model_path, nullptr);
    std::string model_path(path_c ? path_c : "");
    env->ReleaseStringUTFChars(j_model_path, path_c);

    if (model_path.empty()) {
        set_last_error("Model path is empty");
        return 0L;
    }

    auto *session = new SiprexLlamaSession();
    session->model_path = model_path;

    llama_model_params mparams = llama_model_default_params();
    mparams.load_mode = LLAMA_LOAD_MODE_MMAP; // Memory-map without mlock to avoid OOM lock failures on Android devices

    __android_log_print(ANDROID_LOG_INFO, LOG_TAG, "Loading GGUF model: %s", model_path.c_str());
    session->model = llama_model_load_from_file(model_path.c_str(), mparams);
    if (!session->model) {
        delete session;
        set_last_error("Failed to load GGUF model file (missing, corrupted, or unsupported architecture)");
        return 0L;
    }

    session->vocab = llama_model_get_vocab(session->model);
    if (!session->vocab) {
        delete session;
        set_last_error("Loaded GGUF model has no vocabulary");
        return 0L;
    }

    const int32_t trained_ctx = llama_model_n_ctx_train(session->model);
    uint32_t req_ctx = context_length >= 256 ? static_cast<uint32_t>(context_length) : 1024u;
    if (trained_ctx > 0 && req_ctx > static_cast<uint32_t>(trained_ctx)) {
        req_ctx = static_cast<uint32_t>(trained_ctx);
    }
    req_ctx = std::min<uint32_t>(req_ctx, 4096u); // Safe mobile cap

    const int32_t safe_threads = std::max(1, std::min(8, static_cast<int32_t>(threads > 0 ? threads : 2)));
    const uint32_t batch_size = std::min<uint32_t>(256u, req_ctx);

    llama_context_params cparams = llama_context_default_params();
    cparams.n_ctx = req_ctx;
    cparams.n_batch = batch_size;
    cparams.n_ubatch = batch_size;
    cparams.n_threads = safe_threads;
    cparams.n_threads_batch = safe_threads;
    cparams.no_perf = true;
    cparams.abort_callback = abort_decode_callback;
    cparams.abort_callback_data = session;

    session->ctx = llama_init_from_model(session->model, cparams);
    if (!session->ctx) {
        delete session;
        set_last_error("Failed to initialize llama_context (insufficient RAM for requested context size " +
                       std::to_string(req_ctx) + ")");
        return 0L;
    }

    session->batch = llama_batch_ext_init(session->ctx);
    if (!session->batch) {
        delete session;
        set_last_error("Failed to allocate llama_batch_ext");
        return 0L;
    }

    session->n_ctx = llama_n_ctx(session->ctx);
    session->n_batch = llama_n_batch(session->ctx);
    session->n_threads = safe_threads;

    char desc[192];
    std::memset(desc, 0, sizeof(desc));
    llama_model_desc(session->model, desc, sizeof(desc));
    const double size_mib = static_cast<double>(llama_model_size(session->model)) / (1024.0 * 1024.0);
    const double params_b = static_cast<double>(llama_model_n_params(session->model)) / 1e9;

    std::ostringstream summary;
    summary << desc << " | " << params_b << "B params | " << size_mib << " MiB | ctx=" << session->n_ctx
            << " | threads=" << session->n_threads;
    session->model_desc = summary.str();

    __android_log_print(ANDROID_LOG_INFO, LOG_TAG, "Model ready: %s", session->model_desc.c_str());
    return reinterpret_cast<jlong>(session);
}

JNIEXPORT jstring JNICALL
Java_com_example_offline_LlamaNativeBridge_nativeGetModelSummary(
        JNIEnv *env,
        jobject /*thiz*/,
        jlong handle) {
    auto *session = reinterpret_cast<SiprexLlamaSession *>(handle);
    if (!session) return to_jstring_safe(env, "");
    return to_jstring_safe(env, session->model_desc);
}

JNIEXPORT void JNICALL
Java_com_example_offline_LlamaNativeBridge_nativeRequestStop(
        JNIEnv * /*env*/,
        jobject /*thiz*/,
        jlong handle) {
    auto *session = reinterpret_cast<SiprexLlamaSession *>(handle);
    if (session) {
        session->stop_requested.store(true, std::memory_order_relaxed);
    }
}

JNIEXPORT void JNICALL
Java_com_example_offline_LlamaNativeBridge_nativeClearContext(
        JNIEnv * /*env*/,
        jobject /*thiz*/,
        jlong handle) {
    auto *session = reinterpret_cast<SiprexLlamaSession *>(handle);
    if (!session) return;
    session->stop_requested.store(true, std::memory_order_relaxed);
    std::lock_guard<std::mutex> lock(session->op_mutex);
    if (session->ctx) {
        llama_memory_clear(llama_get_memory(session->ctx), true);
    }
    session->cur_pos = 0;
    session->stop_requested.store(false, std::memory_order_relaxed);
}

JNIEXPORT jstring JNICALL
Java_com_example_offline_LlamaNativeBridge_nativeGenerateStream(
        JNIEnv *env,
        jobject /*thiz*/,
        jlong handle,
        jstring j_system_prompt,
        jstring j_user_prompt,
        jint max_tokens,
        jfloat temperature,
        jfloat top_p,
        jint top_k,
        jobject callback) {
    auto *session = reinterpret_cast<SiprexLlamaSession *>(handle);
    if (!session || !session->ctx || !session->vocab || !session->batch) {
        set_last_error("Invalid native engine handle");
        return to_jstring_safe(env, "");
    }

    std::lock_guard<std::mutex> lock(session->op_mutex);
    session->stop_requested.store(false, std::memory_order_relaxed);

    // Clear KV cache per request for predictable bounded memory on mobile devices
    llama_memory_clear(llama_get_memory(session->ctx), true);
    session->cur_pos = 0;

    std::string system_prompt;
    if (j_system_prompt) {
        const char *sys_c = env->GetStringUTFChars(j_system_prompt, nullptr);
        if (sys_c) system_prompt.assign(sys_c);
        env->ReleaseStringUTFChars(j_system_prompt, sys_c);
    }

    std::string user_prompt;
    if (j_user_prompt) {
        const char *usr_c = env->GetStringUTFChars(j_user_prompt, nullptr);
        if (usr_c) user_prompt.assign(usr_c);
        env->ReleaseStringUTFChars(j_user_prompt, usr_c);
    }

    const std::string formatted = format_single_turn_prompt(session->model, system_prompt, user_prompt);
    std::vector<llama_token> prompt_tokens = tokenize_string(session->vocab, formatted, true, true);
    if (prompt_tokens.empty()) {
        set_last_error("Prompt tokenization produced 0 tokens");
        return to_jstring_safe(env, "");
    }

    const int32_t safe_max_tokens = std::max(1, std::min(static_cast<int32_t>(max_tokens), 1024));
    const int32_t max_prompt_tokens = std::max(32, static_cast<int32_t>(session->n_ctx) - safe_max_tokens - 16);
    if (static_cast<int32_t>(prompt_tokens.size()) > max_prompt_tokens) {
        // Preserve the system/user opening header and the exact assistant turn + non-thinking suffix
        const std::vector<llama_token> suffix_tokens =
                tokenize_string(session->vocab, format_assistant_suffix(session->model), false, true);
        const int32_t suffix_len = std::min<int32_t>(
                static_cast<int32_t>(suffix_tokens.size()),
                max_prompt_tokens / 2);
        const int32_t head_len = std::max(1, max_prompt_tokens - suffix_len);
        std::vector<llama_token> truncated;
        truncated.reserve(static_cast<size_t>(head_len + suffix_len));
        truncated.insert(truncated.end(), prompt_tokens.begin(), prompt_tokens.begin() + head_len);
        if (suffix_len > 0) {
            truncated.insert(
                    truncated.end(),
                    suffix_tokens.end() - suffix_len,
                    suffix_tokens.end());
        }
        prompt_tokens.swap(truncated);
    }

    const int32_t prompt_rc = decode_prompt_tokens(session, prompt_tokens);
    if (prompt_rc != 0) {
        return to_jstring_safe(env, "");
    }

    auto sparams = llama_sampler_chain_default_params();
    llama_sampler *sampler = llama_sampler_chain_init(sparams);
    if (temperature <= 0.01f) {
        llama_sampler_chain_add(sampler, llama_sampler_init_greedy());
    } else {
        llama_sampler_chain_add(
                sampler,
                llama_sampler_init_penalties(
                        llama_vocab_n_tokens(session->vocab),
                        64,     // penalty_last_n
                        1.12f,  // penalty_repeat (stops observed Arabic/code loops)
                        0.0f,   // penalty_freq
                        0.10f)); // penalty_present
        llama_sampler_chain_add(sampler, llama_sampler_init_top_k(top_k > 0 ? top_k : 40));
        llama_sampler_chain_add(sampler, llama_sampler_init_top_p(top_p > 0.0f && top_p <= 1.0f ? top_p : 0.9f, 1));
        llama_sampler_chain_add(sampler, llama_sampler_init_temp(temperature));
        llama_sampler_chain_add(sampler, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));
    }

    jmethodID on_token_method = nullptr;
    if (callback != nullptr) {
        jclass cb_cls = env->GetObjectClass(callback);
        if (cb_cls != nullptr) {
            on_token_method = env->GetMethodID(cb_cls, "onToken", "(Ljava/lang/String;)Z");
            env->DeleteLocalRef(cb_cls);
        }
    }

    std::string full_output;
    std::string utf8_buffer;
    const int32_t ctx_limit = static_cast<int32_t>(session->n_ctx) - 4;

    for (int32_t generated = 0; generated < safe_max_tokens; ++generated) {
        if (session->stop_requested.load(std::memory_order_relaxed)) {
            break;
        }
        if (session->cur_pos >= ctx_limit) {
            break;
        }

        const llama_token next_tok = llama_sampler_sample(sampler, session->ctx, -1);
        llama_sampler_accept(sampler, next_tok);

        if (llama_vocab_is_eog(session->vocab, next_tok)) {
            break;
        }

        const std::string piece = token_to_piece(session->vocab, next_tok);
        if (!piece.empty()) {
            utf8_buffer += piece;
            if (is_valid_utf8(utf8_buffer) || utf8_buffer.size() >= 6) {
                full_output += utf8_buffer;
                if (callback != nullptr && on_token_method != nullptr) {
                    jstring j_chunk = to_jstring_safe(env, utf8_buffer);
                    jboolean keep_going = env->CallBooleanMethod(callback, on_token_method, j_chunk);
                    env->DeleteLocalRef(j_chunk);
                    if (env->ExceptionCheck()) {
                        env->ExceptionClear();
                        session->stop_requested.store(true, std::memory_order_relaxed);
                        break;
                    }
                    if (!keep_going) {
                        session->stop_requested.store(true, std::memory_order_relaxed);
                        break;
                    }
                }
                utf8_buffer.clear();
            }
        }

        llama_batch_ext_clear(session->batch);
        const int32_t idx = llama_batch_ext_add_token(session->batch, 0, next_tok);
        if (idx < 0) break;
        const llama_pos pos = session->cur_pos;
        llama_batch_ext_set_pos(session->batch, idx, &pos);
        llama_batch_ext_set_output_logits(session->batch, idx, true);

        const int32_t dec_rc = llama_process(session->ctx, LLAMA_PROCESS_TYPE_DECODE, session->batch);
        if (dec_rc != 0) {
            if (!session->stop_requested.load(std::memory_order_relaxed)) {
                set_last_error("llama_process(gen) failed with code " + std::to_string(dec_rc));
            }
            break;
        }
        session->cur_pos += 1;
    }

    // Flush any remaining valid UTF-8 characters
    if (!utf8_buffer.empty() && is_valid_utf8(utf8_buffer)) {
        full_output += utf8_buffer;
    }

    llama_sampler_free(sampler);
    return to_jstring_safe(env, full_output);
}

JNIEXPORT void JNICALL
Java_com_example_offline_LlamaNativeBridge_nativeFreeModel(
        JNIEnv * /*env*/,
        jobject /*thiz*/,
        jlong handle) {
    auto *session = reinterpret_cast<SiprexLlamaSession *>(handle);
    if (!session) return;
    session->stop_requested.store(true, std::memory_order_relaxed);
    {
        std::lock_guard<std::mutex> lock(session->op_mutex);
        // Ensure active inference has exited before destroying native state
    }
    delete session;
}

JNIEXPORT void JNICALL
Java_com_example_offline_LlamaNativeBridge_nativeShutdownBackend(
        JNIEnv * /*env*/,
        jobject /*thiz*/) {
    std::lock_guard<std::mutex> lock(g_init_mutex);
    if (g_backend_initialized.load()) {
        llama_backend_free();
        g_backend_initialized.store(false);
    }
}

} // extern "C"
