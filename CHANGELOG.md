# What's new in Efira for Android

## v1.8-beta (1556) · 2026-12-22

- Battery: on Pixel with root the modem helper no longer keeps a processor core busy — in the background the phone draws about a third of the power it did with 1.7.
- Forcing with root: lock to 2G channels and to a 3G channel or cell; on Qualcomm also «Block this cell» for 2G and blocked LTE channels.
- Forcing without root (Shizuku), Pixel: lock to up to six 2G channels; a 3G lock the phone doesn't hold is taken back.
- Forcing is much faster: on Pixel bands in 1-1.5s and a template with a cell lock in 5-10 s instead of up to a minute and a half; on Qualcomm most locks apply almost at once.
- Forcing: a network lock holds after a band change and a modem restart; a template that fails brings back what was set before.
- Forcing, Pixel 6/6a: bands, network types, NR mode and locks work, for SIM 2 too. Pixel 7/8: the choice of NR SA bands takes effect.
- Samsung without root (Shizuku): *#0011# starts by itself and follows the SIM on the page; speeds and power from its screen, and «VxLTE / VoNR Analysis» with the codec during a call.
- Samsung (Qualcomm / root): codec, packets, loss, jitter and rate of a VoLTE call.
- Qualcomm: Payload and Throughput of a call without the RTP header, right size of EVS-128.
- Qualcomm, NR Dedicated Mode: PDCCH aggregation levels and DCI formats, DRX, SS-SINR and CSI-SINR per antenna.
- Phones with Snapdragon 855 and a separate X50 modem: 5G next to LTE, live and in raw logs.
- NSA CA Matrix DL instead of Dual Connectivity: every NR carrier with beam, CSI-RSRP, CSI-SINR, grants and modulation; switching between NSA and SA keeps you on the same matrix.
- NR uplink: no more false second carrier when the network gave only one.
- LTE Cell Configurations: DeltaF PUCCH from SIB2.
- SA Sessions: without 5G NAS logs, sessions come from Android and RRC; the page says when the modem encrypts these logs.
- Signalling search: short names (mib, sib1, tau, smc), PCI and channel (PCI 245, EARFCN 1300), words in any order; message fields by short names too (pci, tac, scs).
- Signalling hints (LTE and 5G): measurement and idle thresholds, secondary carriers, SSB beams, lost cell, access barring, sessions not resumed, time until a retry.
- Signalling hints (2G and 3G): events and thresholds, cell levels and load, reports during a call.
- Signalling: position, speed and GNSS time in measurement reports as fields, not bytes.
- Pixel: RACH with Msg3, Msg4 and PRACH settings, no false «OK»; signalling keeps the right time after a modem restart.
- GPS spoofing: false satellite time counts as a sign of it.
- «Hide in screenshots and recordings»: the covers no longer lie over menus, sheets and Settings.
- MediaTek: the two SIMs no longer swap places on Dimensity 800U; NVRAM records are read on it.
- Info: the transceiver is named on X105 (SDR885), every USIM service has a name, more Qualcomm carrier combinations are read.
- Other fixes and improvements.

## v1.7-beta (1483) · 2026-12-21

