/* Call RTP (VoLTE, VoNR) as the modem logs it per packet, summed into the streams of a "stats" answer.
 * Part of efira-diagd.c. */
#ifndef DIAG_IMS_H
#define DIAG_IMS_H

/* ── 0x1568 "IMS RTP SN and Payload" ──────────────────────────────
 * One log per RTP packet each way: 50 a second in a voice call. Layouts of versions 1–22 (12, 13, 20 and 22 seen):
 *   v1:     u8 version, u8 direction, u32 SSRC, u16 sequence number, u32 RTP timestamp, u8 payload type,
 *           u16 packet size, u16 payload size, the payload (17 bytes before it).
 *   v2–v22: u8 version, u8 direction (v6 on: 3 bits, then the RAT in 5 bits: 1 LTE, 2 WLAN, 3 NR5G), u16 sequence
 *           number, u32 SSRC, u32 RTP timestamp, u8 codec, u8 media (0 audio, 1 video), u16 packet size, u16 payload
 *           size, the payload (18 bytes before it); from v8 the payload is split further.
 * Direction 0 is "Network To UE", 1 "UE To Network". Codecs: 0 AMR, 1 AMR-WB, 2–4 and 8 video, 5 G.711 µ-law,
 * 6 G.711 A-law, 7 EVS, 9 telephone events, 10 T.140 text, 11 and 12 "AMR_WB_1" and "AMR_WB_2".
 * Audio has its own part after the 18 bytes (v2–v6, v8–v22; v7 differs): u8 marker, u8 CMR, u8 F, then for EVS from
 * v8 u8 FT mode (0 EVS primary, 1 AMR-WB IO), then u8 frame type and u8 frame quality. The frame type is the rate as
 * numbered in RFC 4867 and TS 26.445: AMR 0–7 (4.75 … 12.2), 8 SID; AMR-WB 0–8 (6.6 … 23.85), 9 SID; EVS primary
 * 0–11 (2.8 … 128 kbit/s), 12 SID; 14 a lost frame, 15 no data.
 * The packet size counts the RTP header (rtp_payload).
 *
 * Packet time is the log's own (modem clock, not arrival: DCI hands logs over in bursts). From it and the RTP
 * timestamps the RFC 3550 interarrival jitter is kept at the codec's clock, as efira-sdmd does for Shannon; losses are
 * gaps in sequence numbers. Video, telephone events and text are skipped: they run on their own clocks and are not
 * speech. */
#define RTP_LOG 0x1568
#define RTP_HEAD_V1 17
#define RTP_HEAD 18
#define RTP_LAST_VERSION 22
#define RTP_FIXED_HEADER 12           /* V to SSRC, before any CSRC */
#define RTP_EVS_128 (2 << 8 | 11)     /* rtp_speech_frame of EVS primary 128 kbit/s, and the frame's bytes */
#define RTP_EVS_128_BYTES 320
#define RTP_FT_MODE 21                /* EVS's FT mode, v8 on */
#define RTP_KEPT 24                   /* header plus the audio part's six bytes: what "raws" keeps (no speech) */

/* One direction of a SIM's stream. */
struct rtp_dir {
    int seen, quiet;                  /* had packets; windows without any since (reported for a few, then dropped) */
    int have_last, pt, codec;         /* pt: RTP payload type (v1), else -1; codec (v2 on), else -1 */
    int frame;                        /* last speech frame (rtp_speech_frame); -1: none yet */
    uint32_t ssrc, last_ts, clock, size;
    uint16_t last_seq;
    uint64_t last_us;                 /* last packet's log time, µs; 0: none to measure from */
    double jitter_us;
    long packets, bytes, lost, total, total_lost;
};
static struct rtp_dir rtp_s[SIMS][2]; /* [SIM][0 received, 1 sent] */
static long rtp_logs, rtp_other;      /* 0x1568 logs read; of an unknown version, too short or unreadable */
static int rtp_other_version;         /* version of the last such log */
/* The RAT of the SIM's last speech packet (v6 on): 1 LTE, 2 WLAN, 3 NR5G; 0 unknown. Seen as 3 in a VoNR call and 1 in
 * a VoLTE call (v22); 2 is the modem's name for IMS over Wi-Fi (ePDG). */
static int rtp_rat[SIMS];

/* ── EVS bandwidth ─────────────────────────────────────────────────
 * Packets do not carry it; it comes from two event reports and covers both directions.
 * EVENT_VOICE_EVS_PARAMS (2883): u32 VSID, then the encoder's bandwidth (0 NB, 1 WB, 2 SWB, 3 FB), the decoder's, …
 * EVENT_IMS_CODEC_INITIALIZATION (2141), used when the first is missing: u8 channel, u8 direction, u8 codec (4 EVS),
 * u8 mode (EVS NB modes 19–25, WB 26–38, SWB 39–48, FB 49–55). Kept per SIM as bandwidth + 1 (0: unknown) until the
 * call's streams are gone. */
