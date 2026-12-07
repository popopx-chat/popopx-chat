/*
 * popopx_mnn_jni.cpp — the JNI seam between chat.popopx.common.localai.PopopxMnnJni and the
 * Alibaba MNN LLM engine (transformers/llm), written against MNN 3.6.2 exactly the way the
 * desktop shim verifies it (cpp/desktop/mnn/popopx_mnn_jni.cpp, E2E-passed on Metal+CPU):
 *
 *  - The path handed to Llm::createLLM is the model DIRECTORY and it ends with '/' — LlmConfig
 *    concatenates file names onto that base directory without a separator, so the slash is
 *    load-bearing (without it the engine looks for "...qwen3-int4llm.mnn" and fails not-found).
 *  - The tokenizer entry is merged through set_config's JSON-string overload. The catalog models
 *    ship tokenizer.mtok while MNN's default key names tokenizer.txt; the Kotlin side resolves
 *    which name applies (and the backend) and passes the finished JSON down — the construction
 *    lives where the unit tests can pin it, since gradle never compiles this file.
 *  - Backend iteration (vulkan → opencl → cpu) is owned by the Kotlin bridge: MNN builds the
 *    backend during load(), so one nativeCreate() is one attempt, and the first success wins.
 *
 * The Kotlin side probes System.loadLibrary("popopx-mnn") ONCE and reports DORMANT_BRIDGE when
 * the library is absent (scripts/android/build-mnn-android.sh produces it), so an APK without
 * the artifact is a rules-only build and nothing here is reachable.
 *
 * Every entry point is wrapped: a C++ exception must never unwind into the JVM.
 */

#include <jni.h>
#include <android/log.h>

#include <llm/llm.hpp>

#include <mutex>
#include <sstream>
#include <string>

namespace {

constexpr const char *kLogTag = "popopx-mnn";

struct PopopxLlmHandle {
  MNN::Transformer::Llm *llm = nullptr;
  // The Kotlin engine serialises every completion under its own lock; this one keeps the native
  // seam safe on its own terms (the 30-second reclaimer may release from another thread).
  std::mutex mutex;
};

PopopxLlmHandle *handleOf(jlong raw) {
  return reinterpret_cast<PopopxLlmHandle *>(raw);
}

std::string toStdString(JNIEnv *env, jstring value) {
  if (value == nullptr) return std::string();
  const char *chars = env->GetStringUTFChars(value, nullptr);
  std::string out = chars != nullptr ? std::string(chars) : std::string();
  if (chars != nullptr) env->ReleaseStringUTFChars(value, chars);
  return out;
}

}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_chat_popopx_common_localai_PopopxMnnJni_nativeCreate(JNIEnv *env, jobject /*self*/, jstring modelDirectory, jstring configJson) {
  try {
    std::string directory = toStdString(env, modelDirectory);
    const std::string config = toStdString(env, configJson);
    if (directory.empty() || config.empty()) return 0;
    // Defensive re-check of the load-bearing slash; normalisation is idempotent.
    if (directory.back() != '/') directory += '/';
    auto *llm = MNN::Transformer::Llm::createLLM(directory);
    if (llm == nullptr) {
      __android_log_print(ANDROID_LOG_WARN, kLogTag, "cannot open the model directory: %s", directory.c_str());
      return 0;
    }
    llm->set_config(config);
    if (!llm->load()) {
      __android_log_print(ANDROID_LOG_WARN, kLogTag, "load failed with config %s", config.c_str());
      MNN::Transformer::Llm::destroy(llm);
      return 0;
    }
    auto *handle = new PopopxLlmHandle();
    handle->llm = llm;
    return reinterpret_cast<jlong>(handle);
  } catch (...) {
    __android_log_print(ANDROID_LOG_ERROR, kLogTag, "create threw");
    return 0;
  }
}

JNIEXPORT jstring JNICALL
Java_chat_popopx_common_localai_PopopxMnnJni_nativeGenerate(JNIEnv *env, jobject /*self*/, jlong handle, jstring prompt, jint maxTokens) {
  PopopxLlmHandle *state = handleOf(handle);
  if (state == nullptr || state->llm == nullptr) return nullptr;
  try {
    const std::string input = toStdString(env, prompt);
    if (input.empty() || maxTokens <= 0) return nullptr;
    std::ostringstream out;
    {
      std::lock_guard<std::mutex> guard(state->mutex);
      state->llm->response(input, &out, nullptr, static_cast<int>(maxTokens));
    }
    const std::string answer = out.str();
    if (answer.empty()) return nullptr;
    return env->NewStringUTF(answer.c_str());
  } catch (...) {
    __android_log_print(ANDROID_LOG_ERROR, kLogTag, "generate threw");
    return nullptr;
  }
}

JNIEXPORT void JNICALL
Java_chat_popopx_common_localai_PopopxMnnJni_nativeReset(JNIEnv * /*env*/, jobject /*self*/, jlong handle) {
  PopopxLlmHandle *state = handleOf(handle);
  if (state == nullptr || state->llm == nullptr) return;
  try {
    std::lock_guard<std::mutex> guard(state->mutex);
    state->llm->reset();
  } catch (...) {
    __android_log_print(ANDROID_LOG_ERROR, kLogTag, "reset threw");
  }
}

JNIEXPORT void JNICALL
Java_chat_popopx_common_localai_PopopxMnnJni_nativeRelease(JNIEnv * /*env*/, jobject /*self*/, jlong handle) {
  PopopxLlmHandle *state = handleOf(handle);
  if (state == nullptr) return;
  try {
    {
      std::lock_guard<std::mutex> guard(state->mutex);
      // Destroy the engine while holding the lock, so a concurrent generate cannot observe a
      // half-destroyed runtime; the Kotlin bridge drops its handle before anything can call again.
      if (state->llm != nullptr) {
        state->llm->reset();
        MNN::Transformer::Llm::destroy(state->llm);
        state->llm = nullptr;
      }
    }
  } catch (...) {
    __android_log_print(ANDROID_LOG_ERROR, kLogTag, "release threw");
  }
  delete state;
}

}  // extern "C"
