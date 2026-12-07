/*
 * POPOPX Android - JNI marshaling for the shared PECS C core identity predicate.
 *
 * The ONLY job of this file is marshaling. The eligibility decision is made by
 * popopx_ed25519_public_key_eligible() from popopx-embedded/core/ed25519.c,
 * compiled into this library from source (there is no second Ed25519
 * implementation on Android).
 *
 * Return contract, stable across C -> JNI -> Kotlin:
 *   0                     eligible
 *   1..8                  ineligible, value == popopx_ed25519_key_reason_t
 *   -1                    marshaling failure (null array / oversized length)
 *
 * SPDX-License-Identifier: MIT
 * Copyright (c) 2026 POPOPX
 */
#include <jni.h>
#include <stddef.h>
#include <stdint.h>

#include "popopx/pecs.h"
#include "popopx/pecs_crypto.h"

#define PECS_JNI_BUF_MAX 64

JNIEXPORT jint JNICALL
Java_chat_popopx_common_embedded_PopopxPecsIdentityJni_nativeEligible(
    JNIEnv *env, jobject thiz, jbyteArray key)
{
    uint8_t buf[PECS_JNI_BUF_MAX];
    popopx_ed25519_key_reason_t reason = POPOPX_ED25519_KEY_INTERNAL;
    jsize len;
    int rc;

    (void)thiz;
    if (!key)
        return -1;
    len = (*env)->GetArrayLength(env, key);
    if (len < 0 || len > (jsize)PECS_JNI_BUF_MAX)
        return -1;
    if (len > 0)
        (*env)->GetByteArrayRegion(env, key, 0, len, (jbyte *)buf);
    rc = popopx_ed25519_public_key_eligible(buf, (size_t)len, &reason);
    if (rc == POPOPX_OK)
        return 0;
    if ((int)reason <= 0 || reason > POPOPX_ED25519_KEY_INTERNAL)
        return (jint)POPOPX_ED25519_KEY_INTERNAL;
    return (jint)reason;
}
