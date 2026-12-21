/*
 * sip_cap_test.c: host unit tests for sip_cap.h — AES-128/192/256-CBC, RFC 3686 AES-CTR, RFC 4106 AES-GCM,
 * DES/3DES-CBC, NETLINK_XFRM SA parsing, classic BPF filter, IPv4/IPv6 fragmentation, ESP transport & nested
 * NAT-T tunnel decryption, NULL-ESP heuristic fallback, TCP stream reassembly, and deduplication.
 *
 * Runs on the computer:
 *   cc -Wall -Wextra -o /tmp/sip_cap_test android/modemd/test/sip_cap_test.c && /tmp/sip_cap_test
 */
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#ifndef __linux__
#define SIP_CAP_TEST_XFRM 1
#define SIP_CAP_TEST_BPF 1

/* Minimal Linux netlink / XFRM wire definitions so sip_xfrm_parse() is tested verbatim on macOS. */
struct nlmsghdr {
    uint32_t nlmsg_len;
    uint16_t nlmsg_type;
    uint16_t nlmsg_flags;
    uint32_t nlmsg_seq;
    uint32_t nlmsg_pid;
};
struct nlattr {
    uint16_t nla_len;
    uint16_t nla_type;
};
#define NLMSG_ALIGNTO 4U
#define NLMSG_ALIGN(len) (((len) + NLMSG_ALIGNTO - 1) & ~(NLMSG_ALIGNTO - 1))
#define NLMSG_HDRLEN ((int)NLMSG_ALIGN(sizeof(struct nlmsghdr)))
#define NLMSG_LENGTH(len) ((len) + NLMSG_HDRLEN)
#define NLMSG_DATA(nlh) ((void *)(((char *)(nlh)) + NLMSG_HDRLEN))
#define NLMSG_NEXT(nlh, len) ((len) -= NLMSG_ALIGN((nlh)->nlmsg_len), \
    (struct nlmsghdr *)(((char *)(nlh)) + NLMSG_ALIGN((nlh)->nlmsg_len)))
#define NLMSG_OK(nlh, len) ((len) >= (size_t)sizeof(struct nlmsghdr) && \
    (nlh)->nlmsg_len >= sizeof(struct nlmsghdr) && (nlh)->nlmsg_len <= (len))
#define NLMSG_ERROR 0x2
#define NLMSG_DONE  0x3

typedef union { uint32_t a4; uint32_t a6[4]; } xfrm_address_t;
struct xfrm_id { xfrm_address_t daddr; uint32_t spi; uint8_t proto; };
struct xfrm_selector {
    xfrm_address_t daddr; xfrm_address_t saddr;
    uint16_t dport; uint16_t dport_mask; uint16_t sport; uint16_t sport_mask;
    uint16_t family; uint8_t prefixlen_d; uint8_t prefixlen_s; uint8_t proto;
    int32_t ifindex; uint32_t user;
};
struct xfrm_lifetime_cfg {
    uint64_t soft_byte_limit, hard_byte_limit, soft_packet_limit, hard_packet_limit;
    uint64_t soft_add_expires_seconds, hard_add_expires_seconds, soft_use_expires_seconds, hard_use_expires_seconds;
};
struct xfrm_lifetime_cur { uint64_t bytes, packets, add_time, use_time; };
struct xfrm_stats { uint32_t replay_window, replay, integrity_failed; };
struct xfrm_usersa_info {
    struct xfrm_selector sel;
    struct xfrm_id id;
    xfrm_address_t saddr;
    struct xfrm_lifetime_cfg lft;
    struct xfrm_lifetime_cur curlft;
    struct xfrm_stats stats;
    uint32_t seq;
    uint32_t reqid;
    uint16_t family;
    uint8_t mode;
    uint8_t replay_window;
    uint8_t flags;
};
struct xfrm_usersa_id { xfrm_address_t daddr; uint32_t spi; uint16_t family; uint8_t proto; };
struct xfrm_user_expire { struct xfrm_usersa_info state; uint8_t hard; };
struct xfrm_usersa_flush { uint8_t proto; };
struct xfrm_algo { char alg_name[64]; uint32_t alg_key_len; char alg_key[0]; };
struct xfrm_algo_auth { char alg_name[64]; uint32_t alg_key_len; uint32_t alg_trunc_len; char alg_key[0]; };
struct xfrm_algo_aead { char alg_name[64]; uint32_t alg_key_len; uint32_t alg_icv_len; char alg_key[0]; };

#define XFRM_MSG_NEWSA   0x10
#define XFRM_MSG_DELSA   0x11
#define XFRM_MSG_UPDSA   0x1a
#define XFRM_MSG_EXPIRE  0x14
#define XFRM_MSG_FLUSHSA 0x15
#define XFRMA_ALG_AUTH       1
#define XFRMA_ALG_CRYPT      2
#define XFRMA_ALG_AEAD      18
#define XFRMA_ALG_AUTH_TRUNC 20

/* Minimal classic BPF definitions so sip_build_bpf() is tested verbatim on macOS. */
struct sock_filter { uint16_t code; uint8_t jt; uint8_t jf; uint32_t k; };
#define BPF_LD   0x00
#define BPF_LDX  0x01
#define BPF_JMP  0x05
#define BPF_RET  0x06
#define BPF_W    0x00
#define BPF_H    0x08
#define BPF_B    0x10
#define BPF_ABS  0x20
#define BPF_IND  0x40
#define BPF_MSH  0xa0
#define BPF_JA   0x00
#define BPF_JEQ  0x10
#define BPF_JGT  0x20
#define BPF_JGE  0x30
#define BPF_JSET 0x40
#define BPF_K    0x00
#define SKF_AD_OFF      (-0x1000)
#define SKF_AD_PROTOCOL 0
#define ETH_P_IP   0x0800
#define ETH_P_IPV6 0x86DD
#endif

#include "../sip_cap.h"

static int failures = 0;
#define CHECK(cond, ...) do { \
    if (!(cond)) { \
        failures++; \
        printf("FAIL %s:%d: ", __FILE__, __LINE__); \
        printf(__VA_ARGS__); \
        printf("\n"); \
    } \
} while (0)

/* ── Captured SIP callback recorder ───────────────────────────────────────────────────────────────────────── */

#define CAP_MAX 32
struct cap_msg { int uplink; int len; uint8_t data[4096]; };
static struct cap_msg cap_msgs[CAP_MAX];
static int cap_n = 0;

static void cap_reset(void) { cap_n = 0; }

static void on_sip_record(int uplink, const uint8_t *msg, int len) {
    if (cap_n >= CAP_MAX) return;
    struct cap_msg *m = &cap_msgs[cap_n++];
    m->uplink = uplink;
    m->len = len > (int)sizeof m->data ? (int)sizeof m->data : len;
    memcpy(m->data, msg, (size_t)m->len);
}

/* ── Crypto encryption helpers (for constructing realistic ESP test packets) ──────────────────────────────── */

static void test_aes_cbc_encrypt(const uint8_t *key, int klen, const uint8_t iv[16],
                                 const uint8_t *in, uint8_t *out, int len) {
    struct sip_aes ctx;
    sip_aes_init(&ctx, key, klen);
    uint8_t prev[16];
    memcpy(prev, iv, 16);
    for (int off = 0; off < len; off += 16) {
        uint8_t x[16];
        for (int i = 0; i < 16; i++) x[i] = in[off + i] ^ prev[i];
        sip_aes_encrypt_block(&ctx, x, out + off);
        memcpy(prev, out + off, 16);
    }
}

static void test_des_cbc_encrypt(const uint8_t *key, int klen, const uint8_t iv[8],
                                 const uint8_t *in, uint8_t *out, int len) {
    uint64_t k1[16], k2[16], k3[16];
    sip_des_subkeys(key, k1);
    int triple = (klen == 16 || klen == 24);
    if (triple) {
        sip_des_subkeys(key + 8, k2);
        sip_des_subkeys(klen == 24 ? key + 16 : key, k3);
    }
    uint64_t prev = sip_be64(iv);
    for (int off = 0; off < len; off += 8) {
        uint64_t b = sip_be64(in + off) ^ prev;
        if (triple) {
            b = sip_des_block(b, k1, 0);
            b = sip_des_block(b, k2, 1);
            b = sip_des_block(b, k3, 0);
        } else {
            b = sip_des_block(b, k1, 0);
        }
        sip_put_be64(out + off, b);
        prev = b;
    }
}

