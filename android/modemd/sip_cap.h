/*
 * sip_cap.h — captures IMS SIP messages directly from the Linux network stack for phones whose IMS stack runs in
 * userspace (e.g. Samsung's secims / com.sec.imsservice) rather than inside the modem, so the modem's diagnostic
 * stream carries no SIP logs. Shared by efira-diagd.c and efira-sdmd.c.
 *
 * Captures IPv4 and IPv6 traffic through an AF_PACKET SOCK_DGRAM socket with a kernel BPF filter (ESP, IPv6
 * fragments, SIP/NAT-T UDP, and TCP on SIP ports), tracks active kernel IPsec security associations via NETLINK_XFRM
 * (both an initial XFRM_MSG_GETSA dump and live XFRMGRP_SA updates), decrypts ESP (NULL, AES-128/192/256-CBC,
 * RFC 3686 AES-CTR, RFC 4106 AES-GCM, 3DES-CBC, DES-CBC), reassembles fragmented IPv4/IPv6 packets and TCP streams,
 * and hands each complete SIP request or response to a callback.
 */
#ifndef SIP_CAP_H
#define SIP_CAP_H

#include <errno.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#ifdef __linux__
#include <arpa/inet.h>
#include <ctype.h>
#include <dirent.h>
#include <fcntl.h>
#include <linux/filter.h>
#include <linux/if_arp.h>
#include <linux/if_ether.h>
#include <linux/if_packet.h>
#include <linux/netlink.h>
#include <linux/xfrm.h>
#include <netinet/in.h>
#include <poll.h>
#include <sys/socket.h>
#include <sys/system_properties.h>
#include <sys/wait.h>
#include <unistd.h>
#endif

/* ── Portable XFRM wire definitions (for host unit tests outside Linux) ───────────────────────────────────── */

#ifndef __linux__
#ifndef AF_INET
#define AF_INET 2
#endif
#ifndef AF_INET6
#define AF_INET6 10
#endif
#ifndef IPPROTO_IPIP
#define IPPROTO_IPIP 4
#endif
#ifndef IPPROTO_TCP
#define IPPROTO_TCP 6
#endif
#ifndef IPPROTO_UDP
#define IPPROTO_UDP 17
#endif
#ifndef IPPROTO_IPV6
#define IPPROTO_IPV6 41
#endif
#ifndef IPPROTO_FRAGMENT
#define IPPROTO_FRAGMENT 44
#endif
#ifndef IPPROTO_ESP
#define IPPROTO_ESP 50
#endif
#endif

#ifndef IPPROTO_FRAGMENT
#define IPPROTO_FRAGMENT 44
#endif

/* ── Big-endian helpers ───────────────────────────────────────────────────────────────────────────────────── */

static uint16_t sip_be16(const uint8_t *p) { return (uint16_t)((p[0] << 8) | p[1]); }
static uint32_t sip_be32(const uint8_t *p) {
    return ((uint32_t)p[0] << 24) | ((uint32_t)p[1] << 16) | ((uint32_t)p[2] << 8) | (uint32_t)p[3];
}
static uint64_t sip_be64(const uint8_t *p) {
    return ((uint64_t)sip_be32(p) << 32) | (uint64_t)sip_be32(p + 4);
}
static void sip_put_be32(uint8_t *p, uint32_t v) {
    p[0] = (uint8_t)(v >> 24);
    p[1] = (uint8_t)(v >> 16);
    p[2] = (uint8_t)(v >> 8);
    p[3] = (uint8_t)v;
}
static void sip_put_be64(uint8_t *p, uint64_t v) {
    sip_put_be32(p, (uint32_t)(v >> 32));
    sip_put_be32(p + 4, (uint32_t)v);
}

/* ── AES-128 / AES-192 / AES-256 (FIPS 197) ───────────────────────────────────────────────────────────────── */

static const uint8_t SIP_AES_SBOX[256] = {
    0x63,0x7c,0x77,0x7b,0xf2,0x6b,0x6f,0xc5,0x30,0x01,0x67,0x2b,0xfe,0xd7,0xab,0x76,
    0xca,0x82,0xc9,0x7d,0xfa,0x59,0x47,0xf0,0xad,0xd4,0xa2,0xaf,0x9c,0xa4,0x72,0xc0,
    0xb7,0xfd,0x93,0x26,0x36,0x3f,0xf7,0xcc,0x34,0xa5,0xe5,0xf1,0x71,0xd8,0x31,0x15,
    0x04,0xc7,0x23,0xc3,0x18,0x96,0x05,0x9a,0x07,0x12,0x80,0xe2,0xeb,0x27,0xb2,0x75,
    0x09,0x83,0x2c,0x1a,0x1b,0x6e,0x5a,0xa0,0x52,0x3b,0xd6,0xb3,0x29,0xe3,0x2f,0x84,
    0x53,0xd1,0x00,0xed,0x20,0xfc,0xb1,0x5b,0x6a,0xcb,0xbe,0x39,0x4a,0x4c,0x58,0xcf,
    0xd0,0xef,0xaa,0xfb,0x43,0x4d,0x33,0x85,0x45,0xf9,0x02,0x7f,0x50,0x3c,0x9f,0xa8,
    0x51,0xa3,0x40,0x8f,0x92,0x9d,0x38,0xf5,0xbc,0xb6,0xda,0x21,0x10,0xff,0xf3,0xd2,
    0xcd,0x0c,0x13,0xec,0x5f,0x97,0x44,0x17,0xc4,0xa7,0x7e,0x3d,0x64,0x5d,0x19,0x73,
    0x60,0x81,0x4f,0xdc,0x22,0x2a,0x90,0x88,0x46,0xee,0xb8,0x14,0xde,0x5e,0x0b,0xdb,
    0xe0,0x32,0x3a,0x0a,0x49,0x06,0x24,0x5c,0xc2,0xd3,0xac,0x62,0x91,0x95,0xe4,0x79,
    0xe7,0xc8,0x37,0x6d,0x8d,0xd5,0x4e,0xa9,0x6c,0x56,0xf4,0xea,0x65,0x7a,0xae,0x08,
    0xba,0x78,0x25,0x2e,0x1c,0xa6,0xb4,0xc6,0xe8,0xdd,0x74,0x1f,0x4b,0xbd,0x8b,0x8a,
    0x70,0x3e,0xb5,0x66,0x48,0x03,0xf6,0x0e,0x61,0x35,0x57,0xb9,0x86,0xc1,0x1d,0x9e,
    0xe1,0xf8,0x98,0x11,0x69,0xd9,0x8e,0x94,0x9b,0x1e,0x87,0xe9,0xce,0x55,0x28,0xdf,
    0x8c,0xa1,0x89,0x0d,0xbf,0xe6,0x42,0x68,0x41,0x99,0x2d,0x0f,0xb0,0x54,0xbb,0x16,
};

static const uint8_t SIP_AES_ISBOX[256] = {
    0x52,0x09,0x6a,0xd5,0x30,0x36,0xa5,0x38,0xbf,0x40,0xa3,0x9e,0x81,0xf3,0xd7,0xfb,
    0x7c,0xe3,0x39,0x82,0x9b,0x2f,0xff,0x87,0x34,0x8e,0x43,0x44,0xc4,0xde,0xe9,0xcb,
    0x54,0x7b,0x94,0x32,0xa6,0xc2,0x23,0x3d,0xee,0x4c,0x95,0x0b,0x42,0xfa,0xc3,0x4e,
    0x08,0x2e,0xa1,0x66,0x28,0xd9,0x24,0xb2,0x76,0x5b,0xa2,0x49,0x6d,0x8b,0xd1,0x25,
    0x72,0xf8,0xf6,0x64,0x86,0x68,0x98,0x16,0xd4,0xa4,0x5c,0xcc,0x5d,0x65,0xb6,0x92,
    0x6c,0x70,0x48,0x50,0xfd,0xed,0xb9,0xda,0x5e,0x15,0x46,0x57,0xa7,0x8d,0x9d,0x84,
    0x90,0xd8,0xab,0x00,0x8c,0xbc,0xd3,0x0a,0xf7,0xe4,0x58,0x05,0xb8,0xb3,0x45,0x06,
    0xd0,0x2c,0x1e,0x8f,0xca,0x3f,0x0f,0x02,0xc1,0xaf,0xbd,0x03,0x01,0x13,0x8a,0x6b,
    0x3a,0x91,0x11,0x41,0x4f,0x67,0xdc,0xea,0x97,0xf2,0xcf,0xce,0xf0,0xb4,0xe6,0x73,
    0x96,0xac,0x74,0x22,0xe7,0xad,0x35,0x85,0xe2,0xf9,0x37,0xe8,0x1c,0x75,0xdf,0x6e,
    0x47,0xf1,0x1a,0x71,0x1d,0x29,0xc5,0x89,0x6f,0xb7,0x62,0x0e,0xaa,0x18,0xbe,0x1b,
    0xfc,0x56,0x3e,0x4b,0xc6,0xd2,0x79,0x20,0x9a,0xdb,0xc0,0xfe,0x78,0xcd,0x5a,0xf4,
    0x1f,0xdd,0xa8,0x33,0x88,0x07,0xc7,0x31,0xb1,0x12,0x10,0x59,0x27,0x80,0xec,0x5f,
    0x60,0x51,0x7f,0xa9,0x19,0xb5,0x4a,0x0d,0x2d,0xe5,0x7a,0x9f,0x93,0xc9,0x9c,0xef,
    0xa0,0xe0,0x3b,0x4d,0xae,0x2a,0xf5,0xb0,0xc8,0xeb,0xbb,0x3c,0x83,0x53,0x99,0x61,
    0x17,0x2b,0x04,0x7e,0xba,0x77,0xd6,0x26,0xe1,0x69,0x14,0x63,0x55,0x21,0x0c,0x7d,
};

struct sip_aes {
    uint8_t rk[240];
    int nr;
};

static uint8_t sip_xtime(uint8_t x) { return (uint8_t)((x << 1) ^ ((x & 0x80) ? 0x1b : 0)); }

static uint8_t sip_gmul(uint8_t a, uint8_t b) {
    uint8_t r = 0;
    for (int i = 0; i < 8; i++) {
        if (b & 1) r ^= a;
        a = sip_xtime(a);
        b >>= 1;
    }
    return r;
}

static int sip_aes_init(struct sip_aes *ctx, const uint8_t *key, int key_len) {
    static const uint8_t rcon[10] = { 0x01, 0x02, 0x04, 0x08, 0x10, 0x20, 0x40, 0x80, 0x1b, 0x36 };
    int nk;
    if (key_len == 16) { nk = 4; ctx->nr = 10; }
    else if (key_len == 24) { nk = 6; ctx->nr = 12; }
    else if (key_len == 32) { nk = 8; ctx->nr = 14; }
    else return 0;
    memcpy(ctx->rk, key, (size_t)key_len);
    int total = 4 * (ctx->nr + 1);
    for (int i = nk; i < total; i++) {
        uint8_t t[4];
        memcpy(t, ctx->rk + 4 * (i - 1), 4);
        if (i % nk == 0) {
            uint8_t tmp = t[0];
            t[0] = SIP_AES_SBOX[t[1]] ^ rcon[i / nk - 1];
            t[1] = SIP_AES_SBOX[t[2]];
            t[2] = SIP_AES_SBOX[t[3]];
            t[3] = SIP_AES_SBOX[tmp];
        } else if (nk > 6 && i % nk == 4) {
            for (int j = 0; j < 4; j++) t[j] = SIP_AES_SBOX[t[j]];
        }
        for (int j = 0; j < 4; j++) ctx->rk[4 * i + j] = ctx->rk[4 * (i - nk) + j] ^ t[j];
    }
    return 1;
}

