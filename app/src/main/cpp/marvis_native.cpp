// Marvis native core. Deliberately small: only two jobs live in C++.
//   1. Skill / utility-key vault: key assembly + AES-256-GCM decryption, in RAM only.
//   2. Audio DSP: RMS and the far-field gain / noise-floor stage (called 50 times a second).
// Everything else (UI, Accessibility, orchestration) is Kotlin, which keeps JNI overhead near zero.
#include <jni.h>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <vector>

#include "aes_gcm.h"
#include "vault_keys.h"   // MV_A, MV_B, MV_C, MV_D: key shares, random on every build

namespace {

constexpr size_t kHeader = 4 + 1 + 12;    // "MVLT" + version + IV
constexpr size_t kTag = 16;
constexpr size_t kMaxBlob = 4u * 1024 * 1024;

inline uint8_t rotl8(uint8_t x, int s) { return static_cast<uint8_t>((x << s) | (x >> (8 - s))); }

/** The AES key never exists in storage: it is rebuilt from four shares each time, used, and wiped. */
void assemble_key(uint8_t out[32]) {
    for (int i = 0; i < 32; i++) {
        out[i] = static_cast<uint8_t>(MV_A[i] ^ MV_B[(i * 7 + 3) & 31] ^ rotl8(MV_C[i], 3) ^ MV_D[(i * 5 + 1) & 31]);
    }
}

/** blob = "MVLT" | version(1) | iv(12) | ciphertext | tag(16). The asset name is the authenticated data. */
bool decrypt_blob(const uint8_t *blob, size_t len, const char *name, std::vector<uint8_t> &plain) {
    if (len < kHeader + kTag || len > kMaxBlob) return false;
    if (memcmp(blob, "MVLT", 4) != 0 || blob[4] != 1) return false;
    size_t ct_len = len - kHeader - kTag;
    plain.assign(ct_len ? ct_len : 1, 0);
    uint8_t key[32];
    assemble_key(key);
    bool ok = mv::gcm256_decrypt(key, blob + 5, reinterpret_cast<const uint8_t *>(name), strlen(name),
                                 blob + kHeader, ct_len, blob + kHeader + ct_len, plain.data());
    mv::secure_zero(key, sizeof(key));
    if (!ok) { mv::secure_zero(plain.data(), plain.size()); plain.clear(); return false; }
    plain.resize(ct_len);
    return true;
}

/** Far-field stage for one 20 ms frame: tracks room noise, steers the gain, writes 16-bit little-endian PCM. */
float dsp_process(const int16_t *in, int n, uint8_t *out, float *state) {
    double sum = 0;
    for (int i = 0; i < n; i++) sum += static_cast<double>(in[i]) * in[i];
    float rms = n > 0 ? static_cast<float>(std::sqrt(sum / n)) : 0.f;
    float &gain = state[0], &floor = state[1], &speech = state[2];
    if (rms < floor * 1.6f) floor = floor * 0.98f + rms * 0.02f;           // slowly learn the room noise
    if (floor < 30.f) floor = 30.f; else if (floor > 3000.f) floor = 3000.f;
    float thr = floor * 2.f > 120.f ? floor * 2.f : 120.f;
    if (rms > thr) {                                                        // speech: steer toward a good level
        speech += 1.f;
        float target = rms > 0.f ? 3200.f / rms : 12.f;
        if (target < 1.f) target = 1.f; else if (target > 12.f) target = 12.f;
        gain += (target - gain) * 0.08f;
    } else {
        gain += (3.f - gain) * 0.01f;                                       // silence: relax to the resting boost
    }
    for (int i = 0; i < n; i++) {
        int v = static_cast<int>(in[i] * gain);
        if (v > 32767) v = 32767; else if (v < -32768) v = -32768;
        out[2 * i] = static_cast<uint8_t>(v & 0xFF);
        out[2 * i + 1] = static_cast<uint8_t>((v >> 8) & 0xFF);
    }
    return rms;
}

float rms_pcm16(const uint8_t *p, int bytes) {
    int n = bytes / 2;
    if (n <= 0) return 0.f;
    double sum = 0;
    for (int i = 0; i < n; i++) {
        int16_t s = static_cast<int16_t>(p[2 * i] | (p[2 * i + 1] << 8));
        sum += static_cast<double>(s) * s;
    }
    return static_cast<float>(std::sqrt(sum / n));
}

}  // namespace

#ifndef MV_TEST_NO_JNI
extern "C" {

JNIEXPORT jbyteArray JNICALL
Java_com_marvis_ai_core_security_NativeVault_nativeDecrypt(JNIEnv *env, jobject, jstring jname, jbyteArray jdata) {
    if (jname == nullptr || jdata == nullptr) return nullptr;
    jsize len = env->GetArrayLength(jdata);
    if (len < 0 || static_cast<size_t>(len) > kMaxBlob) return nullptr;
    std::vector<uint8_t> blob(static_cast<size_t>(len));
    env->GetByteArrayRegion(jdata, 0, len, reinterpret_cast<jbyte *>(blob.data()));
    const char *name = env->GetStringUTFChars(jname, nullptr);
    if (name == nullptr) return nullptr;
    std::vector<uint8_t> plain;
    bool ok = decrypt_blob(blob.data(), blob.size(), name, plain);
    env->ReleaseStringUTFChars(jname, name);
    jbyteArray result = nullptr;
    if (ok) {
        result = env->NewByteArray(static_cast<jsize>(plain.size()));
        if (result != nullptr) env->SetByteArrayRegion(result, 0, static_cast<jsize>(plain.size()), reinterpret_cast<const jbyte *>(plain.data()));
    }
    mv::secure_zero(plain.data(), plain.size());      // the native copy is wiped before returning
    return result;
}

JNIEXPORT jfloat JNICALL
Java_com_marvis_ai_core_audio_NativeDsp_rmsPcm16(JNIEnv *env, jobject, jbyteArray pcm, jint bytes) {
    if (pcm == nullptr || bytes <= 0 || bytes > env->GetArrayLength(pcm)) return 0.f;
    std::vector<uint8_t> buf(static_cast<size_t>(bytes));
    env->GetByteArrayRegion(pcm, 0, bytes, reinterpret_cast<jbyte *>(buf.data()));
    return rms_pcm16(buf.data(), bytes);
}

JNIEXPORT jfloat JNICALL
Java_com_marvis_ai_core_audio_NativeDsp_processFrame(JNIEnv *env, jobject, jshortArray frame, jint n, jbyteArray out, jfloatArray state) {
    if (frame == nullptr || out == nullptr || state == nullptr || n <= 0 || n > 4800) return 0.f;
    if (env->GetArrayLength(frame) < n || env->GetArrayLength(out) < 2 * n || env->GetArrayLength(state) < 3) return 0.f;
    int16_t in[4800];
    uint8_t buf[9600];
    float st[3];
    env->GetShortArrayRegion(frame, 0, n, reinterpret_cast<jshort *>(in));
    env->GetFloatArrayRegion(state, 0, 3, st);
    float rms = dsp_process(in, n, buf, st);
    env->SetByteArrayRegion(out, 0, 2 * n, reinterpret_cast<const jbyte *>(buf));
    env->SetFloatArrayRegion(state, 0, 3, st);
    return rms;
}

}  // extern "C"
#endif