/* ── Packet builders ──────────────────────────────────────────────────────────────────────────────────────── */

static int build_udp(uint8_t *out, uint16_t sport, uint16_t dport, const uint8_t *pl, int plen) {
    out[0] = (uint8_t)(sport >> 8); out[1] = (uint8_t)sport;
    out[2] = (uint8_t)(dport >> 8); out[3] = (uint8_t)dport;
    int ulen = 8 + plen;
    out[4] = (uint8_t)(ulen >> 8); out[5] = (uint8_t)ulen;
    out[6] = 0; out[7] = 0;
    memcpy(out + 8, pl, (size_t)plen);
    return ulen;
}

static int build_tcp(uint8_t *out, uint16_t sport, uint16_t dport, uint32_t seq, uint8_t flags,
                     const uint8_t *pl, int plen) {
    memset(out, 0, 20);
    out[0] = (uint8_t)(sport >> 8); out[1] = (uint8_t)sport;
    out[2] = (uint8_t)(dport >> 8); out[3] = (uint8_t)dport;
    sip_put_be32(out + 4, seq);
    out[12] = 0x50; /* 20 bytes */
    out[13] = flags;
    if (plen > 0) memcpy(out + 20, pl, (size_t)plen);
    return 20 + plen;
}

static int build_ipv4(uint8_t *out, const uint8_t src[4], const uint8_t dst[4],
                      uint8_t proto, uint16_t id, uint16_t frag_field, const uint8_t *pl, int plen) {
    memset(out, 0, 20);
    out[0] = 0x45;
    int tlen = 20 + plen;
    out[2] = (uint8_t)(tlen >> 8); out[3] = (uint8_t)tlen;
    out[4] = (uint8_t)(id >> 8); out[5] = (uint8_t)id;
    out[6] = (uint8_t)(frag_field >> 8); out[7] = (uint8_t)frag_field;
    out[8] = 64;
    out[9] = proto;
    memcpy(out + 12, src, 4);
    memcpy(out + 16, dst, 4);
    memcpy(out + 20, pl, (size_t)plen);
    return tlen;
}

static int build_ipv6(uint8_t *out, const uint8_t src[16], const uint8_t dst[16],
                      uint8_t nh, const uint8_t *pl, int plen) {
    memset(out, 0, 40);
    out[0] = 0x60;
    out[4] = (uint8_t)(plen >> 8); out[5] = (uint8_t)plen;
    out[6] = nh;
    out[7] = 64;
    memcpy(out + 8, src, 16);
    memcpy(out + 24, dst, 16);
    memcpy(out + 40, pl, (size_t)plen);
    return 40 + plen;
}

static int build_esp(uint8_t *out, uint32_t spi_be, uint32_t seq, enum sip_esp_alg alg,
                     const uint8_t *key, int klen, const uint8_t *iv, int icv_len,
                     uint8_t next_hdr, const uint8_t *inner, int inner_len) {
    int block = (alg == SIP_ALG_AES_CBC) ? 16 : (alg == SIP_ALG_3DES_CBC || alg == SIP_ALG_DES_CBC) ? 8 : 4;
    int rem = (inner_len + 2) % block;
    int pad = rem ? (block - rem) : 0;
    uint8_t plain[8192];
    memcpy(plain, inner, (size_t)inner_len);
    for (int i = 0; i < pad; i++) plain[inner_len + i] = (uint8_t)(i + 1);
    plain[inner_len + pad] = (uint8_t)pad;
    plain[inner_len + pad + 1] = next_hdr;
    int plen = inner_len + pad + 2;

    memcpy(out, &spi_be, 4);
    sip_put_be32(out + 4, seq);
    int off = 8;
    if (alg == SIP_ALG_NULL) {
        memcpy(out + off, plain, (size_t)plen);
        off += plen;
    } else if (alg == SIP_ALG_AES_CBC) {
        memcpy(out + off, iv, 16);
        off += 16;
        test_aes_cbc_encrypt(key, klen, iv, plain, out + off, plen);
        off += plen;
    } else if (alg == SIP_ALG_AES_CTR || alg == SIP_ALG_AES_GCM) {
        memcpy(out + off, iv, 8);
        off += 8;
        /* CTR is symmetric: encryption == decryption. */
        uint32_t start = alg == SIP_ALG_AES_GCM ? 2U : 1U;
        sip_aes_ctr_decrypt(key, klen, iv, start, plain, out + off, plen);
        off += plen;
    } else if (alg == SIP_ALG_3DES_CBC || alg == SIP_ALG_DES_CBC) {
        memcpy(out + off, iv, 8);
        off += 8;
        test_des_cbc_encrypt(key, klen, iv, plain, out + off, plen);
        off += plen;
    }
    for (int i = 0; i < icv_len; i++) out[off + i] = (uint8_t)(0xA0 + i);
    return off + icv_len;
}

/* ── 1. Crypto test vectors ───────────────────────────────────────────────────────────────────────────────── */

