/*
 * popopx_mnn_jni.cpp — the JNI seam between chat.popopx.common.localai.PopopxMnnJni and the
 * Alibaba MNN LLM engine (transformers/llm). Mirrors the cactus shim's discipline: thin, one
 * long-lived handle per load, no state that outlives an explicit release.
 *
 * The Kotlin side (`PopopxMnnJni` in common/src/androidMain) probes System.loadLibrary("popopx-mnn")
 * ONCE and reports the engine as DORMANT_BRIDGE when the library is absent, so an APK built
 * without running scripts/android/build-mnn-android.sh is a rules-only build that says so —
 * nothing in this file is reachable in that case.
 *
 * Backend order is Vulkan → OpenCL → CPU, the brief's "hardware acceleration with a guaranteed
 * floor": the same model directory is attempted under each backend override and the first load
 * that succeeds wins. config.json supplies everything else (threads, precision, mrope).
 *
 * API pinning: this file is written against MNN's transformers/llm API (Llm::createLLM / load /
 * set_config / response / reset). The build script pins an exact MNN ref and compiles this file
 * against the headers of that checkout, so upstream drift fails the native build loudly instead
 * of surfacing on a phone. The file is intentionally not compiled by the app's gradle build
 * (CMakeLists.txt next to it explains the one-line packaging guard).
 */

#include <jni.h>
#include <android/log.h>

#include <llm/llm.hpp>
#include <memory>
#include <mutex>
#include <string>

namespace {

constexpr const char *kLogTag = "popopx-mnn";

struct PopopxLlmHandle {
  std::unique_ptr<MNN::Transformer::Llm> llm;
  // The Kotlin engine serialises every completion under its own lock; this one keeps the native
  // seam safe on its own terms (the 30-second reclaimer may release from another thread).
  std::mutex mutex;
};

PopopxLlmHandle *handleOf(jlong raw) {
  return reinterpret_cast<PopopxLlmHandle *>(raw);
}

jlong createWithBackend(const std::string &configPath, const char *backend) {
  auto llm = std::unique_ptr<MNN::Transformer::Llm>(MNN::Transformer::Llm::createLLM(configPath));
  if (!llm) return 0;
  std::map<std::string, std::string> config;
  config["backend_type"] = backend;
  llm->set_config(config);
  if (!llm->load()) {
    __android_log_print(ANDROID_LOG_WARN, kLogTag, "backend %s failed to load", backend);
    return 0;
  }
  __android_log_print(ANDROID_LOG_INFO, kLogTag, "loaded with backend %s", backend);
  auto *handle = new PopopxLlmHandle();
  handle->llm = std::move(llm);
  return reinterpret_cast<jlong>(handle);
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
Java_chat_popopx_common_localai_PopopxMnnJni_nativeCreate(JNIEnv *env, jobject /*self*/, jstring modelDirectory) {
  const std::string directory = toStdString(env, modelDirectory);
  if (directory.empty()) return 0;
  const std::string configPath = directory + "/config.json";

  for (const char *backend : {"vulkan", "opencl", "cpu"}) {
    jlong handle = createWithBackend(configPath, backend);
    if (handle != 0) return handle;
  }
  __android_log_print(ANDROID_LOG_ERROR, kLogTag, "no backend could load %s", configPath.c_str());
  return 0;
}

JNIEXPORT jstring JNICALL
Java_chat_popopx_common_localai_PopopxMnnJni_nativeGenerate(JNIEnv *env, jobject /*self*/, jlong handle, jstring prompt, jint maxTokens) {
  PopopxLlmHandle *state = handleOf(handle);
  if (state == nullptr || state->llm == nullptr) return nullptr;
  const std::string input = toStdString(env, prompt);
  if (input.empty() || maxTokens <= 0) return nullptr;
  std::string output;
  {
    std::lock_guard<std::mutex> guard(state->mutex);
    state->llm->response(input, &output, static_cast<int>(maxTokens));
  }
  if (output.empty()) return nullptr;
  return env->NewStringUTF(output.c_str());
}

JNIEXPORT void JNICALL
Java_chat_popopx_common_localai_PopopxMnnJni_nativeReset(JNIEnv *env, jobject /*self*/, jlong handle) {
  (void) env;
  PopopxLlmHandle *state = handleOf(handle);
  if (state == nullptr || state->llm == nullptr) return;
  std::lock_guard<std::mutex> guard(state->mutex);
  state->llm->reset();
}

JNIEXPORT void JNICALL
Java_chat_popopx_common_localai_PopopxMnnJni_nativeRelease(JNIEnv *env, jobject /*self*/, jlong handle) {
  (void) env;
  PopopxLlmHandle *state = handleOf(handle);
  if (state == nullptr) return;
  {
    std::lock_guard<std::mutex> guard(state->mutex);
    // Destroy the engine while holding the lock, so a concurrent generate cannot observe a
    // half-destroyed runtime; the Kotlin bridge drops its handle before anything can call again.
    state->llm.reset();
  }
  delete state;
}

}  // extern "C"