static void sip_aes_add_rk(uint8_t s[16], const uint8_t *rk) {
    for (int i = 0; i < 16; i++) s[i] ^= rk[i];
}

static void sip_aes_encrypt_block(const struct sip_aes *ctx, const uint8_t in[16], uint8_t out[16]) {
    uint8_t s[16];
    memcpy(s, in, 16);
    sip_aes_add_rk(s, ctx->rk);
    for (int r = 1; r <= ctx->nr; r++) {
        for (int i = 0; i < 16; i++) s[i] = SIP_AES_SBOX[s[i]];
        /* ShiftRows (column-major state) */
        uint8_t t = s[1]; s[1] = s[5]; s[5] = s[9]; s[9] = s[13]; s[13] = t;
        t = s[2]; s[2] = s[10]; s[10] = t; t = s[6]; s[6] = s[14]; s[14] = t;
        t = s[15]; s[15] = s[11]; s[11] = s[7]; s[7] = s[3]; s[3] = t;
        if (r < ctx->nr) {
            for (int c = 0; c < 4; c++) {
                uint8_t *col = s + 4 * c;
                uint8_t a0 = col[0], a1 = col[1], a2 = col[2], a3 = col[3];
                uint8_t x = a0 ^ a1 ^ a2 ^ a3;
                col[0] ^= x ^ sip_xtime(a0 ^ a1);
                col[1] ^= x ^ sip_xtime(a1 ^ a2);
                col[2] ^= x ^ sip_xtime(a2 ^ a3);
                col[3] ^= x ^ sip_xtime(a3 ^ a0);
            }
        }
        sip_aes_add_rk(s, ctx->rk + 16 * r);
    }
    memcpy(out, s, 16);
}

static void sip_aes_decrypt_block(const struct sip_aes *ctx, const uint8_t in[16], uint8_t out[16]) {
    uint8_t s[16];
    memcpy(s, in, 16);
    sip_aes_add_rk(s, ctx->rk + 16 * ctx->nr);
    for (int r = ctx->nr - 1; r >= 0; r--) {
        /* InvShiftRows */
        uint8_t t = s[13]; s[13] = s[9]; s[9] = s[5]; s[5] = s[1]; s[1] = t;
        t = s[2]; s[2] = s[10]; s[10] = t; t = s[6]; s[6] = s[14]; s[14] = t;
        t = s[3]; s[3] = s[7]; s[7] = s[11]; s[11] = s[15]; s[15] = t;
        for (int i = 0; i < 16; i++) s[i] = SIP_AES_ISBOX[s[i]];
        sip_aes_add_rk(s, ctx->rk + 16 * r);
        if (r > 0) {
            for (int c = 0; c < 4; c++) {
                uint8_t *col = s + 4 * c;
                uint8_t a0 = col[0], a1 = col[1], a2 = col[2], a3 = col[3];
                col[0] = sip_gmul(a0, 14) ^ sip_gmul(a1, 11) ^ sip_gmul(a2, 13) ^ sip_gmul(a3, 9);
                col[1] = sip_gmul(a0, 9)  ^ sip_gmul(a1, 14) ^ sip_gmul(a2, 11) ^ sip_gmul(a3, 13);
                col[2] = sip_gmul(a0, 13) ^ sip_gmul(a1, 9)  ^ sip_gmul(a2, 14) ^ sip_gmul(a3, 11);
                col[3] = sip_gmul(a0, 11) ^ sip_gmul(a1, 13) ^ sip_gmul(a2, 9)  ^ sip_gmul(a3, 14);
            }
        }
    }
    memcpy(out, s, 16);
}

static int sip_aes_cbc_decrypt(const uint8_t *key, int key_len, const uint8_t iv[16],
                               const uint8_t *in, uint8_t *out, int len) {
    struct sip_aes ctx;
    if (len <= 0 || (len & 15) || !sip_aes_init(&ctx, key, key_len)) return 0;
    uint8_t prev[16], next[16];
    memcpy(prev, iv, 16);
    for (int off = 0; off < len; off += 16) {
        memcpy(next, in + off, 16);
        sip_aes_decrypt_block(&ctx, next, out + off);
        for (int j = 0; j < 16; j++) out[off + j] ^= prev[j];
        memcpy(prev, next, 16);
    }
    return 1;
}

/* RFC 3686 AES-CTR (start_ctr = 1) and RFC 4106 AES-GCM decryption (start_ctr = 2). */
static int sip_aes_ctr_decrypt(const uint8_t *key_salt, int key_salt_len, const uint8_t iv[8],
                               uint32_t start_ctr, const uint8_t *in, uint8_t *out, int len) {
    struct sip_aes ctx;
    if (len <= 0 || key_salt_len < 20 || !sip_aes_init(&ctx, key_salt, key_salt_len - 4)) return 0;
    uint8_t ctr_blk[16], ks[16];
    memcpy(ctr_blk, key_salt + key_salt_len - 4, 4);
    memcpy(ctr_blk + 4, iv, 8);
    uint32_t ctr = start_ctr;
    for (int off = 0; off < len; off += 16) {
        sip_put_be32(ctr_blk + 12, ctr++);
        sip_aes_encrypt_block(&ctx, ctr_blk, ks);
        int take = len - off < 16 ? len - off : 16;
        for (int j = 0; j < take; j++) out[off + j] = in[off + j] ^ ks[j];
    }
    return 1;
}

/* ── DES & 3DES-EDE-CBC (FIPS 46-3 / NIST SP 800-67) ──────────────────────────────────────────────────────── */

static const uint8_t SIP_DES_IP[64] = {
    58,50,42,34,26,18,10, 2, 60,52,44,36,28,20,12, 4,
    62,54,46,38,30,22,14, 6, 64,56,48,40,32,24,16, 8,
    57,49,41,33,25,17, 9, 1, 59,51,43,35,27,19,11, 3,
    61,53,45,37,29,21,13, 5, 63,55,47,39,31,23,15, 7,
};
static const uint8_t SIP_DES_FP[64] = {
    40, 8,48,16,56,24,64,32, 39, 7,47,15,55,23,63,31,
    38, 6,46,14,54,22,62,30, 37, 5,45,13,53,21,61,29,
    36, 4,44,12,52,20,60,28, 35, 3,43,11,51,19,59,27,
    34, 2,42,10,50,18,58,26, 33, 1,41, 9,49,17,57,25,
};
static const uint8_t SIP_DES_E[48] = {
    32, 1, 2, 3, 4, 5,  4, 5, 6, 7, 8, 9,
     8, 9,10,11,12,13, 12,13,14,15,16,17,
    16,17,18,19,20,21, 20,21,22,23,24,25,
    24,25,26,27,28,29, 28,29,30,31,32, 1,
};
static const uint8_t SIP_DES_P[32] = {
    16, 7,20,21, 29,12,28,17,  1,15,23,26,  5,18,31,10,
     2, 8,24,14, 32,27, 3, 9, 19,13,30, 6, 22,11, 4,25,
};
static const uint8_t SIP_DES_PC1[56] = {
    57,49,41,33,25,17, 9,  1,58,50,42,34,26,18,
    10, 2,59,51,43,35,27, 19,11, 3,60,52,44,36,
    63,55,47,39,31,23,15,  7,62,54,46,38,30,22,
    14, 6,61,53,45,37,29, 21,13, 5,28,20,12, 4,
};
static const uint8_t SIP_DES_PC2[48] = {
    14,17,11,24, 1, 5,  3,28,15, 6,21,10,
    23,19,12, 4,26, 8, 16, 7,27,20,13, 2,
    41,52,31,37,47,55, 30,40,51,45,33,48,
    44,49,39,56,34,53, 46,42,50,36,29,32,
};
static const uint8_t SIP_DES_SHIFTS[16] = { 1,1,2,2,2,2,2,2,1,2,2,2,2,2,2,1 };
static const uint8_t SIP_DES_S[8][64] = {
    { 14,4,13,1,2,15,11,8,3,10,6,12,5,9,0,7, 0,15,7,4,14,2,13,1,10,6,12,11,9,5,3,8,
       4,1,14,8,13,6,2,11,15,12,9,7,3,10,5,0, 15,12,8,2,4,9,1,7,5,11,3,14,10,0,6,13 },
    { 15,1,8,14,6,11,3,4,9,7,2,13,12,0,5,10, 3,13,4,7,15,2,8,14,12,0,1,10,6,9,11,5,
       0,14,7,11,10,4,13,1,5,8,12,6,9,3,2,15, 13,8,10,1,3,15,4,2,11,6,7,12,0,5,14,9 },
    { 10,0,9,14,6,3,15,5,1,13,12,7,11,4,2,8, 13,7,0,9,3,4,6,10,2,8,5,14,12,11,15,1,
      13,6,4,9,8,15,3,0,11,1,2,12,5,10,14,7, 1,10,13,0,6,9,8,7,4,15,14,3,11,5,2,12 },
    {  7,13,14,3,0,6,9,10,1,2,8,5,11,12,4,15, 13,8,11,5,6,15,0,3,4,7,2,12,1,10,14,9,
      10,6,9,0,12,11,7,13,15,1,3,14,5,2,8,4, 3,15,0,6,10,1,13,8,9,4,5,11,12,7,2,14 },
    {  2,12,4,1,7,10,11,6,8,5,3,15,13,0,14,9, 14,11,2,12,4,7,13,1,5,0,15,10,3,9,8,6,
       4,2,1,11,10,13,7,8,15,9,12,5,6,3,0,14, 11,8,12,7,1,14,2,13,6,15,0,9,10,4,5,3 },
    { 12,1,10,15,9,2,6,8,0,13,3,4,14,7,5,11, 10,15,4,2,7,12,9,5,6,1,13,14,0,11,3,8,
       9,14,15,5,2,8,12,3,7,0,4,10,1,13,11,6, 4,3,2,12,9,5,15,10,11,14,1,7,6,0,8,13 },
    {  4,11,2,14,15,0,8,13,3,12,9,7,5,10,6,1, 13,0,11,7,4,9,1,10,14,3,5,12,2,15,8,6,
       1,4,11,13,12,3,7,14,10,15,6,8,0,5,9,2, 6,11,13,8,1,4,10,7,9,5,0,15,14,2,3,12 },
    { 13,2,8,4,6,15,11,1,10,9,3,14,5,0,12,7, 1,15,13,8,10,3,7,4,12,5,6,11,0,14,9,2,
       7,11,4,1,9,12,14,2,0,6,10,13,15,3,5,8, 2,1,14,7,4,10,8,13,15,12,9,0,3,5,6,11 },
};