static void test_crypto_vectors(void) {
    /* NIST SP 800-38A F.2.2 (AES-128-CBC) */
    static const uint8_t pt[64] = {
        0x6b,0xc1,0xbe,0xe2,0x2e,0x40,0x9f,0x96,0xe9,0x3d,0x7e,0x11,0x73,0x93,0x17,0x2a,
        0xae,0x2d,0x8a,0x57,0x1e,0x03,0xac,0x9c,0x9e,0xb7,0x6f,0xac,0x45,0xaf,0x8e,0x51,
        0x30,0xc8,0x1c,0x46,0xa3,0x5c,0xe4,0x11,0xe5,0xfb,0xc1,0x19,0x1a,0x0a,0x52,0xef,
        0xf6,0x9f,0x24,0x45,0xdf,0x4f,0x9b,0x17,0xad,0x2b,0x41,0x7b,0xe6,0x6c,0x37,0x10
    };
    static const uint8_t iv[16] = {
        0x00,0x01,0x02,0x03,0x04,0x05,0x06,0x07,0x08,0x09,0x0a,0x0b,0x0c,0x0d,0x0e,0x0f
    };
    static const uint8_t k128[16] = {
        0x2b,0x7e,0x15,0x16,0x28,0xae,0xd2,0xa6,0xab,0xf7,0x15,0x88,0x09,0xcf,0x4f,0x3c
    };
    static const uint8_t ct128[64] = {
        0x76,0x49,0xab,0xac,0x81,0x19,0xb2,0x46,0xce,0xe9,0x8e,0x9b,0x12,0xe9,0x19,0x7d,
        0x50,0x86,0xcb,0x9b,0x50,0x72,0x19,0xee,0x95,0xdb,0x11,0x3a,0x91,0x76,0x78,0xb2,
        0x73,0xbe,0xd6,0xb8,0xe3,0xc1,0x74,0x3b,0x71,0x16,0xe6,0x9e,0x22,0x22,0x95,0x16,
        0x3f,0xf1,0xca,0xa1,0x68,0x1f,0xac,0x09,0x12,0x0e,0xca,0x30,0x75,0x86,0xe1,0xa7
    };
    uint8_t out[64];
    CHECK(sip_aes_cbc_decrypt(k128, 16, iv, ct128, out, 64), "AES-128-CBC decrypt ok");
    CHECK(memcmp(out, pt, 64) == 0, "AES-128-CBC matches NIST SP 800-38A F.2.2");

    /* NIST SP 800-38A F.2.4 (AES-192-CBC) */
    static const uint8_t k192[24] = {
        0x8e,0x73,0xb0,0xf7,0xda,0x0e,0x64,0x52,0xc8,0x10,0xf3,0x2b,
        0x80,0x90,0x79,0xe5,0x62,0xf8,0xea,0xd2,0x52,0x2c,0x6b,0x7b
    };
    static const uint8_t ct192[64] = {
        0x4f,0x02,0x1d,0xb2,0x43,0xbc,0x63,0x3d,0x71,0x78,0x18,0x3a,0x9f,0xa0,0x71,0xe8,
        0xb4,0xd9,0xad,0xa9,0xad,0x7d,0xed,0xf4,0xe5,0xe7,0x38,0x76,0x3f,0x69,0x14,0x5a,
        0x57,0x1b,0x24,0x20,0x12,0xfb,0x7a,0xe0,0x7f,0xa9,0xba,0xac,0x3d,0xf1,0x02,0xe0,
        0x08,0xb0,0xe2,0x79,0x88,0x59,0x88,0x81,0xd9,0x20,0xa9,0xe6,0x4f,0x56,0x15,0xcd
    };
    CHECK(sip_aes_cbc_decrypt(k192, 24, iv, ct192, out, 64), "AES-192-CBC decrypt ok");
    CHECK(memcmp(out, pt, 64) == 0, "AES-192-CBC matches NIST SP 800-38A F.2.4");

    /* NIST SP 800-38A F.2.6 (AES-256-CBC) */
    static const uint8_t k256[32] = {
        0x60,0x3d,0xeb,0x10,0x15,0xca,0x71,0xbe,0x2b,0x73,0xae,0xf0,0x85,0x7d,0x77,0x81,
        0x1f,0x35,0x2c,0x07,0x3b,0x61,0x08,0xd7,0x2d,0x98,0x10,0xa3,0x09,0x14,0xdf,0xf4
    };
    static const uint8_t ct256[64] = {
        0xf5,0x8c,0x4c,0x04,0xd6,0xe5,0xf1,0xba,0x77,0x9e,0xab,0xfb,0x5f,0x7b,0xfb,0xd6,
        0x9c,0xfc,0x4e,0x96,0x7e,0xdb,0x80,0x8d,0x67,0x9f,0x77,0x7b,0xc6,0x70,0x2c,0x7d,
        0x39,0xf2,0x33,0x69,0xa9,0xd9,0xba,0xcf,0xa5,0x30,0xe2,0x63,0x04,0x23,0x14,0x61,
        0xb2,0xeb,0x05,0xe2,0xc3,0x9b,0xe9,0xfc,0xda,0x6c,0x19,0x07,0x8c,0x6a,0x9d,0x1b
    };
    CHECK(sip_aes_cbc_decrypt(k256, 32, iv, ct256, out, 64), "AES-256-CBC decrypt ok");
    CHECK(memcmp(out, pt, 64) == 0, "AES-256-CBC matches NIST SP 800-38A F.2.6");

    /* RFC 3686 §6 Test Vector #1 (AES-128-CTR, 16 bytes) */
    static const uint8_t ctr1_key[20] = {
        0xae,0x68,0x52,0xf8,0x12,0x10,0x67,0xcc,0x4b,0xf7,0xa5,0x76,0x55,0x77,0xf3,0x9e,
        0x00,0x00,0x00,0x30
    };
    static const uint8_t ctr1_iv[8] = { 0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00 };
    static const uint8_t ctr1_ct[16] = {
        0xe4,0x09,0x5d,0x4f,0xb7,0xa7,0xb3,0x79,0x2d,0x61,0x75,0xa3,0x26,0x13,0x11,0xb8
    };
    static const char ctr1_pt[] = "Single block msg";
    CHECK(sip_aes_ctr_decrypt(ctr1_key, 20, ctr1_iv, 1U, ctr1_ct, out, 16), "RFC 3686 #1 decrypt ok");
    CHECK(memcmp(out, ctr1_pt, 16) == 0, "RFC 3686 #1 matches");

    /* RFC 3686 §6 Test Vector #2 (AES-128-CTR, 36 bytes = 2 full blocks + 4 bytes) */
    static const uint8_t ctr2_key[20] = {
        0x7e,0x24,0x06,0x78,0x17,0xfa,0xe0,0xd7,0x43,0xd6,0xce,0x1f,0x32,0x53,0x91,0x63,
        0x00,0x6c,0xb6,0xdb
    };
    static const uint8_t ctr2_iv[8] = { 0xc0,0x54,0x3b,0x59,0xda,0x48,0xd9,0x0b };
    static const uint8_t ctr2_ct[36] = {
        0x51,0x04,0xa1,0x06,0x16,0x8a,0x72,0xd9,0x79,0x0d,0x41,0xee,0x8e,0xda,0xd3,0x88,
        0xeb,0x2e,0x1e,0xfc,0x46,0xda,0x57,0xc8,0xfc,0xe6,0x30,0xdf,0x91,0x41,0xbe,0x28,
        0xf9,0x33,0x27,0x5a
    };
    uint8_t ctr2_pt[36];
    for (int i = 0; i < 36; i++) ctr2_pt[i] = (uint8_t)i;
    CHECK(sip_aes_ctr_decrypt(ctr2_key, 20, ctr2_iv, 1U, ctr2_ct, out, 36), "RFC 3686 #2 decrypt ok");
    CHECK(memcmp(out, ctr2_pt, 36) == 0, "RFC 3686 #2 matches (multi-block + partial)");

    /* RFC 4106 AES-128-GCM keystream (initial counter = 2, 36 bytes) */
    static const uint8_t gcm_ct[36] = {
        0xfb,0x3e,0x0e,0xec,0x56,0xca,0x47,0xd8,0xec,0xf6,0x20,0xcf,0x81,0x51,0xae,0x38,
        0xc9,0x03,0x17,0x6a,0xf5,0x5e,0x72,0xbb,0xe2,0x92,0xad,0x11,0x62,0x31,0xa3,0x72,
        0x04,0x8b,0xb1,0xd9
    };
    CHECK(sip_aes_ctr_decrypt(ctr2_key, 20, ctr2_iv, 2U, gcm_ct, out, 36), "RFC 4106 GCM decrypt ok");
    CHECK(memcmp(out, ctr2_pt, 36) == 0, "RFC 4106 GCM counter=2 matches");

    /* FIPS 46-3 DES vector */
    static const uint8_t des_k[8] = { 0x13,0x34,0x57,0x79,0x9b,0xbc,0xdf,0xf1 };
    static const uint8_t des_iv[8] = { 0,0,0,0,0,0,0,0 };
    static const uint8_t des_pt[8] = { 0x01,0x23,0x45,0x67,0x89,0xab,0xcd,0xef };
    static const uint8_t des_ct[8] = { 0x85,0xe8,0x13,0x54,0x0f,0x0a,0xb4,0x05 };
    CHECK(sip_des_cbc_decrypt(des_k, 8, des_iv, des_ct, out, 8), "DES-CBC decrypt ok");
    CHECK(memcmp(out, des_pt, 8) == 0, "DES matches FIPS 46-3 vector");

    /* 3DES-EDE-CBC (NIST SP 800-67 / RFC 2451 multi-block + 2-key roundtrip) */
    static const uint8_t tdes_k[24] = {
        0x01,0x23,0x45,0x67,0x89,0xab,0xcd,0xef,
        0x23,0x45,0x67,0x89,0xab,0xcd,0xef,0x01,
        0x45,0x67,0x89,0xab,0xcd,0xef,0x01,0x23
    };
    static const uint8_t tdes_iv[8] = { 0x12,0x34,0x56,0x78,0x90,0xab,0xcd,0xef };
    static const char tdes_pt[] = "Now is the time for all ";
    /* 3DES-EDE-CBC ciphertext for key/IV/plaintext above */
    static const uint8_t tdes_ct[24] = {
        0xf3,0xc0,0xff,0x02,0x6c,0x02,0x30,0x89,
        0x65,0x6f,0xbb,0x16,0x9d,0xef,0x7e,0xdb,
        0x30,0xba,0x36,0x07,0x5d,0x6f,0x01,0x76
    };
    CHECK(sip_des_cbc_decrypt(tdes_k, 24, tdes_iv, tdes_ct, out, 24), "3DES-CBC decrypt ok");
    CHECK(memcmp(out, tdes_pt, 24) == 0, "3DES-EDE-CBC matches OpenSSL vector");

    /* 2-key 3DES round-trip */
    uint8_t tdes2_ct[24];
    test_des_cbc_encrypt(tdes_k, 16, tdes_iv, (const uint8_t *)tdes_pt, tdes2_ct, 24);
    CHECK(sip_des_cbc_decrypt(tdes_k, 16, tdes_iv, tdes2_ct, out, 24), "2-key 3DES decrypt ok");
    CHECK(memcmp(out, tdes_pt, 24) == 0, "2-key 3DES round-trip matches");
}

