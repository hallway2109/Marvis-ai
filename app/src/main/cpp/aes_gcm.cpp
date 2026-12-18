#include "aes_gcm.h"
#include <cstring>

namespace mv {

void secure_zero(void *p, size_t n) {
    volatile uint8_t *v = static_cast<volatile uint8_t *>(p);
    while (n--) *v++ = 0;
}

namespace {

uint8_t g_sbox[256];
bool g_sbox_ready = false;

inline uint8_t rotl8(uint8_t x, int s) { return static_cast<uint8_t>((x << s) | (x >> (8 - s))); }

// S-box computed from its mathematical definition (inverse in GF(2^8) + affine map): no 256-value table to mistype.
void init_sbox() {
    if (g_sbox_ready) return;
    uint8_t p = 1, q = 1;
    do {
        p = static_cast<uint8_t>(p ^ (p << 1) ^ ((p & 0x80) ? 0x1B : 0));       // p *= 3
        q ^= static_cast<uint8_t>(q << 1);                                       // q /= 3
        q ^= static_cast<uint8_t>(q << 2);
        q ^= static_cast<uint8_t>(q << 4);
        if (q & 0x80) q ^= 0x09;
        uint8_t x = static_cast<uint8_t>(q ^ rotl8(q, 1) ^ rotl8(q, 2) ^ rotl8(q, 3) ^ rotl8(q, 4));
        g_sbox[p] = static_cast<uint8_t>(x ^ 0x63);
    } while (p != 1);
    g_sbox[0] = 0x63;
    g_sbox_ready = true;
}

inline uint8_t xtime(uint8_t x) { return static_cast<uint8_t>((x << 1) ^ ((x & 0x80) ? 0x1B : 0)); }

struct Aes256 {
    uint8_t rk[15][16];   // 14 rounds + initial

    explicit Aes256(const uint8_t key[32]) {
        init_sbox();
        uint8_t w[240];
        memcpy(w, key, 32);
        uint8_t rcon = 1;
        for (int i = 8; i < 60; i++) {
            uint8_t t[4];
            memcpy(t, w + 4 * (i - 1), 4);
            if (i % 8 == 0) {
                uint8_t k = t[0];
                t[0] = static_cast<uint8_t>(g_sbox[t[1]] ^ rcon);
                t[1] = g_sbox[t[2]];
                t[2] = g_sbox[t[3]];
                t[3] = g_sbox[k];
                rcon = xtime(rcon);
            } else if (i % 8 == 4) {
                for (int j = 0; j < 4; j++) t[j] = g_sbox[t[j]];
            }
            for (int j = 0; j < 4; j++) w[4 * i + j] = static_cast<uint8_t>(w[4 * (i - 8) + j] ^ t[j]);
        }
        memcpy(rk, w, 240);
        secure_zero(w, sizeof(w));
    }
    ~Aes256() { secure_zero(rk, sizeof(rk)); }