static uint64_t sip_des_perm(uint64_t in, int in_bits, const uint8_t *tbl, int out_bits) {
    uint64_t out = 0;
    for (int i = 0; i < out_bits; i++)
        out = (out << 1) | ((in >> (in_bits - tbl[i])) & 1ULL);
    return out;
}

static void sip_des_subkeys(const uint8_t key[8], uint64_t sk[16]) {
    uint64_t k56 = sip_des_perm(sip_be64(key), 64, SIP_DES_PC1, 56);
    uint32_t c = (uint32_t)((k56 >> 28) & 0x0fffffffU);
    uint32_t d = (uint32_t)(k56 & 0x0fffffffU);
    for (int r = 0; r < 16; r++) {
        int s = SIP_DES_SHIFTS[r];
        c = ((c << s) | (c >> (28 - s))) & 0x0fffffffU;
        d = ((d << s) | (d >> (28 - s))) & 0x0fffffffU;
        sk[r] = sip_des_perm(((uint64_t)c << 28) | d, 56, SIP_DES_PC2, 48);
    }
}

static uint64_t sip_des_block(uint64_t in, const uint64_t sk[16], int decrypt) {
    uint64_t ip = sip_des_perm(in, 64, SIP_DES_IP, 64);
    uint32_t l = (uint32_t)(ip >> 32), r = (uint32_t)ip;
    for (int i = 0; i < 16; i++) {
        uint64_t k = sk[decrypt ? 15 - i : i];
        uint64_t er = sip_des_perm(r, 32, SIP_DES_E, 48) ^ k;
        uint32_t s_out = 0;
        for (int b = 0; b < 8; b++) {
            uint8_t six = (uint8_t)((er >> (42 - 6 * b)) & 0x3fU);
            int row = ((six & 0x20) >> 4) | (six & 1);
            int col = (six >> 1) & 0x0f;
            s_out = (s_out << 4) | SIP_DES_S[b][row * 16 + col];
        }
        uint32_t f = (uint32_t)sip_des_perm(s_out, 32, SIP_DES_P, 32);
        uint32_t nl = r;
        r = l ^ f;
        l = nl;
    }
    return sip_des_perm(((uint64_t)r << 32) | l, 64, SIP_DES_FP, 64);
}

static int sip_des_cbc_decrypt(const uint8_t *key, int key_len, const uint8_t iv[8],
                               const uint8_t *in, uint8_t *out, int len) {
    if (len <= 0 || (len & 7)) return 0;
    uint64_t k1[16], k2[16], k3[16];
    int triple = 0;
    if (key_len == 8) {
        sip_des_subkeys(key, k1);
    } else if (key_len == 16) {
        sip_des_subkeys(key, k1);
        sip_des_subkeys(key + 8, k2);
        memcpy(k3, k1, sizeof k3);
        triple = 1;
    } else if (key_len == 24) {
        sip_des_subkeys(key, k1);
        sip_des_subkeys(key + 8, k2);
        sip_des_subkeys(key + 16, k3);
        triple = 1;
    } else {
        return 0;
    }
    uint64_t prev = sip_be64(iv);
    for (int off = 0; off < len; off += 8) {
        uint64_t blk = sip_be64(in + off);
        uint64_t dec = triple ? sip_des_block(sip_des_block(sip_des_block(blk, k3, 1), k2, 0), k1, 1)
                              : sip_des_block(blk, k1, 1);
        sip_put_be64(out + off, dec ^ prev);
        prev = blk;
    }
    return 1;
}

/* ── IPsec SA table & NETLINK_XFRM parsing ────────────────────────────────────────────────────────────────── */

enum sip_esp_alg {
    SIP_ALG_NULL = 0,
    SIP_ALG_AES_CBC,
    SIP_ALG_AES_CTR,
    SIP_ALG_AES_GCM,
    SIP_ALG_3DES_CBC,
    SIP_ALG_DES_CBC,
};

#define SIP_SA_MAX 64

struct sip_sa {
    int used;
    uint32_t spi;              /* network byte order, matching xfrm_id.spi and ESP wire header */
    uint16_t family;           /* AF_INET or AF_INET6 */
    uint8_t daddr[16];         /* IPv4 in first 4 bytes, IPv6 in all 16 */
    enum sip_esp_alg alg;
    uint8_t key[36];           /* up to 32-byte key + 4-byte CTR/GCM salt */
    int key_len;
    int icv_len;               /* authentication tag / ICV length in bytes */
    uint64_t seq;              /* insertion order for LRU eviction */
};

/* ── IP fragment reassembly ───────────────────────────────────────────────────────────────────────────────── */

#define SIP_FRAG_SLOTS 8
#define SIP_FRAG_MAX 8192
#define SIP_FRAG_UNITS (SIP_FRAG_MAX / 8)

struct sip_frag {
    int used;
    uint16_t family;
    uint8_t proto;
    uint8_t uplink;
    uint32_t id;
    uint8_t saddr[16];
    uint8_t daddr[16];
    int have_last;
    int total_len;
    int64_t at_ms;
    uint8_t have[SIP_FRAG_UNITS / 8];
    uint8_t data[SIP_FRAG_MAX];
};

/* ── TCP stream reassembly ────────────────────────────────────────────────────────────────────────────────── */

#define SIP_TCP_FLOWS 16
#define SIP_TCP_BUF 16384
#define SIP_TCP_OOO 2
#define SIP_TCP_OOO_MAX 2048

struct sip_tcp_ooo {
    int used;
    uint32_t seq;
    int len;
    uint8_t data[SIP_TCP_OOO_MAX];
};

struct sip_tcp_flow {
    int used;
    uint16_t family;
    uint8_t saddr[16];
    uint8_t daddr[16];
    uint16_t sport, dport;
    uint8_t uplink;
    int synced;
    uint32_t next_seq;
    int64_t last_ms;
    int len;
    uint8_t buf[SIP_TCP_BUF];
    struct sip_tcp_ooo ooo[SIP_TCP_OOO];
};

/* ── Recent SIP deduplication ─────────────────────────────────────────────────────────────────────────────── */

#define SIP_DEDUP_SLOTS 16
#define SIP_DEDUP_MS 250

struct sip_seen {
    uint64_t hash;
    int len;
    int uplink;
    int64_t at_ms;
};

/* ── Capture context ──────────────────────────────────────────────────────────────────────────────────────── */

typedef void (*sip_cap_cb)(int uplink, const uint8_t *msg, int len);

struct sip_cap {
    int active;
    int pkt_fd;
    int xfrm_fd;
    uint32_t xfrm_seq;
    int64_t last_xfrm_dump_ms;
    sip_cap_cb on_sip;
    int err_no;

    struct sip_sa sas[SIP_SA_MAX];
    uint64_t sa_clock;
    struct sip_frag frags[SIP_FRAG_SLOTS];
    struct sip_tcp_flow flows[SIP_TCP_FLOWS];
    struct sip_seen seen[SIP_DEDUP_SLOTS];
    int seen_next;

    /* Diagnostic counters for debug archives. */
    long pkts;
    long esp_pkts;
    long esp_dec;
    long esp_null;
    long esp_miss;
    long sip_out;
};

#ifdef __linux__
static int64_t sip_mono_ms(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return (int64_t)t.tv_sec * 1000 + t.tv_nsec / 1000000;
}
#endif

/*
 * First thing in the helper, whether the capture is wanted or not: descriptor 0 is its stdin, /dev/null, which poll()
 * always finds readable. (Not an initializer, which would put the whole struct into the file.)
 */
static void sip_cap_init(struct sip_cap *c, sip_cap_cb cb) {
    memset(c, 0, sizeof *c);
    c->pkt_fd = -1;
    c->xfrm_fd = -1;
    c->on_sip = cb;
}

static int sip_sa_count(const struct sip_cap *c) {
    int n = 0;
    for (int i = 0; i < SIP_SA_MAX; i++) if (c->sas[i].used) n++;
    return n;
}

/* ── SA table operations ──────────────────────────────────────────────────────────────────────────────────── */

static int sip_addr_len(uint16_t family) { return family == AF_INET6 ? 16 : 4; }

static int sip_sa_match(const struct sip_sa *sa, uint32_t spi, uint16_t family, const uint8_t *daddr) {
    return sa->used && sa->spi == spi && sa->family == family &&
           memcmp(sa->daddr, daddr, (size_t)sip_addr_len(family)) == 0;
}

static void sip_sa_put(struct sip_cap *c, uint32_t spi, uint16_t family, const uint8_t *daddr,
                       enum sip_esp_alg alg, const uint8_t *key, int key_len, int icv_len) {
    if (family != AF_INET && family != AF_INET6) return;
    if (key_len < 0 || key_len > (int)sizeof c->sas[0].key) return;
    if (icv_len < 0 || icv_len > 64) return;
    int slot = -1;
    for (int i = 0; i < SIP_SA_MAX; i++) {
        if (sip_sa_match(&c->sas[i], spi, family, daddr)) { slot = i; break; }
    }
    if (slot < 0) {
        for (int i = 0; i < SIP_SA_MAX; i++) {
            if (!c->sas[i].used) { slot = i; break; }
        }
    }
    if (slot < 0) {
        slot = 0;
        for (int i = 1; i < SIP_SA_MAX; i++)
            if (c->sas[i].seq < c->sas[slot].seq) slot = i;
    }
    struct sip_sa *sa = &c->sas[slot];
    memset(sa, 0, sizeof *sa);
    sa->used = 1;
    sa->spi = spi;
    sa->family = family;
    memcpy(sa->daddr, daddr, (size_t)sip_addr_len(family));
    sa->alg = alg;
    if (key_len > 0) memcpy(sa->key, key, (size_t)key_len);
    sa->key_len = key_len;
    sa->icv_len = icv_len;
    sa->seq = ++c->sa_clock;
}

static void sip_sa_del(struct sip_cap *c, uint32_t spi, uint16_t family, const uint8_t *daddr) {
    for (int i = 0; i < SIP_SA_MAX; i++) {
        if (sip_sa_match(&c->sas[i], spi, family, daddr)) c->sas[i].used = 0;
    }
}

static void sip_sa_flush(struct sip_cap *c) {
    for (int i = 0; i < SIP_SA_MAX; i++) c->sas[i].used = 0;
}

static const struct sip_sa *sip_sa_find(const struct sip_cap *c, uint32_t spi, uint16_t family, const uint8_t *daddr) {
    for (int i = 0; i < SIP_SA_MAX; i++) {
        if (sip_sa_match(&c->sas[i], spi, family, daddr)) return &c->sas[i];
    }
    return NULL;
}

/* Default RFC truncation length in bytes for legacy XFRMA_ALG_AUTH without explicit alg_trunc_len. */
static int sip_auth_default_icv(const char *name) {
    if (!strcmp(name, "digest_null")) return 0;
    if (strstr(name, "sha512")) return 32;
    if (strstr(name, "sha384")) return 24;
    if (strstr(name, "sha256")) return 16;
    if (strstr(name, "sha1") || strstr(name, "md5") || strstr(name, "xcbc") || strstr(name, "cmac")) return 12;
    return 12;
}