/* ── 2. NETLINK_XFRM parser test ──────────────────────────────────────────────────────────────────────────── */

static size_t append_nlattr(uint8_t *buf, size_t off, uint16_t type, const void *val, size_t vlen) {
    struct nlattr na;
    na.nla_len = (uint16_t)(sizeof na + vlen);
    na.nla_type = type;
    memcpy(buf + off, &na, sizeof na);
    memcpy(buf + off + sizeof na, val, vlen);
    size_t step = (na.nla_len + 3U) & ~3U;
    if (step > na.nla_len) memset(buf + off + na.nla_len, 0, step - na.nla_len);
    return off + step;
}

static size_t build_xfrm_newsa(uint8_t *buf, uint16_t msg_type, uint32_t spi_be, uint16_t family,
                               const uint8_t *daddr, const char *crypt_name, const uint8_t *key, int klen,
                               int is_aead, int aead_icv_bits,
                               const char *auth_name, int auth_trunc_bits) {
    memset(buf, 0, 512);
    struct nlmsghdr nlh;
    memset(&nlh, 0, sizeof nlh);
    nlh.nlmsg_type = msg_type;

    struct xfrm_usersa_info info;
    memset(&info, 0, sizeof info);
    info.id.spi = spi_be;
    info.id.proto = IPPROTO_ESP;
    info.family = family;
    memcpy(&info.id.daddr, daddr, family == AF_INET6 ? 16 : 4);

    size_t off = NLMSG_HDRLEN;
    memcpy(buf + off, &info, sizeof info);
    off += NLMSG_ALIGN(sizeof info);

    if (is_aead) {
        uint8_t raw[sizeof(struct xfrm_algo_aead) + 36];
        memset(raw, 0, sizeof raw);
        struct xfrm_algo_aead a;
        memset(&a, 0, sizeof a);
        snprintf(a.alg_name, sizeof a.alg_name, "%s", crypt_name);
        a.alg_key_len = (uint32_t)(klen * 8);
        a.alg_icv_len = (uint32_t)aead_icv_bits;
        memcpy(raw, &a, sizeof a);
        if (klen > 0) memcpy(raw + sizeof a, key, (size_t)klen);
        off = append_nlattr(buf, off, XFRMA_ALG_AEAD, raw, sizeof a + (size_t)klen);
    } else if (crypt_name) {
        uint8_t raw[sizeof(struct xfrm_algo) + 36];
        memset(raw, 0, sizeof raw);
        struct xfrm_algo a;
        memset(&a, 0, sizeof a);
        snprintf(a.alg_name, sizeof a.alg_name, "%s", crypt_name);
        a.alg_key_len = (uint32_t)(klen * 8);
        memcpy(raw, &a, sizeof a);
        if (klen > 0) memcpy(raw + sizeof a, key, (size_t)klen);
        off = append_nlattr(buf, off, XFRMA_ALG_CRYPT, raw, sizeof a + (size_t)klen);
    }
    if (auth_name && auth_trunc_bits >= 0) {
        struct xfrm_algo_auth aa;
        memset(&aa, 0, sizeof aa);
        snprintf(aa.alg_name, sizeof aa.alg_name, "%s", auth_name);
        aa.alg_key_len = 0;
        aa.alg_trunc_len = (uint32_t)auth_trunc_bits;
        off = append_nlattr(buf, off, XFRMA_ALG_AUTH_TRUNC, &aa, sizeof aa);
    } else if (auth_name) {
        struct xfrm_algo aa;
        memset(&aa, 0, sizeof aa);
        snprintf(aa.alg_name, sizeof aa.alg_name, "%s", auth_name);
        aa.alg_key_len = 0;
        off = append_nlattr(buf, off, XFRMA_ALG_AUTH, &aa, sizeof aa);
    }
    nlh.nlmsg_len = (uint32_t)off;
    memcpy(buf, &nlh, sizeof nlh);
    return NLMSG_ALIGN(off);
}

static void test_xfrm_parser(void) {
    struct sip_cap c;
    sip_cap_init(&c, on_sip_record);

    uint8_t dst6[16] = { 0x20,0x01,0x0d,0xb8,0,0,0,0,0,0,0,0,0,0,0,1 };
    uint8_t dst4[4]  = { 10,20,30,40 };
    uint8_t k16[16]  = { 1,2,3,4,5,6,7,8,9,10,11,12,13,14,15,16 };
    uint8_t k20[20]  = { 1,2,3,4,5,6,7,8,9,10,11,12,13,14,15,16,0xaa,0xbb,0xcc,0xdd };
    uint32_t spi1 = 0x11223344U, spi2 = 0x55667788U, spi3 = 0x99aabbccU, spi4 = 0xdeadbeefU;

    uint8_t msg[2048];
    size_t n = 0;
    n += build_xfrm_newsa(msg + n, XFRM_MSG_NEWSA, spi1, AF_INET6, dst6, "cbc(aes)", k16, 16, 0, 0, "hmac(sha1)", 96);
    n += build_xfrm_newsa(msg + n, XFRM_MSG_NEWSA, spi2, AF_INET6, dst6, "rfc4106(gcm(aes))", k20, 20, 1, 128, NULL, -1);
    n += build_xfrm_newsa(msg + n, XFRM_MSG_NEWSA, spi3, AF_INET, dst4, "ecb(cipher_null)", NULL, 0, 0, 0, "hmac(sha256)", -1);
    n += build_xfrm_newsa(msg + n, XFRM_MSG_NEWSA, spi4, AF_INET, dst4, "cbc(camellia)", k16, 16, 0, 0, "hmac(sha1)", 96);
    /* Append NLMSG_DONE */
    struct nlmsghdr done_hdr;
    memset(&done_hdr, 0, sizeof done_hdr);
    done_hdr.nlmsg_len = NLMSG_HDRLEN;
    done_hdr.nlmsg_type = NLMSG_DONE;
    memcpy(msg + n, &done_hdr, sizeof done_hdr);
    n += NLMSG_HDRLEN;

    int done = sip_xfrm_parse(&c, msg, n);
    CHECK(done == 1, "NLMSG_DONE returned 1");
    CHECK(sip_sa_count(&c) == 3, "3 supported SAs stored (got %d)", sip_sa_count(&c));

    const struct sip_sa *sa1 = sip_sa_find(&c, spi1, AF_INET6, dst6);
    CHECK(sa1 && sa1->alg == SIP_ALG_AES_CBC && sa1->key_len == 16 && sa1->icv_len == 12, "AES-CBC SA parsed");
    const struct sip_sa *sa2 = sip_sa_find(&c, spi2, AF_INET6, dst6);
    CHECK(sa2 && sa2->alg == SIP_ALG_AES_GCM && sa2->key_len == 20 && sa2->icv_len == 16, "AES-GCM SA parsed");
    const struct sip_sa *sa3 = sip_sa_find(&c, spi3, AF_INET, dst4);
    CHECK(sa3 && sa3->alg == SIP_ALG_NULL && sa3->icv_len == 16, "NULL-ESP + legacy sha256 default ICV=16");
    CHECK(sip_sa_find(&c, spi4, AF_INET, dst4) == NULL, "unsupported cipher ignored");

    /* UPDSA updates existing SA */
    n = build_xfrm_newsa(msg, XFRM_MSG_UPDSA, spi1, AF_INET6, dst6, "rfc3686(ctr(aes))", k20, 20, 0, 0, "hmac(sha1)", 96);
    CHECK(sip_xfrm_parse(&c, msg, n) == 0, "UPDSA without DONE returns 0");
    sa1 = sip_sa_find(&c, spi1, AF_INET6, dst6);
    CHECK(sa1 && sa1->alg == SIP_ALG_AES_CTR && sa1->key_len == 20, "UPDSA updated algorithm to AES-CTR");
    CHECK(sip_sa_count(&c) == 3, "UPDSA updated in-place");

    /* Soft EXPIRE keeps SA; hard EXPIRE removes it */
    struct { struct nlmsghdr h; struct xfrm_user_expire ex; } exp;
    memset(&exp, 0, sizeof exp);
    exp.h.nlmsg_len = sizeof exp;
    exp.h.nlmsg_type = XFRM_MSG_EXPIRE;
    exp.ex.state.id.spi = spi1;
    exp.ex.state.id.proto = IPPROTO_ESP;
    exp.ex.state.family = AF_INET6;
    memcpy(&exp.ex.state.id.daddr, dst6, 16);
    exp.ex.hard = 0;
    sip_xfrm_parse(&c, (const uint8_t *)&exp, sizeof exp);
    CHECK(sip_sa_find(&c, spi1, AF_INET6, dst6) != NULL, "soft expire kept SA");
    exp.ex.hard = 1;
    sip_xfrm_parse(&c, (const uint8_t *)&exp, sizeof exp);
    CHECK(sip_sa_find(&c, spi1, AF_INET6, dst6) == NULL, "hard expire deleted SA");

    /* DELSA deletes spi2 */
    struct { struct nlmsghdr h; struct xfrm_usersa_id id; } del;
    memset(&del, 0, sizeof del);
    del.h.nlmsg_len = sizeof del;
    del.h.nlmsg_type = XFRM_MSG_DELSA;
    del.id.spi = spi2;
    del.id.proto = IPPROTO_ESP;
    del.id.family = AF_INET6;
    memcpy(&del.id.daddr, dst6, 16);
    sip_xfrm_parse(&c, (const uint8_t *)&del, sizeof del);
    CHECK(sip_sa_find(&c, spi2, AF_INET6, dst6) == NULL && sip_sa_count(&c) == 1, "DELSA deleted spi2");

    /* FLUSHSA clears remaining */
    struct { struct nlmsghdr h; struct xfrm_usersa_flush fl; } fl;
    memset(&fl, 0, sizeof fl);
    fl.h.nlmsg_len = sizeof fl;
    fl.h.nlmsg_type = XFRM_MSG_FLUSHSA;
    fl.fl.proto = IPPROTO_ESP;
    sip_xfrm_parse(&c, (const uint8_t *)&fl, sizeof fl);
    CHECK(sip_sa_count(&c) == 0, "FLUSHSA cleared all SAs");
}