#define EVENT_IMS_CODEC_INIT 2141
#define EVENT_EVS_PARAMS 2883
static int evs_band_params[SIMS], evs_band_init[SIMS];
static int rtp_live[SIMS];            /* a stream of the SIM was in the last answer */

/* An event report of SIM [index], payload [p]. Called with the lock held. */
static void ims_event(int index, int id, const uint8_t *p, int n) {
    if (index < 0 || index >= SIMS) return;
    if (id == EVENT_EVS_PARAMS && n >= 5 && p[4] <= 3) evs_band_params[index] = p[4] + 1;
    if (id == EVENT_IMS_CODEC_INIT && n >= 4 && p[2] == 4) {
        const int mode = p[3];
        evs_band_init[index] = mode >= 19 && mode <= 25 ? 1 : mode >= 26 && mode <= 38 ? 2 : mode >= 39 && mode <= 48 ? 3 :
                               mode >= 49 && mode <= 55 ? 4 : 0;
    }
}

/* For a frame type of [codec] that carries speech ([io]: EVS AMR-WB IO mode): kind << 8 | rate index, kinds 0 AMR,
 * 1 AMR-WB, 2 EVS primary, 3 EVS AMR-WB IO. -1 for SID, a lost frame, no data, or a codec without frame types. */
static int rtp_speech_frame(int codec, int io, int ft) {
    switch (codec) {
    case 0: return ft >= 0 && ft <= 7 ? ft : -1;
    case 1: case 11: case 12: return ft >= 0 && ft <= 8 ? 1 << 8 | ft : -1;
    case 7: return io ? (ft >= 0 && ft <= 8 ? 3 << 8 | ft : -1) : (ft >= 0 && ft <= 11 ? 2 << 8 | ft : -1);
    default: return -1;
    }
}

/* A log's time in µs: the upper 48 bits count 1.25 ms, the lower 16 the 1/32 chips within (49152 per 1.25 ms). */
static uint64_t diag_time_us(uint64_t stamp) {
    uint64_t sub = stamp & 0xffff;
    return (stamp >> 16) * 1250 + (sub < 49152 ? sub * 1250 / 49152 : 0);
}

/* The RTP timestamp clock of a codec; 0 for anything but speech. */
static uint32_t rtp_codec_clock(int codec) {
    switch (codec) {
    case 0: case 5: case 6: return 8000;               /* AMR, G.711 */
    case 1: case 7: case 11: case 12: return 16000;    /* AMR-WB, EVS (always 16 kHz in RTP), AMR-WB of EVS */
    default: return 0;
    }
}

/* The codec's name (EVS bandwidth and rate: rtp_speech_name). */
static const char *rtp_codec_name(int codec) {
    switch (codec) {
    case 0: return "AMR";
    case 1: return "AMR-WB";
    case 5: return "G.711 u-law";
    case 6: return "G.711 a-law";
    case 7: return "EVS";
    case 11: return "AMR_WB_1";
    case 12: return "AMR_WB_2";
    default: return NULL;
    }
}

/* Rates by frame type index, kbit/s, formatted as the app writes them elsewhere. */
static const char *const AMR_KBPS[] = { "4.75", "5.15", "5.90", "6.70", "7.40", "7.95", "10.20", "12.20" };
static const char *const AMR_WB_KBPS[] = { "6.60", "8.85", "12.65", "14.25", "15.85", "18.25", "19.85", "23.05", "23.85" };
static const char *const EVS_KBPS[] = { "2.8", "7.2", "8.0", "9.6", "13.2", "16.4", "24.4", "32.0", "48.0", "64.0", "96.0", "128.0" };
static const char *const EVS_BANDS[] = { "NB", "WB", "SWB", "FB" };

/* [codec] with the rate of its last speech [frame] where there is one ("EVS-SWB 13.2", "EVS 13.2" without bandwidth,
 * "EVS IO 12.65", "AMR-WB 12.65"), into [out]; NULL when it is not speech. [band]: EVS bandwidth + 1 for the SIM, 0 when
 * unknown. */
static const char *rtp_speech_name(char *out, size_t cap, int codec, int frame, int band) {
    const char *name = codec >= 0 ? rtp_codec_name(codec) : NULL;
    if (!name) return NULL;
    const int kind = frame >= 0 ? frame >> 8 : -1, rate = frame & 0xFF;
    const char *kbps = kind == 0 ? AMR_KBPS[rate] : kind == 1 || kind == 3 ? AMR_WB_KBPS[rate] : kind == 2 ? EVS_KBPS[rate] : NULL;
    if (codec == 7 && kind == 3) snprintf(out, cap, "EVS IO %s", kbps);
    else if (codec == 7 && band > 0) snprintf(out, cap, "EVS-%s%s%s", EVS_BANDS[band - 1], kbps ? " " : "", kbps ? kbps : "");
    else snprintf(out, cap, "%s%s%s", name, kbps ? " " : "", kbps ? kbps : "");
    return out;
}

