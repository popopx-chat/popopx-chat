#include <jni.h>
#include <stddef.h>

#include "popopx_presets.h"

/*
 * The JNI seam: chat.popopx.common.platform.CoreKt.popopxGluePresetUri (Core.kt, next to chatParseServer).
 * The plaintext exists only for the duration of one call - it is wiped before the buffer is freed.
 */

JNIEXPORT jstring JNICALL
Java_chat_popopx_common_platform_CoreKt_popopxGluePresetUri(JNIEnv *env, __unused jclass clazz, jint kind) {
  char *buffer = NULL;
  size_t len = 0;
  if (popopx_preset_decode((int)kind, &buffer, &len) != 0) return NULL;
  jstring result = (*env)->NewStringUTF(env, buffer);
  popopx_preset_free(buffer, len);
  return result;
}