- Modem logs: raw logs open in the app — .qmdl, .qmdl2, .qdss, .dlf, .sdmraw, .sdm, .muxz, .muxraw, .trp and field-test .log / .log.gz; add a .gpx for the track.
- Modem logs: a .trp without the modem's own packets opens too, from the values its recorder decoded.
- Modem logs: the last three unsaved sessions are kept; sessions of another install are listed once you give access.
- Modem logs: a new log knows the vendor, bands and broadcast of cells seen earlier.
- Modem logs: a trimmed part holds exactly its time span; a damaged log is never replaced by its part.
- Cell files: any size; each operator in its own colour and shape, site names on the map, sector petals with the serving one lit; tap the legend to hide an operator.
- Cell files: «Record new data» collects what your files lack — new cells, a changed PCI, channel or TAC, new sites placed by Timing Advance (fix them with a pin); also from saved logs; merge into your CSV.
- Cell files: site address and description, shown in Cell Table too; cells in Signalling are named from your files.
- Map: a flag button marks the moment in the current log, a tap on «Mark N» opens all marks; the logs menu opens from the map too.
- Map: «5G only» in Layers — only the points with 5G; stations from files show without internet again.
- Satellite networks: a satellite before the network type; for Starlink, the satellite and its beam instead of eNB / Cell.
- Wide screens: two pages side by side, each with its own swipes — unfolded foldables, tablets and a phone on its side; nothing sits under the navigation buttons or the camera.
- Floating bars (speed test, scripts, update, player) stay where you drop them on tablets, foldables and a phone on its side.
- CA Matrix: up to five carriers in a row, the sixth and more below.
- 5G band: on a channel shared by several bands (n77/n78, n41/n90) it shows only when the modem or the network names it, otherwise a dash.
- LTE vendor detection: Nokia is no longer taken for Ericsson.
- Signalling filter: «Clear all» and a search of message types with «Only these».
- Signalling: bytes are folded by default, a long press copies only them; LPP, SUPL and more of 5G NAS and 3G system information are decoded.
- Samsung with root: IMS SIP messages in Signalling, decrypted from IPsec, even when DIAG is closed.
- Without root (Shizuku), Samsung: cells from *#0011# in a hidden window (testing).
- Without root (Shizuku), OPPO / OnePlus / Realme: LTE and NR SINR, channel, PCI and band from the system log (testing).
- Without root: an NSA leg no longer shows as a cell with PCI 0; on Exynos the previous cell's ID no longer stays on a new PCI.
- Restart modem (Qualcomm, Exynos): stages with a timer and «Radio off / on»; Qualcomm also «Sync EFS to flash», and the restart waits until your changes are written; Pixel also «Reload combination files».
- Data preferences (Qualcomm): LTE RX chains, NR MIMO by band, LTE UL 64-QAM, DL 4×4 MIMO, a summary of active limits; SIM 2 has its own settings.
- Exynos NV: 15 more switches (some not tested), NR limits by band, a choice of the carrier's UE capability profile, a summary of active limits.
- Exynos NV: values are read right while another app holds the modem's AT channel; NR band switches of Pixel 8 are recognised.
- Exynos, LTE CA: an SCell with the same PCI as the PCell shows its own antennas and RSRP / RSRQ per antenna.
- Forcing: «Clear all» goes on after a step the modem refuses; a helper that did not answer says why.
- MediaTek NVRAM (root): records with search, export and backup, editing with «Put back», 30 known settings as plain switches.
- MediaTek: SIM 2 with root, 0.5 / 0.25 s refresh at once, RRC state, Access Delay, LTE layers and PMI; real SINR instead of 40 dB on idle carriers.
- MediaTek: dropped and failed IMS calls from the modem, the call's access (VoLTE, VoNR, VoWiFi) and latency; right width of 5G carriers.
- MediaTek Helio: 2G signalling, coding schemes, TBF and cell parameters.
- 2G: C/I during EDGE, every frequency of a hopping channel, a «GSM C/I by Frequency» table.
- 3G on Exynos: RRC state, HSDPA / HSUPA and RLC statistics, transmit powers, speech codec and quality of calls.
- 3G on Qualcomm: WCDMA Data Metrics — DC-HSDPA, HSUPA, RLC.
- Qualcomm: NB-IoT and LTE-M pages; CDMA 1x and 1xEV pages show up when the phone meets such a network.
- Qualcomm: PDSCH BLER counts every block of the carrier, paging and system information included.
- Qualcomm: active NR BWP from the modem; NR uplink on X53, LTE uplink on X75, NR Timing Advance on X70 and Snapdragon 695.
- Qualcomm: LTE neighbours while connected on Snapdragon 855 and X65; call latency without RTP packets.
- Qualcomm: a lost LTE cell no longer stays on screen, and its NSA leg goes with it.
- Older Qualcomm (Snapdragon 435, 820, 835, 845): more rows instead of dashes — CQI, rank, uplink MCS, BLER, powers or random access, depending on the chip.
- Pixel 8/8a: NR rank, CQI, RB, MCS, modulation and BLER under load, right CSI-SINR and RRC state; SCell width in 5G; no more junk neighbour rows.
- Pixel 6/6a: NR readings in NSA. Pixel 7 Pro: right TAC in 5G SA on older firmware.
- Pixel: NR-DC on SA (n257) in the cell table and matrices; EVS band in Codec; call latency from the modem's report.
- 5G: broadcast of a neighbour no longer replaces the serving cell's TDD pattern, SC Offset and width.
- UNISOC: first support (not tested).
- Long screenshots: no gaps or overlaps at the joins.
- «Hide in screenshots and recordings»: the covers no longer flash when the phone turns, where Android allows it.
- Fixes: the speed test no longer hangs when the LibreSpeed list is cut off; «Restart the modem» works again on X52.
- Other fixes and improvements.