/* Adds a packet to stream [r]: [at] its time, µs (0: unknown); [codec] and [pt] -1 when unknown; [frame] as
 * rtp_speech_frame gives it. */
static void rtp_packet(struct rtp_dir *r, uint64_t at, uint32_t ssrc, uint32_t seq, uint32_t ts, uint32_t size, int codec, int pt, int frame) {
    if (!r->have_last || ssrc != r->ssrc) {
        /* A new stream: counting starts here. */
        r->have_last = 1; r->ssrc = ssrc; r->jitter_us = 0; r->total = 0; r->total_lost = 0; r->frame = -1;
        r->clock = codec >= 0 ? rtp_codec_clock(codec) : 16000;
    } else {
        const uint32_t steps = (seq - r->last_seq) & 0xffff;
        /* A duplicate, or a packet arriving after later ones: counted, but not measured. A late one was counted lost
         * when the later ones came, so that loss is taken back. */
        if (steps == 0 || steps >= 0x8000) {
            if (steps > 0x10000 - 3000) {
                if (r->total_lost > 0) r->total_lost--;
                if (r->lost > 0) r->lost--;
            }
            r->packets++; r->bytes += size; r->total++; r->seen = 1; r->quiet = 0;
            return;
        }
        if (steps > 1 && steps < 3000) { r->lost += steps - 1; r->total_lost += steps - 1; }
        if (steps < 3000 && at && r->last_us && at > r->last_us) {
            const uint64_t dt_us = at - r->last_us;
            const uint32_t dts = ts - r->last_ts;
            /* Without a codec (v1), a 20 ms frame gives the clock: 160 per frame at 8 kHz, 320 at 16 kHz, … */
            if (codec < 0 && steps == 1 && dt_us > 15000 && dt_us < 25000 && (dts == 160 || dts == 320 || dts == 640 || dts == 960)) r->clock = dts * 50;
            double d = (double)dt_us - (double)dts * 1e6 / r->clock;
            if (d < 0) d = -d;
            if (d < 2e6) r->jitter_us += (d - r->jitter_us) / 16.0;
        }
    }
    r->last_seq = (uint16_t)seq; r->last_ts = ts; r->last_us = at;
    /* Silence (SID, no data) keeps the speech's rate; a new codec has none yet. */
    if (codec != r->codec) r->frame = -1;
    if (frame >= 0) r->frame = frame;
    r->size = size; r->pt = pt; r->codec = codec;
    r->packets++; r->bytes += size; r->total++;
    r->seen = 1; r->quiet = 0;
}

/* Bytes of payload in a packet from the log's two sizes. [size] is the whole RTP packet's: [logged], the payload's own,
 * plus the fixed header (RFC 3550) in v12, v13, v20 and v22. [logged] is not used alone: it is what the log holds, which
 * may be cut short. Equal sizes leave no room for a header.
 * A received packet's [size] is its low byte only: EVS 128 comes as 76 for 332. Its frame is 320 bytes (TS 26.445 Table
 * A.1) and goes one to a packet (TS 26.114 Table 7.1); no other single frame takes a packet over 255. */
static uint32_t rtp_payload(uint32_t size, uint32_t logged, int frame) {
    uint32_t payload = size == logged ? size : size > RTP_FIXED_HEADER ? size - RTP_FIXED_HEADER : 0;
    if (frame == RTP_EVS_128 && payload < RTP_EVS_128_BYTES) payload += 256;
    return payload;
}

/* One 0x1568 of the selected SIM: [stamp] the log header's time, [p] the payload from the version byte. Called with
 * the lock held. */
static void rtp_log(uint64_t stamp, const uint8_t *p, int n) {
    if (n < 1) return;
    const int version = p[0];
    int sent, codec = -1, pt = -1, frame = -1;
    uint32_t ssrc, seq, ts, size;
    if (version == 1 && n >= RTP_HEAD_V1) {
        sent = p[1];
        if (sent > 1) { rtp_other++; rtp_other_version = version; return; }
        ssrc = le32(p + 2); seq = le16(p + 6); ts = le32(p + 8);
        pt = p[12] & 0x7f;
        size = rtp_payload(le16(p + 13), le16(p + 15), -1);
    } else if (version >= 2 && version <= RTP_LAST_VERSION && n >= RTP_HEAD) {
        sent = p[1] & 7;
        if (sent > 1) { rtp_other++; rtp_other_version = version; return; }
        seq = le16(p + 2); ssrc = le32(p + 4); ts = le32(p + 8);
        codec = p[12];
        if (p[13] != 0 || !rtp_codec_clock(codec)) return;          /* video, telephone events, text */
        /* Before v6 the whole byte is the direction, so these bits are 0. */
        if (p[1] >> 3 >= 1 && p[1] >> 3 <= 3) rtp_rat[sim] = p[1] >> 3;
        if (version != 7) {
            const int evs_mode = codec == 7 && version >= 8, at = RTP_FT_MODE + evs_mode;
            if (n > at && (!evs_mode || p[RTP_FT_MODE] <= 1)) frame = rtp_speech_frame(codec, evs_mode && p[RTP_FT_MODE] == 1, p[at]);
        }
        size = rtp_payload(le16(p + 14), le16(p + 16), frame);
    } else {
        rtp_other++;
        rtp_other_version = version;
        return;
    }
    rtp_logs++;
    rtp_packet(&rtp_s[sim][sent], stamp ? diag_time_us(stamp) : 0, ssrc, seq, ts, size, codec, pt, frame);
}