static int sip_crypt_alg(const char *name, int key_bytes, enum sip_esp_alg *out) {
    if (!strcmp(name, "ecb(cipher_null)") || !strcmp(name, "cipher_null") || !strcmp(name, "null")) {
        *out = SIP_ALG_NULL;
        return 1;
    }
    if (!strcmp(name, "cbc(aes)") || !strcmp(name, "aes")) {
        if (key_bytes != 16 && key_bytes != 24 && key_bytes != 32) return 0;
        *out = SIP_ALG_AES_CBC;
        return 1;
    }
    if (!strcmp(name, "rfc3686(ctr(aes))")) {
        if (key_bytes != 20 && key_bytes != 28 && key_bytes != 36) return 0;
        *out = SIP_ALG_AES_CTR;
        return 1;
    }
    if (!strcmp(name, "cbc(des3_ede)") || !strcmp(name, "des3_ede")) {
        if (key_bytes != 24 && key_bytes != 16) return 0;
        *out = SIP_ALG_3DES_CBC;
        return 1;
    }
    if (!strcmp(name, "cbc(des)") || !strcmp(name, "des")) {
        if (key_bytes != 8) return 0;
        *out = SIP_ALG_DES_CBC;
        return 1;
    }
    return 0;
}

/*
 * Parses one or more NETLINK_XFRM messages (from a live broadcast or an XFRM_MSG_GETSA dump).
 * Returns 1 if NLMSG_DONE or NLMSG_ERROR was seen, 0 otherwise.
 */
#if defined(__linux__) || defined(SIP_CAP_TEST_XFRM)
static int sip_xfrm_parse(struct sip_cap *c, const uint8_t *buf, size_t len) {
    int done = 0;
    size_t left = len;
    const struct nlmsghdr *nlh = (const struct nlmsghdr *)buf;
    for (; NLMSG_OK(nlh, left); nlh = NLMSG_NEXT(nlh, left)) {
        if (nlh->nlmsg_type == NLMSG_DONE || nlh->nlmsg_type == NLMSG_ERROR) {
            done = 1;
            continue;
        }
        const uint8_t *body = (const uint8_t *)NLMSG_DATA(nlh);
        size_t blen = nlh->nlmsg_len >= NLMSG_HDRLEN ? (size_t)(nlh->nlmsg_len - NLMSG_HDRLEN) : 0;
        if (nlh->nlmsg_type == XFRM_MSG_NEWSA || nlh->nlmsg_type == XFRM_MSG_UPDSA) {
            if (blen < sizeof(struct xfrm_usersa_info)) continue;
            struct xfrm_usersa_info info;
            memcpy(&info, body, sizeof info);
            if (info.id.proto != IPPROTO_ESP) continue;
            enum sip_esp_alg alg = SIP_ALG_NULL;
            int alg_ok = 1;
            uint8_t key[36];
            int key_len = 0;
            int icv_len = 0;
            int has_aead = 0, has_auth_trunc = 0;

            size_t attr_off = NLMSG_ALIGN(sizeof(struct xfrm_usersa_info));
            while (attr_off + sizeof(struct nlattr) <= blen) {
                struct nlattr na;
                memcpy(&na, body + attr_off, sizeof na);
                if (na.nla_len < sizeof na || attr_off + na.nla_len > blen) break;
                const uint8_t *val = body + attr_off + sizeof na;
                size_t vlen = (size_t)na.nla_len - sizeof na;
                uint16_t type = na.nla_type & 0x3fff;

                if (type == XFRMA_ALG_CRYPT && vlen >= sizeof(struct xfrm_algo) && !has_aead) {
                    struct xfrm_algo a;
                    memcpy(&a, val, sizeof a);
                    a.alg_name[sizeof a.alg_name - 1] = 0;
                    int kb = (int)((a.alg_key_len + 7U) / 8U);
                    if (kb >= 0 && kb <= (int)sizeof key && (size_t)kb <= vlen - sizeof a &&
                        sip_crypt_alg(a.alg_name, kb, &alg)) {
                        if (kb > 0) memcpy(key, val + sizeof a, (size_t)kb);
                        key_len = kb;
                        alg_ok = 1;
                    } else {
                        alg_ok = 0;
                    }
                } else if (type == XFRMA_ALG_AEAD && vlen >= sizeof(struct xfrm_algo_aead)) {
                    struct xfrm_algo_aead a;
                    memcpy(&a, val, sizeof a);
                    a.alg_name[sizeof a.alg_name - 1] = 0;
                    int kb = (int)((a.alg_key_len + 7U) / 8U);
                    if (!strcmp(a.alg_name, "rfc4106(gcm(aes))") &&
                        (kb == 20 || kb == 28 || kb == 36) && (size_t)kb <= vlen - sizeof a) {
                        alg = SIP_ALG_AES_GCM;
                        memcpy(key, val + sizeof a, (size_t)kb);
                        key_len = kb;
                        icv_len = (int)(a.alg_icv_len / 8U);
                        has_aead = 1;
                        alg_ok = 1;
                    } else {
                        alg_ok = 0;
                    }
                } else if (type == XFRMA_ALG_AUTH_TRUNC && vlen >= sizeof(struct xfrm_algo_auth) && !has_aead) {
                    struct xfrm_algo_auth a;
                    memcpy(&a, val, sizeof a);
                    icv_len = (int)(a.alg_trunc_len / 8U);
                    has_auth_trunc = 1;
                } else if (type == XFRMA_ALG_AUTH && vlen >= sizeof(struct xfrm_algo) && !has_aead && !has_auth_trunc) {
                    struct xfrm_algo a;
                    memcpy(&a, val, sizeof a);
                    a.alg_name[sizeof a.alg_name - 1] = 0;
                    icv_len = sip_auth_default_icv(a.alg_name);
                }
                size_t step = (size_t)((na.nla_len + 3U) & ~3U);
                if (step == 0) break;
                attr_off += step;
            }
            if (alg_ok) {
                uint8_t daddr[16];
                memset(daddr, 0, sizeof daddr);
                memcpy(daddr, &info.id.daddr, (size_t)sip_addr_len(info.family));
                sip_sa_put(c, info.id.spi, info.family, daddr, alg, key, key_len, icv_len);
            }
        } else if (nlh->nlmsg_type == XFRM_MSG_DELSA) {
            if (blen < sizeof(struct xfrm_usersa_id)) continue;
            struct xfrm_usersa_id id;
            memcpy(&id, body, sizeof id);
            if (id.proto != IPPROTO_ESP) continue;
            uint8_t daddr[16];
            memset(daddr, 0, sizeof daddr);
            memcpy(daddr, &id.daddr, (size_t)sip_addr_len(id.family));
            sip_sa_del(c, id.spi, id.family, daddr);
        } else if (nlh->nlmsg_type == XFRM_MSG_EXPIRE) {
            if (blen < sizeof(struct xfrm_user_expire)) continue;
            struct xfrm_user_expire ex;
            memcpy(&ex, body, sizeof ex);
            if (!ex.hard || ex.state.id.proto != IPPROTO_ESP) continue;
            uint8_t daddr[16];
            memset(daddr, 0, sizeof daddr);
            memcpy(daddr, &ex.state.id.daddr, (size_t)sip_addr_len(ex.state.family));
            sip_sa_del(c, ex.state.id.spi, ex.state.family, daddr);
        } else if (nlh->nlmsg_type == XFRM_MSG_FLUSHSA) {
            if (blen < sizeof(struct xfrm_usersa_flush)) continue;
            struct xfrm_usersa_flush fl;
            memcpy(&fl, body, sizeof fl);
            if (fl.proto == 0 || fl.proto == IPPROTO_ESP) sip_sa_flush(c);
        }
    }
    return done;
}
#endif

#ifdef __linux__
static int sip_xfrm_dump_send(struct sip_cap *c) {
    if (c->xfrm_fd < 0) return 0;
    struct nlmsghdr req;
    memset(&req, 0, sizeof req);
    req.nlmsg_len = NLMSG_LENGTH(0);
    req.nlmsg_type = XFRM_MSG_GETSA;
    req.nlmsg_flags = NLM_F_REQUEST | NLM_F_DUMP;
    req.nlmsg_seq = ++c->xfrm_seq;
    struct sockaddr_nl dst;
    memset(&dst, 0, sizeof dst);
    dst.nl_family = AF_NETLINK;
    c->last_xfrm_dump_ms = sip_mono_ms();
    return sendto(c->xfrm_fd, &req, req.nlmsg_len, MSG_DONTWAIT, (struct sockaddr *)&dst, sizeof dst) > 0;
}

static void sip_xfrm_drain(struct sip_cap *c, int wait_done_ms) {
    if (c->xfrm_fd < 0) return;
    uint8_t buf[32768];
    int64_t deadline = wait_done_ms > 0 ? sip_mono_ms() + wait_done_ms : 0;
    for (;;) {
        ssize_t n = recv(c->xfrm_fd, buf, sizeof buf, MSG_DONTWAIT);
        if (n > 0) {
            int done = sip_xfrm_parse(c, buf, (size_t)n);
            if (done && wait_done_ms > 0) return;
            continue;
        }
        if (n < 0 && errno == EINTR) continue;
        if (n < 0 && errno == ENOBUFS) {
            if (sip_mono_ms() - c->last_xfrm_dump_ms >= 500) sip_xfrm_dump_send(c);
            continue;
        }
        if (wait_done_ms <= 0) return;
        int64_t left = deadline - sip_mono_ms();
        if (left <= 0) return;
        struct pollfd p = { .fd = c->xfrm_fd, .events = POLLIN };
        if (poll(&p, 1, (int)left) <= 0) return;
    }
}
#endif

/* ── SIP message recognition & framing ────────────────────────────────────────────────────────────────────── */

static int sip_has_prefix(const uint8_t *p, int n, const char *prefix) {
    size_t k = strlen(prefix);
    return n >= (int)k && memcmp(p, prefix, k) == 0;
}

/* Fast check that a datagram or TCP stream starts with a SIP request method or "SIP/2.0 ". */
static int sip_starts_like_sip(const uint8_t *p, int n) {
    if (n < 8) return 0;
    if (sip_has_prefix(p, n, "SIP/2.0 ")) return 1;
    static const char *const methods[] = {
        "REGISTER ", "INVITE ", "ACK ", "BYE ", "CANCEL ", "OPTIONS ",
        "PRACK ", "SUBSCRIBE ", "NOTIFY ", "UPDATE ", "REFER ", "MESSAGE ", "INFO ", "PUBLISH ",
    };
    for (size_t i = 0; i < sizeof methods / sizeof methods[0]; i++)
        if (sip_has_prefix(p, n, methods[i])) return 1;
    return 0;
}