## v1.6-beta (1199) · 2026-12-15

- Modem logs: marks on the timeline and the map — tap one to jump to it; trim a log to the part you need.
- Map: scrubbing a log moves the dot and the camera together at once.
- Stations and cells: export the track as CSV.
- Signalling and Events: an arrow back to the newest.
- Speed test: «Repeat» runs tests one after another, with a pause and a data limit.
- Options: Timing Advance step of 78 or 144m, without root.
- EFS: a warning before editing, with a backup of the modem partitions.
- Hidden identifiers: also TMSI inside GUTI and 5G-GUTI, phone numbers of calls and SMS, and SIP Call ID.
- Pixel: LTE lock on several channels and NR SA lock; on Pixel 8/8a also LTE/NR bands and 2G/3G.
- Pixel 6–8: Info → CA shows the modem's full LTE CA list.
- Pixel: VoLTE codec rate and RoHC rate.
- MediaTek without root: a band lock the phone doesn't follow is taken back, and the app says so.
- A modem not connected to the phone's DIAG driver is named, instead of endless «Reading the modem's diagnostics…».
- Fixed: a crash at start on Android 12 with «Hide in screenshots and recordings».
- Wide screens (tablets, unfolded phones, desktop mode): Cell Table, the other pages and the map side by side; the map can go full screen.
- Other fixes.

## v1.5-beta (1122) · 2026-12-14

- Speed test: M-Lab servers — the nearest or a city from the list.
- Speed test: a busy server says «Rate limited» and offers «Pick another server».
- Highlights: bands and carriers in your own colours (Customize → Highlights) — pick where they show; also from a Cell Table row's long-press menu and in Info → UE Caps.
- Map: each track label is the reading at its point, a stop shows its average; the track is coloured by DL / UL, labels sit closer.
- Forcing: All / Invert in the quick band row; seen bands grouped by region.
- Modem restart: where the phone can't restart the modem alone, the button says why, and a channel lock waits for a phone restart.
- Forcing without root (Qualcomm): GSM 1800 no longer goes missing after a lock or «Clear all»; a warning before a 2G/3G lock on older radios.
- Forcing without root (MediaTek): LTE locks by channel fixed; a lock that leaves the phone without service is undone.
- No service from the start (flight mode): Cell Table, Signalling and Events stay, «No service» in red in the title.
- Modem logs: «Discard» deletes the current log; a new one starts with the next reading.
- Modem logs: an opened log no longer starts with «No service».
- Screenshots: «Hide pop-ups» chooses which pop-ups stay; «Pop-ups» in the viewer and on full pages; with the timeline hidden, the caption names the log and its moment.
- Info → SIM: emergency numbers from the card; Signalling names the service of an emergency call.
- UE Capability: answers to separate requests are joined — EN-DC with layers, every list of the exchange, «Message in hex».
- Cell Configurations: NW requested / UE reported bands on separate LTE and NR rows.
- Sessions: a session set up before recording started shows up once it's modified.
- LTE / NR pages: RB, MCS and CQI as whole numbers; Qualcomm CQI 0 reports stay out of the average.
- Scripts: ping counts toward the data limit; on Android 17 local network addresses ask for permission instead of showing 100% loss.
- Pixel 6/6a: Forcing reads bands, technologies, NR mode and PLMN, LTE locks by channel; Info → CA from the last UE Capability Information.
- Pixel 7/8: Info → CA with EN-DC and NR CA from the carrier's file for the phone's hardware variant.
- Shannon: outgoing SIP INVITE back in Signalling; signalling sent at session start keeps its own times; LTE Layers from the share of two-codeword TTIs.
- Galaxy with root (testing): «Modem menu via diagnostic port» for Forcing and the engineering menu.
- MediaTek: Cell Configurations rows from signalling, Vendor too; LTE Rx only from four-chain records, SCell Tx from RRC.
- Qualcomm: the QMI helper runs on old kernels without QRTR (4.4 / 4.9).
- Fixes: a gone NSA leg no longer lingers; an NR SA SCell with the PCell's PCI keeps its own width; NR PCell CSI ports in EN-DC.
- Android 10–13: the modem service keeps location in the background.
- Other fixes.