/* ── 0x156A "IMS RTCP Packet" ─────────────────────────────────────
 * One log per RTCP packet each way: one every few seconds, or none when the call has RTCP off. Layout of versions
 * 1–14, the same in the X105's v18 (in a VoLTE call, an LSR equal to the middle of the NTP time
 * of the preceding sender report):
 *   v3:    u8 version, u8 direction, u8 type (0 sender report, 1 receiver report, others without report blocks),
 *          u8 codec (0x1568's numbers), u8 padding, u8 report count, u8 packet type (200, 201), u16 length, u32 SSRC;
 *          a sender report's 20 bytes of sender info (NTP time, RTP time, packets, octets); the report blocks; then
 *          the rest of the compound packet (SDES with the CNAME, …).
 *   v4 on: the same, with the direction in 3 bits and the RAT in the 5 above, as in 0x1568.
 *   v1–v2: no round trip.
 * A report block is RFC 3550's (u32 SSRC, u8 fraction lost, u24 lost, u32 highest sequence number, u32 interarrival
 * jitter, u32 LSR, u32 DLSR) plus u16 "Rdtrip Time": the round trip the modem derived from LSR and DLSR when the
 * block reports on its own stream; 30 bytes per block up to v10, 26 from v11. Half the last nonzero round trip is the
 * call's latency, ms. The X105's packets had no block, or one without an LSR yet (the network had no sender report
 * from the phone yet), so no round trip. Versions 15–17 and 19 not seen; laid out as 14. */
#define RTCP_LOG 0x156A
#define RTCP_LAST_VERSION 19
#define RTCP_BLOCK 26
static int rtcp_rtt[SIMS];            /* last round trip a block reported during the call, ms; 0: none */
static int rtcp_seen_win[SIMS];       /* an 0x156A arrived in the current window */
static int rtcp_quiet[SIMS];          /* windows without 0x156A while 0x1568 RTP is not live */
static int rtcp_live[SIMS];           /* RTCP is active on its own (without live 0x1568) */
static long rtcp_logs, rtcp_other;    /* 0x156A logs read; of an unknown version, or too short */
static int rtcp_other_version;

/* Where the report blocks of RTCP log [p] ([n] bytes) start, and their count; 0 when there are none (or the version
 * has none). */
static int rtcp_blocks(const uint8_t *p, int n, int *count) {
    *count = 0;
    if (n < 13 || p[0] < 3 || p[0] > RTCP_LAST_VERSION || p[2] > 1) return 0;
    *count = p[5] & 0x1F;
    return p[2] == 0 ? 33 : 13;
}

/* One 0x156A of the selected SIM: [p] the payload from the version byte. Called with the lock held. */
static void rtcp_log(const uint8_t *p, int n) {
    if (n < 1) return;
    const int version = p[0];
    if (version < 1 || version > RTCP_LAST_VERSION || (version >= 3 && n < 13)) {
        rtcp_other++;
        rtcp_other_version = version;
        return;
    }
    rtcp_logs++;
    rtcp_seen_win[sim] = 1;
    if (version >= 4 && (p[1] >> 3) >= 1 && (p[1] >> 3) <= 3) rtp_rat[sim] = p[1] >> 3;
    int count;
    int at = rtcp_blocks(p, n, &count);
    const int stride = version <= 10 ? 30 : RTCP_BLOCK;
    /* The last nonzero one. */
    for (int i = 0; i < count && at + RTCP_BLOCK <= n; i++, at += stride) {
        const int rtt = le16(p + at + 24);
        if (rtt) rtcp_rtt[sim] = rtt;
    }
}