/* Validates the start-line before delivering a SIP message. */
static int sip_valid_message(const uint8_t *p, int n) {
    if (!sip_starts_like_sip(p, n)) return 0;
    int eol = -1;
    int limit = n < 512 ? n : 512;
    for (int i = 0; i < limit; i++) {
        if (p[i] == '\n') { eol = i; break; }
    }
    if (eol < 8) return 0;
    if (eol > 0 && p[eol - 1] == '\r') eol--;
    if (sip_has_prefix(p, eol, "SIP/2.0 ")) {
        return eol >= 11 && p[8] >= '1' && p[8] <= '6' &&
               p[9] >= '0' && p[9] <= '9' && p[10] >= '0' && p[10] <= '9';
    }
    return eol >= 12 && memcmp(p + eol - 8, " SIP/2.0", 8) == 0;
}

static uint64_t sip_fnv1a(int uplink, const uint8_t *p, int n) {
    uint64_t h = 14695981039346656037ULL ^ (uint64_t)(uplink ? 1 : 0);
    for (int i = 0; i < n; i++) {
        h ^= p[i];
        h *= 1099511628211ULL;
    }
    return h;
}

/* Delivers a validated SIP message while suppressing identical stacked-interface duplicates (< SIP_DEDUP_MS). */
static void sip_emit(struct sip_cap *c, int uplink, const uint8_t *p, int n, int64_t now) {
    while (n > 0 && (p[n - 1] == '\0')) n--;
    if (!sip_valid_message(p, n)) return;
    uint64_t h = sip_fnv1a(uplink, p, n);
    for (int i = 0; i < SIP_DEDUP_SLOTS; i++) {
        const struct sip_seen *s = &c->seen[i];
        if (s->len == n && s->uplink == uplink && s->hash == h && now - s->at_ms >= 0 && now - s->at_ms < SIP_DEDUP_MS)
            return;
    }
    struct sip_seen *slot = &c->seen[c->seen_next++ % SIP_DEDUP_SLOTS];
    slot->hash = h;
    slot->len = n;
    slot->uplink = uplink;
    slot->at_ms = now;
    c->sip_out++;
    if (c->on_sip) c->on_sip(uplink, p, n);
}

/* Finds the end of SIP headers (index right after \r\n\r\n or \n\n), or -1 if incomplete. */
static int sip_header_end(const uint8_t *p, int n) {
    for (int i = 0; i + 1 < n; i++) {
        if (p[i] == '\r' && i + 3 < n && p[i + 1] == '\n' && p[i + 2] == '\r' && p[i + 3] == '\n') return i + 4;
        if (p[i] == '\n' && p[i + 1] == '\n') return i + 2;
    }
    return -1;
}

static int sip_ascii_lower(uint8_t ch) { return (ch >= 'A' && ch <= 'Z') ? ch + 32 : ch; }

/* Parses Content-Length or compact "l" header inside [0..hdr_end); returns 0 if absent, -1 if malformed. */
static int sip_content_length(const uint8_t *p, int hdr_end) {
    static const char cl[] = "content-length";
    int i = 0;
    /* Skip start line */
    while (i < hdr_end && p[i] != '\n') i++;
    if (i < hdr_end) i++;
    while (i < hdr_end) {
        int line = i;
        while (i < hdr_end && p[i] != '\n') i++;
        int end = i;
        if (end > line && p[end - 1] == '\r') end--;
        if (i < hdr_end) i++;
        if (end == line) break;
        int colon = -1;
        for (int j = line; j < end; j++) if (p[j] == ':') { colon = j; break; }
        if (colon <= line) continue;
        int nend = colon;
        while (nend > line && (p[nend - 1] == ' ' || p[nend - 1] == '\t')) nend--;
        int nlen = nend - line;
        int match = 0;
        if (nlen == 1 && sip_ascii_lower(p[line]) == 'l') {
            match = 1;
        } else if (nlen == 14) {
            match = 1;
            for (int k = 0; k < 14; k++)
                if (sip_ascii_lower(p[line + k]) != cl[k]) { match = 0; break; }
        }
        if (!match) continue;
        int v = colon + 1;
        while (v < end && (p[v] == ' ' || p[v] == '\t')) v++;
        if (v >= end || p[v] < '0' || p[v] > '9') return -1;
        long val = 0;
        while (v < end && p[v] >= '0' && p[v] <= '9') {
            val = val * 10 + (p[v++] - '0');
            if (val > SIP_TCP_BUF) return -1;
        }
        return (int)val;
    }
    return 0;
}

/* ── TCP stream reassembly ────────────────────────────────────────────────────────────────────────────────── */

static void sip_tcp_drain(struct sip_cap *c, struct sip_tcp_flow *f, int64_t now) {
    for (;;) {
        int skip = 0;
        while (skip < f->len && (f->buf[skip] == '\r' || f->buf[skip] == '\n')) skip++;
        if (skip > 0) {
            memmove(f->buf, f->buf + skip, (size_t)(f->len - skip));
            f->len -= skip;
        }
        if (f->len < 8) return;
        if (!sip_starts_like_sip(f->buf, f->len)) {
            f->len = 0;
            return;
        }
        int hend = sip_header_end(f->buf, f->len);
        if (hend < 0) {
            if (f->len >= 8192) f->len = 0;
            return;
        }
        int clen = sip_content_length(f->buf, hend);
        if (clen < 0) {
            f->len = 0;
            return;
        }
        int total = hend + clen;
        if (total > SIP_TCP_BUF) {
            /* Larger than buffer: emit what we have once full, else wait. */
            if (f->len < SIP_TCP_BUF) return;
            sip_emit(c, f->uplink, f->buf, f->len, now);
            f->len = 0;
            return;
        }
        if (f->len < total) return;
        sip_emit(c, f->uplink, f->buf, total, now);
        if (f->len > total) memmove(f->buf, f->buf + total, (size_t)(f->len - total));
        f->len -= total;
    }
}

static void sip_tcp_append(struct sip_tcp_flow *f, const uint8_t *p, int n) {
    if (n <= 0) return;
    if (f->len + n > SIP_TCP_BUF) {
        int drop = f->len + n - SIP_TCP_BUF;
        if (drop >= f->len) f->len = 0;
        else { memmove(f->buf, f->buf + drop, (size_t)(f->len - drop)); f->len -= drop; }
        if (n > SIP_TCP_BUF) { p += n - SIP_TCP_BUF; n = SIP_TCP_BUF; }
    }
    memcpy(f->buf + f->len, p, (size_t)n);
    f->len += n;
}

static struct sip_tcp_flow *sip_tcp_find_or_alloc(struct sip_cap *c, uint16_t family, const uint8_t *saddr,
                                                  const uint8_t *daddr, uint16_t sport, uint16_t dport,
                                                  int uplink, int64_t now) {
    int alen = sip_addr_len(family);
    int free_slot = -1, oldest = 0;
    for (int i = 0; i < SIP_TCP_FLOWS; i++) {
        struct sip_tcp_flow *f = &c->flows[i];
        if (f->used && now - f->last_ms > 60000) f->used = 0;
        if (f->used && f->family == family && f->sport == sport && f->dport == dport &&
            memcmp(f->saddr, saddr, (size_t)alen) == 0 && memcmp(f->daddr, daddr, (size_t)alen) == 0) {
            return f;
        }
        if (!f->used && free_slot < 0) free_slot = i;
        if (f->last_ms < c->flows[oldest].last_ms) oldest = i;
    }
    struct sip_tcp_flow *f = &c->flows[free_slot >= 0 ? free_slot : oldest];
    memset(f, 0, sizeof *f);
    f->used = 1;
    f->family = family;
    memcpy(f->saddr, saddr, (size_t)alen);
    memcpy(f->daddr, daddr, (size_t)alen);
    f->sport = sport;
    f->dport = dport;
    f->uplink = (uint8_t)(uplink ? 1 : 0);
    f->last_ms = now;
    return f;
}

static void sip_handle_tcp(struct sip_cap *c, uint16_t family, const uint8_t *saddr, const uint8_t *daddr,
                           const uint8_t *tcp, int len, int uplink, int64_t now) {
    if (len < 20) return;
    int doff = (tcp[12] >> 4) * 4;
    if (doff < 20 || doff > len) return;
    uint16_t sport = sip_be16(tcp);
    uint16_t dport = sip_be16(tcp + 2);
    uint32_t seq = sip_be32(tcp + 4);
    uint8_t flags = tcp[13];
    const uint8_t *pl = tcp + doff;
    int plen = len - doff;

    struct sip_tcp_flow *f = sip_tcp_find_or_alloc(c, family, saddr, daddr, sport, dport, uplink, now);
    f->last_ms = now;
    f->uplink = (uint8_t)(uplink ? 1 : 0);

    if (flags & 0x04) { /* RST */
        f->used = 0;
        return;
    }
    if (flags & 0x02) { /* SYN */
        f->synced = 1;
        f->next_seq = seq + 1;
        f->len = 0;
        memset(f->ooo, 0, sizeof f->ooo);
        return;
    }
    if (plen == 0) {
        if (flags & 0x01) { /* FIN */
            sip_tcp_drain(c, f, now);
            f->used = 0;
        }
        return;
    }
    if (!f->synced) {
        /* Mid-stream capture: only sync at a SIP message start. */
        int skip = 0;
        while (skip < plen && (pl[skip] == '\r' || pl[skip] == '\n')) skip++;
        if (!sip_starts_like_sip(pl + skip, plen - skip)) return;
        f->synced = 1;
        f->next_seq = seq;
    }
    int32_t diff = (int32_t)(seq - f->next_seq);
    if (diff < 0) {
        if (-diff >= plen) return; /* pure retransmission */
        pl += -diff;
        plen -= -diff;
        diff = 0;
    }
    if (diff == 0) {
        sip_tcp_append(f, pl, plen);
        f->next_seq += (uint32_t)plen;
        /* Drain any queued out-of-order segments that are now contiguous. */
        for (int progressed = 1; progressed;) {
            progressed = 0;
            for (int i = 0; i < SIP_TCP_OOO; i++) {
                struct sip_tcp_ooo *o = &f->ooo[i];
                if (!o->used) continue;
                int32_t od = (int32_t)(o->seq - f->next_seq);
                if (od <= 0) {
                    int trim = -od;
                    if (trim < o->len) {
                        sip_tcp_append(f, o->data + trim, o->len - trim);
                        f->next_seq += (uint32_t)(o->len - trim);
                    }
                    o->used = 0;
                    progressed = 1;
                }
            }
        }
        sip_tcp_drain(c, f, now);
    } else if (diff < 8192 && plen <= SIP_TCP_OOO_MAX) {
        for (int i = 0; i < SIP_TCP_OOO; i++) {
            if (!f->ooo[i].used || f->ooo[i].seq == seq) {
                f->ooo[i].used = 1;
                f->ooo[i].seq = seq;
                f->ooo[i].len = plen;
                memcpy(f->ooo[i].data, pl, (size_t)plen);
                break;
            }
        }
    }
    if (flags & 0x01) {
        sip_tcp_drain(c, f, now);
        f->used = 0;
    }
}