## v1.41-beta (1022) · 2026-12-13

- Signalling: SMS shows its text, sender and time; SMS over IMS is no longer garbled.
- Sessions: AMBR from Extended APN-AMBR too, up to Tbps.
- Qualcomm: Raw DIAG follows «DIAG reading» again.

## v1.4-beta (1011) · 2026-12-13

- Signalling: SMS inside LTE and 5G NAS is decoded; ciphering chips name the layer — «RRC ciphering AES», «NAS ciphering AES».
- Signalling: share combos straight from UE Capability Information; search and filter stay pinned with newest on top too.
- UE Capability: DL 1024QAM per LTE band; choose how the peak counts 1024QAM.
- Info → SIM: a SUCI row — whether the IMSI is hidden at 5G registration, and whether the phone or the SIM does it.
- Info → SIM: network names checked worldwide, 479 more networks.
- Info → MBN: search.
- VxLTE: calls over Wi-Fi show as VoWiFi.
- Title: VoLTE / VoNR follow the serving cell.
- Qualcomm: Raw DIAG no longer crashes the modem at high speeds.
- Qualcomm X60: NR powers.
- Charts: no jump after a pinch.
- Double-tap on PCI, TAC or Cell ID hides identifiers again.
- Other fixes.

## v1.35-beta (940) · 2026-12-12

- NR-DC on MediaTek and Pixel too; with one carrier in each group the title is just «NR-DC».
- Uplink CA: SCells with an uplink come from RRC — no more extra UL carriers.
- Pwr Headr.: from the phone's maximum on the band and the network's limit; its own scale in Customize → Legends.
- Forcing: a template applied over another undoes what the previous one set; on Pixel a template switches straight from one with a cell lock.
- Charts: «Line → Steps» draws steps on every modem chart.
- Qualcomm NSA: the NR leg shows at once, not 3s later.
- Events: grouped under a sticky time, rows show milliseconds; tap a row for its full text; failures in red.
- Scripts: after Call and Answer, Efira comes back over the dialer (with root or Shizuku).
- Modem logs: an open log takes half as much memory.
- Title: the voice service (VoLTE / VoNR / VoWiFi) after the network name — Customize → Pages, off by default.
- NR: BWP-ID and Ports stay after RRC Release while the phone stays on the same cell.
- Other fixes.

## v1.3-beta (904) · 2026-12-10

- Modem pages: a page you come back to opens from its top.
- LTE SCells keep their order — S1, S2, S3 no longer swap places by level.
- Forcing: «All / Invert» for bands in templates and in All bands; B11 and B21 in Asian bands.
- Screenshots: «Trim empty space» cuts the empty bottom of short pages too (Settings → Screenshots).
- Other fixes.

## v1.25-beta (847) · 2026-12-10

- Info on Pixel: a SIM tab, IMS for each SIM, Device and RIL.
- Info → SIM: networks sorted by code, with the country's flag and the operator.
- Modem logs: search and sorting; unsaved sessions go to the unsaved folder beside logs in your folder.
- Speed test: «Stop» stops at once.
- Modem pages are 90% size by default.
- Charts: band beside EARFCN in eNB TX Antenna Differences.
- Other fixes.

## v1.2-beta (808) · 2026-12-10

- Updates: a bar on the modem page shows what's new and offers «Restart»; an update never installs under the open app.
- UE Capability: 1024-QAM in NR downlink per band; very long messages are decoded.
- Quiet seconds: RB and BLER show 0, not a dash; MIMO, MCS and CQI keep their last value.
- Map: the track ahead of a rewound moment keeps its colours, dimmed.
- Colour picker: a «Shades» row.
- Other fixes.

## v1.1-beta (758) · 2026-12-09