/* ── 0x1914 / 0x1915 vocoder frames ───────────────────────────────
 * One log per 20 ms frame of a call's speech codec: 0x1914 encoded (sent), 0x1915 to decode (received). Phones whose IMS
 * stack runs outside the modem (Samsung) have these and no 0x1568. Layout: u16 record length, nested parts, the VSID at
 * 16, the frame's number in its direction (u32) at 24, the media ID (u32, VSS_MEDIA_ID_*) at 48, the frame header (one
 * byte) at 54, then the speech, as many bytes as the frame's rate takes. Headers:
 *   AMR, AMR-WB: rate in bits 0–3, type in bits 4–7 (0–2 speech, 3 bad speech, 4 first SID, 5 SID, 6 bad SID, 7 nothing).
 *   EVS: rate in bits 0–3 as TS 26.445 numbers it (12 SID, 15 nothing), bit 4 set on a good frame, bit 5 AMR-WB IO.
 * On an SM8850 with 0x1568 the frames that carry speech or SID match its packets one for one in both directions; EVS
 * was seen on a Samsung SM8850 (0x16, 0x1C, 0x0F), AMR-WB IO never. */
#define VOC_UP_LOG 0x1914
#define VOC_DOWN_LOG 0x1915
#define VOC_HEAD 55
#define VOC_AMR 0x10FC6u
#define VOC_AMR_WB 0x10FC7u
#define VOC_EVS 0x10FD8u
struct voc_dir {
    int seen, quiet;                  /* had frames; windows without any since */
    int codec, frame;                 /* 0x1568's codec number, -1: not a speech codec; last speech frame, -1: none yet */
    int size;                         /* bytes of the last frame that carried anything */
    long frames, bytes;               /* in the window */
};
static struct voc_dir voc_s[SIMS][2]; /* [SIM][0 received, 1 sent], as rtp_s */

/* Whole bytes of a speech frame by rate: TS 26.101, TS 26.201, TS 26.445 Table A.1. */
static const uint8_t AMR_BYTES[] = { 12, 13, 15, 17, 19, 20, 26, 31 };
static const uint8_t AMR_WB_BYTES[] = { 17, 23, 32, 36, 40, 46, 50, 58, 60 };
static const uint16_t EVS_BYTES[] = { 7, 18, 20, 24, 33, 41, 61, 80, 120, 160, 240, 320 };
#define AMR_SID_BYTES 5
#define EVS_SID_BYTES 6

/* A frame of the selected SIM with header [hdr], its record carrying [carried] bytes of speech. */
static void voc_frame(int sent, uint32_t media, int hdr, int carried) {
    struct voc_dir *v = &voc_s[sim][sent];
    const int codec = media == VOC_AMR ? 0 : media == VOC_AMR_WB ? 1 : media == VOC_EVS ? 7 : -1;
    if (!v->seen || codec != v->codec) { v->frame = -1; v->size = 0; }
    v->seen = 1; v->quiet = 0; v->codec = codec; v->frames++;
    const int rate = hdr & 15, type = hdr >> 4;
    int frame = -1, bytes = 0;
    if (codec == 7) {
        if (type == 1) {
            frame = rtp_speech_frame(7, 0, rate);
            bytes = frame >= 0 ? EVS_BYTES[rate] : rate == 12 ? EVS_SID_BYTES : 0;
        } else if ((type & 2) && rate <= 8 && carried == AMR_WB_BYTES[rate]) {
            frame = rtp_speech_frame(7, 1, rate);
            bytes = carried;
        }
    } else if (codec >= 0) {
        if (type <= 2) {
            frame = rtp_speech_frame(codec, 0, rate);
            bytes = frame < 0 ? 0 : codec == 0 ? AMR_BYTES[rate] : AMR_WB_BYTES[rate];
        } else if (type == 4 || type == 5) bytes = AMR_SID_BYTES;
    }
    if (frame >= 0) v->frame = frame;
    if (bytes) { v->size = bytes; v->bytes += bytes; }
}

/* ── 0x1361 "RoHC Compressor", 0x1362 "RoHC Decompressor" ─────────
 * One log per packet the modem's RoHC compresses (sent) or decompresses (received): nineteen u32, no version:
 * received timestamp, RoHC instance, CID, profile, mode, state, error, packet type, compressed header size, original
 * header size, then the RTP SN, its window size, minimum and maximum, the RTP timestamp and its scaled values and window.
 * The RoHC rate is compressed header bytes over a second against the original headers', %, each way (compressor up,
 * decompressor down), when the second's sums show the headers shrank. A rate is kept until three windows pass without a
 * log in its direction.
 *
 * The RTP profile's logs (0x0001, 0x0101) also stand in for 0x1568 where the modem writes none: their numbers and
 * timestamps are the packets' own (equal to 0x1568's on an SM8850 that writes both). They give the packets, the losses
 * and the jitter; the codec and the bytes come from the vocoder's frames. A video stream's packets went without RoHC in
 * a video call; one that did come here would have its own instance, or timestamps off the 20 ms grid. */