/* ── ESP decryption, NAT-T UDP, and IP parsing ────────────────────────────────────────────────────────────── */

static void sip_handle_ip(struct sip_cap *c, const uint8_t *pkt, int len, int uplink, int64_t now, int depth);
static void sip_handle_esp(struct sip_cap *c, uint16_t family, const uint8_t *saddr, const uint8_t *daddr,
                           const uint8_t *esp, int len, int uplink, int64_t now, int depth);

static void sip_handle_udp(struct sip_cap *c, uint16_t family, const uint8_t *saddr, const uint8_t *daddr,
                           const uint8_t *udp, int len, int uplink, int64_t now, int depth) {
    if (len < 8) return;
    uint16_t sport = sip_be16(udp);
    uint16_t dport = sip_be16(udp + 2);
    int ulen = sip_be16(udp + 4);
    if (ulen < 8 || ulen > len) ulen = len;
    const uint8_t *pl = udp + 8;
    int plen = ulen - 8;
    if (plen <= 0) return;

    /* RFC 3948 NAT-T ESP-in-UDP (port 4500): 4-byte zero non-ESP marker is IKE, non-zero SPI is ESP. */
    if ((sport == 4500 || dport == 4500) && plen >= 10 && sip_be32(pl) != 0 && depth < 2) {
        sip_handle_esp(c, family, saddr, daddr, pl, plen, uplink, now, depth);
        return;
    }
    sip_emit(c, uplink, pl, plen, now);
}

static int sip_esp_padding_ok(const uint8_t *plain, int plain_len, int *inner_len, uint8_t *next_hdr) {
    if (plain_len < 2) return 0;
    uint8_t pad = plain[plain_len - 2];
    uint8_t nh = plain[plain_len - 1];
    if ((int)pad + 2 > plain_len) return 0;
    int start = plain_len - 2 - (int)pad;
    for (int i = 0; i < (int)pad; i++) {
        if (plain[start + i] != (uint8_t)(i + 1)) return 0;
    }
    *inner_len = start;
    *next_hdr = nh;
    return 1;
}

/* Sanity check for heuristic NULL-ESP stripping when no XFRM SA was found. */
static int sip_inner_plausible(uint8_t nh, const uint8_t *p, int n) {
    if (nh == IPPROTO_UDP) {
        if (n < 8) return 0;
        int ulen = sip_be16(p + 4);
        return ulen >= 8 && ulen <= n;
    }
    if (nh == IPPROTO_TCP) {
        if (n < 20) return 0;
        int doff = (p[12] >> 4) * 4;
        return doff >= 20 && doff <= n;
    }
    if (nh == IPPROTO_IPIP) {
        if (n < 20) return 0;
        int ihl = (p[0] & 0x0f) * 4;
        return (p[0] >> 4) == 4 && ihl >= 20 && ihl <= n;
    }
    if (nh == IPPROTO_IPV6) {
        return n >= 40 && (p[0] >> 4) == 6;
    }
    return 0;
}

static void sip_handle_esp(struct sip_cap *c, uint16_t family, const uint8_t *saddr, const uint8_t *daddr,
                           const uint8_t *esp, int len, int uplink, int64_t now, int depth) {
    if (len < 10 || depth >= 2) return;
    c->esp_pkts++;
    uint32_t spi;
    memcpy(&spi, esp, 4); /* keep network byte order to match xfrm_id.spi */

    const struct sip_sa *sa = sip_sa_find(c, spi, family, daddr);
#ifdef __linux__
    if (!sa && c->xfrm_fd >= 0 && now - c->last_xfrm_dump_ms >= 500) {
        if (sip_xfrm_dump_send(c)) sip_xfrm_drain(c, 20);
        sa = sip_sa_find(c, spi, family, daddr);
    }
#endif

    uint8_t plain_buf[SIP_FRAG_MAX];
    const uint8_t *plain = NULL;
    int plain_len = 0;
    int inner_len = 0;
    uint8_t nh = 0;

    if (sa) {
        int icv = sa->icv_len;
        if (sa->alg == SIP_ALG_NULL) {
            if (len >= 8 + 2 + icv) {
                plain = esp + 8;
                plain_len = len - 8 - icv;
                if (sip_esp_padding_ok(plain, plain_len, &inner_len, &nh)) c->esp_null++;
                else plain = NULL;
            }
        } else if (sa->alg == SIP_ALG_AES_CBC) {
            int clen = len - 24 - icv;
            if (clen >= 16 && clen <= (int)sizeof plain_buf && !(clen & 15) &&
                sip_aes_cbc_decrypt(sa->key, sa->key_len, esp + 8, esp + 24, plain_buf, clen) &&
                sip_esp_padding_ok(plain_buf, clen, &inner_len, &nh)) {
                plain = plain_buf;
                c->esp_dec++;
            }
        } else if (sa->alg == SIP_ALG_AES_CTR || sa->alg == SIP_ALG_AES_GCM) {
            int clen = len - 16 - icv;
            uint32_t start = sa->alg == SIP_ALG_AES_GCM ? 2U : 1U;
            if (clen >= 2 && clen <= (int)sizeof plain_buf &&
                sip_aes_ctr_decrypt(sa->key, sa->key_len, esp + 8, start, esp + 16, plain_buf, clen) &&
                sip_esp_padding_ok(plain_buf, clen, &inner_len, &nh)) {
                plain = plain_buf;
                c->esp_dec++;
            }
        } else if (sa->alg == SIP_ALG_3DES_CBC || sa->alg == SIP_ALG_DES_CBC) {
            int clen = len - 16 - icv;
            if (clen >= 8 && clen <= (int)sizeof plain_buf && !(clen & 7) &&
                sip_des_cbc_decrypt(sa->key, sa->key_len, esp + 8, esp + 16, plain_buf, clen) &&
                sip_esp_padding_ok(plain_buf, clen, &inner_len, &nh)) {
                plain = plain_buf;
                c->esp_dec++;
            }
        }
    } else {
        c->esp_miss++;
        /* No SA in cache: fall back to NULL-encryption ESP heuristic (12-byte, 16-byte, or 0-byte ICV). */
        static const int icvs[3] = { 12, 16, 0 };
        for (int k = 0; k < 3; k++) {
            int icv = icvs[k];
            if (len < 8 + 2 + icv) continue;
            const uint8_t *cand = esp + 8;
            int clen = len - 8 - icv;
            int il = 0;
            uint8_t next = 0;
            if (sip_esp_padding_ok(cand, clen, &il, &next) && sip_inner_plausible(next, cand, il)) {
                plain = cand;
                inner_len = il;
                nh = next;
                c->esp_null++;
                break;
            }
        }
    }

    if (!plain || inner_len <= 0) return;
    if (nh == IPPROTO_UDP) sip_handle_udp(c, family, saddr, daddr, plain, inner_len, uplink, now, depth + 1);
    else if (nh == IPPROTO_TCP) sip_handle_tcp(c, family, saddr, daddr, plain, inner_len, uplink, now);
    else if (nh == IPPROTO_IPIP || nh == IPPROTO_IPV6) sip_handle_ip(c, plain, inner_len, uplink, now, depth + 1);
}

static void sip_dispatch_l4(struct sip_cap *c, uint16_t family, const uint8_t *saddr, const uint8_t *daddr,
                            uint8_t proto, const uint8_t *pl, int plen, int uplink, int64_t now, int depth) {
    if (proto == IPPROTO_ESP) sip_handle_esp(c, family, saddr, daddr, pl, plen, uplink, now, depth);
    else if (proto == IPPROTO_UDP) sip_handle_udp(c, family, saddr, daddr, pl, plen, uplink, now, depth);
    else if (proto == IPPROTO_TCP) sip_handle_tcp(c, family, saddr, daddr, pl, plen, uplink, now);
}

/* Reassembles IPv4 / IPv6 fragments (8-byte unit bitmap) and dispatches once complete. */
static void sip_handle_frag(struct sip_cap *c, uint16_t family, const uint8_t *saddr, const uint8_t *daddr,
                            uint8_t proto, uint32_t id, int frag_off, int more,
                            const uint8_t *pl, int plen, int uplink, int64_t now, int depth) {
    if (plen <= 0 || frag_off < 0 || (frag_off & 7) || frag_off + plen > SIP_FRAG_MAX) return;
    if (more && (plen & 7)) return;
    int alen = sip_addr_len(family);
    struct sip_frag *slot = NULL;
    int free_i = -1, oldest_i = 0;
    for (int i = 0; i < SIP_FRAG_SLOTS; i++) {
        struct sip_frag *f = &c->frags[i];
        if (f->used && now - f->at_ms > 5000) f->used = 0;
        if (f->used && f->family == family && f->proto == proto && f->id == id &&
            memcmp(f->saddr, saddr, (size_t)alen) == 0 && memcmp(f->daddr, daddr, (size_t)alen) == 0) {
            slot = f;
            break;
        }
        if (!f->used && free_i < 0) free_i = i;
        if (f->at_ms < c->frags[oldest_i].at_ms) oldest_i = i;
    }
    if (!slot) {
        slot = &c->frags[free_i >= 0 ? free_i : oldest_i];
        memset(slot, 0, sizeof *slot);
        slot->used = 1;
        slot->family = family;
        slot->proto = proto;
        slot->uplink = (uint8_t)(uplink ? 1 : 0);
        slot->id = id;
        memcpy(slot->saddr, saddr, (size_t)alen);
        memcpy(slot->daddr, daddr, (size_t)alen);
    }
    slot->at_ms = now;
    memcpy(slot->data + frag_off, pl, (size_t)plen);
    int u0 = frag_off / 8, u1 = (frag_off + plen + 7) / 8;
    for (int u = u0; u < u1 && u < SIP_FRAG_UNITS; u++) slot->have[u >> 3] |= (uint8_t)(1U << (u & 7));
    if (!more) {
        slot->have_last = 1;
        slot->total_len = frag_off + plen;
    }
    if (!slot->have_last) return;
    int need = (slot->total_len + 7) / 8;
    for (int u = 0; u < need; u++) {
        if (!(slot->have[u >> 3] & (1U << (u & 7)))) return;
    }
    uint8_t done[SIP_FRAG_MAX];
    int total = slot->total_len;
    memcpy(done, slot->data, (size_t)total);
    slot->used = 0;
    sip_dispatch_l4(c, family, saddr, daddr, proto, done, total, uplink, now, depth);
}

static int sip_ipv6_loopback(const uint8_t a[16]) {
    for (int i = 0; i < 15; i++) if (a[i] != 0) return 0;
    return a[15] == 1;
}

