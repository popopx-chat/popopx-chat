#include <jni.h>
#include <stdlib.h>

#include "PopopxPresetNodes.h"

// Returns the decoded payload on success, NULL when the buffer needs to grow
// (the -2 capacity probe) and "" for any decode failure, so the Kotlin side
// can tell "retry bigger" apart from "give up". The intermediate buffer is
// wiped with volatile stores before free.
JNIEXPORT jstring JNICALL
Java_chat_popopx_common_cfgsec_PopopxPresetNodesKt_popopxGluePresetNodes(
    JNIEnv *env, jclass clazz, jint kind, jint capacity) {
  (void) clazz;
  if (capacity < 2) return NULL;
  char *buf = (char *) malloc((size_t) capacity);
  if (buf == NULL) return NULL;
  const int rc = popopx_preset_nodes_copy((int) kind, buf, (size_t) capacity);
  jstring result = NULL;
  if (rc == 0) {
    result = (*env)->NewStringUTF(env, buf);
  } else if (rc != -2) {
    result = (*env)->NewStringUTF(env, "");
  }
  volatile char *wipe = (volatile char *) buf;
  for (size_t i = 0; i < (size_t) capacity; i++) wipe[i] = 0;
  free(buf);
  return result;
}
