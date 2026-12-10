// JNI bridge between chat.popopx.desktop.localai.PopopxMnnJni and the MNN LLM runtime.
//
// The runtime is statically linked into libpopopx-mnn.dylib by scripts/desktop/build-mnn-mac.sh,
// so the packaged app carries exactly one extra file. Every entry point is wrapped: a C++
// exception must never unwind into the JVM, and the last error is reported through
// nativeLastError() instead of a crash.

#include <jni.h>

#include <llm/llm.hpp>

#include <mutex>
#include <sstream>
#include <string>
#include <unistd.h>

namespace {

thread_local std::string g_lastError;

void setLastError(const std::string& message) {
  g_lastError = message;
  // MNN's own logger is chatty; the reader is the settings page, which needs one sentence.
}

std::string fromJava(JNIEnv* env, jstring value) {
  if (value == nullptr) return {};
  const char* chars = env->GetStringUTFChars(value, nullptr);
  if (chars == nullptr) return {};
  std::string copy(chars);
  env->ReleaseStringUTFChars(value, chars);
  return copy;
}

// Returns a loaded Llm instance or nullptr; retries on CPU when the Metal path fails.
MNN::Transformer::Llm* createAndLoad(const std::string& modelDir, int threads) {
  if (threads <= 0) threads = 4;
  // LlmConfig treats a suffix-less path as base_dir_ and concatenates file names onto it
  // without a separator, so the trailing slash is load-bearing: without it the engine looks
  // for "...qwen3-1.7b-int4llm.mnn" and fails with "file not found".
  std::string base = modelDir;
  if (!base.empty() && base.back() != '/') base += '/';
  // The catalog models ship tokenizer.mtok; MNN's default key names tokenizer.txt. Measured
  // from the pinned repositories, not guessed — override only when the file is actually there.
  const std::string tokenizerEntry =
      "\"tokenizer_file\":\"" +
      std::string(::access((base + "tokenizer.mtok").c_str(), R_OK) == 0 ? "tokenizer.mtok"
                                                                         : "tokenizer.txt") +
      "\",";
  // The Qwen3 thinking guard at the config layer, the same jinja context switch iOS and Android
  // measured: with enable_thinking=false the chat template itself takes the disabled-thinking
  // branch, so the model is not asked to reason at all — /no_think and "think":false only advise.
  // Both backends carry it: a metal failure falls back to cpu on the same guard.
  const std::string thinkingGuardEntry =
      "\"jinja\":{\"context\":{\"enable_thinking\":false}},";
  auto* llm = MNN::Transformer::Llm::createLLM(base);
  if (llm == nullptr) {
    setLastError("cannot open the model directory: " + base);
    return nullptr;
  }
  // The shipped config.json asks for cpu/4 threads; override before load, which is where the
  // backend is created (llm.cpp initRuntime reads backend_type at load time).
  const std::string metalConfig =
      "{" + tokenizerEntry + thinkingGuardEntry + "\"backend_type\":\"metal\",\"thread_num\":" +
      std::to_string(threads) + "}";
  llm->set_config(metalConfig);
  if (llm->load()) return llm;

  setLastError("metal load failed, retrying on cpu");
  MNN::Transformer::Llm::destroy(llm);
  llm = MNN::Transformer::Llm::createLLM(base);
  if (llm == nullptr) {
    setLastError("cannot reopen the model directory after a metal failure: " + base);
    return nullptr;
  }
  const std::string cpuConfig =
      "{" + tokenizerEntry + thinkingGuardEntry + "\"backend_type\":\"cpu\",\"thread_num\":" +
      std::to_string(threads) + "}";
  llm->set_config(cpuConfig);
  if (llm->load()) return llm;

  setLastError("load failed on both metal and cpu backends for: " + base);
  MNN::Transformer::Llm::destroy(llm);
  return nullptr;
}

}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_chat_popopx_desktop_localai_PopopxMnnJni_nativeCreate(JNIEnv* env, jobject /*thiz*/,
                                                           jstring modelDir, jint threads) {
  g_lastError.clear();
  try {
    auto* llm = createAndLoad(fromJava(env, modelDir), static_cast<int>(threads));
    return reinterpret_cast<jlong>(llm);
  } catch (const std::exception& e) {
    setLastError(std::string("mnn create threw: ") + e.what());
  } catch (...) {
    setLastError("mnn create threw an unknown exception");
  }
  return 0;
}

JNIEXPORT jstring JNICALL
Java_chat_popopx_desktop_localai_PopopxMnnJni_nativeGenerate(JNIEnv* env, jobject /*thiz*/,
                                                             jlong handle, jstring prompt,
                                                             jint maxNewTokens) {
  auto* llm = reinterpret_cast<MNN::Transformer::Llm*>(handle);
  if (llm == nullptr) {
    setLastError("generate called on a released handle");
    return env->NewStringUTF("");
  }
  try {
    std::ostringstream out;
    llm->response(fromJava(env, prompt), &out, nullptr, static_cast<int>(maxNewTokens));
    return env->NewStringUTF(out.str().c_str());
  } catch (const std::exception& e) {
    setLastError(std::string("mnn generate threw: ") + e.what());
  } catch (...) {
    setLastError("mnn generate threw an unknown exception");
  }
  return env->NewStringUTF("");
}

JNIEXPORT void JNICALL
Java_chat_popopx_desktop_localai_PopopxMnnJni_nativeRelease(JNIEnv* /*env*/, jobject /*thiz*/,
                                                            jlong handle) {
  auto* llm = reinterpret_cast<MNN::Transformer::Llm*>(handle);
  if (llm == nullptr) return;
  try {
    llm->reset();
  } catch (...) {
    // Reset only frees the conversation; destroying below is what must happen.
  }
  try {
    MNN::Transformer::Llm::destroy(llm);
  } catch (...) {
    setLastError("mnn release threw");
  }
}

JNIEXPORT jstring JNICALL
Java_chat_popopx_desktop_localai_PopopxMnnJni_nativeLastError(JNIEnv* env, jobject /*thiz*/) {
  return env->NewStringUTF(g_lastError.c_str());
}

}  // extern "C"