static void sip_handle_ip(struct sip_cap *c, const uint8_t *pkt, int len, int uplink, int64_t now, int depth) {
    if (len < 20 || depth > 2) return;
    int ver = pkt[0] >> 4;
    if (ver == 4) {
        int ihl = (pkt[0] & 0x0f) * 4;
        int tlen = sip_be16(pkt + 2);
        if (ihl < 20 || ihl > len) return;
        if (tlen >= ihl && tlen < len) len = tlen;
        if (pkt[12] == 127 || pkt[16] == 127) return;
        uint8_t saddr[16] = {0}, daddr[16] = {0};
        memcpy(saddr, pkt + 12, 4);
        memcpy(daddr, pkt + 16, 4);
        uint16_t ff = sip_be16(pkt + 6);
        int frag_off = (ff & 0x1fff) * 8;
        int more = (ff & 0x2000) != 0;
        uint8_t proto = pkt[9];
        const uint8_t *pl = pkt + ihl;
        int plen = len - ihl;
        if (more || frag_off > 0) {
            sip_handle_frag(c, AF_INET, saddr, daddr, proto, sip_be16(pkt + 4), frag_off, more, pl, plen, uplink, now, depth);
        } else {
            sip_dispatch_l4(c, AF_INET, saddr, daddr, proto, pl, plen, uplink, now, depth);
        }
    } else if (ver == 6) {
        if (len < 40) return;
        int pay_len = sip_be16(pkt + 4);
        if (pay_len > 0 && 40 + pay_len < len) len = 40 + pay_len;
        const uint8_t *saddr = pkt + 8, *daddr = pkt + 24;
        if (sip_ipv6_loopback(saddr) || sip_ipv6_loopback(daddr)) return;
        uint8_t nh = pkt[6];
        int off = 40;
        /* Walk IPv6 extension headers (Hop-by-Hop 0, Routing 43, DestOpts 60, Fragment 44). */
        for (int hops = 0; hops < 6; hops++) {
            if (nh == 0 || nh == 43 || nh == 60) {
                if (off + 8 > len) return;
                int ext_len = (pkt[off + 1] + 1) * 8;
                if (off + ext_len > len) return;
                nh = pkt[off];
                off += ext_len;
            } else if (nh == IPPROTO_FRAGMENT) {
                if (off + 8 > len) return;
                uint8_t inner_nh = pkt[off];
                uint16_t fo = sip_be16(pkt + off + 2);
                int frag_off = fo & 0xfff8;
                int more = (fo & 1) != 0;
                uint32_t fid = sip_be32(pkt + off + 4);
                sip_handle_frag(c, AF_INET6, saddr, daddr, inner_nh, fid, frag_off, more,
                                pkt + off + 8, len - off - 8, uplink, now, depth);
                return;
            } else {
                break;
            }
        }
        sip_dispatch_l4(c, AF_INET6, saddr, daddr, nh, pkt + off, len - off, uplink, now, depth);
    }
}

/* Public entry point for feeding one raw IPv4/IPv6 packet (also used by unit tests). */
static void sip_cap_feed(struct sip_cap *c, const uint8_t *pkt, int len, int uplink, int64_t now) {
    c->pkts++;
    sip_handle_ip(c, pkt, len, uplink, now, 0);
}

/* ── Android secims detection & live sockets ──────────────────────────────────────────────────────────────── */

#ifdef __linux__

/* Whether Samsung's userspace IMS service (com.sec.imsservice / binder "secims") is present on this phone.
 * EFIRA_SIP_CAP=1 forces it on; EFIRA_SIP_CAP=0 disables it. */
static int sip_cap_wanted(void) {
    const char *env = getenv("EFIRA_SIP_CAP");
    if (env && !strcmp(env, "1")) return 1;
    if (env && !strcmp(env, "0")) return 0;

    /* Fast path: scan /proc/<pid>/cmdline for com.sec.imsservice (zero fork/exec). */
    DIR *proc = opendir("/proc");
    if (proc) {
        struct dirent *de;
        int found = 0;
        while ((de = readdir(proc)) != NULL) {
            if (de->d_name[0] < '0' || de->d_name[0] > '9') continue;
            char path[64], cmd[64];
            snprintf(path, sizeof path, "/proc/%.20s/cmdline", de->d_name);
            int fd = open(path, O_RDONLY | O_CLOEXEC);
            if (fd < 0) continue;
            ssize_t n = read(fd, cmd, sizeof cmd - 1);
            close(fd);
            if (n > 0) {
                cmd[n] = 0;
                if (!strcmp(cmd, "com.sec.imsservice")) { found = 1; break; }
            }
        }
        closedir(proc);
        if (found) return 1;
    }

    /* Fallback on Samsung hardware: ask ServiceManager for the "secims" binder service. */
    char mfr[PROP_VALUE_MAX] = "";
    __system_property_get("ro.product.manufacturer", mfr);
    for (int i = 0; mfr[i]; i++) mfr[i] = (char)tolower((unsigned char)mfr[i]);
    if (!strstr(mfr, "samsung")) return 0;

    int pfd[2];
    if (pipe2(pfd, O_CLOEXEC) < 0) return 0;
    pid_t pid = fork();
    if (pid == 0) {
        close(pfd[0]);
        dup2(pfd[1], STDOUT_FILENO);
        int devnull = open("/dev/null", O_WRONLY);
        if (devnull >= 0) { dup2(devnull, STDERR_FILENO); close(devnull); }
        close(pfd[1]);
        execl("/system/bin/service", "service", "check", "secims", (char *)NULL);
        _exit(127);
    }
    close(pfd[1]);
    if (pid < 0) { close(pfd[0]); return 0; }
    char out[128] = "";
    size_t got = 0;
    struct pollfd pf = { .fd = pfd[0], .events = POLLIN };
    int64_t until = sip_mono_ms() + 1000;
    while (got + 1 < sizeof out) {
        int64_t left = until - sip_mono_ms();
        if (left <= 0 || poll(&pf, 1, (int)left) <= 0) break;
        ssize_t k = read(pfd[0], out + got, sizeof out - 1 - got);
        if (k <= 0) break;
        got += (size_t)k;
    }
    out[got] = 0;
    close(pfd[0]);
    int status = 0;
    if (waitpid(pid, &status, WNOHANG) == 0) {
        usleep(50000);
        if (waitpid(pid, &status, WNOHANG) == 0) { kill(pid, SIGKILL); waitpid(pid, &status, 0); }
    }
    return strstr(out, "secims: found") != NULL;
}

/*
 * Builds the kernel BPF attached to AF_PACKET SOCK_DGRAM (offset 0 = network header).
 * Accepts:
 *   - IPv4 (non-loopback) & IPv6: ESP (50), IPv6 Fragment (44),
 *   - UDP: fragmented IPv4, port 5060 or 4500 (NAT-T), or payload starting with a SIP method / "SIP/",
 *   - TCP: port 5060..5099.
 * Returns the instruction count (<= 96).
 */