/* ── 3. End-to-end packet pipeline tests ──────────────────────────────────────────────────────────────────── */

static void test_packet_pipeline(void) {
    struct sip_cap c;
    sip_cap_init(&c, on_sip_record);
    cap_reset();

    uint8_t ip4_ue[4] = { 10, 1, 2, 3 }, ip4_pcscf[4] = { 10, 9, 8, 7 }, ip4_lo[4] = { 127, 0, 0, 1 };
    uint8_t ip6_ue[16] = { 0x2a,0x01,0,0,0,0,0,0,0,0,0,0,0,0,0,0x10 };
    uint8_t ip6_pcscf[16] = { 0x2a,0x01,0,0,0,0,0,0,0,0,0,0,0,0,0,0x20 };
    uint8_t ip6_lo[16] = { 0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,1 };

    const char reg[] =
        "REGISTER sip:ims.example.net SIP/2.0\r\n"
        "Via: SIP/2.0/UDP [2a01::10]:5060;branch=z9hG4bK1\r\n"
        "Call-ID: reg-1@ue\r\n"
        "CSeq: 1 REGISTER\r\n"
        "Content-Length: 0\r\n\r\n";
    const char ok200[] =
        "SIP/2.0 200 OK\r\n"
        "Call-ID: reg-1@ue\r\n"
        "CSeq: 1 REGISTER\r\n"
        "Content-Length: 0\r\n\r\n";

    uint8_t udp[4096], pkt[4096];

    /* Plain IPv4 UDP SIP + loopback ignored */
    int ulen = build_udp(udp, 5060, 5060, (const uint8_t *)reg, (int)strlen(reg));
    int plen = build_ipv4(pkt, ip4_ue, ip4_pcscf, IPPROTO_UDP, 1, 0, udp, ulen);
    sip_cap_feed(&c, pkt, plen, 1, 1000);
    /* Duplicate within 100 ms (stacked interface) -> suppressed */
    sip_cap_feed(&c, pkt, plen, 1, 1100);
    /* Loopback -> ignored */
    int lop = build_ipv4(pkt, ip4_lo, ip4_lo, IPPROTO_UDP, 2, 0, udp, ulen);
    sip_cap_feed(&c, pkt, lop, 1, 2000);
    /* Retransmission after 500 ms -> emitted! */
    plen = build_ipv4(pkt, ip4_ue, ip4_pcscf, IPPROTO_UDP, 3, 0, udp, ulen);
    sip_cap_feed(&c, pkt, plen, 1, 1500);
    CHECK(cap_n == 2 && cap_msgs[0].uplink == 1 && cap_msgs[0].len == (int)strlen(reg),
          "IPv4 plain UDP + dedup + retransmit (cap_n=%d)", cap_n);

    /* IPv6 UDP response with Hop-by-Hop extension header + ::1 ignored */
    cap_reset();
    ulen = build_udp(udp, 5060, 5060, (const uint8_t *)ok200, (int)strlen(ok200));
    uint8_t hbh_udp[4096];
    hbh_udp[0] = IPPROTO_UDP; hbh_udp[1] = 0; memset(hbh_udp + 2, 0, 6);
    memcpy(hbh_udp + 8, udp, (size_t)ulen);
    plen = build_ipv6(pkt, ip6_pcscf, ip6_ue, 0, hbh_udp, 8 + ulen);
    sip_cap_feed(&c, pkt, plen, 0, 3000);
    int lo6 = build_ipv6(pkt, ip6_lo, ip6_lo, IPPROTO_UDP, udp, ulen);
    sip_cap_feed(&c, pkt, lo6, 0, 3500);
    CHECK(cap_n == 1 && cap_msgs[0].uplink == 0 && memcmp(cap_msgs[0].data, ok200, strlen(ok200)) == 0,
          "IPv6 with HBH ext header + ::1 ignored (cap_n=%d)", cap_n);

    /* Fragmented IPv4 UDP (2 fragments arriving out-of-order) */
    cap_reset();
    const char inv[] =
        "INVITE tel:+49170000000 SIP/2.0\r\n"
        "Call-ID: call-frag-4@ue\r\n"
        "CSeq: 1 INVITE\r\n"
        "Content-Type: application/sdp\r\n"
        "Content-Length: 42\r\n\r\n"
        "v=0\r\no=- 1 1 IN IP6 2a01::10\r\nm=audio 5000";
    ulen = build_udp(udp, 31100, 5060, (const uint8_t *)inv, (int)strlen(inv));
    int split4 = 80; /* multiple of 8 */
    uint8_t f2[2048], f1[2048];
    int n2 = build_ipv4(f2, ip4_ue, ip4_pcscf, IPPROTO_UDP, 42, (uint16_t)(split4 / 8), udp + split4, ulen - split4);
    int n1 = build_ipv4(f1, ip4_ue, ip4_pcscf, IPPROTO_UDP, 42, 0x2000, udp, split4);
    sip_cap_feed(&c, f2, n2, 1, 4000);
    CHECK(cap_n == 0, "waiting for first IPv4 fragment");
    sip_cap_feed(&c, f1, n1, 1, 4010);
    CHECK(cap_n == 1 && cap_msgs[0].len == (int)strlen(inv) && memcmp(cap_msgs[0].data, inv, strlen(inv)) == 0,
          "IPv4 out-of-order fragments reassembled");

    /* Fragmented IPv6 UDP (3 fragments, out-of-order) */
    cap_reset();
    int s1 = 48, s2 = 112; /* multiples of 8 */
    uint8_t fh[1024];
    /* Frag 3 (last) */
    fh[0] = IPPROTO_UDP; fh[1] = 0; fh[2] = (uint8_t)(s2 >> 8); fh[3] = (uint8_t)(s2 & 0xf8);
    sip_put_be32(fh + 4, 0x12345678U);
    memcpy(fh + 8, udp + s2, (size_t)(ulen - s2));
    plen = build_ipv6(pkt, ip6_ue, ip6_pcscf, IPPROTO_FRAGMENT, fh, 8 + (ulen - s2));
    sip_cap_feed(&c, pkt, plen, 1, 5000);
    /* Frag 1 (offset 0, M=1) */
    fh[2] = 0; fh[3] = 1;
    memcpy(fh + 8, udp, (size_t)s1);
    plen = build_ipv6(pkt, ip6_ue, ip6_pcscf, IPPROTO_FRAGMENT, fh, 8 + s1);
    sip_cap_feed(&c, pkt, plen, 1, 5005);
    /* Frag 2 (offset s1, M=1) */
    fh[2] = (uint8_t)(s1 >> 8); fh[3] = (uint8_t)((s1 & 0xf8) | 1);
    memcpy(fh + 8, udp + s1, (size_t)(s2 - s1));
    plen = build_ipv6(pkt, ip6_ue, ip6_pcscf, IPPROTO_FRAGMENT, fh, 8 + (s2 - s1));
    sip_cap_feed(&c, pkt, plen, 1, 5010);
    CHECK(cap_n == 1 && cap_msgs[0].len == (int)strlen(inv) && memcmp(cap_msgs[0].data, inv, strlen(inv)) == 0,
          "IPv6 3-way out-of-order fragments reassembled");

    /* NULL-ESP heuristic WITHOUT any XFRM SA (12-byte, 16-byte, and 0-byte ICV) */
    cap_reset();
    int icvs[3] = { 12, 16, 0 };
    uint8_t esp[4096];
    for (int i = 0; i < 3; i++) {
        uint32_t spi = 0x01000000U + (uint32_t)i;
        int elen = build_esp(esp, spi, (uint32_t)(i + 1), SIP_ALG_NULL, NULL, 0, NULL, icvs[i], IPPROTO_UDP, udp, ulen);
        plen = build_ipv6(pkt, ip6_ue, ip6_pcscf, IPPROTO_ESP, esp, elen);
        sip_cap_feed(&c, pkt, plen, 1, 6000 + i * 500);
    }
    CHECK(cap_n == 3 && c.esp_null == 3 && c.esp_miss == 3,
          "NULL-ESP heuristic succeeded for 12/16/0-byte ICV (cap_n=%d null=%ld)", cap_n, c.esp_null);

    /* Encrypted ESP over IPv6: AES-128-CBC, AES-128-CTR, AES-128-GCM, 3DES-CBC, DES-CBC */
    cap_reset();
    static const uint8_t key16[16] = { 0x10,0x11,0x12,0x13,0x14,0x15,0x16,0x17,0x18,0x19,0x1a,0x1b,0x1c,0x1d,0x1e,0x1f };
    static const uint8_t key20[20] = { 0x10,0x11,0x12,0x13,0x14,0x15,0x16,0x17,0x18,0x19,0x1a,0x1b,0x1c,0x1d,0x1e,0x1f, 0xa1,0xb2,0xc3,0xd4 };
    static const uint8_t key24[24] = { 1,2,3,4,5,6,7,8, 9,10,11,12,13,14,15,16, 17,18,19,20,21,22,23,24 };
    static const uint8_t iv16[16]  = { 0x20,0x21,0x22,0x23,0x24,0x25,0x26,0x27,0x28,0x29,0x2a,0x2b,0x2c,0x2d,0x2e,0x2f };

    struct { uint32_t spi; enum sip_esp_alg alg; const uint8_t *k; int kl; int icv; } cases[] = {
        { 0xa0000001U, SIP_ALG_AES_CBC,  key16, 16, 12 },
        { 0xa0000002U, SIP_ALG_AES_CTR,  key20, 20, 12 },
        { 0xa0000003U, SIP_ALG_AES_GCM,  key20, 20, 16 },
        { 0xa0000004U, SIP_ALG_3DES_CBC, key24, 24, 12 },
        { 0xa0000005U, SIP_ALG_DES_CBC,  key24,  8, 12 },
    };
    for (int i = 0; i < 5; i++) {
        sip_sa_put(&c, cases[i].spi, AF_INET6, ip6_pcscf, cases[i].alg, cases[i].k, cases[i].kl, cases[i].icv);
        int elen = build_esp(esp, cases[i].spi, 1, cases[i].alg, cases[i].k, cases[i].kl, iv16, cases[i].icv,
                             IPPROTO_UDP, udp, ulen);
        plen = build_ipv6(pkt, ip6_ue, ip6_pcscf, IPPROTO_ESP, esp, elen);
        sip_cap_feed(&c, pkt, plen, 1, 10000 + i * 500);
    }
    CHECK(cap_n == 5 && c.esp_dec == 5,
          "all 5 encrypted ESP ciphers decrypted (cap_n=%d esp_dec=%ld)", cap_n, c.esp_dec);

    /* VoWiFi nested IPsec: IPv4 UDP 4500 (NAT-T) -> AES-CBC tunnel ESP -> inner IPv6 -> inner AES-CBC transport ESP -> UDP SIP */
    cap_reset();
    uint8_t epdg4[4] = { 198, 51, 100, 1 };
    uint32_t outer_spi = 0xbe000001U;
    sip_sa_put(&c, outer_spi, AF_INET, epdg4, SIP_ALG_AES_CBC, key16, 16, 16);

    /* 4-byte zero IKE keepalive on UDP 4500 must be ignored */
    uint8_t ike_pl[24] = { 0, 0, 0, 0, 'I', 'K', 'E', 'v', '2' };
    int ike_u = build_udp(udp, 4500, 4500, ike_pl, sizeof ike_pl);
    plen = build_ipv4(pkt, ip4_ue, epdg4, IPPROTO_UDP, 99, 0, udp, ike_u);
    sip_cap_feed(&c, pkt, plen, 1, 20000);
    CHECK(cap_n == 0, "NAT-T non-ESP IKE marker ignored");

    /* Inner IPv6 encrypted ESP carrying UDP SIP */
    int inner_u = build_udp(udp, 31100, 5060, (const uint8_t *)reg, (int)strlen(reg));
    uint8_t inner_esp[2048], inner_ip6[2048], outer_esp[2048], outer_udp[2048];
    int ie = build_esp(inner_esp, cases[0].spi, 7, SIP_ALG_AES_CBC, key16, 16, iv16, 12, IPPROTO_UDP, udp, inner_u);
    int ii = build_ipv6(inner_ip6, ip6_ue, ip6_pcscf, IPPROTO_ESP, inner_esp, ie);
    /* Outer IPv4 NAT-T UDP 4500 tunnel ESP wrapping inner IPv6 */
    int oe = build_esp(outer_esp, outer_spi, 42, SIP_ALG_AES_CBC, key16, 16, iv16, 16, IPPROTO_IPV6, inner_ip6, ii);
    int ou = build_udp(outer_udp, 4500, 4500, outer_esp, oe);
    plen = build_ipv4(pkt, ip4_ue, epdg4, IPPROTO_UDP, 100, 0, outer_udp, ou);
    sip_cap_feed(&c, pkt, plen, 1, 20500);
    CHECK(cap_n == 1 && cap_msgs[0].len == (int)strlen(reg) && memcmp(cap_msgs[0].data, reg, strlen(reg)) == 0,
          "VoWiFi nested NAT-T tunnel + inner transport ESP decrypted (cap_n=%d)", cap_n);

    /* TCP stream reassembly inside AES-256-CBC ESP:
     * - initial non-SIP garbage ignored before mid-stream sync
     * - multi-segment INVITE with Content-Length + out-of-order segment arrival + retransmission
     * - pipelined RFC 5626 CRLF keepalive + compact "l:" header message in one segment */
    cap_reset();
    static const uint8_t key32[32] = {
        0x30,0x31,0x32,0x33,0x34,0x35,0x36,0x37,0x38,0x39,0x3a,0x3b,0x3c,0x3d,0x3e,0x3f,
        0x40,0x41,0x42,0x43,0x44,0x45,0x46,0x47,0x48,0x49,0x4a,0x4b,0x4c,0x4d,0x4e,0x4f
    };
    uint32_t tcp_spi = 0xc0000001U;
    sip_sa_put(&c, tcp_spi, AF_INET6, ip6_pcscf, SIP_ALG_AES_CBC, key32, 32, 12);

    const char tcp_msg1[] =
        "INVITE sip:+1555@ims.net SIP/2.0\r\n"
        "Call-ID: tcp-1@ue\r\n"
        "CSeq: 1 INVITE\r\n"
        "Content-Length: 14\r\n\r\n"
        "v=0\r\ns=hello\r\n";
    const char tcp_msg2[] =
        "BYE sip:+1555@ims.net SIP/2.0\r\n"
        "Call-ID: tcp-1@ue\r\n"
        "CSeq: 2 BYE\r\n"
        "l: 0\r\n\r\n";
    uint8_t tcp_buf[2048];
    uint32_t seq = 1000;

    /* Garbage mid-stream before SIP start */
    int tl = build_tcp(tcp_buf, 31200, 31100, 900, 0x18, (const uint8_t *)"random-continuation-bytes", 25);
    int el = build_esp(esp, tcp_spi, 1, SIP_ALG_AES_CBC, key32, 32, iv16, 12, IPPROTO_TCP, tcp_buf, tl);
    plen = build_ipv6(pkt, ip6_ue, ip6_pcscf, IPPROTO_ESP, esp, el);
    sip_cap_feed(&c, pkt, plen, 1, 30000);
    CHECK(cap_n == 0, "mid-stream garbage ignored");

    /* Part 1 of msg1 (first 40 bytes) */
    int p1 = 40, p2 = 30, p3 = (int)strlen(tcp_msg1) - p1 - p2;
    tl = build_tcp(tcp_buf, 31200, 31100, seq, 0x18, (const uint8_t *)tcp_msg1, p1);
    el = build_esp(esp, tcp_spi, 2, SIP_ALG_AES_CBC, key32, 32, iv16, 12, IPPROTO_TCP, tcp_buf, tl);
    plen = build_ipv6(pkt, ip6_ue, ip6_pcscf, IPPROTO_ESP, esp, el);
    sip_cap_feed(&c, pkt, plen, 1, 30010);
    /* Retransmit part 1 -> must be ignored */
    sip_cap_feed(&c, pkt, plen, 1, 30015);
    /* Part 3 arrives OUT OF ORDER before part 2! */
    uint8_t tail_with_msg2[512];
    int tail_len = 0;
    memcpy(tail_with_msg2 + tail_len, tcp_msg1 + p1 + p2, (size_t)p3); tail_len += p3;
    memcpy(tail_with_msg2 + tail_len, "\r\n\r\n", 4); tail_len += 4; /* RFC 5626 keepalive */
    memcpy(tail_with_msg2 + tail_len, tcp_msg2, strlen(tcp_msg2)); tail_len += (int)strlen(tcp_msg2);
    tl = build_tcp(tcp_buf, 31200, 31100, seq + (uint32_t)(p1 + p2), 0x18, tail_with_msg2, tail_len);
    el = build_esp(esp, tcp_spi, 3, SIP_ALG_AES_CBC, key32, 32, iv16, 12, IPPROTO_TCP, tcp_buf, tl);
    plen = build_ipv6(pkt, ip6_ue, ip6_pcscf, IPPROTO_ESP, esp, el);
    sip_cap_feed(&c, pkt, plen, 1, 30020);
    CHECK(cap_n == 0, "waiting for missing middle TCP segment");
    /* Now part 2 arrives -> drains BOTH msg1 and pipelined msg2! */
    tl = build_tcp(tcp_buf, 31200, 31100, seq + (uint32_t)p1, 0x18, (const uint8_t *)tcp_msg1 + p1, p2);
    el = build_esp(esp, tcp_spi, 4, SIP_ALG_AES_CBC, key32, 32, iv16, 12, IPPROTO_TCP, tcp_buf, tl);
    plen = build_ipv6(pkt, ip6_ue, ip6_pcscf, IPPROTO_ESP, esp, el);
    sip_cap_feed(&c, pkt, plen, 1, 30030);
    CHECK(cap_n == 2, "TCP OOO + pipelined + compact l: emitted 2 messages (got %d)", cap_n);
    if (cap_n == 2) {
        CHECK(cap_msgs[0].len == (int)strlen(tcp_msg1) && memcmp(cap_msgs[0].data, tcp_msg1, strlen(tcp_msg1)) == 0,
              "TCP message 1 exact");
        CHECK(cap_msgs[1].len == (int)strlen(tcp_msg2) && memcmp(cap_msgs[1].data, tcp_msg2, strlen(tcp_msg2)) == 0,
              "TCP message 2 (compact l:) exact");
    }

    /* Truncated / malformed packets must not crash or emit */
    cap_reset();
    uint8_t bad1[10] = { 0x45, 0, 0, 10 };
    uint8_t bad2[20] = { 0x4f, 0, 0, 20 }; /* IHL=60 > len */
    uint8_t bad3[40] = { 0x60, 0, 0, 0, 0, 20, IPPROTO_ESP }; /* truncated IPv6 */
    sip_cap_feed(&c, bad1, sizeof bad1, 0, 40000);
    sip_cap_feed(&c, bad2, sizeof bad2, 0, 40001);
    sip_cap_feed(&c, bad3, sizeof bad3, 0, 40002);
    CHECK(cap_n == 0, "malformed packets ignored");

    /* JSON diagnostic summary */
    char json[256];
    size_t jn = sip_cap_put_json(&c, json, sizeof json);
    CHECK(jn > 0 && strstr(json, "\"sip_cap\":{\"on\":false,") && strstr(json, "\"dec\":") && strstr(json, "\"sip\":"),
          "diagnostic JSON formatted: %s", json);
}