- 5G: the cell's vendor from its SIB1 — Ericsson, Huawei, Nokia, Samsung or Rakuten.
- NR: carrier width from the cell's own SIB1 / RRC.
- Uplink values stay while the cell is the same.
- Forcing: «Whole channel» LTE lock without a PCI, also on SIM 2 (Qualcomm); templates can lock an NR cell.
- Logs: «Export as .qmdl» (.sdmraw, .muxraw) in the log's ⋯ menu.
- Qualcomm: NR and EN-DC combinations on more phones, like Fairphone 6; the cause of a lost LTE link; Signalling keeps up on busy logs.
- Galaxy with Exynos: NR carriers, cell identity and RRC state on older modems.
- 5G mmWave: logs of the NR-DC second cell group are read.
- Screenshots: «Full page by default».
- Fixed: Pixel cell identity and levels; TA, Ports and BWP no longer carry over to another cell.
- Qualcomm: events on phones with a separate 5G modem, like Sony Xperia 5 II.
- Other fixes.

## v1.0-beta (676) · 2026-12-07

- Screenshots: a shutter next to the floating bar takes the screen or the whole page, with crop and a caption (Settings → Screenshot button).
- Modem logs: folders and «Record here»; logs are kept in Documents/Efira by default.
- Signalling: far more decoded field by field — 5G / LTE NAS, 2G and 3G; Filter templates; a very long message can be shared or saved as .txt.
- Speed test: public LibreSpeed servers to pick from.
- Qualcomm: Info → Modem → RF front end; Info → EFS → Decoded shows the modem's settings in plain words.
- Galaxy with Exynos and root: Forcing without the engineering menu; NR next to LTE on older Galaxy modems.
- 5G mmWave: NR-DC shown as «NR-DC 1+7CA», its second cell group from the modem.
- Forcing: long-press a cell in the Cell table to lock it, even when paused; templates keep Voice / Data centric.
- Customize → Pages: «Dense rows» and value names at the left edge.
- Qualcomm: Snapdragon X105 phones like Motorola signature 27 read much better; SA Access Channel and VoNR latency filled in.
- Pixel: an NR SA cell lock holds during a connection; Data preferences work with KernelSU too.
- The app is faster: modem pages, map, Car mode and switching between sections.
- Fixed: Preferred network type no longer reverts on Samsung phones with Qualcomm.
- Other fixes.

## v0.99-alpha (565) · 2026-12-03

- Pixel with root: Forcing → Data preferences turns off NR and LTE CA, UL CA and MIMO.
- MediaTek Dimensity: cells, their IDs and the mode come from the modem, 2G and 3G too; NR neighbours with all their beams.
- MediaTek: a cell lock now holds during a connection too.
- Forcing reads the modem again when you come back to Efira or pull the page down.
- The modem notification shows both SIMs, the one with mobile data first.
- Signalling → Fields: levels and thresholds in dBm / dB, like «rsrp : 88 (−69 … −68 dBm)».
- Cell table: «Mark the beams of the cells in use» in Customize → Cell table.
- 5G SA: CSI-RSRP for secondary cells too; NR CQI bars are amber, as in LTE.
- Qualcomm: modem pages on phones with diag-router, like Motorola signature.
- Fixed: PCell in the SA CA Matrix right after start (Qualcomm), search arrows in Signalling, a crash in the combinations editor.

## v0.95-alpha (535) · 2026-12-02

- Indoor: walk a building with its floor plan instead of the map (Map → Layers → Indoor testing).
- Speed test: every cell of the test with its time and speed; a test stopped by hand is kept in history.
- CA combinations: UL Tx switching is read — the uplink of such a combination is its best band, not the sum; the UL column wraps instead of being cut.
- MediaTek Dimensity: fixed LTE throughput per cell under load and missing SS-SINR.
- MediaTek: raw DIAG is saved as .muxraw.
- Qualcomm: no more network «000 000» and wrong TAC at NR handovers.
- Fixed: satellites page and GPS test on Android 10.

## v0.9-alpha (502) · 2026-12-01

- Signalling: many more hints on messages — LTE and 5G link, capabilities, cell settings, registration etc.
- Signalling → Customize: a message can open on Overview or Fields.
- LTE CA Matrix and MIMO: transmission mode by name, like «TM3-OL SM».
- Cell tables: «Dense rows» fit more cells, «Shade the cells in use», and the table header can be turned off.
- Speed test: data used, live during the test; long tests run their full time.
- The modem notification shows the SIM with mobile data.
- Qualcomm and MediaTek: cells no longer in use leave the pages at once.
- Qualcomm with root: a cell lock the modem refuses at first is tried again.
- Qualcomm: modem logs start on phones like Xiaomi 13 Pro.
- Data preferences: two-choice rows are a switch; «Modem's own» instead of «—».
- MediaTek: right LTE throughput when the modem undercounts.

