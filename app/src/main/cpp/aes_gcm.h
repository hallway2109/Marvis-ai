// AES-256-GCM (decrypt only) with no dependencies. Small, constant-time tag compare, wipes its own state.
#pragma once
#include <cstddef>
#include <cstdint>

namespace mv {

/** Wipes memory in a way the optimiser may not remove. */
void secure_zero(void *p, size_t n);

/**
 * Decrypts and AUTHENTICATES AES-256-GCM data.
 *  key: 32 bytes, iv: 12 bytes, ct: ciphertext (without tag), tag: 16 bytes, out: ct_len bytes.
 * Returns false (and zeroes `out`) when the tag does not match: tampered or wrong key.
 */
bool gcm256_decrypt(const uint8_t key[32], const uint8_t iv[12],
                    const uint8_t *aad, size_t aad_len,
                    const uint8_t *ct, size_t ct_len,
                    const uint8_t tag[16], uint8_t *out);

}  // namespace mv