#define ROHC_UP_LOG 0x1361
#define ROHC_DOWN_LOG 0x1362
#define ROHC_SIZES 40                 /* bytes up to the original header's size */
#define ROHC_LOG 76
struct rohc_dir {
    unsigned long small, whole;       /* compressed and original header bytes in the window */
    int quiet;                        /* windows without a log since the rate */
    int has;                          /* [rate] comes from a window */
    double rate;                      /* %, from the last window whose sums gave one */
};
static struct rohc_dir rohc_s[SIMS][2]; /* [SIM][0 received, 1 sent], as rtp_s */
static long rohc_logs, rohc_other;    /* logs read; too short, or with impossible sizes */
/* The call's stream as the RTP profile's logs show it (its SSRC is not in them). */
struct rohc_stream { struct rtp_dir r; uint32_t instance, cid; };
static struct rohc_stream rohc_rtp[SIMS][2];
/* Windows in a row that RoHC or the vocoder had something and 0x1568 nothing. The first is not reported: 0x1568 may
 * follow, and the vocoder still runs on its default codec before the call's own is set. */
static int rtp_stand_in[SIMS];

/* Counts the RTP packet of log [p] in the call's stream: [stamp] the log header's time. */
static void rohc_packet(uint64_t stamp, int up, const uint8_t *p, int n) {
    if (n < ROHC_LOG) return;
    const uint32_t profile = le32(p + 12), instance = le32(p + 4), cid = le32(p + 8);
    /* A packet the decompressor failed on is lost to the call. */
    if ((profile != 1 && profile != 0x101) || le32(p + 24)) return;
    const uint32_t seq = le32(p + 40) & 0xffff, ts = le32(p + 56);
    struct rohc_stream *c = &rohc_rtp[sim][up];
    struct rtp_dir *r = &c->r;
    if (r->have_last) {
        const uint32_t steps = (seq - r->last_seq) & 0xffff;
        const int follows = steps < 3000 || steps > 0x10000 - 100;
        if (!follows && r->quiet == 0 && (instance != c->instance || cid != c->cid)) return;
        /* 160 is 20 ms at 8 kHz, half of it at 16 kHz. */
        if (steps == 1 && (ts == r->last_ts || (ts - r->last_ts) % 160)) { r->have_last = 0; return; }
        if (!follows || r->quiet > 3) r->have_last = 0;
    }
    c->instance = instance; c->cid = cid;
    const struct voc_dir *v = &voc_s[sim][up];
    const int codec = v->seen ? v->codec : -1;
    if (codec >= 0) r->clock = rtp_codec_clock(codec);
    rtp_packet(r, stamp ? diag_time_us(stamp) : 0, 0, seq, ts, 0, codec, -1, -1);
}

/* One 0x1361 ([up] 1) or 0x1362 of the selected SIM: [stamp] the log header's time. Called with the lock held. */
static void rohc_log(uint64_t stamp, int up, const uint8_t *p, int n) {
    /* Before the sizes: a context's first headers come out longer than the original. */
    rohc_packet(stamp, up, p, n);
    if (n < ROHC_SIZES) { rohc_other++; return; }
    const uint32_t small = le32(p + 32), whole = le32(p + 36);
    if (whole == 0 || whole > 1500 || small > whole) { rohc_other++; return; }
    rohc_logs++;
    struct rohc_dir *r = &rohc_s[sim][up];
    r->small += small;
    r->whole += whole;
}

/* ── Vocoder counters (0x1914/0x1915, 0x7143/0x7144), RTP loss (0x1569) ──────────────────────────────────────────
 * Never stores speech audio, VSID or SSRC. */
struct vocoder_state {
    int seen, quiet, has_mvs, has_rate;
    uint32_t media_id;
    int frame_hdr, umts_rate;
    long frames, umts_frames, umts_bfi;
};
struct rtp_loss_state {
    int seen, quiet, has_codec, has_type, has_totals;
    int codec, loss_type;
    long lost, frames;
    uint32_t total_lost, total_pkts;
};
static struct vocoder_state vocoder_s[SIMS];
static struct rtp_loss_state rtp_loss_s[SIMS];

/* One 0x1914 ([sent] 1) or 0x1915 of the selected SIM. Called with the lock held. */
static void vocoder_log(int sent, const uint8_t *p, int n) {
    if (n < VOC_HEAD || le32(p + 10) != 0x131E1u || le16(p) < VOC_HEAD) return;
    struct vocoder_state *v = &vocoder_s[sim];
    v->seen = v->has_mvs = 1;
    v->quiet = 0;
    v->media_id = le32(p + 48);
    v->frame_hdr = p[54];
    v->frames++;
    voc_frame(sent, v->media_id, p[54], le16(p) - VOC_HEAD);
}

static void umts_vocoder_log(int rx, const uint8_t *p, int n) {
    if (n < 3) return;
    struct vocoder_state *v = &vocoder_s[sim];
    v->seen = 1;
    v->quiet = 0;
    v->umts_frames++;
    if (p[0] == 3) {
        v->umts_rate = p[1];
        v->has_rate = 1;
    } else if (rx && p[0] == 4 && ((p[1] >> 1) & 1)) {
        v->umts_bfi++;
    }
}