## v0.89-alpha (464) · 2026-11-30

- MediaTek: Forcing locks 2G / 3G cells and turns LTE carrier aggregation on or off.
- MediaTek with root: Forcing works for SIM 2 too.
- Forcing → Calls: VoLTE, Wi-Fi calling and VoNR switches for each SIM (root or Shizuku).
- MediaTek Dimensity: call throughput during a call; set-up LTE secondary carriers stay in the cell table.
- Events: tapping an event no longer hides the ones after it.
- Car mode: you can swipe along the bottom bar.
- Fixed: a SIM on a 2G / 3G cell is no longer titled «LTE».
- Fixed: «All» for preferred bands in Forcing templates now works.

## v0.85-alpha (443) · 2026-11-29

- Logs → Share: an amber warning when Anonymous copy is off — the log goes as recorded.
- Log links on efira.app: keep for 1 hour/12 hours/a day, 7 or 30 days.
- VoNR / VxLTE Analysis on Qualcomm: codec with bandwidth and rate, like «EVS-SWB 13.2 kbps».
- Qualcomm: RRC messages the modem writes in segments are joined (UE capabilities on newer modems).
- Signalling: going to an opened message's time in a log no longer moves the list.
- Fixed: Car mode trip summary counts from the first second.

## v0.8-alpha (433) · 2026-11-29

- Car mode: the levels of one or two SIMs in big type, alone or over the modem map, with voice, marks and a trip
  summary (⋯ → Car mode; what it shows is in Settings).
- Web Efira Viewer: share a log as a link or open a file on the site (efira.app/mlog); Download and Open in Efira there.
- CA combos: share as a link on efira.app, a web page or a file; on the site — filters, columns, two lists compared.
- Settings → Backup: export, import and reset settings; settings and scripts can be shared by link.
- Scripts: share as a file, a message or a link; take them from files and other apps.
- Info → EFS (Qualcomm with root): browse and edit the modem's files, with permissions and ZIP export.
- Qualcomm with root (experimental): EFS, NV and the LTE channel lock also on phones without /dev/diag (not tested).
- Raw DIAG in logs (Settings → Modem): Off, Standard or Everything; export to .qmdl, .sdmraw and .mtkraw.
- Modem logs: «Start new log» under Saved.
- Shannon: 3G serving cell and WCDMA pages; Ec/No added on all modems.
- Qualcomm: CA combos of Snapdragon 8 Elite and 8 Elite Gen 5; media rows in VoNR / VxLTE Analysis.
- 5G NAS: URSP rules with slices, also in anonymous logs.
- Peak rates: TDD bands by their frame pattern, which you can pick.
- Start button for scripts/speedtests on the right (Settings → Appearance).
- Signalling: the opened message stays marked; long SIP lines wrap.
- Data preferences: a switch the modem refused shows what it will be after a modem restart, with a restart button.
- Fixed: the app no longer closes when a root helper is lost; Back closes a sheet, not the page under it.
- Other fixes.

## v0.7-alpha (284) · 2026-11-27

- Settings → Modem → DIAG reading: DCI or Memory device (Qualcomm with root).
- Charts: values in the legend, hold to read a moment, time under the chart.
- SA: BWP table and BWP-ID; SSB Index, SC Offset and TDD slots in Cell Configurations.
- NR-NSA: fixed LTE CA Matrix UL page; Cell Configurations show the NR leg.
- Signalling: coloured hints next to the message name.
- Fixed: scripts and speed tests on the mobile network with a VPN on.
- Other fixes.

## v0.65-alpha (251) · 2026-11-26

- Forcing: Usage setting, voice- or data-centric for each SIM (Qualcomm with root; Shannon on Android 13+).
- MediaTek Dimensity (experimental): GSM signalling and measurements, LTE secondary carriers in the cell table.
- The first launch after an update is faster.
- Smoother floating bar on 60 Hz screens.
- Modem map: fewer switches in Layers; My files and map lines are also in Settings.
- Signalling: very long values wrap.
- Fixed: long screenshots of Speed test and Scripts.
- Other fixes.

