/*
 * POPOPX Android - JNI marshaling for the shared PECS C core identity predicate
 * and Ed25519 verifier.
 *
 * The ONLY job of this file is marshaling. The eligibility decision is made by
 * popopx_ed25519_public_key_eligible() and every signature decision by
 * popopx_ed25519_verify(), both from popopx-embedded/core, compiled into this
 * library from source (there is no second Ed25519 implementation on Android).
 *
 * nativeEligible return contract, stable across C -> JNI -> Kotlin:
 *   0                     eligible
 *   1..8                  ineligible, value == popopx_ed25519_key_reason_t
 *   -1                    marshaling failure (null array / oversized length)
 *
 * nativeVerify return contract:
 *   0                     signature valid (POPOPX_OK)
 *   1                     signature rejected by the core
 *   -1                    marshaling failure (null/sized array off contract,
 *                         message past PECS_JNI_MSG_MAX)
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
#define PECS_JNI_PUB_LEN 32
#define PECS_JNI_SIG_LEN 64
#define PECS_JNI_MSG_MAX 4096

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

JNIEXPORT jint JNICALL
Java_chat_popopx_common_embedded_PopopxPecsIdentityJni_nativeVerify(
    JNIEnv *env, jobject thiz, jbyteArray public_key, jbyteArray message,
    jbyteArray signature)
{
    uint8_t pk[PECS_JNI_PUB_LEN];
    uint8_t sig[PECS_JNI_SIG_LEN];
    uint8_t msg[PECS_JNI_MSG_MAX];
    jsize pk_len, msg_len, sig_len;

    (void)thiz;
    if (!public_key || !message || !signature)
        return -1;
    pk_len = (*env)->GetArrayLength(env, public_key);
    sig_len = (*env)->GetArrayLength(env, signature);
    msg_len = (*env)->GetArrayLength(env, message);
    if (pk_len != PECS_JNI_PUB_LEN || sig_len != PECS_JNI_SIG_LEN)
        return -1;
    if (msg_len < 0 || msg_len > (jsize)PECS_JNI_MSG_MAX)
        return -1;
    (*env)->GetByteArrayRegion(env, public_key, 0, pk_len, (jbyte *)pk);
    (*env)->GetByteArrayRegion(env, signature, 0, sig_len, (jbyte *)sig);
    if (msg_len > 0)
        (*env)->GetByteArrayRegion(env, message, 0, msg_len, (jbyte *)msg);
    if (popopx_ed25519_verify(pk, msg, (size_t)msg_len, sig) == POPOPX_OK)
        return 0;
    return 1;
}