/* ── 4. Classic BPF VM to verify sip_build_bpf() ──────────────────────────────────────────────────────────── */

static uint32_t run_bpf(const struct sock_filter *code, int n, uint16_t eth_proto, const uint8_t *pkt, int len) {
    uint32_t A = 0, X = 0;
    for (int pc = 0; pc < n; pc++) {
        const struct sock_filter *f = &code[pc];
        uint16_t cls = f->code & 0x07;
        if (cls == BPF_LD) {
            uint16_t mode = f->code & 0xe0;
            uint16_t sz = f->code & 0x18;
            if (mode == BPF_ABS && f->k == (uint32_t)(SKF_AD_OFF + SKF_AD_PROTOCOL)) {
                A = eth_proto;
                continue;
            }
            uint32_t off = (mode == BPF_IND) ? (X + f->k) : f->k;
            int need = sz == BPF_B ? 1 : sz == BPF_H ? 2 : 4;
            if ((int64_t)off + need > len) return 0;
            if (need == 1) A = pkt[off];
            else if (need == 2) A = sip_be16(pkt + off);
            else A = sip_be32(pkt + off);
        } else if (cls == BPF_LDX) {
            if ((f->code & 0xe0) == BPF_MSH) {
                if ((int)f->k >= len) return 0;
                X = (uint32_t)((pkt[f->k] & 0x0f) * 4);
            }
        } else if (cls == BPF_JMP) {
            uint16_t op = f->code & 0xf0;
            if (op == BPF_JA) { pc += (int)f->k; continue; }
            int cond = 0;
            if (op == BPF_JEQ) cond = (A == f->k);
            else if (op == BPF_JGT) cond = (A > f->k);
            else if (op == BPF_JGE) cond = (A >= f->k);
            else if (op == BPF_JSET) cond = ((A & f->k) != 0);
            pc += cond ? (int)f->jt : (int)f->jf;
        } else if (cls == BPF_RET) {
            return f->k;
        }
    }
    return 0;
}