#endif
#if defined(__linux__) || defined(SIP_CAP_TEST_BPF)
static int sip_build_bpf(struct sock_filter code[96]) {
    /* Four-byte big-endian prefixes of SIP start lines. */
    static const uint32_t sip4[15] = {
        0x5349502fU, /* SIP/ */
        0x52454749U, /* REGI */
        0x494e5649U, /* INVI */
        0x41434b20U, /* ACK  */
        0x42594520U, /* BYE  */
        0x43414e43U, /* CANC */
        0x4f505449U, /* OPTI */
        0x50524143U, /* PRAC */
        0x53554253U, /* SUBS */
        0x4e4f5449U, /* NOTI */
        0x55504441U, /* UPDA */
        0x52454645U, /* REFE */
        0x4d455353U, /* MESS */
        0x494e464fU, /* INFO */
        0x5055424cU, /* PUBL */
    };
    int n = 0;
    int fix_accept[48], n_acc = 0;
    int fix_drop[48], n_drp = 0;
    int fix_v6 = -1, fix_sip4_v4 = -1, fix_sip4_v6 = -1;

#define EMIT(c_, jt_, jf_, k_) do { code[n++] = (struct sock_filter){ (c_), (jt_), (jf_), (k_) }; } while (0)
#define EMIT_JEQ_ACC(k_) do { fix_accept[n_acc++] = n; EMIT(BPF_JMP | BPF_JEQ | BPF_K, 0, 0, (k_)); } while (0)
#define EMIT_JEQ_DRP(k_) do { fix_drop[n_drp++] = n; EMIT(BPF_JMP | BPF_JEQ | BPF_K, 0, 0, (k_)); } while (0)

    /* Load protocol (ETH_P_IP / ETH_P_IPV6) from skb->protocol. */
    EMIT(BPF_LD | BPF_H | BPF_ABS, 0, 0, (uint32_t)(SKF_AD_OFF + SKF_AD_PROTOCOL));
    fix_v6 = n;
    EMIT(BPF_JMP | BPF_JEQ | BPF_K, 0, 0, ETH_P_IP); /* jf -> v6 check */

    /* ── IPv4 ── */
    EMIT(BPF_LD | BPF_B | BPF_ABS, 0, 0, 12);
    EMIT_JEQ_DRP(127);
    EMIT(BPF_LD | BPF_B | BPF_ABS, 0, 0, 16);
    EMIT_JEQ_DRP(127);
    EMIT(BPF_LD | BPF_B | BPF_ABS, 0, 0, 9);          /* protocol */
    EMIT_JEQ_ACC(IPPROTO_ESP);
    int fix_v4_tcp = n;
    EMIT(BPF_JMP | BPF_JEQ | BPF_K, 0, 0, IPPROTO_UDP); /* jf -> v4_tcp */

    /* IPv4 UDP: accept any fragment, port 5060/4500, or SIP 4-byte prefix. */
    EMIT(BPF_LD | BPF_H | BPF_ABS, 0, 0, 6);
    int fix_v4_ufrag = n;
    EMIT(BPF_JMP | BPF_JSET | BPF_K, 0, 0, 0x3fff);   /* jt -> accept */
    fix_accept[n_acc++] = fix_v4_ufrag;
    EMIT(BPF_LDX | BPF_B | BPF_MSH, 0, 0, 0);         /* X = IHL */
    EMIT(BPF_LD | BPF_H | BPF_IND, 0, 0, 0);          /* sport */
    EMIT_JEQ_ACC(5060);
    EMIT_JEQ_ACC(4500);
    EMIT(BPF_LD | BPF_H | BPF_IND, 0, 0, 2);          /* dport */
    EMIT_JEQ_ACC(5060);
    EMIT_JEQ_ACC(4500);
    EMIT(BPF_LD | BPF_W | BPF_IND, 0, 0, 8);          /* first 4 bytes of UDP payload */
    fix_sip4_v4 = n;
    EMIT(BPF_JMP | BPF_JA, 0, 0, 0);

    /* IPv4 TCP: ports 5060..5099 */
    code[fix_v4_tcp].jf = (uint8_t)(n - fix_v4_tcp - 1);
    int fix_v4_not_tcp = n;
    EMIT(BPF_JMP | BPF_JEQ | BPF_K, 0, 0, IPPROTO_TCP);
    fix_drop[n_drp++] = fix_v4_not_tcp;               /* patched via jf below */
    EMIT(BPF_LD | BPF_H | BPF_ABS, 0, 0, 6);
    int fix_v4_tfrag = n;
    EMIT(BPF_JMP | BPF_JSET | BPF_K, 0, 0, 0x1fff);   /* jt -> drop */
    fix_drop[n_drp++] = fix_v4_tfrag;
    EMIT(BPF_LDX | BPF_B | BPF_MSH, 0, 0, 0);
    EMIT(BPF_LD | BPF_H | BPF_IND, 0, 0, 0);          /* sport */
    EMIT(BPF_JMP | BPF_JGE | BPF_K, 0, 1, 5060);      /* if >= 5060 next, else skip */
    int f_v4_s = n;
    EMIT(BPF_JMP | BPF_JGT | BPF_K, 0, 0, 5099);      /* if <= 5099 (jf) -> accept */
    EMIT(BPF_LD | BPF_H | BPF_IND, 0, 0, 2);          /* dport */
    int f_v4_d1 = n;
    EMIT(BPF_JMP | BPF_JGE | BPF_K, 0, 0, 5060);      /* jf -> drop */
    int f_v4_d2 = n;
    EMIT(BPF_JMP | BPF_JGT | BPF_K, 0, 0, 5099);      /* jt -> drop, jf -> accept */

    /* ── IPv6 ── */
    int lbl_v6 = n;
    code[fix_v6].jf = (uint8_t)(lbl_v6 - fix_v6 - 1);
    int fix_not_v6 = n;
    EMIT(BPF_JMP | BPF_JEQ | BPF_K, 0, 0, ETH_P_IPV6);
    EMIT(BPF_LD | BPF_B | BPF_ABS, 0, 0, 6);          /* next header */
    EMIT_JEQ_ACC(IPPROTO_ESP);
    EMIT_JEQ_ACC(IPPROTO_FRAGMENT);
    int fix_v6_tcp = n;
    EMIT(BPF_JMP | BPF_JEQ | BPF_K, 0, 0, IPPROTO_UDP);

    /* IPv6 UDP */
    EMIT(BPF_LD | BPF_H | BPF_ABS, 0, 0, 40);
    EMIT_JEQ_ACC(5060);
    EMIT_JEQ_ACC(4500);
    EMIT(BPF_LD | BPF_H | BPF_ABS, 0, 0, 42);
    EMIT_JEQ_ACC(5060);
    EMIT_JEQ_ACC(4500);
    EMIT(BPF_LD | BPF_W | BPF_ABS, 0, 0, 48);
    fix_sip4_v6 = n;
    EMIT(BPF_JMP | BPF_JA, 0, 0, 0);

    /* IPv6 TCP: ports 5060..5099 */
    code[fix_v6_tcp].jf = (uint8_t)(n - fix_v6_tcp - 1);
    int fix_v6_not_tcp = n;
    EMIT(BPF_JMP | BPF_JEQ | BPF_K, 0, 0, IPPROTO_TCP);
    EMIT(BPF_LD | BPF_H | BPF_ABS, 0, 0, 40);
    EMIT(BPF_JMP | BPF_JGE | BPF_K, 0, 1, 5060);
    int f_v6_s = n;
    EMIT(BPF_JMP | BPF_JGT | BPF_K, 0, 0, 5099);      /* jf -> accept */
    EMIT(BPF_LD | BPF_H | BPF_ABS, 0, 0, 42);
    int f_v6_d1 = n;
    EMIT(BPF_JMP | BPF_JGE | BPF_K, 0, 0, 5060);      /* jf -> drop */
    int f_v6_d2 = n;
    EMIT(BPF_JMP | BPF_JGT | BPF_K, 0, 0, 5099);      /* jt -> drop, jf -> accept */

    /* Shared 4-byte SIP prefix matcher */
    int lbl_sip4 = n;
    code[fix_sip4_v4].k = (uint32_t)(lbl_sip4 - fix_sip4_v4 - 1);
    code[fix_sip4_v6].k = (uint32_t)(lbl_sip4 - fix_sip4_v6 - 1);
    for (int i = 0; i < 15; i++) EMIT_JEQ_ACC(sip4[i]);

    int lbl_drop = n;
    EMIT(BPF_RET | BPF_K, 0, 0, 0);
    int lbl_accept = n;
    EMIT(BPF_RET | BPF_K, 0, 0, 16384);

    for (int i = 0; i < n_acc; i++) code[fix_accept[i]].jt = (uint8_t)(lbl_accept - fix_accept[i] - 1);
    for (int i = 0; i < n_drp; i++) {
        if (fix_drop[i] == fix_v4_not_tcp) code[fix_drop[i]].jf = (uint8_t)(lbl_drop - fix_drop[i] - 1);
        else code[fix_drop[i]].jt = (uint8_t)(lbl_drop - fix_drop[i] - 1);
    }
    code[f_v4_s].jf = (uint8_t)(lbl_accept - f_v4_s - 1);
    code[f_v4_d1].jf = (uint8_t)(lbl_drop - f_v4_d1 - 1);
    code[f_v4_d2].jt = (uint8_t)(lbl_drop - f_v4_d2 - 1);
    code[f_v4_d2].jf = (uint8_t)(lbl_accept - f_v4_d2 - 1);
    code[fix_not_v6].jf = (uint8_t)(lbl_drop - fix_not_v6 - 1);
    code[fix_v6_not_tcp].jf = (uint8_t)(lbl_drop - fix_v6_not_tcp - 1);
    code[f_v6_s].jf = (uint8_t)(lbl_accept - f_v6_s - 1);
    code[f_v6_d1].jf = (uint8_t)(lbl_drop - f_v6_d1 - 1);
    code[f_v6_d2].jt = (uint8_t)(lbl_drop - f_v6_d2 - 1);
    code[f_v6_d2].jf = (uint8_t)(lbl_accept - f_v6_d2 - 1);

#undef EMIT
#undef EMIT_JEQ_ACC
#undef EMIT_JEQ_DRP
    return n;
}
#endif

#ifdef __linux__
static int sip_attach_bpf(int fd) {
    struct sock_filter code[96];
    int n = sip_build_bpf(code);
    struct sock_fprog prog = { .len = (unsigned short)n, .filter = code };
    return setsockopt(fd, SOL_SOCKET, SO_ATTACH_FILTER, &prog, sizeof prog) == 0;
}

static int sip_cap_open(struct sip_cap *c, sip_cap_cb cb) {
    sip_cap_init(c, cb);
    int pfd = socket(AF_PACKET, SOCK_DGRAM | SOCK_NONBLOCK | SOCK_CLOEXEC, htons(ETH_P_ALL));
    if (pfd < 0) {
        c->err_no = errno;
        return 0;
    }
    int rcv = 256 * 1024;
    setsockopt(pfd, SOL_SOCKET, SO_RCVBUF, &rcv, sizeof rcv);
    sip_attach_bpf(pfd);
    c->pkt_fd = pfd;

    int xfd = socket(AF_NETLINK, SOCK_RAW | SOCK_NONBLOCK | SOCK_CLOEXEC, NETLINK_XFRM);
    if (xfd >= 0) {
        setsockopt(xfd, SOL_SOCKET, SO_RCVBUF, &rcv, sizeof rcv);
        struct sockaddr_nl sa;
        memset(&sa, 0, sizeof sa);
        sa.nl_family = AF_NETLINK;
        sa.nl_groups = XFRMGRP_SA | XFRMGRP_EXPIRE;
        if (bind(xfd, (struct sockaddr *)&sa, sizeof sa) < 0) {
            /* Fall back to unicast-only dump if multicast group bind is refused. */
            sa.nl_groups = 0;
            if (bind(xfd, (struct sockaddr *)&sa, sizeof sa) < 0) { close(xfd); xfd = -1; }
        }
    }
    c->xfrm_fd = xfd;
    if (xfd >= 0 && sip_xfrm_dump_send(c)) sip_xfrm_drain(c, 50);
    c->active = 1;
    return 1;
}

static void sip_cap_close(struct sip_cap *c) {
    if (c->pkt_fd >= 0) { close(c->pkt_fd); c->pkt_fd = -1; }
    if (c->xfrm_fd >= 0) { close(c->xfrm_fd); c->xfrm_fd = -1; }
    c->active = 0;
}

/* Drains all pending packets from pkt_fd (call when POLLIN fires). */
static void sip_cap_on_pkt(struct sip_cap *c) {
    if (c->pkt_fd < 0) return;
    uint8_t buf[16384];
    for (int limit = 0; limit < 128; limit++) {
        struct sockaddr_ll sll;
        socklen_t sl = sizeof sll;
        ssize_t n = recvfrom(c->pkt_fd, buf, sizeof buf, MSG_DONTWAIT, (struct sockaddr *)&sll, &sl);
        if (n <= 0) break;
        if (sll.sll_hatype == ARPHRD_LOOPBACK) continue;
        uint16_t proto = ntohs(sll.sll_protocol);
        if (proto != ETH_P_IP && proto != ETH_P_IPV6) continue;
        int uplink = sll.sll_pkttype == PACKET_OUTGOING;
        sip_cap_feed(c, buf, (int)n, uplink, sip_mono_ms());
    }
}

static void sip_cap_on_xfrm(struct sip_cap *c) {
    sip_xfrm_drain(c, 0);
}

/*
 * What poll() said of the two sockets (0 for one it was not asked about). An error alone (an interface went down) is
 * cleared by reading; a socket that is no more is let go. Left alone, either would end every following poll() at once.
 */
static void sip_cap_ready(struct sip_cap *c, short pkt, short xfrm) {
    if (xfrm & (POLLIN | POLLERR)) sip_cap_on_xfrm(c);
    if (pkt & (POLLIN | POLLERR)) sip_cap_on_pkt(c);
    if ((xfrm & (POLLHUP | POLLNVAL)) && c->xfrm_fd >= 0) { close(c->xfrm_fd); c->xfrm_fd = -1; }
    if ((pkt & (POLLHUP | POLLNVAL)) && c->pkt_fd >= 0) { close(c->pkt_fd); c->pkt_fd = -1; }
}

#else

static inline int sip_cap_wanted(void) { return 0; }
static inline int sip_cap_open(struct sip_cap *c, sip_cap_cb cb) { sip_cap_init(c, cb); return 0; }
static inline void sip_cap_close(struct sip_cap *c) { c->active = 0; }
static inline void sip_cap_on_pkt(struct sip_cap *c) { (void)c; }
static inline void sip_cap_on_xfrm(struct sip_cap *c) { (void)c; }
static inline void sip_cap_ready(struct sip_cap *c, short pkt, short xfrm) { (void)c; (void)pkt; (void)xfrm; }

#endif

/* Formats diagnostic counters as a JSON fragment (without leading comma). */
static inline size_t sip_cap_put_json(const struct sip_cap *c, char *out, size_t cap) {
    return (size_t)snprintf(out, cap,
        "\"sip_cap\":{\"on\":%s,\"xfrm\":%s,\"sa\":%d,\"pkts\":%ld,\"esp\":%ld,\"dec\":%ld,\"null\":%ld,\"miss\":%ld,\"sip\":%ld,\"err\":%d}",
        c->active ? "true" : "false", c->xfrm_fd >= 0 ? "true" : "false", sip_sa_count(c),
        c->pkts, c->esp_pkts, c->esp_dec, c->esp_null, c->esp_miss, c->sip_out, c->err_no);
}

#endif