    void encrypt(const uint8_t in[16], uint8_t out[16]) const {
        uint8_t s[16];
        for (int i = 0; i < 16; i++) s[i] = static_cast<uint8_t>(in[i] ^ rk[0][i]);
        for (int round = 1; round <= 14; round++) {
            uint8_t t[16];
            for (int i = 0; i < 16; i++) t[i] = g_sbox[s[i]];                 // SubBytes
            // ShiftRows (column-major state)
            uint8_t u[16];
            for (int c = 0; c < 4; c++)
                for (int r = 0; r < 4; r++) u[4 * c + r] = t[4 * ((c + r) & 3) + r];
            if (round != 14) {                                                // MixColumns
                for (int c = 0; c < 4; c++) {
                    uint8_t *col = u + 4 * c;
                    uint8_t a0 = col[0], a1 = col[1], a2 = col[2], a3 = col[3];
                    uint8_t all = static_cast<uint8_t>(a0 ^ a1 ^ a2 ^ a3);
                    col[0] = static_cast<uint8_t>(a0 ^ all ^ xtime(static_cast<uint8_t>(a0 ^ a1)));
                    col[1] = static_cast<uint8_t>(a1 ^ all ^ xtime(static_cast<uint8_t>(a1 ^ a2)));
                    col[2] = static_cast<uint8_t>(a2 ^ all ^ xtime(static_cast<uint8_t>(a2 ^ a3)));
                    col[3] = static_cast<uint8_t>(a3 ^ all ^ xtime(static_cast<uint8_t>(a3 ^ a0)));
                }
            }
            for (int i = 0; i < 16; i++) s[i] = static_cast<uint8_t>(u[i] ^ rk[round][i]);
        }
        memcpy(out, s, 16);
        secure_zero(s, sizeof(s));
    }
};

// x = x * y in GF(2^128), the GCM way (bitwise: small and obviously correct; our files are tiny).
void gf_mult(uint8_t x[16], const uint8_t y[16]) {
    uint8_t z[16] = {0}, v[16];
    memcpy(v, y, 16);
    for (int i = 0; i < 128; i++) {
        if ((x[i / 8] >> (7 - (i % 8))) & 1) for (int j = 0; j < 16; j++) z[j] ^= v[j];
        bool lsb = v[15] & 1;
        for (int j = 15; j > 0; j--) v[j] = static_cast<uint8_t>((v[j] >> 1) | (v[j - 1] << 7));
        v[0] >>= 1;
        if (lsb) v[0] ^= 0xE1;
    }
    memcpy(x, z, 16);
}

void ghash_update(uint8_t y[16], const uint8_t h[16], const uint8_t *data, size_t len) {
    for (size_t off = 0; off < len; off += 16) {
        uint8_t block[16] = {0};
        size_t n = (len - off < 16) ? len - off : 16;
        memcpy(block, data + off, n);
        for (int j = 0; j < 16; j++) y[j] ^= block[j];
        gf_mult(y, h);
    }
}

void put_be64(uint8_t *p, uint64_t v) { for (int i = 7; i >= 0; i--) { p[i] = static_cast<uint8_t>(v & 0xFF); v >>= 8; } }

}  // namespace

bool gcm256_decrypt(const uint8_t key[32], const uint8_t iv[12], const uint8_t *aad, size_t aad_len,
                    const uint8_t *ct, size_t ct_len, const uint8_t tag[16], uint8_t *out) {
    Aes256 aes(key);
    uint8_t h[16] = {0}, zero[16] = {0};
    aes.encrypt(zero, h);

    // tag = E(K, J0) ^ GHASH(AAD, C, lengths)
    uint8_t y[16] = {0};
    if (aad_len) ghash_update(y, h, aad, aad_len);
    if (ct_len) ghash_update(y, h, ct, ct_len);
    uint8_t lens[16];
    put_be64(lens, static_cast<uint64_t>(aad_len) * 8);
    put_be64(lens + 8, static_cast<uint64_t>(ct_len) * 8);
    for (int j = 0; j < 16; j++) y[j] ^= lens[j];
    gf_mult(y, h);

    uint8_t j0[16], ej0[16];
    memcpy(j0, iv, 12);
    j0[12] = 0; j0[13] = 0; j0[14] = 0; j0[15] = 1;
    aes.encrypt(j0, ej0);
    uint8_t calc[16];
    for (int j = 0; j < 16; j++) calc[j] = static_cast<uint8_t>(y[j] ^ ej0[j]);

    uint8_t diff = 0;                                   // constant-time compare
    for (int j = 0; j < 16; j++) diff |= static_cast<uint8_t>(calc[j] ^ tag[j]);
    bool ok = (diff == 0);

    if (ok) {                                           // CTR decrypt, counter starts at J0 + 1
        uint8_t ctr[16], ks[16];
        memcpy(ctr, j0, 16);
        for (size_t off = 0; off < ct_len; off += 16) {
            for (int i = 15; i >= 12; i--) if (++ctr[i] != 0) break;    // inc32
            aes.encrypt(ctr, ks);
            size_t n = (ct_len - off < 16) ? ct_len - off : 16;
            for (size_t j = 0; j < n; j++) out[off + j] = static_cast<uint8_t>(ct[off + j] ^ ks[j]);
        }
        secure_zero(ctr, sizeof(ctr));
        secure_zero(ks, sizeof(ks));
    } else if (ct_len) {
        secure_zero(out, ct_len);
    }
    secure_zero(h, sizeof(h));
    secure_zero(y, sizeof(y));
    secure_zero(ej0, sizeof(ej0));
    secure_zero(calc, sizeof(calc));
    return ok;
}

}  // namespace mv