static void test_bpf_filter(void) {
    struct sock_filter code[96];
    int n = sip_build_bpf(code);
    CHECK(n > 0 && n <= 96, "BPF program size %d <= 96", n);

    uint8_t ip4_a[4] = { 10, 1, 2, 3 }, ip4_b[4] = { 10, 9, 8, 7 }, ip4_lo[4] = { 127, 0, 0, 1 };
    uint8_t ip6_a[16] = { 0x20,0x01,0,0,0,0,0,0,0,0,0,0,0,0,0,1 };
    uint8_t ip6_b[16] = { 0x20,0x01,0,0,0,0,0,0,0,0,0,0,0,0,0,2 };
    uint8_t l4[256], pkt[512];
    int l, p;

    /* Non-IP (ARP) -> drop */
    CHECK(run_bpf(code, n, 0x0806, pkt, 64) == 0, "BPF drops ARP");

    /* IPv4 loopback -> drop even on port 5060 */
    l = build_udp(l4, 5060, 5060, (const uint8_t *)"SIP/2.0 200 OK", 14);
    p = build_ipv4(pkt, ip4_lo, ip4_b, IPPROTO_UDP, 1, 0, l4, l);
    CHECK(run_bpf(code, n, ETH_P_IP, pkt, p) == 0, "BPF drops IPv4 src 127.x");
    p = build_ipv4(pkt, ip4_a, ip4_lo, IPPROTO_UDP, 1, 0, l4, l);
    CHECK(run_bpf(code, n, ETH_P_IP, pkt, p) == 0, "BPF drops IPv4 dst 127.x");

    /* IPv4 ESP -> accept */
    p = build_ipv4(pkt, ip4_a, ip4_b, IPPROTO_ESP, 1, 0, l4, 32);
    CHECK(run_bpf(code, n, ETH_P_IP, pkt, p) > 0, "BPF accepts IPv4 ESP");

    /* IPv4 UDP 5060, 4500, dynamic SIP, fragmented -> accept; QUIC -> drop */
    l = build_udp(l4, 5060, 31100, (const uint8_t *)"\x01\x02\x03\x04", 4);
    p = build_ipv4(pkt, ip4_a, ip4_b, IPPROTO_UDP, 1, 0, l4, l);
    CHECK(run_bpf(code, n, ETH_P_IP, pkt, p) > 0, "BPF accepts IPv4 UDP 5060");

    l = build_udp(l4, 4500, 4500, (const uint8_t *)"\x01\x02\x03\x04", 4);
    p = build_ipv4(pkt, ip4_a, ip4_b, IPPROTO_UDP, 1, 0, l4, l);
    CHECK(run_bpf(code, n, ETH_P_IP, pkt, p) > 0, "BPF accepts IPv4 UDP 4500");

    l = build_udp(l4, 31100, 32200, (const uint8_t *)"INVITE sip:x SIP/2.0", 20);
    p = build_ipv4(pkt, ip4_a, ip4_b, IPPROTO_UDP, 1, 0, l4, l);
    CHECK(run_bpf(code, n, ETH_P_IP, pkt, p) > 0, "BPF accepts IPv4 UDP dynamic SIP");

    l = build_udp(l4, 54321, 443, (const uint8_t *)"\xc0\x00\x00\x01QUIC", 8);
    p = build_ipv4(pkt, ip4_a, ip4_b, IPPROTO_UDP, 1, 0, l4, l);
    CHECK(run_bpf(code, n, ETH_P_IP, pkt, p) == 0, "BPF drops IPv4 QUIC UDP 443");

    p = build_ipv4(pkt, ip4_a, ip4_b, IPPROTO_UDP, 1, 0x2000, l4, l);
    CHECK(run_bpf(code, n, ETH_P_IP, pkt, p) > 0, "BPF accepts IPv4 UDP fragment");

    /* IPv4 TCP 5060..5099 -> accept; 443 / 5100 -> drop */
    l = build_tcp(l4, 41234, 5060, 1, 0x18, (const uint8_t *)"x", 1);
    p = build_ipv4(pkt, ip4_a, ip4_b, IPPROTO_TCP, 1, 0, l4, l);
    CHECK(run_bpf(code, n, ETH_P_IP, pkt, p) > 0, "BPF accepts IPv4 TCP dport 5060");
    l = build_tcp(l4, 5099, 41234, 1, 0x18, (const uint8_t *)"x", 1);
    p = build_ipv4(pkt, ip4_a, ip4_b, IPPROTO_TCP, 1, 0, l4, l);
    CHECK(run_bpf(code, n, ETH_P_IP, pkt, p) > 0, "BPF accepts IPv4 TCP sport 5099");
    l = build_tcp(l4, 41234, 443, 1, 0x18, (const uint8_t *)"x", 1);
    p = build_ipv4(pkt, ip4_a, ip4_b, IPPROTO_TCP, 1, 0, l4, l);
    CHECK(run_bpf(code, n, ETH_P_IP, pkt, p) == 0, "BPF drops IPv4 TCP 443");

    /* IPv6 ESP, Fragment, UDP 5060/4500/SIP, TCP 5060..5099 -> accept; QUIC/HTTPS -> drop */
    p = build_ipv6(pkt, ip6_a, ip6_b, IPPROTO_ESP, l4, 32);
    CHECK(run_bpf(code, n, ETH_P_IPV6, pkt, p) > 0, "BPF accepts IPv6 ESP");
    p = build_ipv6(pkt, ip6_a, ip6_b, IPPROTO_FRAGMENT, l4, 32);
    CHECK(run_bpf(code, n, ETH_P_IPV6, pkt, p) > 0, "BPF accepts IPv6 Fragment");
    l = build_udp(l4, 31100, 32200, (const uint8_t *)"REGISTER sip:x", 14);
    p = build_ipv6(pkt, ip6_a, ip6_b, IPPROTO_UDP, l4, l);
    CHECK(run_bpf(code, n, ETH_P_IPV6, pkt, p) > 0, "BPF accepts IPv6 UDP dynamic SIP");
    l = build_udp(l4, 54321, 443, (const uint8_t *)"\xc0\x00\x00\x01QUIC", 8);
    p = build_ipv6(pkt, ip6_a, ip6_b, IPPROTO_UDP, l4, l);
    CHECK(run_bpf(code, n, ETH_P_IPV6, pkt, p) == 0, "BPF drops IPv6 QUIC UDP 443");
    l = build_tcp(l4, 5075, 41234, 1, 0x18, (const uint8_t *)"x", 1);
    p = build_ipv6(pkt, ip6_a, ip6_b, IPPROTO_TCP, l4, l);
    CHECK(run_bpf(code, n, ETH_P_IPV6, pkt, p) > 0, "BPF accepts IPv6 TCP 5075");
    l = build_tcp(l4, 41234, 443, 1, 0x18, (const uint8_t *)"x", 1);
    p = build_ipv6(pkt, ip6_a, ip6_b, IPPROTO_TCP, l4, l);
    CHECK(run_bpf(code, n, ETH_P_IPV6, pkt, p) == 0, "BPF drops IPv6 TCP 443");
}

int main(void) {
    test_crypto_vectors();
    test_xfrm_parser();
    test_packet_pipeline();
    test_bpf_filter();
    printf("%s\n", failures ? "FAILED" : "ok");
    return failures != 0;
}