## v0.6-alpha (229) · 2026-11-25

- GPS spoofing is detected: the location comes from the network until the real GPS is back.
- MediaTek Dimensity (experimental): VoNR and VoLTE calls, SIP, TX powers, per-carrier throughput, neighbours and more.
- Pixel 11 (experimental): LTE and NR band lock with root.
- Qualcomm: 5G NAS messages are decoded; PUCCH and SRS power in SA.
- Forcing without root: rewritten, locks finish faster.
- SCell colours: a colour for each SCell, eight templates.
- Data preferences: new layout.
- Other fixes.

## v0.5-alpha (191) · 2026-11-24

- Modem logs: share or save an anonymous copy.
- Privacy: cell IDs stay on screen but are covered in screenshots and recordings (Android 12+).
- Long-press an NR cell to lock it or its channel.
- MediaTek Dimensity (experimental): signalling, LTE, neighbours, more NR data; fixed the modem not being found after
  reopening the app.
- Swipes: floating bar, modem pages, Speed test and script windows.
- Modem map: search in your own cell files.
- Signalling: arrows to the previous and next message.
- CA combos: show or hide repeated bands (n78+n78).
- Qualcomm: fixed NR CA and UL MIMO switches, CA combos filter, SIM 2 and logs after a modem restart.
- After a crash, its cause is saved to the Debug archive.
- Fixed: too thin font on some phones (MIUI).
- Fixed: logs cut short or lost; false Speed test peak.
- Other fixes.

## v0.4-alpha (129) · 2026-11-23

- Logs open 4–5× faster.
- Signalling: many more message hints, and new headers (Customization → Signaling and events).
- Modem map: speed and value labels along the track, cell names, search, movement speed.
- Modulation and rank charts: a summary of shares under the legend.
- Speed test can run for up to an hour.
- Fixed: long recordings are no longer cut every 3 hours.
- Fixed: false NR speed spikes on Shannon.
- Other fixes.

## v0.36-alpha (108) · 2026-11-22

- Forcing templates can lock an LTE cell or channel.
- Shannon: a template's network lock holds in Limited service.
- Shannon: Clear all after a network lock works again.

## v0.35-alpha (101) · 2026-11-22

- Customization: sections, and your own SCell colours.
- Signalling: message hints in the list (Customization → Signaling and events).
- Other fixes.

## v0.3-alpha (90) · 2026-11-22

- Home screen widgets: serving cell, signal chart, modem log, forcing templates, speed test and cell site.
- A new first-launch page asks for permissions one by one.
- Logging keeps going with the screen off.
- Settings → Battery saving: location only while the map is open, and keep the screen on.
- Forcing templates can also lock a network (PLMN).
- Qualcomm: a network lock survives airplane mode, and Limited service shows the cell the phone is on.
- SA CA matrices: more rows in DL and UL, and table and card layouts.
- Shannon: per-carrier values, uplink CA, VoLTE packet loss, steadier RB, MCS and BLER.
- Signalling: scroll bars, and messages can be selected and copied.
- Scripts: delete several at once; http:// works for scripts and your own speed server.
- Fixes: map tracks, replay timeline on long logs, false locks in Forcing, root dropping out.

## v0.2-alpha (49) · 2026-11-21

- New Settings page: tap the gear in the floating bar.
- What's new: this list, in Settings → Updates.
- Hide cell IDs for screenshots: double-tap a PCI, TAC or cell ID.
- Requirements and Debug archive are now at the bottom of Settings.
- Signalling: message meanings for 5G NAS, 2G and 3G.
- Open .mlog files shared from other apps.
- More display formats, and separate settings for SIM 1 and SIM 2.
- Shannon forcing fixed: bands can be changed after «NR SA only».
- The map uses OpenStreetMap by default.

## v0.1-alpha (22) · 2026-11-20

- Modem pages for Qualcomm, Shannon and MediaTek (with root or Shizuku): serving cells, CA, MIMO, signalling, events and
  more.
- Modem logs with replay; a map with the track and your own cell files.
- Forcing: technologies, bands, frequency and cell locks.
- Modem capabilities and CA combos.
- Speed test and scripts.
- Updates right in the app.