static void rtp_loss_log(const uint8_t *p, int n) {
    if (n < 11 || p[0] < 4 || p[0] > 14) return;
    int v = p[0], required = v == 4 ? 11 : v <= 6 ? 12 : v == 7 ? 16 : 20;
    if (n < required) return;
    struct rtp_loss_state *l = &rtp_loss_s[sim];
    /* The loss count grew by a byte in v5. Cumulative totals arrived in v7 and doubled in width in v8. */
    l->lost += v == 4 ? p[1] : le16(p + 1);
    int codec = v == 4 ? 8 : 9;
    l->codec = p[codec];
    l->loss_type = p[codec + 1];
    l->frames += p[codec + 2];
    l->has_codec = l->has_type = 1;
    l->has_totals = v >= 7;
    if (l->has_totals) {
        l->total_lost = v == 7 ? le16(p + 12) : le32(p + 12);
        l->total_pkts = v == 7 ? le16(p + 14) : le32(p + 16);
    }
    l->seen = 1;
    l->quiet = 0;
}

/* Writes the SIM's streams into its "stats" answer, as DiagStats.rtp reads them. "rtp_down" and "rtp_up" are
 * [span ms, packets, payload bytes, lost, last payload size, payload type (-1: unknown), jitter ms, clock Hz, packets
 * since the stream began, lost since, null, null, SSRC]; "speech" [received, sent] names the codec and rate
 * (rtp_speech_name). Without 0x1568 the streams come from RoHC and the vocoder: SSRC 0, payload bytes the vocoder's
 * frames (null without them), the last payload's size only for EVS (0 otherwise), whose compact format is the frame
 * alone; AMR's depends on the payload format the SDP chose. The vocoder alone still names the codec. Reported while
 * packets arrive and for three windows after, so the app sees the call end; the
 * window's sums then restart. "rtt": the call's last RTCP round trip, ms (while its streams are reported); "rtp_rat":
 * the RAT its last speech packet ran over (1 LTE, 2 WLAN, 3 NR5G; while its streams are reported); "rohc":
 * header compression rate [received, sent], % (null: none). "rtp_logs" and "rtcp_logs": 0x1568 and 0x156A logs read
 * and unread, with the last unread version (reveals a modem newer than the known layouts); "rohc_logs": RoHC logs
 * read and unread. Returns the length written; like snprintf, more than [cap] when it did not fit. */
