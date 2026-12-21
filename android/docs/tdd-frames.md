# TDD frames in peak rates

`modem/qc/TddFrame.kt` (and the same table on the efira.app combinations page) counts each TDD carrier's peak by the
share of the frame that carries data each way. Without it a TDD carrier would count as fast as an FDD one, which no
network runs. Researched 2026-11-28; "most common" is by number of networks.

## How a frame is counted

- Up: only the uplink subframes / slots. LTE's UpPTS carries no PUSCH; NR's special-slot uplink symbols go to SRS and
  PUCCH in practice.
- Down, NR: a special slot by its downlink symbols of 14.
- Down, LTE: a special subframe by its transport block — TS 36.213 7.1.7 takes 0.75 × N_PRB in special subframe
  configurations 1–4 and 6–8, and DwPTS carries no PDSCH in 0 and 5.

| Frame | Down | Up |
|---|---|---|
| LTE config 2 + special 7 (10:2:2) | (6 + 2 × 0.75) / 10 = 75 % | 2 / 10 = 20 % |
| LTE config 1 + special 7 | (4 + 2 × 0.75) / 10 = 55 % | 40 % |
| LTE config 2 + special 5 (3:9:2) | 6 / 10 = 60 % | 20 % |
| LTE config 5 + special 7 | (8 + 0.75) / 10 = 87.5 % | 10 % |
| NR DDDSU, 2.5 ms, 10:2:2 | (3 + 10/14) / 5 = 74.3 % | 20 % |
| NR DDDDDDDSUU (≡ DDDSUUDDDD), 5 ms, 6:4:4 | (7 + 6/14) / 10 = 74.3 % | 20 % |
| NR DDDSUDDSUU, 2.5 ms dual period, 10:2:2 | (5 + 20/14) / 10 = 64.3 % | 30 % |
| NR DDDSUUUUDD, 5 ms (LTE config 1), 6:4:4 | (5 + 6/14) / 10 = 54.3 % | 40 % |
| FR2 DDDSU, 120 kHz, 10:2:2 | 74.3 % | 20 % |
| FR2 DDSU, 11:3:0 | (2 + 11/14) / 4 = 69.6 % | 25 % |

## Defaults by band

| Band | Default | Who | Confidence |
|---|---|---|---|
| LTE B34, B38–B43, B48, others | config 2, special 7 | GTI: config 2 in over 90 % of commercial LTE TDD networks; CBRS (B48) mandates config 1 or 2 with special 7, config 2 the fallback | well (config), plausible (special 7 everywhere) |
| n41, n90 | DDDDDDDSUU 6:4:4 | China Mobile 2.6 GHz, T-Mobile US (measured DDDSUUDDDD) | well (pattern), plausible (6:4:4 at T-Mobile) |
| n77 | DDDDDDDSUU 6:4:4 | Verizon, AT&T C-band (measured 7D + S 6:4:4 + 2U); Japan unverified | well (US) |
| n78 | DDDSU 10:2:2 | ECC/REC/(20)03 frame A, GSMA; Deutsche Telekom, Orange Spain, BE/NL/LU/CH/DE agreement, Korea (4:1) | well (Europe, Korea) |
| n79 | DDDSUDDSUU 10:2:2 | China Mobile, China Broadnet 4.9 GHz | plausible |
| n34, n38, n39, n40, n48 | DDDDDDDSUU 6:4:4 | few networks; refarmed from LTE TDD, so LTE config 2's NR form (CBRS Alliance's fallback for n48) | guess / rule |
| n53, n104, others | DDDSU | essentially none; 3GPP test pattern FR1.30-2 | guess |
| n257–n262 | DDDSU 10:2:2 | Verizon (measured), 3GPP FR2.120-1, EU 26 GHz 4:1 | well (Verizon), plausible |

Where the two counts differ:

- n78: France (Orange, SFR), Italy (Vodafone) and others still beside LTE run DDDSUUDDDD 6:4:4 (same share).
- n78 by subscribers: China Telecom and China Unicom run DDDSUDDSUU (64 %), likely the largest block. A Chinese
  network is the one case where choosing another frame matters.
- B39: China Mobile ran config 2 with special 5 beside TD-SCDMA.

## Sources

1. ECC/REC/(20)03 — https://docdb.cept.org/download/1738
2. GSMA, 3.5 GHz 5G TDD Synchronisation (2020) — https://www.gsma.com/spectrum/wp-content/uploads/2020/04/3.5-GHz-5G-TDD-Synchronisation.pdf
3. NGMN, 5G TDD Uplink white paper (2022) — https://www.ngmn.org/wp-content/uploads/220117-5G-TDD-Uplink-White-Paper-v1.0.pdf
4. Multilateral agreement 3400–3800 MHz (2024) — https://www.anfr.fr/fileadmin/accords_par_pays/Multilateral_agreement_3400-3800MHz___2024.pdf
5. Fezeu et al., mid-band 5G in Europe and the US (2023) — https://arxiv.org/html/2310.11000v1
6. Rochman et al. (Verizon C-band) — https://arxiv.org/html/2304.07690v2
7. Fezeu et al., mmWave PHY latency (PAM 2023) — https://ahmadhassandebugs.github.io/assets/pdf/5Gmmwavelatency_pam23.pdf
8. CBRSA-TS-2001 V3.1.0 — https://ongoalliance.org/wp-content/uploads/2021/04/CBRSA-TS-2001-V3.1.0_Approved-for-publication.pdf
9. Verizon, CBRS and licensed spectrum for dedicated networks — https://www.verizon.com/business/resources/whitepapers/study-of-cbrs-and-licensed-spectrum-for-dedicated-networks.pdf
10. GTI TDD Spectrum White Paper — https://www.gtigroup.org/Uploads/File/2022/03/14/u622eed197387d.pdf
11. Zhang Shouguo, 5G NR Wireless Network Optimization in Practice (in Chinese) — https://novel.qq.com/read/1053035175/19
12. C114 (China Mobile 4.9 GHz frames) — https://m.c114.com.cn/w16-1319145.html, https://m.c114.com.cn/w84-1312617.html
13. 3GPP TS 38.521-4 Annex A (test patterns) — https://www.3gpp.org/ftp/TSG_RAN/WG5_Test_ex-T1/Working_documents/draft_specs_with_CRs_implemented/after_RAN5-96/clean/38521-4-h00_sAnnexes.pdf
14. iNews24, Korea 3.5 GHz 4:1 (2019) — https://v.daum.net/v/Np5GHamZr4
15. DOCOMO Technical Journal Vol. 28 No. 2 — https://www.docomo.ne.jp/binary/pdf/corporate/technology/rd/technical_journal/bn/vol28_2/vol28_2_005jp.pdf
16. ITU-R BT.2550 (2025) — https://www.itu.int/dms_pub/itu-r/opb/rep/R-REP-BT.2550-2025-PDF-E.pdf