static size_t rtp_put(char *out, size_t cap, long ms) {
    size_t o = 0;
#define RPUT(...) do { int k = snprintf(out + o, o < cap ? cap - o : 0, __VA_ARGS__); if (k > 0) o += (size_t)k; } while (0)
    const char *names[2] = { NULL, NULL };
    char named[2][32];
    /* From the EVS_PARAMS event, else from codec setup. */
    const int band = evs_band_params[sim] ? evs_band_params[sim] : evs_band_init[sim];
    int live = 0;
    for (int sent = 0; sent < 2; sent++) {
        struct rtp_dir *r = &rtp_s[sim][sent];
        if (!r->seen || r->quiet > 3) continue;
        live = 1;
        RPUT(",\"%s\":[%ld,%ld,%ld,%ld,%u,%d,%.2f,%u,%ld,%ld,null,null,%u]", sent ? "rtp_up" : "rtp_down", ms, r->packets, r->bytes,
             r->lost, r->size, r->pt, r->jitter_us / 1000.0, r->clock, r->total, r->total_lost, r->ssrc);
        names[sent] = rtp_speech_name(named[sent], sizeof named[sent], r->codec, r->frame, band);
        if (r->packets == 0) r->quiet++;
        r->packets = 0; r->bytes = 0; r->lost = 0;
    }
    int other = 0;
    for (int sent = 0; sent < 2; sent++) {
        const struct rtp_dir *r = &rohc_rtp[sim][sent].r;
        const struct voc_dir *v = &voc_s[sim][sent];
        other |= (r->seen && r->quiet <= 3) || (v->seen && v->codec >= 0);
    }
    rtp_stand_in[sim] = live || !other ? 0 : rtp_stand_in[sim] + 1;
    const int logged = live, stands_in = rtp_stand_in[sim] > 1;
    for (int sent = 0; sent < 2; sent++) {
        struct rtp_dir *r = &rohc_rtp[sim][sent].r;
        struct voc_dir *v = &voc_s[sim][sent];
        const int coded = v->seen && v->codec >= 0;
        if (r->seen && r->quiet <= 3) {
            if (stands_in) {
                live = 1;
                RPUT(",\"%s\":[%ld,%ld,", sent ? "rtp_up" : "rtp_down", ms, r->packets);
                if (coded) RPUT("%ld", v->bytes); else RPUT("null");
                RPUT(",%ld,%d,-1,%.2f,%u,%ld,%ld,null,null,0]", r->lost, coded && v->codec == 7 ? v->size : 0, r->jitter_us / 1000.0, r->clock,
                     r->total, r->total_lost);
            }
            if (r->packets == 0) r->quiet++;
            r->packets = 0; r->lost = 0;
        }
        if (coded && !names[sent] && (logged || stands_in)) {
            live = 1;
            names[sent] = rtp_speech_name(named[sent], sizeof named[sent], v->codec, v->frame, band);
        }
        if (v->seen) {
            if (v->frames == 0 && ++v->quiet > 3) v->seen = 0;
            v->frames = 0; v->bytes = 0;
        }
    }
    /* The call is over: its bandwidth and round trip must not carry into the next call, whose events precede its
     * first packet. */
    if (rtp_live[sim] && !live) {
        evs_band_params[sim] = evs_band_init[sim] = 0;
        /* RTCP of this very window is past the streams: it goes on by itself below. */
        if (!rtcp_seen_win[sim]) rtcp_rtt[sim] = rtp_rat[sim] = rtcp_live[sim] = rtcp_quiet[sim] = 0;
    }
    rtp_live[sim] = live;
    if (live) {
        rtcp_live[sim] = rtcp_quiet[sim] = rtcp_seen_win[sim] = 0;
    } else if (rtcp_seen_win[sim]) {
        rtcp_live[sim] = 1;
        rtcp_quiet[sim] = 0;
        rtcp_seen_win[sim] = 0;
    } else if (rtcp_live[sim] && ++rtcp_quiet[sim] > 5) {
        rtcp_live[sim] = rtcp_quiet[sim] = rtcp_rtt[sim] = rtp_rat[sim] = 0;
    }
    const int call_live = live || rtcp_live[sim];
    if (names[0] || names[1]) {
        RPUT(",\"speech\":[");
        for (int i = 0; i < 2; i++) {
            if (names[i]) RPUT("%s\"%s\"", i ? "," : "", names[i]);
            else RPUT("%snull", i ? "," : "");
        }
        RPUT("]");
    }
    if (call_live && rtcp_rtt[sim]) RPUT(",\"rtt\":%d", rtcp_rtt[sim]);
    if (call_live && rtp_rat[sim]) RPUT(",\"rtp_rat\":%d", rtp_rat[sim]);
    int rates = 0;
    for (int up = 0; up < 2; up++) {
        struct rohc_dir *r = &rohc_s[sim][up];
        if (r->whole) { r->rate = 100.0 * (double)r->small / (double)r->whole; r->has = 1; r->quiet = 0; }
        else if (r->has && ++r->quiet > 3) r->has = 0;
        r->small = r->whole = 0;
        rates |= r->has;
    }
    if (rates) {
        RPUT(",\"rohc\":[");
        for (int up = 0; up < 2; up++) {
            const struct rohc_dir *r = &rohc_s[sim][up];
            if (r->has) RPUT("%s%.1f", up ? "," : "", r->rate);
            else RPUT("%snull", up ? "," : "");
        }
        RPUT("]");
    }
    struct rtp_loss_state *l = &rtp_loss_s[sim];
    if (l->seen) {
        if (l->quiet <= 3) {
            RPUT(",\"rtp_loss\":{\"lost\":%ld", l->lost);
            if (l->has_codec) RPUT(",\"codec\":%d", l->codec);
            if (l->has_type) RPUT(",\"type\":%d,\"frames\":%ld", l->loss_type, l->frames);
            if (l->has_totals) RPUT(",\"total_lost\":%u,\"total_pkts\":%u", l->total_lost, l->total_pkts);
            RPUT("}");
            l->lost = 0;
            l->frames = 0;
            l->quiet++;
        } else {
            memset(l, 0, sizeof *l);
        }
    }
    struct vocoder_state *v = &vocoder_s[sim];
    if (v->seen) {
        if (v->quiet <= 3) {
            RPUT(",\"vocoder\":{\"frames\":%ld", v->frames);
            if (v->has_mvs) RPUT(",\"media_id\":%u,\"frame_hdr\":%d", v->media_id, v->frame_hdr);
            if (v->umts_frames) RPUT(",\"umts_frames\":%ld,\"umts_bfi\":%ld", v->umts_frames, v->umts_bfi);
            if (v->has_rate) RPUT(",\"rate\":%d", v->umts_rate);
            RPUT("}");
            v->frames = 0;
            v->umts_frames = 0;
            v->umts_bfi = 0;
            v->quiet++;
        } else {
            memset(v, 0, sizeof *v);
        }
    }
    if (rtp_logs || rtp_other) RPUT(",\"rtp_logs\":[%ld,%ld,%d]", rtp_logs, rtp_other, rtp_other_version);
    if (rtcp_logs || rtcp_other) RPUT(",\"rtcp_logs\":[%ld,%ld,%d]", rtcp_logs, rtcp_other, rtcp_other_version);
    if (rohc_logs || rohc_other) RPUT(",\"rohc_logs\":[%ld,%ld]", rohc_logs, rohc_other);
#undef RPUT
    return o;
}

#endif
