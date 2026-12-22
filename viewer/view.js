'use strict';
// efira.app/mlog: a modem log played back in the browser as the app plays a log, read on the server by Efira's own
// code (the viewer's service). The page gets a token for the log — a file picked here (kept nowhere) or a link's
// password — and asks with it for the log read in, the charts' numbers and places, the «Modem» page at a moment, a
// message on a tap, the .mlog itself. Laid out for the width it has: on a computer «Modem» at the left, the lists and
// charts in the middle, the map at the right edge, the player below; on a phone as the app's own screen — its title bar,
// the serving cell's panel, the pages turned by a swipe or their dots, the replay bar and the floating bar.
(() => {
  const $ = (id) => document.getElementById(id);
  const main = $('main');
  const MODE = main.dataset.mode;
  const LINK = main.dataset.id || '';
  const MOST = 64 * 1024 * 1024;
  const ANDROID = /Android/i.test(navigator.userAgent);

  let token = null;
  let name = 'modem log';
  let expires = 0;
  let log = null;
  let series = null;
  let rows = [];
  let events = [];
  let stepTimes = [];
  let start = 0;
  let end = 0;
  let moment = 0;
  let playing = false;
  let speed = 1;
  let layout = '';
  let tab = '';
  let dataSim = 1;
  let hasMap = false;
  let hasReadings = false;
  // Walks on floor plans (the app's Indoor) in the log: its «Indoor» tab.
  let hasIndoor = false;
  // A log was shown in this page: another one opens on the page loaded again (handOff), not in it.
  let entered = false;
  const gateTitle = document.title;

  const sleep = (ms) => new Promise((done) => setTimeout(done, ms));

  function el(tag, className, text) {
    const node = document.createElement(tag);
    if (className) node.className = className;
    if (text != null) node.textContent = text;
    return node;
  }

  function parse(text) {
    try { return JSON.parse(text); } catch (e) { return null; }
  }

  function minus(text) {
    return String(text).replace('-', '−');
  }

  function number(v, digits) {
    return minus(v.toFixed(digits));
  }

  function lowerBound(list, at) {
    let low = 0;
    let high = list.length;
    while (low < high) {
      const middle = (low + high) >> 1;
      if (list[middle] < at) low = middle + 1;
      else high = middle;
    }
    return low;
  }

  /** How many of [list] (in time order) are at or before [at]. */
  function upTo(list, at) {
    let low = 0;
    let high = list.length;
    while (low < high) {
      const middle = (low + high) >> 1;
      if (list[middle] <= at) low = middle + 1;
      else high = middle;
    }
    return low;
  }

  // ── The viewer's version: what changed in it, for the people who come back ──
  // Each change worth knowing of gets a version and its lines here. The pill in the window (and the link under the
  // page before a log) opens the list; a browser that had seen an older version gets a dot on the pill until the list
  // is opened. Nothing opens by itself.
  const VIEWER = '0.7-alpha';
  const NEWS = [
    ['0.7-alpha', '22 Dec 2026', [
      '«NSA CA Matrix DL» instead of Dual Connectivity: every 5G carrier with beam, CSI-RSRP, CSI-SINR, grants and modulation, next to LTE.',
      'Dedicated Mode, Qualcomm 5G: PDCCH aggregation levels and DCI formats, DRX, SS-SINR and CSI-SINR per antenna.',
      'Dedicated Mode: CSI-RSRP and CSI-SINR are the CSI values themselves, a dash where the modem gives none.',
      'Logs of phones with Snapdragon 855 and a separate X50 modem: 5G next to LTE.',
      'Samsung logs without root (*#0011#): speeds, power and «VxLTE / VoNR Analysis» with the codec; no rows for what the log doesn’t have.',
      'Signalling search: short names (mib, sib1, tau, smc), PCI and channel (PCI 245, EARFCN 1300), words in any order; message fields by short names too.',
      'Signalling filter: a search of message types with «Only these».',
      'Signalling: more hints for 5G, LTE, 3G and 2G; position, speed and GNSS time in measurement reports as fields.',
      '5G uplink: carriers the network gave an uplink, silent ones too; no more false second carrier.',
      'Qualcomm .trp and raw logs: right LTE uplink rate when the log holds only part of the uplink records; a damaged time stamp no longer moves the log days ahead.',
      'Your own copy of the viewer: a log that could not be read leaves no files behind.',
    ]],
    ['0.6-alpha', '21 Dec 2026', [
      'Opens field-test logs, .log and .log.gz.',
      'Opens a .trp without the modem’s own packets, from the values its recorder decoded.',
      'Summary: time by band, and statistics (min, P10, median, mean, P90, max) for levels and rates; save them as .csv or a PDF report.',
      'Map: «5G only» in the menu — only the points with 5G.',
      'Qualcomm raw logs: right times when the modem’s clock was not set or it restarted; a lost LTE cell no longer stays on screen.',
      '5G band: on a channel shared by several bands a dash, unless the modem or the network names it.',
      'Signalling: LPP, SUPL and more of 5G NAS and 3G system information are decoded.',
      'Exynos, LTE CA: an SCell with the same PCI as the PCell shows its own antennas.',
    ]],
    ['0.5-alpha', '18 Dec 2026', [
      'A log left alone warns a minute before it closes, with a countdown; reading, scrolling and the map now keep it open too.',
      'Pixel and Galaxy with Exynos: after a handover the cell ID and TAC are the new cell’s, not the last one’s; 5G takes its ID from SIB1.',
      'Pixel: NR-DC in SA (the mmWave group) in the cell table and the matrices; 5G SCell widths on Pixel 7 and 8; call Latency from the modem.',
      'Qualcomm .trp and raw logs: more LTE neighbours, the Cell ID of the cell nearby, and 5G SA no longer shown as NSA.',
      'Qualcomm: the active 5G BWP from the modem; LTE uplink MCS, BLER and power on X75; CQI, rank, MCS and powers on old Snapdragons.',
      'LTE CA: an SCell’s transmission mode from RRC («TM9-8L») where the modem names none; CA Matrix puts five carriers in a row, more below.',
      'MediaTek: a real SINR for idle cells instead of 40 dB. Base stations: Nokia no longer taken for Ericsson; Bulat recognised.',
    ]],
    ['0.4.2-alpha', '17 Dec 2026', [
      '.trp logs from Pixel phones: 5G RBs, MCS, modulation, BLER, rank and CQI are filled in, per carrier.',
      'Calls on Pixel: the EVS bandwidth beside the rate («EVS-SWB/24.4 kbps»).',
      '.trp logs show the time in their own time zone.',
    ]],
    ['0.4.1-alpha', '16 Dec 2026', [
      'Opens .trp drive-test logs from Pixel and other phones with a Samsung modem too.',
    ]],
    ['0.4-alpha', '15 Dec 2026', [
      'Close a log and open another: ✕ by its name (⋯ → Close log on a phone), or drop a file on the open log.',
      '.trp with several phones: choose which to open. More of the modem’s messages are read, at the modem’s own time.',
      'Calls on Pixel and Galaxy with Exynos: the codec with its rate («AMR-WB/12.65 kbps»); Payload and Throughput without the RTP header.',
      'Track CSV as the app’s: a row for every reading of each SIM, with the speed, the cell’s full ID, PCI, channel and band.',
    ]],
    ['0.3-alpha', '14 Dec 2026', [
      'Opens .trp drive-test logs from Qualcomm phones.',
      'Signalling: SMS shows its text, sender and time; SMS over IMS is no longer garbled.',
      'Sessions: AMBR from Extended APN-AMBR too, up to Tbps; a session set up before the recording appears once it is modified.',
      'RB, MCS and CQI as whole numbers, as in the app.',
      'Fixes from the app: NSA legs, NR SA SCell widths, Shannon LTE layers, MediaTek Rx.',
    ]],
    ['0.2-alpha', '13 Dec 2026', [
      'Signalling: a phone’s UE Capability Information says «↓1024QAM» after LTE or 5G where it has DL 1024-QAM.',
      'Calls: the technology as in the app — VoWiFi when the call’s media, SIP or Android’s IMS registration goes over Wi-Fi; «VoNR Analysis» only for VoNR calls.',
      'Sessions on logs without root: «5QI» instead of «QCI» for 5G connections.',
    ]],
    ['0.1.11-alpha', '12 Dec 2026', [
      'Pwr Headr.: from the phone’s maximum on the band and the network’s limit, coloured as in the app; its scale in Levels.',
      'NR-DC: the second group on MediaTek and Pixel logs too; with one carrier in each group the title is just «NR-DC».',
    ]],
    ['0.1.10-alpha', '8 Dec 2026', [
      'On a phone the viewer is laid out as the app: the mode and the network in the title, the serving cell’s panel on every page, the app’s Cell Table, its replay bar and its floating bar with the pages, the map, Summary and Customization.',
      'Pages turn with a swipe, along their dots, or from the list under their title; in a narrow window on a computer with the trackpad or the mouse too.',
      'On a phone’s map the title and the panel are one card over it, and the map’s buttons are at the bottom.',
    ]],
    ['0.1.9-alpha', '8 Dec 2026', [
      'iPhone: drop a sysdiagnose and it opens as a log — about the last hour of cells, carriers and levels from the system log, and the last seconds from the modem’s own trace with neighbours, the CA matrix, RRC and NAS. Several at once open as one log, and a .gpx track from any tracker app puts it on the map. It needs an iPhone with a Qualcomm modem and Apple’s Baseband logging profile on it; the archive and the track are read in your browser, only the modem’s part and the track’s points of the log’s time are sent.',
      'Efira Viewer now lives at efira.app/viewer; links to efira.app/mlog keep working.',
      '5G SA cells name their likely maker from SIB1 (Huawei, Samsung, Ericsson, Nokia, Rakuten), as LTE cells do.',
      'Carrier widths as the network set them: a 5G carrier’s from its SIB1 or RRC (O2’s n78: 70 MHz, not 60), an LTE secondary cell’s band and width from the cell itself.',
      'Uplink figures stay while the cell is the same, instead of dropping out between bursts.',
      'The CA matrices write the rank in full («Rank 2») where it fits, as the app does.',
      'Pixel and Galaxy (Exynos): the cell’s identity and «not measured» read right; 5G SA timing advance, ports and bandwidth part no longer carry over to another cell; Galaxy S22: 5G per carrier and the SA cell named.',
      'Qualcomm: newer chips’ logs read; in logs from the latest app, mmWave NR-DC’s second cell group and the cause of a radio link failure.',
      'A log left alone closes after 5 minutes.',
    ]],
    ['0.1.8-alpha', '7 Dec 2026', [
      'Signalling filter templates, as in the app: save a filter under a name, put it on with a tap, rename or delete it; they come from the app’s settings file too.',
      'The SIM switch marks the SIM mobile data went through at the moment with Android’s arrows.',
    ]],
    ['0.1.7-alpha', '7 Dec 2026', [
      'Pages as in the app: VoLTE / VoNR latency and RoHC, the 5G PRACH power and contention type, power headroom on every uplink carrier, Dual Connectivity RBs as bars, three LTE carriers a column each.',
      '5G: CSI-RS ports, bands and bandwidth parts from RRC where the modem leaves them out; the LTE timing advance from the last random access.',
      'Galaxy phones with Exynos: 5G beside LTE and the LTE neighbours read right (they showed as GSM).',
    ]],
    ['0.1.6-alpha', '6 Dec 2026', [
      'NR-DC: the title counts both cell groups («NR-DC 1+7CA»), the CA matrix fits up to 16 carriers in blocks of four, the PSCell is marked.',
    ]],
    ['0.1.5-alpha', '4 Dec 2026', [
      'Indoor: a log with a walk on a floor plan (the app’s ⋯ → Indoor) gets its own tab — the plan, the way from pin to pin, the readings on it in the track’s colours, where the phone is at the moment. A dot puts the player there; zoom and drag the plan, switch between walks.',
    ]],
    ['0.1.4-alpha', '1 Dec 2026', [
      'Logs without root: the connection’s technology as it is now, SINR from the signal report marked «*», 5G timing advance in µs, idle and sleep only where the modem counts them; the pages in the app’s order.',
      'The SIM’s title as in the app — «LTE 3xCA», «NR-NSA 1+3CA», «EDGE».',
      'CA Matrix: RSRP in dBm, power headroom as a coloured bar, uplink modulations from QPSK up.',
      'Customization → Cell table: the header off, dense rows, cells in use shaded. Signalling: the message opened last stays marked.',
    ]],
    ['0.1.3-alpha', '1 Dec 2026', [
      'Signalling: many more hints — measurements taken away, 5G uplink waveform and rank limit, DSS, SRS antenna switching, capability enquiries and answers, the level to camp from, LTE-M, emergency calls, whether the phone offers 5G.',
    ]],
    ['0.1.2-alpha', '1 Dec 2026', [
      'CA Matrix DL and MIMO Spatial: the transmission mode with how it sends, as in the app — «TM3-OL SM», «TM4-CL SM».',
    ]],
    ['0.1.1-alpha', '29 Nov 2026', [
      'VoLTE / VoNR: the codec with its rate, and EVS with its bandwidth, where the modem tells it — «EVS-SWB 13.2 kbps».',
    ]],
    ['0.1-alpha', '29 Nov 2026', [
      'Open a modem log recorded in Efira: by the link the app shares (with its password), or by dropping an .mlog here — its raw packets stay behind.',
      'The app’s window, played back on one timeline: Signalling with the app’s filter and search, Events, Charts, the modem’s pages (cells, CA, Data Metrics, Sessions, RACH…) and the map.',
      'The map draws the track by RSRP, RSRQ, SINR, RSSI, TX power or serving cell, with handovers, values and speeds, over several base maps.',
      'Customization as in the app — page order, legends, cell identity formats, SCell colours — or taken from the app’s settings file.',
      'A link to a moment; the log and its track to download (CSV, GPX, KML).',
    ]],
  ];
  // Key v2: a version noted under the first key is of an earlier numbering (0.15.3…) and is left aside.
  const SEEN = 'efira.viewer.seen.v2';

  /** Whether version [a] («0.10») comes after [b] («0.9»). */
  function newer(a, b) {
    // «0.1-alpha»: the numbers, then the stage after the dash; a version without one comes after it (0.1 > 0.1-beta > 0.1-alpha).
    const read = (v) => {
      const [numbers, stage] = String(v).split('-');
      return { n: numbers.split('.').map((part) => parseInt(part, 10) || 0), stage: stage || '' };
    };
    const x = read(a);
    const y = read(b);
    for (let i = 0; i < Math.max(x.n.length, y.n.length); i++) {
      if ((x.n[i] || 0) !== (y.n[i] || 0)) return (x.n[i] || 0) > (y.n[i] || 0);
    }
    if (x.stage === y.stage) return false;
    if (!x.stage) return true;
    if (!y.stage) return false;
    return x.stage > y.stage;
  }

  function seenVersion() {
    try { return localStorage.getItem(SEEN); } catch (e) { return null; }
  }

  function rememberVersion() {
    try { localStorage.setItem(SEEN, VIEWER); } catch (e) { /* private window: the dot comes back */ }
  }

  let newsFocus = null;

  // A dialog's way in and out (the site's Dialog: fade-in-0 zoom-in-95, 200 ms): shown, then given «open» on the next
  // frame so that its transition runs; closed, hidden once it has faded.
  const LAYER_MS = 200;
  const layerTimers = new Map();

  function showLayer(layer) {
    clearTimeout(layerTimers.get(layer));
    layer.hidden = false;
    void layer.offsetWidth;
    layer.classList.add('open');
  }

  function hideLayer(layer) {
    layer.classList.remove('open');
    clearTimeout(layerTimers.get(layer));
    const quick = matchMedia('(prefers-reduced-motion: reduce)').matches;
    layerTimers.set(layer, setTimeout(() => { layer.hidden = true; }, quick ? 0 : LAYER_MS));
  }

  /** A dialog open, or still on its way out. */
  function layerUp(layer) {
    return !layer.hidden && layer.classList.contains('open');
  }

  function openNews() {
    const body = $('news-body');
    body.replaceChildren();
    for (const [version, day, lines] of NEWS) {
      const title = el('h3', null, 'Efira Viewer v' + version);
      title.append(el('span', null, day));
      const list = el('ul');
      for (const line of lines) list.append(el('li', null, line));
      body.append(title, list);
    }
    newsFocus = document.activeElement;
    showLayer($('news'));
    $('news-x').focus();
    rememberVersion();
    $('ver').classList.remove('new');
  }

  function closeNews() {
    hideLayer($('news'));
    if (newsFocus && newsFocus.focus) newsFocus.focus();
  }

  // ── «Customization»: the app's «Cell identities» group (CustomizeSheet IDS), each choice shown on the moment's own
  // cell where there is one, as the app shows it on the serving cell ──
  let customFocus = null;

  /** The moment's cells of [rat], the data SIM's first: what a choice is shown on. */
  function exampleCell(rat, field) {
    const sims = ((lastMoment && lastMoment.sims) || []).slice().sort((a, b) => (a.slot === dataSim - 1 ? -1 : b.slot === dataSim - 1 ? 1 : 0));
    for (const s of sims) {
      const cell = (s.cells || []).find((c) => c.rat === rat && c[field] != null);
      if (cell) return { value: cell[field], sim: s.slot + 1 };
    }
    return null;
  }

  function buildCustom() {
    const body = $('custom-body');
    body.replaceChildren(el('h4', 'cz-g', 'Cell identities'),
      el('p', 'cz-n', 'How «Modem», the pages and the map write them, as the app’s Customization does; kept in this browser.'));
    const pci = exampleCell('LTE', 'pci') || exampleCell('NR', 'pci');
    const pciValue = pci ? pci.value : 494;
    // The rest shown only on a cell the log has at the moment (a made-up number would read as the log's).
    const eci = exampleCell('LTE', 'cellId');
    const nci = exampleCell('NR', 'cellId');
    const tac = exampleCell('LTE', 'tac') || exampleCell('NR', 'tac');
    const ucid = exampleCell('UMTS', 'cellId');
    const lac = exampleCell('UMTS', 'tac');
    const gsmLac = exampleCell('GSM', 'tac');
    const gsmCell = exampleCell('GSM', 'cellId');
    const bits = (n) => n + (n === 1 ? ' bit' : ' bits');
    const guess = gnbGuess(nci ? nci.sim : dataSim);
    const auto = guess && guess.bits && guess.gnbs >= 4 ? guess.bits : GNB_DEFAULT;
    const split = (n) => bits(n) + ' + ' + bits(NCI_BITS - n);
    // What «Auto» knows of this log, as the app says it of the network on screen.
    const autoNote = guess == null ? 'Auto: ' + split(auto) + ' · no NCIs in this log'
      : guess.bits && guess.gnbs >= 4 ? 'Auto: ' + split(auto) + ' (from ' + guess.gnbs + ' gNBs of this log)'
        : guess.bits ? 'Auto: ' + split(auto) + ' for now · NCIs suggest ' + split(guess.bits) + ', ' + guess.gnbs + ' of 4 gNBs seen'
          : 'Auto: ' + split(auto) + ' for now · length unclear from ' + guess.ncis + ' NCIs';
    const row = (key, label, options, hint) => {
      const line = el('label', 'cz-r');
      const name = el('span', null, label);
      if (hint) name.append(el('small', null, hint));
      const select = el('select');
      for (const [value, words, shown] of options) {
        const option = el('option', null, shown != null ? words + ' — ' + shown : words);
        option.value = String(value);
        if (String(ids[key]) === String(value)) option.selected = true;
        select.append(option);
      }
      select.addEventListener('change', () => {
        ids[key] = key === 'gnbLength' ? Number(select.value) : select.value;
        idsChanged();
      });
      line.append(name, select);
      body.append(line);
    };
    const pciAs = (f) => pciText('LTE', pciValue, f);
    row('pci', 'PCI', [['dec', 'Decimal', pciAs('dec')], ['hex', 'Hexadecimal', pciAs('hex')], ['group', 'Group / PhyID', pciAs('group')], ['pci', 'PCI / PhyID', pciAs('pci')]]);
    const nciAs = (f) => (nci ? writeId(nci.value, NCI_BITS - gnbBits(nci.sim), CELL_FORMATS[f]) : null);
    row('nr', '5G Cell ID', [['dec', 'Decimal', nciAs('dec')], ['hex', 'Hexadecimal', nciAs('hex')], ['gnb', 'gNB / Cell', nciAs('gnb')], ['gnb-hex', 'gNB / Cell (hex)', nciAs('gnb-hex')]]);
    const lengths = [[0, 'Auto']];
    for (let n = 22; n <= 32; n++) lengths.push([n, split(n)]);
    row('gnbLength', 'gNB ID length', lengths, autoNote);
    const lacAs = (example, hex) => (example ? inBase(example.value, hex) : null);
    row('tac', 'TAC (LTE, 5G)', [['dec', 'Decimal', lacAs(tac, false)], ['hex', 'Hexadecimal', lacAs(tac, true)]]);
    const eciAs = (f) => (eci ? writeId(eci.value, LTE_CELL_BITS, CELL_FORMATS[f]) : null);
    row('lte', 'LTE Cell ID', [['dec', 'Decimal', eciAs('dec')], ['hex', 'Hexadecimal', eciAs('hex')], ['split', 'eNB / Cell', eciAs('split')], ['split-hex', 'eNB / Cell (hex)', eciAs('split-hex')]]);
    row('wcdmaLac', 'WCDMA LAC', [['dec', 'Decimal', lacAs(lac, false)], ['hex', 'Hexadecimal', lacAs(lac, true)]]);
    const ucidAs = (f) => (ucid ? writeId(ucid.value, WCDMA_CELL_BITS, CELL_FORMATS[f]) : null);
    row('wcdma', 'WCDMA Cell ID', [['dec', 'Decimal', ucidAs('dec')], ['hex', 'Hexadecimal', ucidAs('hex')], ['split', 'RNC / Cell', ucidAs('split')], ['split-hex', 'RNC / Cell (hex)', ucidAs('split-hex')]]);
    row('gsmLac', 'GSM LAC', [['dec', 'Decimal', lacAs(gsmLac, false)], ['hex', 'Hexadecimal', lacAs(gsmLac, true)]]);
    row('gsm', 'GSM Cell ID', [['dec', 'Decimal', lacAs(gsmCell, false)], ['hex', 'Hexadecimal', lacAs(gsmCell, true)]]);
    const reset = el('button', 'cz-reset', 'As the app starts');
    reset.type = 'button';
    reset.addEventListener('click', () => {
      Object.assign(ids, ID_DEFAULTS);
      idsChanged();
      buildCustom();
    });
    body.append(reset);
    if (hasReadings || rows.length) body.append(pageOrderSection());
    body.append(looksSection());
    body.append(levelsSection());
    body.prepend(fromAppSection());
  }

  // The app's «Signaling and events», «Throughput chart» and «Cell table» rows: a choice a row.
  function looksSection() {
    const box = el('section', 'cz-po cz-looks');
    const select = (label, key, options) => {
      const line = el('label', 'cz-r');
      const choice = el('select');
      for (const [value, words] of options) {
        const option = el('option', null, words);
        option.value = String(value);
        if (String(looks[key]) === String(value)) option.selected = true;
        choice.append(option);
      }
      choice.dataset.key = key;
      choice.addEventListener('change', () => {
        looks[key] = typeof LOOK_DEFAULTS[key] === 'number' ? Number(choice.value) : choice.value;
        looksChanged(key);
      });
      line.append(el('span', null, label), choice);
      return line;
    };
    const toggle = (label, key, onOn) => {
      const button = el('button', 'cz-sw');
      button.type = 'button';
      button.setAttribute('role', 'switch');
      button.setAttribute('aria-checked', String(!!looks[key]));
      button.append(el('span', null, label), el('i'));
      button.addEventListener('click', () => {
        looks[key] = !looks[key];
        button.setAttribute('aria-checked', String(looks[key]));
        looksChanged(key);
        if (looks[key] && onOn) onOn();
      });
      return button;
    };
    const rowsOf = (label, key) => select(label, key, ROW_CHOICES.map((n) => [n, n ? String(n) : 'All']));
    const ROW_KEYS = ['rowsNsa', 'rowsSa', 'rowsLte', 'rowsOlder'];
    // Dense rows turned on show every cell, as the app's do; a count may be picked again under it.
    const allRows = () => {
      for (const key of ROW_KEYS) {
        looks[key] = 0;
        const choice = box.querySelector('select[data-key="' + key + '"]');
        if (choice) choice.value = '0';
        looksChanged(key);
      }
    };
    box.append(
      el('h4', 'cz-g', 'Signaling and events'),
      select('Newest', 'order', [['top', 'On top'], ['bottom', 'At the bottom']]),
      toggle('Hints in the list', 'hints'),
      toggle('Signaling headers', 'headers'),
      el('h4', 'cz-g cz-next', 'Throughput chart'),
      select('Line', 'line', [['straight', 'Straight'], ['steps', 'Steps']]),
      toggle('Fill', 'fill'),
      el('h4', 'cz-g cz-next', 'Cell table'),
      // The app's «Table header» lays out its head five ways; this page has its own, so shown or off.
      select('Table header', 'head', [['shown', 'Shown'], ['off', 'Off']]),
      toggle('Dense rows', 'dense', allRows),
      toggle('Shade the cells in use', 'shade'),
      el('p', 'cz-n', 'Rows in the table: every serving cell, then the strongest neighbours that fit.'),
      rowsOf('NR-NSA', 'rowsNsa'), rowsOf('NR-SA', 'rowsSa'), rowsOf('LTE', 'rowsLte'), rowsOf('WCDMA, GSM', 'rowsOlder'),
      el('h4', 'cz-g cz-next', 'CA Matrix DL'),
      select('Carrier layout', 'ca', [['block', 'Pairs in one block'], ['columns2', 'Pairs, two columns'], ['tables', 'Carrier tables'], ['cards', 'Carrier cards']]),
      sccSection(),
    );
    return box;
  }

  /** «SCell colours»: the templates, each SCell's colour in the one picked, blended 2–6, back to the template. */
  function sccSection() {
    const box = el('div', 'scc-cz');
    const dark = matchMedia('(prefers-color-scheme: dark)').matches;
    const save = (colors) => {
      sccColors = colors;
      store('efira.mlog.scc', { key: sccKey(sccColors) });
      applyScc();
      draw();
    };
    const draw = () => {
      const template = sccColors.template;
      const parts = [el('span', 'scc-l', 'SCell colours')];
      const list = el('div', 'scc-ts');
      for (const [key, [name]] of Object.entries(SCC_TEMPLATES)) {
        const pick = el('button', 'scc-t');
        pick.type = 'button';
        pick.setAttribute('aria-pressed', String(key === template));
        const strip = el('span', 'scc-s');
        for (let k = 1; k <= 7; k++) {
          const dot = el('i');
          dot.style.background = sccRgb(k, dark, { template: key, own: sccColors.own });
          strip.append(dot);
        }
        pick.append(strip, el('span', null, name + (sccColors.own[key] ? ' *' : '')));
        pick.addEventListener('click', () => save({ template: key, own: sccColors.own }));
        list.append(pick);
      }
      parts.push(list);
      const slots = el('div', 'scc-own');
      for (let k = 1; k <= 7; k++) {
        const label = el('label', 'scc-o');
        const input = el('input');
        input.type = 'color';
        input.value = sccRgb(k, dark).toLowerCase();
        input.setAttribute('aria-label', 'SCell ' + k);
        input.addEventListener('change', () => {
          const edits = Object.assign({}, sccColors.own[template] || {}, { [k]: input.value.slice(1).toUpperCase() });
          save({ template, own: Object.assign({}, sccColors.own, { [template]: edits }) });
        });
        label.append(input, el('span', null, 'S' + k));
        slots.append(label);
      }
      parts.push(slots);
      const actions = el('div', 'scc-a');
      const blend = el('button', 'cz-reset', 'Blend 2–6');
      blend.type = 'button';
      blend.title = 'SCells 2 to 6 as even steps from SCell 1’s colour to SCell 7’s';
      blend.addEventListener('click', () => {
        const first = sccRgb(1, dark);
        const last = sccRgb(7, dark);
        const edits = Object.assign({}, sccColors.own[template] || {});
        for (let k = 2; k < 7; k++) edits[k] = oklchBetween(first, last, (k - 1) / 6);
        save({ template, own: Object.assign({}, sccColors.own, { [template]: edits }) });
      });
      actions.append(blend);
      if (sccColors.own[template]) {
        const back = el('button', 'cz-reset', 'Back to ' + SCC_TEMPLATES[template][0]);
        back.type = 'button';
        back.addEventListener('click', () => {
          const own = Object.assign({}, sccColors.own);
          delete own[template];
          save({ template, own });
        });
        actions.append(back);
      }
      parts.push(actions);
      box.replaceChildren(...parts);
    };
    draw();
    return box;
  }

  /** A choice made: kept, and what it changes drawn again. */
  function looksChanged(key) {
    store('efira.mlog.look', looks);
    if (key === 'order') markOrder();
    if (key === 'order' || key === 'hints') {
      for (const r of rows) r.sized = null;
      sigList.set(shown);
      evList.set(events);
    }
    if (key === 'line' || key === 'fill') {
      if (tab === 'ch') {
        charts = [];
        buildCharts();
      }
      if (pageShown()) drawPageCharts();
    }
    if ((key.startsWith('rows') || key === 'ca' || key === 'head' || key === 'dense' || key === 'shade') && lastMoment) renderMoment(lastMoment);
  }

  // «Levels» (the app's «Legend»): each level's ranges per technology — the bounds from the top down and a colour a
  // range; a range split in two or joined with the one under it; for all SIMs or a SIM's own over them.
  let legendScope = 'all';
  let legendOpen = null;

  function legendsChanged() {
    storeLegends();
    trackColors = null;
    trackDirty = true;
    stripCache = null;
    if (lastMoment) renderMoment(lastMoment);
    if (tab === 'sum') buildSummary();
    mapLegend();
    indoorChanged();
    changed();
  }

  function levelsSection() {
    const box = el('section', 'cz-po cz-lv');
    const draw = () => {
      // The log's SIMs: a SIM's own legends to pick where it has two.
      const simsHere = Object.keys((series && series.sims) || {}).map(Number).sort();
      const scopes = simsHere.length > 1 ? [['all', 'All SIMs'], ...simsHere.map((s) => ['sim' + s, 'SIM ' + s])] : [['all', 'All SIMs']];
      if (!scopes.some(([s]) => s === legendScope)) legendScope = 'all';
      const sim = legendScope === 'all' ? null : Number(legendScope.slice(3));
      const head = el('div', 'po-hd');
      head.append(el('h4', 'cz-g', 'Levels'));
      const note = el('p', 'cz-n', 'The ranges and colours of each level, as the app’s legends: the bars, the map, the timeline and Summary use them. A SIM’s own goes over the ones for all SIMs.');
      const parts = [head, note];
      if (scopes.length > 1) {
        const pills = el('div', 'seg po-sets');
        for (const [scope, name] of scopes) {
          const pill = el('button', null, name);
          pill.type = 'button';
          pill.setAttribute('aria-pressed', String(scope === legendScope));
          pill.addEventListener('click', () => {
            legendScope = scope;
            draw();
          });
          pills.append(pill);
        }
        parts.push(pills);
      }
      for (const [group, rat] of [['LTE', 'LTE'], ['5G NR', 'NR'], ['WCDMA', 'UMTS'], ['GSM', 'GSM']]) {
        parts.push(el('h5', 'lv-g', group));
        const list = el('div', 'lv');
        for (const [key, [keyRat, , title, unit]] of Object.entries(LEGEND_KEYS)) {
          if (keyRat !== rat) continue;
          const legend = legendOf(key, sim);
          const own = !!legendSets[legendScope][key];
          const row = el('button', 'lv-r' + (legendOpen === key ? ' open' : ''));
          row.type = 'button';
          row.setAttribute('aria-expanded', String(legendOpen === key));
          const name = el('span', 'lv-n', title);
          if (unit) name.append(el('small', null, unit));
          if (own) name.append(el('em', null, legendScope === 'all' ? 'changed' : 'SIM ' + sim + '’s own'));
          const strip = el('span', 'lv-s');
          for (const color of legend.c) {
            const part = el('i');
            part.style.background = color;
            strip.append(part);
          }
          row.append(name, strip);
          row.addEventListener('click', () => {
            legendOpen = legendOpen === key ? null : key;
            draw();
          });
          list.append(row);
          if (legendOpen === key) list.append(legendEditor(key, sim, draw));
        }
        parts.push(list);
      }
      box.replaceChildren(...parts);
    };
    draw();
    return box;
  }

  /** One legend's ranges to change: a bound between two ranges, a range's colour; split, join, back to what it takes. */
  function legendEditor(key, sim, redraw) {
    const scope = legendScope;
    const legend = legendOf(key, sim);
    const b = legend.b.slice();
    const c = legend.c.slice();
    const box = el('div', 'lv-e');
    const save = (bounds, colors) => {
      const base = scope === 'all' ? defaultLegend(key) : legendOf(key, null);
      if (bounds == null || (JSON.stringify(bounds) === JSON.stringify(base.b) && JSON.stringify(colors) === JSON.stringify(base.c))) delete legendSets[scope][key];
      else legendSets[scope][key] = { b: bounds, c: colors };
      legendsChanged();
      redraw();
    };
    const bound = (k) => {
      const input = el('input');
      input.type = 'number';
      input.step = 'any';
      input.value = String(b[k]);
      input.setAttribute('aria-label', (k === 0 ? 'Top' : k === b.length - 1 ? 'Bottom' : 'Bound ' + k) + ' of ' + LEGEND_KEYS[key][2]);
      input.addEventListener('change', () => {
        const v = Number(input.value);
        // The bounds go down from the top: one between its neighbours, else it stays as it was.
        if (!Number.isFinite(v) || (k > 0 && v >= b[k - 1]) || (k < b.length - 1 && v <= b[k + 1])) {
          input.value = String(b[k]);
          input.classList.add('bad');
          setTimeout(() => input.classList.remove('bad'), 900);
          return;
        }
        const bounds = b.slice();
        bounds[k] = v;
        save(bounds, c);
      });
      const line = el('div', 'lv-b');
      line.append(input, el('span', null, LEGEND_KEYS[key][3]));
      return line;
    };
    box.append(bound(0));
    c.forEach((color, k) => {
      const line = el('div', 'lv-c');
      const pick = el('input');
      pick.type = 'color';
      pick.value = color.toLowerCase();
      pick.setAttribute('aria-label', 'Colour of range ' + (k + 1));
      pick.addEventListener('change', () => {
        const colors = c.slice();
        colors[k] = pick.value.toUpperCase();
        save(b, colors);
      });
      const split = el('button', 'mv', 'Split');
      split.type = 'button';
      split.title = 'Split this range in two at its middle';
      split.addEventListener('click', () => {
        const middle = Math.round((b[k] + b[k + 1]) / 2 * 10) / 10;
        if (!(middle < b[k] && middle > b[k + 1])) return;
        const bounds = b.slice();
        bounds.splice(k + 1, 0, middle);
        const colors = c.slice();
        colors.splice(k + 1, 0, c[k]);
        save(bounds, colors);
      });
      line.append(pick, el('span', 'lv-w', rangeText(k)), split);
      if (k < c.length - 1) {
        const join = el('button', 'mv', 'Join');
        join.type = 'button';
        join.title = 'Join with the range under it';
        join.addEventListener('click', () => {
          const bounds = b.slice();
          bounds.splice(k + 1, 1);
          const colors = c.slice();
          colors.splice(k + 1, 1);
          save(bounds, colors);
        });
        line.append(join);
      }
      box.append(line, bound(k + 1));
    });
    function rangeText(k) {
      return minus(trim(b[k + 1])) + ' … ' + minus(trim(b[k]));
    }
    if (legendSets[scope][key]) {
      const back = el('button', 'cz-reset', scope === 'all' ? 'As the app starts' : 'As for all SIMs');
      back.type = 'button';
      back.addEventListener('click', () => save(null));
      box.append(back);
    }
    return box;
  }

  // «From the app»: the Customization a settings file of the app holds (Settings → Backup), or an efira.app/settings
  // link's: what this page has of it — the cell identities' formats, the page order, the legends — shown, then taken.
  const APP_IDS = {
    pciFormat: 'pci', nrCellIdFormat: 'nr', gnbLength: 'gnbLength', tacFormat: 'tac', lteCellIdFormat: 'lte',
    wcdmaLacFormat: 'wcdmaLac', wcdmaCellIdFormat: 'wcdma', gsmLacFormat: 'gsmLac', gsmCellIdFormat: 'gsm',
  };
  let fromApp = null;

  function fromAppSection() {
    const box = el('section', 'cz-app');
    const draw = (message, bad) => {
      const parts = [el('h4', 'cz-g', 'From the app'),
        el('p', 'cz-n', 'Take the app’s Customization: its settings file (Settings → Backup) or an efira.app/settings link. Read here, in this browser.')];
      const line = el('div', 'cz-in');
      const link = el('input');
      link.type = 'text';
      link.placeholder = 'efira.app/settings/…';
      link.setAttribute('aria-label', 'An efira.app/settings link');
      const go = el('button', 'ghost', 'Read');
      go.type = 'button';
      const file = el('label', 'ghost', 'Choose file');
      const pick = el('input');
      pick.type = 'file';
      pick.accept = '.json,application/json';
      pick.hidden = true;
      file.append(pick);
      line.append(link, go, file);
      parts.push(line);
      const read = async (getText) => {
        try {
          fromApp = appCustomization(JSON.parse(await getText()));
          draw();
        } catch (e) {
          fromApp = null;
          draw(e && e.message ? e.message : 'Not a settings file of Efira.', true);
        }
      };
      go.addEventListener('click', () => {
        const id = (link.value.trim().match(/(?:^|settings\/)([A-Za-z0-9_-]{4,64})(?:\.json)?\/?$/) || [])[1];
        if (!id) return draw('Paste a link like efira.app/settings/…', true);
        read(async () => {
          const response = await fetch('/settings/' + id + '.json', { credentials: 'omit' });
          if (!response.ok) throw new Error(response.status === 404 ? 'No settings at that link.' : 'efira.app did not give the settings (' + response.status + ').');
          return response.text();
        });
      });
      link.addEventListener('keydown', (e) => { if (e.key === 'Enter') go.click(); });
      pick.addEventListener('change', () => {
        const chosen = pick.files && pick.files[0];
        if (chosen) read(() => chosen.text());
      });
      if (message) parts.push(el('p', 'cz-n' + (bad ? ' bad' : ''), message));
      if (fromApp) {
        const list = el('ul', 'cz-take');
        for (const text of fromApp.words) list.append(el('li', null, text));
        parts.push(list);
        if (fromApp.any) {
          const take = el('button', 'ghost cz-go', 'Take these');
          take.type = 'button';
          take.addEventListener('click', () => {
            applyFromApp(fromApp);
            fromApp = null;
            buildCustom();
            const done = $('custom-body').querySelector('.cz-app');
            if (done) done.append(el('p', 'cz-n good', 'Taken from the app.'));
          });
          parts.push(take);
        }
      }
      box.replaceChildren(...parts);
    };
    draw();
    return box;
  }

  /** What of the app's Customization this page has, from a settings file: the values, and what they change, in words. */
  function appCustomization(file) {
    if (!file || file.efira !== 'settings' || !file.parts) throw new Error('Not a settings file of Efira.');
    const prefs = (file.parts.customization || {}).settings || {};
    const general = (file.parts.settings || {}).settings || {};
    const value = (key) => {
      const typed = prefs[key];
      if (!typed || typeof typed !== 'object') return undefined;
      return 'string' in typed ? typed.string : 'int' in typed ? typed.int : 'long' in typed ? typed.long : undefined;
    };
    const out = { ids: {}, looks: {}, orders: null, legends: {}, words: [], any: false };
    const lookNames = [];
    const bool = (key) => {
      const typed = prefs[key];
      return typed && typeof typed === 'object' && typeof typed.bool === 'boolean' ? typed.bool : undefined;
    };
    for (const [appKey, key, kind, words] of [
      ['modemListOrder', 'order', ['top', 'bottom'], 'newest'], ['modemSignallingHints', 'hints', 'bool', 'hints in the list'],
      ['modemSignallingHeaders', 'headers', 'bool', 'signaling headers'], ['modemChartLine', 'line', ['straight', 'steps'], 'chart line'],
      ['modemChartFill', 'fill', 'bool', 'chart fill'], ['modemRowsNrNsa', 'rowsNsa', 'rows', 'NR-NSA rows'], ['modemRowsNrSa', 'rowsSa', 'rows', 'NR-SA rows'],
      ['modemRowsLte', 'rowsLte', 'rows', 'LTE rows'], ['modemRowsOlder', 'rowsOlder', 'rows', 'WCDMA, GSM rows'],
      ['modemCaLayout', 'ca', ['block', 'columns2', 'tables', 'cards'], 'CA Matrix layout'],
      ['modemDenseRows', 'dense', 'bool', 'dense rows'], ['modemServingShade', 'shade', 'bool', 'cells in use shaded'],
      ['modemCellsHead', 'head', ['shown', 'off'], 'table header'],
    ]) {
      // The app's header has five layouts; this page's own is shown unless the app's is off.
      const v = kind === 'bool' ? bool(appKey) : appKey === 'modemCellsHead' ? (value(appKey) === undefined ? undefined : value(appKey) === 'off' ? 'off' : 'shown') : value(appKey);
      const ok = kind === 'bool' ? typeof v === 'boolean' : kind === 'rows' ? ROW_CHOICES.includes(v) : kind.includes(v);
      if (!ok || looks[key] === v) continue;
      out.looks[key] = v;
      lookNames.push(words);
    }
    if (lookNames.length) out.words.push('Signaling, chart, cell table and CA Matrix: ' + lookNames.join(', '));
    // The map's menu (in the app's «Settings» part of the file, not its Customization).
    const mapNames = [];
    for (const [appKey, key, words] of [['modemMapHandovers', 'handovers', 'handovers'], ['modemMapValues', 'values', 'value labels'],
      ['modemMapSpeedDown', 'down', 'DL labels'], ['modemMapSpeedUp', 'up', 'UL labels'], ['modemMapNrOnly', 'nrOnly', '5G only'],
      ['modemMapNsaLeg', 'nsaLeg', '5G signal in NSA']]) {
      const typed = general[appKey];
      const v = typed && typeof typed === 'object' ? typed.bool : undefined;
      if (typeof v !== 'boolean' || (mapChoice[key] !== false) === v) continue;
      out.map = Object.assign(out.map || {}, { [key]: v });
      mapNames.push(words);
    }
    if (mapNames.length) out.words.push('Map: ' + mapNames.join(', '));
    const hiddenTyped = prefs.modemSignallingHidden;
    const hiddenKinds = hiddenTyped && typeof hiddenTyped === 'object' && Array.isArray(hiddenTyped.strings) ? hiddenTyped.strings.filter((id) => typeof id === 'string' && id.includes('|')) : null;
    if (hiddenKinds && JSON.stringify([...hiddenKinds].sort()) !== JSON.stringify([...sfHidden].sort())) {
      out.hidden = hiddenKinds;
      out.words.push(hiddenKinds.length ? 'Signaling filter: ' + hiddenKinds.length + (hiddenKinds.length === 1 ? ' kind or channel off' : ' kinds or channels off') : 'Signaling filter: all shown');
    }
    // The filter's templates (the app's «modemSignallingTemplates», a JSON list): all of them, in the app's order.
    const templatesText = value('modemSignallingTemplates');
    if (typeof templatesText === 'string') {
      let list = null;
      try { list = readTemplates(JSON.parse(templatesText || '[]')); } catch (e) { list = null; }
      if (list && JSON.stringify(list) !== JSON.stringify(sfTemplates)) {
        out.templates = list;
        out.words.push('Signaling filter templates: ' + (list.length ? list.map((t) => '«' + t.name + '»').join(', ') : 'none'));
      }
    }
    const scc = parseScc(value('modemSccInk'));
    if (scc && sccKey(scc) !== sccKey(sccColors)) {
      out.scc = scc;
      out.words.push('SCell colours: ' + SCC_TEMPLATES[scc.template][0] + (Object.keys(scc.own).length ? ', with your own' : ''));
    }
    const idNames = [];
    for (const [appKey, key] of Object.entries(APP_IDS)) {
      const v = value(appKey);
      if (v === undefined) continue;
      const ok = key === 'gnbLength' ? Number.isInteger(v) && (v === 0 || (v >= 22 && v <= 32)) : typeof v === 'string' && /^[a-z-]{2,10}$/.test(v);
      if (!ok || String(ids[key]) === String(v)) continue;
      out.ids[key] = v;
      idNames.push({ pci: 'PCI', nr: '5G Cell ID', gnbLength: 'gNB ID length', tac: 'TAC', lte: 'LTE Cell ID', wcdmaLac: 'WCDMA LAC', wcdma: 'WCDMA Cell ID', gsmLac: 'GSM LAC', gsm: 'GSM Cell ID' }[key]);
    }
    if (idNames.length) out.words.push('Cell identities: ' + idNames.join(', '));
    const order = value('modemPageOrder');
    if (typeof order === 'string') {
      // PageOrders.encode: «lte=graph,cells,…;nr-nsa=…».
      const orders = {};
      for (const part of order.split(';')) {
        const set = part.split('=')[0];
        const pages = [...new Set((part.split('=')[1] || '').split(',').filter((p) => p in APP_TABS))];
        if (SET_PAGES[set] && pages.length) orders[set] = pages;
      }
      const changedSets = Object.keys(SET_PAGES).filter((set) => JSON.stringify(orderedPages(SET_PAGES[set], orders[set])) !== JSON.stringify(setOrder(set)));
      if (changedSets.length) {
        out.orders = orders;
        out.words.push('Page order: ' + changedSets.map((set) => SET_NAMES[set]).join(', '));
      }
    }
    for (const [scope, appKey] of [['all', 'modemLegends'], ['sim1', 'modemLegends@sim1'], ['sim2', 'modemLegends@sim2']]) {
      const text = value(appKey);
      if (typeof text !== 'string') continue;
      let read2 = {};
      try { read2 = text ? readLegends(JSON.parse(text)) : {}; } catch (e) { continue; }
      const keys = Object.keys(read2);
      const now = legendSets[scope];
      const differs = JSON.stringify(keys.sort().map((k) => [k, read2[k]])) !== JSON.stringify(Object.keys(now).sort().map((k) => [k, now[k]]));
      if (!differs) continue;
      out.legends[scope] = read2;
      const who = scope === 'all' ? 'Levels' : 'Levels, SIM ' + scope.slice(3) + '’s own';
      out.words.push(who + ': ' + (keys.length ? keys.map((k) => (LEGEND_KEYS[k][0] === 'UMTS' ? 'WCDMA' : LEGEND_KEYS[k][0]) + ' ' + LEGEND_KEYS[k][2]).join(', ') : 'the app’s own again'));
    }
    out.any = out.words.length > 0;
    if (!out.any) out.words.push('Nothing to change: this page already has the same, or the file has none of it.');
    out.words.push('The cell table’s header the app lays out differently: this page has its own, shown unless the app’s is off.');
    return out;
  }

  function applyFromApp(taken) {
    if (taken.map) trackChoice(taken.map);
    if (taken.hidden) sfSet(taken.hidden);
    if (taken.templates) {
      sfTemplatesSet(taken.templates);
      if (!$('sigfilter').hidden) sfTplDraw();
    }
    if (taken.scc) {
      sccColors = taken.scc;
      store('efira.mlog.scc', { key: sccKey(sccColors) });
      applyScc();
    }
    for (const [key, v] of Object.entries(taken.looks || {})) {
      looks[key] = v;
      looksChanged(key);
    }
    if (Object.keys(taken.ids).length) {
      Object.assign(ids, taken.ids);
      idsChanged();
    }
    if (taken.orders) {
      for (const set of Object.keys(SET_PAGES)) delete pageOrders[set];
      for (const [set, pages] of Object.entries(taken.orders)) {
        const ordered2 = orderedPages(SET_PAGES[set], pages);
        if (JSON.stringify(ordered2) !== JSON.stringify(SET_PAGES[set])) pageOrders[set] = ordered2;
      }
      store('efira.mlog.order', pageOrders);
      buildTabs();
      showTab(tab);
    }
    if (Object.keys(taken.legends).length) {
      for (const [scope, set] of Object.entries(taken.legends)) legendSets[scope] = set;
      legendsChanged();
    }
  }

  // «Page order» (the app's PageOrderSheet): a mode's pages one under another, dragged by their grip or moved with the
  // arrows; the pills switch to another mode's; the tab on screen in the accent, as the app's page on screen.
  let orderSet = null;

  function pageOrderSection() {
    const box = el('section', 'cz-po');
    const sets = rooted() ? ['nr-nsa', 'nr-sa', 'lte', 'wcdma', 'gsm'] : ['plain'];
    if (!sets.includes(orderSet)) orderSet = setAt(dataSim, moment) || logSets(dataSim)[0] || sets[0];
    const draw = () => {
      const set = orderSet;
      const order = setOrder(set);
      const changed = JSON.stringify(order) !== JSON.stringify(setPages(set));
      const head = el('div', 'po-hd');
      head.append(el('h4', 'cz-g', 'Page order'));
      if (changed) {
        const undo = el('button', 'cz-reset', 'As the app’s');
        undo.type = 'button';
        undo.addEventListener('click', () => save(null));
        head.append(undo);
      }
      const note = el('p', 'cz-n', 'The tabs go in the order of the mode the SIM spent most of the log in, the pages of its other modes among them; a page not of the mode at the moment is dimmed.');
      const pills = el('div', 'seg po-sets');
      if (sets.length > 1) {
        for (const s of sets) {
          const pill = el('button', null, SET_NAMES[s]);
          pill.type = 'button';
          pill.setAttribute('aria-pressed', String(s === set));
          pill.addEventListener('click', () => {
            orderSet = s;
            draw();
          });
          pills.append(pill);
        }
      }
      const list = el('ol', 'po');
      const save = (pages) => {
        if (!pages || JSON.stringify(pages) === JSON.stringify(setPages(set))) delete pageOrders[set];
        else pageOrders[set] = pages;
        store('efira.mlog.order', pageOrders);
        buildTabs();
        showTab(tab);
        draw();
      };
      const move = (index, by) => {
        const pages = order.slice();
        const [page] = pages.splice(index, 1);
        pages.splice(index + by, 0, page);
        save(pages);
        const again = box.querySelectorAll('.po li')[index + by];
        if (again) again.querySelector(by < 0 ? '.up' : '.down').focus();
      };
      order.forEach((page, index) => {
        const row = el('li');
        row.dataset.page = page;
        if (APP_TABS[page] === tab) row.classList.add('now');
        const grip = el('span', 'grip');
        grip.setAttribute('aria-hidden', 'true');
        grip.innerHTML = '<svg viewBox="0 0 24 24" fill="currentColor"><circle cx="9" cy="6" r="1.5"/><circle cx="15" cy="6" r="1.5"/><circle cx="9" cy="12" r="1.5"/><circle cx="15" cy="12" r="1.5"/><circle cx="9" cy="18" r="1.5"/><circle cx="15" cy="18" r="1.5"/></svg>';
        const name = el('span', 't', pageTitle(page, set));
        const tabName = { ch: 'Charts', mod: 'Modem', sig: 'Signalling', ev: 'Events' }[APP_TABS[page]] || (page === 'rach' && l1() ? 'Call' : (pageOf(APP_TABS[page]) || {}).label);
        if (tabName) name.append(el('small', null, tabName));
        const arrow = (cls, label, by) => {
          const b = el('button', 'mv ' + cls);
          b.type = 'button';
          b.setAttribute('aria-label', label + ': ' + pageTitle(page, set));
          b.innerHTML = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="' + (by < 0 ? 'M6 15s4.42-6 6-6 6 6 6 6' : 'M6 9s4.42 6 6 6 6-6 6-6') + '"/></svg>';
          b.disabled = index + by < 0 || index + by >= order.length;
          b.addEventListener('click', () => move(index, by));
          return b;
        };
        row.append(grip, name, arrow('up', 'Move up', -1), arrow('down', 'Move down', 1));
        // Dragged by the grip: the row moves past each row the pointer comes over; let go, the order is kept.
        grip.addEventListener('pointerdown', (e) => {
          e.preventDefault();
          try { grip.setPointerCapture(e.pointerId); } catch (err) { /* a pointer the browser has not seen: no capture */ }
          row.classList.add('lifted');
          const over = (ev) => {
            const all = [...list.children];
            const target = all.find((r) => {
              const b = r.getBoundingClientRect();
              return ev.clientY >= b.top && ev.clientY < b.bottom;
            });
            if (!target || target === row) return;
            list.insertBefore(row, all.indexOf(row) < all.indexOf(target) ? target.nextSibling : target);
          };
          const drop = () => {
            grip.removeEventListener('pointermove', over);
            row.classList.remove('lifted');
            save([...list.children].map((r) => r.dataset.page));
          };
          grip.addEventListener('pointermove', over);
          grip.addEventListener('pointerup', drop, { once: true });
          grip.addEventListener('pointercancel', drop, { once: true });
        });
        list.append(row);
      });
      box.replaceChildren(head, note, ...(sets.length > 1 ? [pills] : []), list);
    };
    draw();
    return box;
  }

  /** A choice made: kept, and everything that writes an identity written again. */
  function idsChanged() {
    store('efira.mlog.ids', ids);
    if (lastMoment) renderMoment(lastMoment);
    $('tip').hidden = true;
    if (layerUp($('custom'))) {
      // The examples follow the gNB ID length picked.
      const focused = document.activeElement;
      const index = [...$('custom-body').querySelectorAll('select')].indexOf(focused);
      buildCustom();
      if (index >= 0) $('custom-body').querySelectorAll('select')[index].focus();
    }
  }

  function openCustom() {
    buildCustom();
    customFocus = document.activeElement;
    showLayer($('custom'));
    $('custom-x').focus();
  }

  function closeCustom() {
    hideLayer($('custom'));
    if (customFocus && customFocus.focus) customFocus.focus();
  }

  (function wireCustom() {
    $('custom-open').addEventListener('click', openCustom);
    $('custom-x').addEventListener('click', closeCustom);
    $('custom-dim').addEventListener('click', closeCustom);
    document.addEventListener('keydown', (e) => {
      if (e.key === 'Escape' && layerUp($('custom'))) {
        e.stopImmediatePropagation();
        closeCustom();
      }
    }, true);
  })();

  (function wireVersion() {
    $('ver').textContent = 'v' + VIEWER;
    $('ver').title = 'Efira Viewer ' + VIEWER + ' — what’s new';
    $('ver-gate').textContent = 'Efira Viewer v' + VIEWER;
    const seen = seenVersion();
    // A first visit has nothing new to it: the version is noted, the dot comes with the next one.
    if (seen == null) rememberVersion();
    else if (newer(VIEWER, seen)) $('ver').classList.add('new');
    for (const id of ['ver', 'ver-gate']) $(id).addEventListener('click', openNews);
    $('news-x').addEventListener('click', closeNews);
    $('news-dim').addEventListener('click', closeNews);
    document.addEventListener('keydown', (e) => {
      if (e.key === 'Escape' && layerUp($('news'))) {
        e.stopImmediatePropagation();
        closeNews();
      }
    }, true);
  })();

  // ── Before the log ──────────────────────────────────────────────────
  const drop = $('drop');
  const lock = $('lock');
  const state = $('state');
  const progress = $('progress');
  drop.hidden = MODE !== 'open';
  $('sent').hidden = MODE !== 'open';
  $('sent-more').addEventListener('click', (e) => {
    const open = e.currentTarget.getAttribute('aria-expanded') !== 'true';
    e.currentTarget.setAttribute('aria-expanded', String(open));
    $('sent-body').classList.toggle('on', open);
    $('sent-body').inert = !open;      // closed: out of the tab order and of screen readers
  });
  lock.hidden = MODE !== 'locked';
  if (MODE === 'locked') {
    $('gate-title').textContent = 'Shared modem log';
    $('gate-lede').textContent = 'Someone shared this log from the Efira app.';
    document.body.classList.add('locked');
    $('pw').focus();
    // After the rest of the script: the preview takes the legend's colours from the map's part.
    requestAnimationFrame(() => {
      buildPreview();
      let again = 0;
      window.addEventListener('resize', () => {
        cancelAnimationFrame(again);
        again = requestAnimationFrame(() => { if (document.body.classList.contains('locked')) buildPreview(); });
      });
    });
  }

  /**
   * Behind a link's password, blurred: a log being looked at — made up here, every number of it random (the page knows
   * nothing of the log behind the password yet). The viewer's own parts and classes: the header, «Modem» with a SIM's
   * cells, the signalling, the map with a track in the legend's colours, the player.
   */
  function buildPreview() {
    const box = $('preview');
    const rnd = Math.random;
    const int = (a, b) => a + Math.floor(rnd() * (b - a + 1));
    const pick = (list) => list[Math.floor(rnd() * list.length)];
    const w = window.innerWidth;
    const kind = w >= 1360 ? 'wide' : w >= 900 ? 'medium' : 'narrow';
    const app = el('div', 'app ' + kind);
    const two = (n) => String(n).padStart(2, '0');
    const startMs = int(7, 21) * 3600_000 + int(0, 59) * 60_000 + int(0, 59) * 1000;
    const clockOf = (ms) => two(Math.floor(ms / 3600_000) % 24) + ':' + two(Math.floor(ms / 60_000) % 60) + ':' + two(Math.floor(ms / 1000) % 60) + '.' + String(ms % 1000).padStart(3, '0');
    const levelColor = (v, limits) => {
      for (let k = 0; k < 4; k++) if (v >= limits[k]) return STEP_COLORS[k];
      return STEP_COLORS[4];
    };
    const bar2 = (v, limits, low, high, unit) => {
      const s = el('span', 'lvl', minus(String(v)) + unit);
      s.style.setProperty('--c', levelColor(v, limits));
      s.style.setProperty('--w', Math.max(4, Math.min(100, (v - low) / (high - low) * 100)) + '%');
      return s;
    };

    // The header.
    const head = el('header', 'app-head');
    const mark = el('span', 'pv-logo');
    const who = el('div', 'who');
    who.append(el('h1', null, pick(['Google Pixel 9', 'Samsung Galaxy S24', 'Xiaomi 14', 'Sony Xperia 1 VI', 'OnePlus 12'])),
      el('p', 'meta', pick(['Snapdragon 8 Gen 3', 'Google Tensor G4', 'Exynos 2400', 'Dimensity 9300']) + ' · ' + int(1, 6) + ' h ' + int(1, 59) + ' min · Android ' + int(14, 16)));
    const sims = el('div', 'seg');
    for (const s of ['SIM 1', 'SIM 2']) {
      const b = el('button', null, s);
      b.tabIndex = -1;
      b.setAttribute('aria-pressed', String(s === 'SIM 1'));
      sims.append(b);
    }
    const get = el('span', 'ghost', 'Download');
    head.append(mark, who, sims, get);

    // «Modem»: a SIM's serving cell and its neighbours, the carriers.
    const rsrp = int(-112, -72);
    const sinr = int(-2, 26);
    const modem = el('div', 'modem');
    modem.append(el('p', 'n-note', 'Reading of ' + clockOf(startMs + 2_700_000)));
    const cards = el('div', 'simcards');
    const card = el('section', 'simcard');
    const sh = el('div', 'sh');
    sh.append(el('b', null, pick(['5G NSA', '5G SA', 'LTE'])), el('span', 'sim', 'SIM 1'), el('span', 'op', pick(['262 / 02', '262 / 01', '255 / 03', '234 / 15'])));
    const facts = el('div', 'facts2');
    const fact2 = (label, value) => {
      const f = el('div', 'f');
      const b = el('b');
      b.append(value);
      f.append(el('span', null, label), b);
      facts.append(f);
    };
    fact2('EARFCN', String(pick([1300, 2850, 6300, 100, 3749])));
    fact2('PCI', String(int(1, 503)));
    fact2('RSRP', bar2(rsrp, LIMITS.rsrp.L, -140, -44, ' dBm'));
    fact2('SINR', bar2(sinr, LIMITS.sinr.L, -20, 30, ' dB'));
    fact2('BAND', pick(['B3', 'B7', 'B20', 'B1']));
    fact2('TAC', String(int(1000, 60000)));
    fact2('RSRQ', bar2(int(-16, -7), [-9, -12, -15, -18], -20, -3, ' dB'));
    fact2('BW', pick(['10 MHz', '15 MHz', '20 MHz']));
    card.append(sh, facts, el('h4', null, 'LTE cell table'));
    const table = (heads, rows2) => {
      const t = el('table', 'cells');
      const hr = el('tr');
      for (const h of heads) hr.append(el('th', null, h));
      t.append(hr);
      for (const r of rows2) {
        const tr = el('tr');
        for (const v of r) {
          const td = el('td');
          td.append(v);
          tr.append(td);
        }
        t.append(tr);
      }
      const wrap = el('div', 'tw');
      wrap.append(t);
      return wrap;
    };
    const cells = [];
    for (let k = 0; k < int(4, 7); k++) {
      const v = int(-118, -70);
      cells.push([k ? 'S' + k : 'P', pick(['B3', 'B7', 'B20', 'n78', 'n28']), String(pick([1300, 2850, 6300, 631968, 156510])), String(int(1, 1007)),
        bar2(v, LIMITS.rsrp.L, -140, -44, ''), bar2(int(-18, -7), [-9, -12, -15, -18], -20, -3, ''), String(int(-3, 28))]);
    }
    card.append(table(['', 'Band', 'Channel', 'PCI', 'RSRP', 'RSRQ', 'SINR'], cells), el('h4', null, 'Carriers · from the modem'));
    const carriers = [];
    for (let k = 0; k < int(2, 4); k++) {
      carriers.push([k ? 'S' : 'P', pick(['B3', 'B7', 'B20', 'n78']), pick(['10', '20', '80']) + ' MHz', (rnd() * 300).toFixed(2), (rnd() * 20).toFixed(2), String(int(2, 27)), String(int(0, 12))]);
    }
    card.append(table(['', 'Band', 'BW', 'DL Mbps', 'UL Mbps', 'MCS', 'BLER %'], carriers));
    cards.append(card);
    modem.append(cards);

    // The signalling: the rows of a few seconds, the moment's marked, the ones after it fainter.
    const main2 = el('section', 'pane pane-main');
    const tabs = el('nav', 'pv-tabs');
    for (const [label, count] of [['Signalling', int(8000, 90000)], ['Events', int(900, 15000)], ['Charts', null]]) {
      const t = el('span', label === 'Signalling' ? 'on' : null, label);
      if (count) t.append(' ', el('small', null, count.toLocaleString('en')));
      tabs.append(t);
    }
    const tools = el('div', 'tools');
    const search = el('span', 'search', 'Search: a name, PCI 245, a fact');
    const chips = el('div', 'chips');
    for (const c of ['LTE RRC', 'NR RRC', 'NAS', 'SIP']) {
      const chip = el('span', 'chip', c + ' ');
      chip.append(el('span', 'x', int(10, 40000).toLocaleString('en')));
      chips.append(chip);
    }
    tools.append(search, chips);
    const count = el('div', 'count');
    count.append(el('span', null, int(8000, 90000).toLocaleString('en') + ' messages'));
    const MESSAGES = [
      ['LTE', 0, 'Paging', 'PCCH'], ['LTE', 0, 'Paging', 'PCCH'], ['LTE', 0, 'Paging', 'PCCH'],
      ['LTE', 0, 'RRC Connection Reconfiguration', 'DL-DCCH'], ['LTE', 1, 'RRC Connection Reconfiguration Complete', 'UL-DCCH'],
      ['LTE', 1, 'Measurement Report', 'UL-DCCH'], ['LTE', 1, 'UL Information Transfer MRDC', 'UL-DCCH'],
      ['NR', 0, 'RRC Reconfiguration', 'DL-DCCH'], ['NR', 1, 'RRC Reconfiguration Complete', 'UL-DCCH'],
      ['LTE', 0, 'System Information Block Type 1', 'BCCH-DL-SCH'], ['EMM', 1, 'Tracking Area Update Request', ''],
      ['EMM', 0, 'Tracking Area Update Accept', ''],
    ];
    const KINDS = { LTE: 'l-lte', NR: 'l-nr', EMM: 'l-mm' };
    const scroll = el('div', 'scroll');
    const list = el('div', 'vlist two');
    const rows2 = Math.ceil(window.innerHeight / 40) + 2;
    let at = startMs + 2_690_000;
    const now = int(3, 8);
    for (let k = 0; k < rows2; k++) {
      const [layer, dir, line, channel] = pick(MESSAGES);
      at += int(40, 900);
      const row = el('div', 'msg' + (k === now ? ' now' : k > now ? ' after' : ''));
      row.style.top = k * 40 + 'px';
      const n = el('span', 'n');
      n.append(el('span', 'd' + (dir ? ' up' : ''), dir ? '↑' : '↓'), el('b', null, line));
      if (line === 'Measurement Report' || line.startsWith('UL Information')) n.append(el('span', 'fact f-p', pick(['A3', 'A5', 'B1']) + ' · ' + minus(String(int(-115, -80))) + ' dBm'));
      row.append(el('span', 't', clockOf(at)), el('span', 's', String(pick([1, 1, 1, 2]))), el('span', 'tg tag ' + KINDS[layer], layer), n, el('span', 'c', channel));
      list.append(row);
    }
    list.style.height = rows2 * 40 + 'px';
    scroll.append(list);
    const views = el('div', 'pv-views');
    views.append(tools, count, scroll);
    main2.append(tabs, views);

    // The map: streets and water drawn here, the track in the legend's colours — bright where the phone has been.
    const mapPane = el('section', 'pane pane-map');
    const canvas = el('canvas', 'pv-map');
    const legend = el('div', 'maplegend');
    const seg = el('div', 'seg');
    for (const l of ['RSRP', 'SINR', 'Cell']) {
      const b = el('button', null, l);
      b.tabIndex = -1;
      b.setAttribute('aria-pressed', String(l === 'RSRP'));
      seg.append(b);
    }
    legend.append(seg);
    for (let k = 0; k < 5; k++) {
      const s = el('span');
      s.style.setProperty('--c', STEP_COLORS[k]);
      s.append(el('i'), ['≥ −85', '−95…−85', '−105…−95', '−115…−105', '< −115'][k]);
      legend.append(s);
    }
    const ctl = el('div', 'mapctl');
    for (const t of ['+', '−', '◎']) {
      const b = el('button', null, t);
      b.tabIndex = -1;
      ctl.append(b);
    }
    mapPane.append(canvas, ctl, legend);

    // The player.
    const player = el('footer', 'player');
    const play = el('span', 'pb play');
    play.append(el('i', 'pv-play'));
    const speed = el('span', 'speed', '1×');
    const nowAt = el('div', 'p-now', clockOf(startMs + 2_700_000));
    nowAt.append(el('small', null, 'at ' + int(20, 59) + ':' + two(int(0, 59))));
    const line2 = el('div', 'timeline');
    const strip = el('canvas');
    line2.append(strip);
    player.append(play, speed, nowAt, line2, el('span', 'p-dur', int(1, 6) + ':' + two(int(0, 59)) + ':' + two(int(0, 59))));

    const body2 = el('div', 'app-body');
    if (kind === 'wide') {
      const pane = el('section', 'pane pane-modem');
      pane.append(modem);
      body2.append(pane, el('div'));
    }
    body2.append(main2);
    if (kind !== 'narrow') body2.append(el('div'), mapPane);
    app.append(head, body2, player);
    box.replaceChildren(app);
    box.hidden = false;

    // A signal along the drive, wandering as a drive's does: the track's colours and the timeline's strip.
    const steps = 260;
    const signal = [];
    let v = int(-105, -80);
    for (let k = 0; k < steps; k++) {
      v = Math.max(-128, Math.min(-68, v + (rnd() - 0.5) * 7));
      signal.push(v);
    }
    const playedTo = Math.floor(steps * (0.35 + rnd() * 0.3));
    const dpr = window.devicePixelRatio || 1;
    const dark = darkScheme.matches;
    if (kind !== 'narrow') {
      const cw = canvas.clientWidth;
      const ch = canvas.clientHeight;
      canvas.width = Math.round(cw * dpr);
      canvas.height = Math.round(ch * dpr);
      const ctx = canvas.getContext('2d');
      ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
      ctx.fillStyle = dark ? '#2B2A28' : '#F0EDE6';
      ctx.fillRect(0, 0, cw, ch);
      // Water, a park or two.
      const blob = (color, x, y, r) => {
        ctx.fillStyle = color;
        ctx.beginPath();
        for (let a = 0; a <= 12; a++) {
          const t = a / 12 * 2 * Math.PI;
          const rr = r * (0.7 + rnd() * 0.5);
          ctx[a ? 'lineTo' : 'moveTo'](x + Math.cos(t) * rr, y + Math.sin(t) * rr * 0.7);
        }
        ctx.fill();
      };
      blob(dark ? '#1E2A33' : '#AAD3DF', cw * (0.2 + rnd() * 0.6), ch * (0.2 + rnd() * 0.6), Math.min(cw, ch) * 0.18);
      for (let k = 0; k < 3; k++) blob(dark ? '#25302A' : '#CDEBC4', rnd() * cw, rnd() * ch, Math.min(cw, ch) * 0.1);
      // Streets: long ones crossing, short ones between.
      const street = (width, color) => {
        ctx.strokeStyle = color;
        ctx.lineWidth = width;
        ctx.beginPath();
        let x = rnd() * cw;
        let y = rnd() < 0.5 ? -10 : ch + 10;
        let angle = (y < 0 ? 1 : -1) * (Math.PI / 2) + (rnd() - 0.5) * 1.2;
        ctx.moveTo(x, y);
        for (let k = 0; k < 40; k++) {
          angle += (rnd() - 0.5) * 0.25;
          x += Math.cos(angle) * 30;
          y += Math.sin(angle) * 30;
          ctx.lineTo(x, y);
        }
        ctx.stroke();
      };
      for (let k = 0; k < 26; k++) street(1.5, dark ? '#3A3936' : '#FFFFFF');
      for (let k = 0; k < 6; k++) street(4, dark ? '#4E4B46' : '#F7DA9C');
      // The track: a drive across the map.
      const pts = [];
      let x = cw * (0.15 + rnd() * 0.2);
      let y = ch * (0.6 + rnd() * 0.25);
      let angle = -Math.PI / 4 + (rnd() - 0.5);
      for (let k = 0; k < steps; k++) {
        angle += (rnd() - 0.5) * 0.3;
        // Now and then a corner, as streets have.
        if (rnd() < 0.035) angle += (rnd() < 0.5 ? 1 : -1) * Math.PI / 2;
        // Kept inside the map: turned back towards the middle near an edge.
        const toMiddle = Math.atan2(ch / 2 - y, cw / 2 - x);
        if (x < cw * 0.1 || x > cw * 0.9 || y < ch * 0.1 || y > ch * 0.9) angle = toMiddle + (rnd() - 0.5) * 0.4;
        x += Math.cos(angle) * 5;
        y += Math.sin(angle) * 5;
        pts.push([x, y]);
      }
      ctx.lineWidth = 0.8;
      ctx.strokeStyle = 'rgba(0, 0, 0, .28)';
      pts.forEach(([px, py], k) => {
        ctx.globalAlpha = k < playedTo ? 1 : 0.28;
        ctx.fillStyle = levelColor(signal[k], LIMITS.rsrp.L);
        ctx.beginPath();
        ctx.arc(px, py, 3.6, 0, 2 * Math.PI);
        ctx.fill();
        if (k < playedTo) ctx.stroke();
      });
      ctx.globalAlpha = 1;
      const [mx, my] = pts[playedTo];
      ctx.fillStyle = '#4893C3';
      ctx.globalAlpha = 0.2;
      ctx.beginPath();
      ctx.arc(mx, my, 16, 0, 2 * Math.PI);
      ctx.fill();
      ctx.globalAlpha = 1;
      ctx.fillStyle = '#FFFFFF';
      ctx.beginPath();
      ctx.arc(mx, my, 8, 0, 2 * Math.PI);
      ctx.fill();
      ctx.fillStyle = '#4893C3';
      ctx.beginPath();
      ctx.arc(mx, my, 6, 0, 2 * Math.PI);
      ctx.fill();
    }
    // The timeline: the strip of the signal, the moment's line.
    const sw = strip.clientWidth;
    const sh2 = strip.clientHeight;
    strip.width = Math.round(sw * dpr);
    strip.height = Math.round(sh2 * dpr);
    const sctx = strip.getContext('2d');
    sctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    for (let x = 0; x < sw; x += 2) {
      sctx.fillStyle = levelColor(signal[Math.floor(x / sw * steps)], LIMITS.rsrp.L);
      sctx.fillRect(x, sh2 - 9, 2, 6);
      if (rnd() < 0.3) {
        sctx.fillStyle = dark ? 'rgba(243, 241, 234, .35)' : 'rgba(31, 30, 29, .3)';
        sctx.fillRect(x, sh2 - 22, 1, 10);
      }
    }
    sctx.fillStyle = getComputedStyle(document.documentElement).getPropertyValue('--accent').trim();
    sctx.fillRect(Math.round(playedTo / steps * sw), 2, 2, sh2 - 4);
  }

  function say(text, bad, again) {
    state.textContent = text;
    state.classList.toggle('bad', !!bad);
    if (again) {
      const button = el('button', 'again', again);
      button.type = 'button';
      button.addEventListener('click', () => quietly(() => location.reload()));
      state.append(button);
    }
  }

  function bar(part) {
    progress.hidden = part === undefined;
    progress.classList.toggle('wait', part === null);
    progress.firstElementChild.style.width = part == null ? '' : Math.round(part * 100) + '%';
  }

  function reason(status, body) {
    const said = body && typeof body.error === 'string' ? body.error : '';
    switch (status) {
      case 0: return 'No connection to the server.';
      case 403: return MODE === 'locked' ? 'Wrong password.' : 'The server did not accept this file.';
      case 404: return 'This link no longer works: it was deleted or has expired.';
      case 413: return 'This log is bigger than 64 MB, even without its raw packets.';
      case 415: return 'This is not an Efira log (.mlog).';
      case 422: return 'Efira could not read this log' + (said ? ' (' + said + ').' : '.');
      case 429: return said ? said.charAt(0).toUpperCase() + said.slice(1) + '.' : 'Too many tries. Wait a little.';
      case 401: case 410: return 'The log was closed after 5 minutes without use.';
      case 503: return 'The server is busy. Try again in a minute.';
      default: return 'Something went wrong (' + status + ').';
    }
  }

  $('pick').addEventListener('change', () => {
    const files = [...$('pick').files];
    if (files.length) send(files);
  });
  for (const target of [drop, document.body]) {
    target.addEventListener('dragover', (e) => {
      if (logShown()) return overLog(e);
      if (MODE !== 'open' || log) return;
      e.preventDefault();
      drop.classList.add('over');
    });
    target.addEventListener('drop', (e) => {
      if (logShown()) return dropOnLog(e);
      if (MODE !== 'open' || log) return;
      e.preventDefault();
      drop.classList.remove('over');
      const files = e.dataTransfer ? [...e.dataTransfer.files] : [];
      if (files.length) send(files);
    });
  }
  drop.addEventListener('dragleave', () => drop.classList.remove('over'));

  let sending = false;
  /**
   * A dropped log without the modem's raw diagnostics, as the app sends its links (LogFormat.withoutDiag): the header,
   * then every chunk but those of kind 1 (DIAG), the open end as it is. Only each chunk's 44-byte head is read; what is
   * kept are slices of the file, nothing of it held in memory, so a log of hundreds of MB is cut as fast. The file itself
   * when it has none or is not one of Efira's; the site shows nothing of them anyway.
   */
  async function withoutDiag(file) {
    if (file.size < 12) return file;
    const head = new DataView(await file.slice(0, 12).arrayBuffer());
    if (String.fromCharCode(...new Uint8Array(head.buffer, 0, 6)) !== 'UKMLOG') return file;
    // Little-endian, as LogBytes writes them: the header's length, then the chunks.
    let at = 12 + head.getUint32(8, true);
    const kept = [file.slice(0, at)];
    let dropped = 0;
    while (at + 8 <= file.size) {
      const chunk = new DataView(await file.slice(at, Math.min(file.size, at + 44)).arrayBuffer());
      const magic = chunk.getUint32(0, true);
      if (magic === 0x314F4B55) {
        // «UKO1»: the open end, the records the app had not packed yet, to the end of the file.
        kept.push(file.slice(at));
        break;
      }
      // «UKC1» and its 44 bytes, else what follows is not a chunk (a log cut short): the app's reader stops there too.
      if (magic !== 0x31434B55 || chunk.byteLength < 44) break;
      const end = at + 44 + chunk.getUint32(16, true);
      if (end > file.size) break;
      if (chunk.getUint8(5) === 1) dropped += end - at;
      else kept.push(file.slice(at, end));
      at = end;
    }
    return dropped ? new Blob(kept, { type: 'application/octet-stream' }) : file;
  }

  /** An iPhone's sysdiagnose, by its name: sysdiagnose_….tar.gz as the iPhone names it, or any .tar.gz / .tgz. */
  function isSysdiagnose(file) {
    return /\.(tar\.gz|tgz)$/i.test(file.name) || /^sysdiagnose_/i.test(file.name);
  }

  /** A GPX track, by its name: where the iPhone was while its sysdiagnoses' hours went by. */
  function isTrack(file) {
    return /\.gpx$/i.test(file.name);
  }

  /** A .trp, by its name: a ZIP package with the modem's own DIAG packets of a Qualcomm phone. */
  function isTrp(file) {
    return /\.trp$/i.test(file.name);
  }

  /**
   * The entries of the ZIP [file] by name ({ method, flags, packed: its packed size, local: where its local header is }),
   * from the central directory alone: a .trp of a long drive runs to gigabytes and only a few entries are read, each by
   * file.slice. ZIP64 as large packages write it: the end record's locator, sizes and offsets in extra field 1 (in the
   * order unpacked size, packed size, offset, each there only where the plain field is 0xFFFFFFFF).
   */
  async function zipEntries(file) {
    const view = async (from, to) => new DataView(await file.slice(from, to).arrayBuffer());
    const broken = () => new Error(file.name + ' could not be read: it is not a whole .trp (a ZIP package).');
    const tail = await view(Math.max(0, file.size - 22 - 65535 - 20), file.size);
    let end = -1;
    for (let i = tail.byteLength - 22; i >= 0; i--) if (tail.getUint32(i, true) === 0x06054b50) { end = i; break; }
    if (end < 0) throw broken();
    let count = tail.getUint16(end + 10, true);
    let size = tail.getUint32(end + 12, true);
    let at = tail.getUint32(end + 16, true);
    if (end >= 20 && tail.getUint32(end - 20, true) === 0x07064b50) {
      const where = Number(tail.getBigUint64(end - 12, true));
      const z64 = await view(where, where + 56);
      if (z64.byteLength < 56 || z64.getUint32(0, true) !== 0x06064b50) throw broken();
      count = Number(z64.getBigUint64(32, true));
      size = Number(z64.getBigUint64(40, true));
      at = Number(z64.getBigUint64(48, true));
    }
    if (at + size > file.size) throw broken();
    const dir = await view(at, at + size);
    const names = new TextDecoder();
    const entries = new Map();
    for (let p = 0, k = 0; k < count && p + 46 <= dir.byteLength && dir.getUint32(p, true) === 0x02014b50; k++) {
      const flags = dir.getUint16(p + 8, true);
      const method = dir.getUint16(p + 10, true);
      let packed = dir.getUint32(p + 20, true);
      const plain = dir.getUint32(p + 24, true);
      const nameLength = dir.getUint16(p + 28, true);
      const extraEnd = p + 46 + nameLength + dir.getUint16(p + 30, true);
      let local = dir.getUint32(p + 42, true);
      if (extraEnd > dir.byteLength) break;
      const name = names.decode(new Uint8Array(dir.buffer, p + 46, nameLength));
      for (let e = p + 46 + nameLength; e + 4 <= extraEnd;) {
        const id = dir.getUint16(e, true);
        const length = dir.getUint16(e + 2, true);
        if (id === 1) {
          let q = e + 4;
          if (plain === 0xffffffff) q += 8;
          if (packed === 0xffffffff && q + 8 <= extraEnd) { packed = Number(dir.getBigUint64(q, true)); q += 8; }
          if (local === 0xffffffff && q + 8 <= extraEnd) local = Number(dir.getBigUint64(q, true));
        }
        e += 4 + length;
      }
      entries.set(name, { method, flags, packed, local });
      p = extraEnd + dir.getUint16(p + 32, true);
    }
    return entries;
  }

  /** An entry of [file] ([zipEntries]) as a stream of its unpacked bytes; [counted] sees the packed ones go by. */
  async function zipStream(file, entry, counted) {
    const head = new DataView(await file.slice(entry.local, entry.local + 30).arrayBuffer());
    if (head.byteLength < 30 || head.getUint32(0, true) !== 0x04034b50) throw new Error(file.name + ' is damaged: an entry of it is not where its index says.');
    if (entry.flags & 1) throw new Error(file.name + ' is encrypted.');
    const from = entry.local + 30 + head.getUint16(26, true) + head.getUint16(28, true);
    let stream = file.slice(from, from + entry.packed).stream();
    if (counted) stream = stream.pipeThrough(counted);
    if (entry.method === 8) return stream.pipeThrough(new DecompressionStream('deflate-raw'));
    if (entry.method === 0) return stream;
    throw new Error(file.name + ' packs its entries in a way the site does not read.');
  }

  /** The text of the entry [name] of [file], '' where there is none or it cannot be read; UTF-16 by its byte order mark. */
  async function zipText(file, entries, name) {
    const entry = entries.get(name);
    if (!entry) return '';
    try {
      const bytes = new Uint8Array(await new Response(await zipStream(file, entry)).arrayBuffer());
      if (bytes[0] === 0xFF && bytes[1] === 0xFE) return new TextDecoder('utf-16le').decode(bytes);
      if (bytes[0] === 0xFE && bytes[1] === 0xFF) return new TextDecoder('utf-16be').decode(bytes);
      return new TextDecoder().decode(bytes);
    } catch (err) {
      return '';
    }
  }

  /** The text of the first element [tag] in [xml] holding text alone, with or without a namespace prefix; null if none. */
  function xmlValue(xml, tag) {
    const m = new RegExp('<(?:[\\w.-]+:)?' + tag + '(?:\\s[^>]*)?>([^<]*)</(?:[\\w.-]+:)?' + tag + '>').exec(xml);
    return m ? xmlUnescape(m[1]).trim() : null;
  }

  /** The block of the element [tag] in [xml] (its inside), '' if none. */
  function xmlBlock(xml, tag) {
    const m = new RegExp('<(?:[\\w.-]+:)?' + tag + '(?:\\s[^>]*)?>([\\s\\S]*?)</(?:[\\w.-]+:)?' + tag + '>').exec(xml);
    return m ? m[1] : '';
  }

  /**
   * A property of a .trp's description file: <Property><Name>[name]</Name><Value>…</Value></Property>, its value the
   * first text-only Value inside (a typed one nests it: <Value i:type="…"><Id>1</Id><Value>AirInterface</Value></Value>).
   */
  function trpProperty(xml, name) {
    const at = xml.search(new RegExp('<(?:[\\w.-]+:)?Name>\\s*' + name + '\\s*</(?:[\\w.-]+:)?Name>'));
    if (at < 0) return null;
    const rest = xml.slice(at);
    const end = rest.search(/<\/(?:[\w.-]+:)?Property>/);
    return xmlValue(end < 0 ? rest : rest.slice(0, end), 'Value');
  }

  function xmlUnescape(text) {
    return text.replace(/&(#x[0-9a-f]+|#[0-9]+|amp|lt|gt|quot|apos);/gi, (all, code) => {
      const c = code.toLowerCase();
      if (c[0] === '#') return String.fromCodePoint(c[1] === 'x' ? parseInt(c.slice(2), 16) : parseInt(c.slice(1), 10));
      return { amp: '&', lt: '<', gt: '>', quot: '"', apos: "'" }[c];
    });
  }

  /** Where the log of a DIAG packet begins: 0, or behind the multi-SIM header (8 bytes, or 12–24 as diag_md.h reads); −1 for none. */
  function diagLogAt(p) {
    if (p[0] === 0x10) return 0;
    if (p[0] !== 0x98 || p.length < 9) return -1;
    if (p[8] === 0x10) return 8;
    const n = p.length - 8;
    for (let more = 4; more <= 16; more += 4) {
      const o = 8 + more;
      if (n >= more + 16 && p[o] === 0x10 && p[o + 1] === 0 && (p[o + 2] | p[o + 3] << 8) === n - more - 4 && (p[o + 4] | p[o + 5] << 8) === n - more - 4) return o;
    }
    return -1;
  }

  /**
   * The phones of a .trp that can be read: per device trp/providers/spN/, the channel (channels/chM/) whose
   * serviceproviderchannel.xml says category AirInterface and producer QualcommGenericFrame (DIAG) or SamsungDiagnostic
   * (a Samsung modem's DM frames), and has a channel.log with something in it; for a phone without one, what the
   * recorder decoded (cdf/, [trpValues]): it can be told to keep that alone. Each with its label in the recording (Label:
   * «EQ1»), model (ManufacturerModelName) and modem firmware (AndroidCp, one per SIM); the device's IMEI, IMSI, serial
   * and numbers beside them are never read. An Error to show where there is none.
   */
  async function trpPhones(file) {
    const entries = await zipEntries(file);
    const channels = [...entries.keys()]
      .filter((n) => /^trp\/providers\/[^/]+\/channels\/[^/]+\/serviceproviderchannel\.xml$/i.test(n))
      .sort((a, b) => a.localeCompare(b, 'en', { numeric: true }));
    const modems = { QualcommGenericFrame: 'qualcomm', SamsungDiagnostic: 'shannon' };
    const phones = [];
    let otherModem = false;
    for (const name of channels) {
      const xml = await zipText(file, entries, name);
      if (trpProperty(xml, 'ChannelCategory') !== 'AirInterface') continue;
      const log = name.replace(/serviceproviderchannel\.xml$/i, 'channel.log');
      // An empty channel is its 8 bytes and an empty zlib stream.
      if (!entries.has(log) || entries.get(log).packed <= 16) continue;
      const producer = trpProperty(xml, 'ProducerIdentity');
      const modem = producer ? modems[producer] : 'qualcomm';
      if (!modem) {
        // Wi-Fi scans go by the same category: no modem.
        if (!/wi-?fi/i.test(producer)) otherModem = true;
        continue;
      }
      phones.push({ provider: name.split('/')[2], log, modem });
    }
    for (const [name, entry] of entries) {
      const provider = (/^trp\/providers\/([^/]+)\/cdf\/data\.cdf$/i.exec(name) || [])[1];
      if (provider && entry.packed > 64 && !phones.some((phone) => phone.provider === provider)) phones.push({ provider, log: name, modem: 'values' });
    }
    if (!phones.length) {
      throw new Error(otherModem ? 'The phone of this .trp has neither a Qualcomm nor a Samsung modem: only their packets are read.'
        : 'This .trp has neither the modem’s packets nor values decoded from them.');
    }
    phones.sort((a, b) => a.provider.localeCompare(b.provider, 'en', { numeric: true }));
    for (const phone of phones) {
      const about = await zipText(file, entries, 'trp/providers/' + phone.provider + '/serviceprovider.xml');
      Object.assign(phone, { label: trpProperty(about, 'Label'), model: trpProperty(about, 'ManufacturerModelName'), baseband: trpProperty(about, 'AndroidCp') });
    }
    return { entries, phones };
  }

  /**
   * What the page sends of a .trp for one of its phones ([trpPhones]): its modem's packets, or what
   * the recorder decoded of its cells, as an iPhone's trace goes (Iphone.java on the service makes a log of them). The
   * package (ZIP, ZIP64 for big ones): trp/content.xml (start and stop of the recording, UTC offset),
   * trp/positions/wptrack.xml (GPX of the drive), the phone's channel.log ([trpRecords]) or cdf/ ([trpValues]). Only the
   * recording ± 60 s: a phone may save what the modem had buffered long before its start.
   * Out: "EFIRADG1" [u32 meta length][meta JSON], then [u32 length][record]…, gzipped; or an Error to show.
   */
  async function trpTrace(file, told, listed, phone) {
    const { entries, phones } = listed;
    const content = await zipText(file, entries, 'trp/content.xml');
    const started = Date.parse(xmlValue(xmlBlock(content, 'StartTime'), 'Time') || '');
    const stopped = Date.parse(xmlValue(xmlBlock(content, 'StopTime'), 'Time') || '');
    const from = Number.isFinite(started) ? started - 60_000 : -Infinity;
    const to = Number.isFinite(stopped) ? stopped + 60_000 : Infinity;
    // The phone: its model, with its label where the file has several; without a model, the system's maker and model
    // where that system is the phone (the file describes the PC where a Windows PC recorded).
    let device = phone.model;
    if (!device) {
      const system = await zipText(file, entries, 'trp/systeminformation.xml');
      if (!/Windows/i.test(xmlValue(system, 'Caption') || '')) device = [xmlValue(system, 'Manufacturer'), xmlValue(system, 'Model')].filter(Boolean).join(' ') || null;
    }
    if (phones.length > 1 && phone.label) device = (device || 'Phone') + ' (' + phone.label + ')';
    const offset = parseInt(xmlValue(xmlBlock(content, 'StartTime'), 'UtcOffset'), 10);
    const zone = Number.isFinite(offset) && Math.abs(offset) < 24 * 60
      ? (offset < 0 ? '-' : '+') + String(Math.floor(Math.abs(offset) / 60)).padStart(2, '0') + String(Math.abs(offset) % 60).padStart(2, '0') : null;
    const read = { shannon: trpFrames, values: trpValues }[phone.modem] || trpPackets;
    const { blocks, first, last, meta } = await read(file, entries.get(phone.log), told, from, to, entries, phone);
    if (!blocks.length && phone.modem === 'values') throw new Error('This .trp has no cells of the phone in it: neither the modem’s packets nor values decoded from them.');
    if (!blocks.length) {
      throw new Error(meta.cut && !meta.outside ? 'The modem channel of this .trp could not be unpacked.'
        : 'The modem channel of this .trp has no packets from the modem of the recording’s time.');
    }
    Object.assign(meta, { kind: 'trp', modem: phone.modem, name: file.name, phones: phones.length });
    if (device) meta.device = device;
    if (phone.baseband) meta.baseband = phone.baseband;
    if (zone) meta.zone = zone;
    const places = trpPlaces(await zipText(file, entries, 'trp/positions/wptrack.xml'), Math.max(from, first - 600_000), Math.min(to, last + 600_000));
    if (places.length) meta.places = places;
    const head = new TextEncoder().encode(JSON.stringify(meta));
    const size = new Uint8Array(4);
    new DataView(size.buffer).setUint32(0, head.length, true);
    const plain = new Blob([new TextEncoder().encode('EFIRADG1'), size, head, ...blocks]);
    return { body: await new Response(plain.stream().pipeThrough(new CompressionStream('gzip'))).blob(), device };
  }

  /**
   * A stream file of a .trp ([8 bytes][one zlib stream]) inflated, given to [take](bytes) as it comes: how many of them
   * it took; the rest comes again, before what follows. The stream is often not closed (it ends without its last block),
   * and a file copied while it was written ends mid-stream: what came before is kept. True when it ended so.
   */
  async function trpStream(file, entry, told, take) {
    let read = 0;
    const counted = new TransformStream({ transform(chunk, ctl) { read += chunk.length; told(entry.packed ? read / entry.packed : 0); ctl.enqueue(chunk); } });
    let skip = 8;
    const headless = new TransformStream({
      transform(chunk, ctl) {
        if (skip) {
          const cut = Math.min(skip, chunk.length);
          skip -= cut;
          chunk = chunk.subarray(cut);
          if (!skip && chunk.length && ((chunk[0] & 0x0F) !== 8 || ((chunk[0] << 8) | chunk[1]) % 31)) {
            throw new Error('The phone’s data in this .trp is in a form the site does not read.');
          }
        }
        if (chunk.length) ctl.enqueue(chunk);
      },
    });
    const reader = (await zipStream(file, entry, counted)).pipeThrough(headless).pipeThrough(new DecompressionStream('deflate')).getReader();
    let left = new Uint8Array(0);
    for (;;) {
      let chunk;
      try {
        const { value, done } = await reader.read();
        if (done) return false;
        chunk = value;
      } catch (err) {
        if (err && /form the site/.test(err.message)) throw err;
        return true;
      }
      const buf = left.length ? new Uint8Array(left.length + chunk.length) : chunk;
      if (left.length) { buf.set(left); buf.set(chunk, left.length); }
      left = buf.slice(take(buf));
    }
  }

  /**
   * A .trp channel's records in order ([trpStream]), each given to [take](bytes, where its data is, its length, when it
   * reached the recorder: ms since 1970): [u64 .NET DateTime.ToBinary: low 62 bits ticks of 100 ns since 0001-01-01 UTC]
   * [u16][u64 message type][u16 length][data].
   */
  function trpRecords(file, entry, told, take) {
    return trpStream(file, entry, told, (buf) => {
      const dv = new DataView(buf.buffer, buf.byteOffset, buf.byteLength);
      let p = 0;
      while (p + 20 <= buf.length) {
        const length = dv.getUint16(p + 18, true);
        if (p + 20 + length > buf.length) break;
        const ms = ((dv.getUint32(p + 4, true) & 0x3FFFFFFF) * 4294967296 + dv.getUint32(p, true)) / 10000 - 62135596800000;
        if (length > 3) take(buf, p + 20, length, ms);
        p += 20 + length;
      }
      return p;
    });
  }

  /**
   * What is read of a recorder's decoded values: the phone's cells, their levels, scheduling and rates, as the raw log
   * converter lists them (TrpValues.java; its test holds the two lists together), and a layer-3 message's bytes with what
   * it is. An element outside is not sent: the phone's and the SIM's identities, addresses, calls and web pages are there.
   */
  const TRP_VALUES = {
    'Radio.': 'ServingSystem.Mcc ServingSystem.Mnc ServingSystem.NetworkOperator Lte.ServingSystem.Tac Lte.ServingSystem.RrcState '
      + 'Nr.Downlink.MacThroughputTotal Nr.Uplink.MacThroughputTotal Nr.Rlc.Downlink.ThroughputTotal Nr.Rlc.Uplink.ThroughputTotal '
      + 'Lte.Rlc.Downlink.ThroughputTotal Lte.Rlc.Uplink.ThroughputTotal Common.Mrdc.Pdcp.Downlink.ThroughputTotal Common.Mrdc.Pdcp.Uplink.ThroughputTotal '
      + 'Lte.ServingCellTotal.Mac.Downlink.Throughput Lte.ServingCellTotal.Mac.Uplink.Throughput Lte.ServingCellTotal.Pdsch.Throughput',
    'Radio.Lte.ServingCell.': 'CellType Pci Downlink.Earfcn Uplink.Earfcn Band Downlink.Bandwidth CellIdentity.Complete Rsrp Rsrq Rssi RsSinr RxAntenna.Rsrp '
      + 'RxAntenna.Rsrq RxAntenna.Cinr Downlink.Pathloss TransmissionMode eNodeBAntennaCount UeAntennaCount CqiCodeword0Average Stream.Cqi RankIndication Pmi '
      + 'Rank1.Count Rank2.Count Rank3.Count Rank4.Count Pdsch.Throughput Pdsch.NumberOfResourceBlocks Pdsch.ResourceBlockAllocationCount Pdsch.TtiAllocationCount '
      + 'Pdsch.NumberOfLayers Pdsch.Bler Pdsch.Stream.Mcs Pdsch.Stream.Modulation Pdsch.Stream.Modulation.DistributionCountCurrent Pusch.Throughput '
      + 'Pusch.NumberOfResourceBlocks Pusch.Mcs Pusch.Modulation Pusch.BlockErrorRate Pusch.TxPower Pucch.TxPower',
    'Radio.Nr.ServingCell.': 'CellType CellGroup Pci Downlink.NrArfcn Downlink.BwpCenterNrArfcn Downlink.BwpBandwidth Downlink.BwpId Band Downlink.Bandwidth '
      + 'Downlink.BwpSubCarrierSpacing Uplink.NrArfcn SsRsrp SsRsrq SsSinr Rssi RxAntenna.Rsrp RxAntenna.Sinr RxAntenna.Rssi SsbBeam.Serving.BeamIndex Cri.Cqi '
      + 'Pdsch.RankIndicator Pdsch.NumberOfLayers Pdsch.Throughput Pdsch.AverageResourceBlocksPerAllocatedSlot Pdsch.Bler Pdsch.Codeword.Mcs Pdsch.Codeword.Modulation '
      + 'Pdsch.Codeword.Modulation.DistributionCountCurrent Mac.Downlink.Throughput Pusch.Throughput Pusch.AverageResourceBlocksPerAllocatedSlot Pusch.Mcs '
      + 'Pusch.Modulation Pusch.NumberOfLayers Pusch.TxPower Pucch.TxPower Srs.TxPower Mac.Uplink.Throughput Mac.Uplink.BlerInitial Pusch.Modulation.DistributionCountCurrent',
    'Radio.Lte.Neighbor.': 'Earfcn Pci Rsrp Rsrq Rssi',
    'Radio.Nr.StrongestSsbBeam.': 'Type NrArfcn Pci BeamIndex Rsrp Rsrq Snr',
    'Radio.Intersystem.NrNeighbor.': 'NrArfcn Pci BestBeamIndex SsRsrp SsRsrq SsSinr',
  };
  const TRP_MESSAGE = 'Message.3Gpp.Layer3Message';
  const TRP_MESSAGE_PARTS = ['MessageIdentity', 'Protocol', 'ChannelType', 'DeviceTime', 'Payload'];

  /**
   * A protobuf message's fields in [b] from [at] to [end], each given to [each](its number, its wire type, its value or
   * where its bytes begin, where they or the field end, where the field begins). Values past 2^53 lose their low bits.
   */
  function protoFields(b, at, end, each) {
    const varint = () => {
      let v = 0;
      for (let scale = 1; at < end; scale *= 128) {
        const c = b[at++];
        v += (c & 127) * scale;
        if (c < 128) break;
      }
      return v;
    };
    while (at < end) {
      const begin = at;
      const key = varint();
      const wire = key % 8;
      if (wire === 0) {
        const v = varint();
        each((key - wire) / 8, wire, v, at, begin);
      } else if (wire === 2) {
        const length = varint();
        if (length > end - at) return;
        at += length;
        each((key - wire) / 8, wire, at - length, at, begin);
      } else if (wire === 1 || wire === 5) {
        at += wire === 1 ? 8 : 4;
        if (at > end) return;
        each((key - wire) / 8, wire, at - (wire === 1 ? 8 : 4), at, begin);
      } else return;
    }
  }

  /** The messages of one of cdf/'s files ([trpStream]), each after its length (a varint), given to [take](bytes, from, to). */
  function trpMessages(file, entry, told, take) {
    return trpStream(file, entry, told, (buf) => {
      for (let p = 0; ;) {
        const [length, at] = varintAt(buf, p) || [];
        if (at == null || at + length > buf.length) return p;
        if (length > 0) take(buf, at, at + length);
        p = at + Math.max(0, length);
      }
    });
  }

  /** An element of declarations.cdf: its name (1), first id (2), the enum its type names (5: 6) and an event's parameters (6: 1: 1). */
  function trpElement(b, at, end) {
    const text = (a, z) => new TextDecoder().decode(b.subarray(a, z));
    const out = { name: '', id: -1, enum: null, parts: [] };
    protoFields(b, at, end, (field, wire, a, z) => {
      if (field === 1 && wire === 2) out.name = text(a, z);
      else if (field === 2 && wire === 0) out.id = a;
      else if (field === 5 && wire === 2) protoFields(b, a, z, (f, w, a1, z1) => { if (f === 6 && w === 2) out.enum = text(a1, z1); });
      else if (field === 6 && wire === 2) {
        protoFields(b, a, z, (f, w, a1, z1) => { if (w === 2) protoFields(b, a1, z1, (f2, w2, a2, z2) => { if (w2 === 2) out.parts.push(trpElement(b, a2, z2)); }); });
      }
    });
    return out;
  }

  /**
   * What the recorder decoded of a phone, of a .trp without its modem's packets, for [trpTrace]: trp/providers/spN/cdf/,
   * each file a stream of protobuf messages ([trpMessages]). declarations.cdf: the elements ([trpElement]; an array [n]
   * takes n ids). lookuptables.cdf: the enums, a name (1) and its values. data.cdf: a moment (1: seconds (1), ns (2)) and
   * what changed (3: an id (1) and its value; an event's parameters are in it (15), each (1) an id and a value). Out: the
   * declarations of what is read ([TRP_VALUES]) as one record, their enums as another, then a record a moment, with
   * nothing else in them.
   */
  async function trpValues(file, entry, told, from, to, entries, phone) {
    const beside = (name) => entries.get(phone.log.replace(/data\.cdf$/i, name));
    const wanted = new Set(Object.entries(TRP_VALUES).flatMap(([group, names]) => names.split(' ').map((name) => group + name)));
    const ids = new Set();
    const parts = new Set();
    const enums = new Set();
    let message = -1;
    const declared = [];
    const tables = [];
    const quiet = () => {};
    const take = (list) => (b, at, end) => list.push(...varintBytes(end - at), ...b.subarray(at, end));
    if (beside('declarations.cdf')) {
      await trpMessages(file, beside('declarations.cdf'), quiet, (b, at, end) => {
        const element = trpElement(b, at, end);
        if (element.id < 0) return;
        if (element.name === TRP_MESSAGE) {
          message = element.id;
          for (const part of element.parts) {
            if (!TRP_MESSAGE_PARTS.includes(part.name.slice(part.name.lastIndexOf('.') + 1))) continue;
            parts.add(part.id);
            if (part.enum) enums.add(part.enum);
          }
        } else {
          const count = (element.name.match(/\[\d+\]/g) || []).reduce((n, size) => n * parseInt(size.slice(1), 10), 1);
          if (!wanted.has(element.name.replace(/\[\d+\]/g, '')) || !(count > 0 && count <= 65536)) return;
          for (let k = 0; k < count; k++) ids.add(element.id + k);
          if (element.enum) enums.add(element.enum);
        }
        take(declared)(b, at, end);
      });
    }
    if (beside('lookuptables.cdf')) {
      await trpMessages(file, beside('lookuptables.cdf'), quiet, (b, at, end) => { if (enums.has(trpElement(b, at, end).name)) take(tables)(b, at, end); });
    }
    if (!ids.size || !tables.length) return { blocks: [], meta: {} };
    const out = recordBlocks();
    out.put(Uint8Array.from(declared));
    out.put(Uint8Array.from(tables));
    let kept = new Uint8Array(1 << 16);
    let moments = 0;
    let outside = 0;
    let first = null;
    let last = null;
    const cut = await trpMessages(file, entry, told, (b, at, end) => {
      if (kept.length < end - at + 32) kept = new Uint8Array((end - at) * 2 + 32);
      let used = 0;
      let values = 0;
      let ms = NaN;
      const keep = (bytes) => { kept.set(bytes, used); used += bytes.length; };
      protoFields(b, at, end, (field, wire, a, z, begin) => {
        if (field === 1 && wire === 2) {
          ms = 0;
          protoFields(b, a, z, (f, w, v) => { if (w === 0) ms += f === 1 ? v * 1000 : f === 2 ? v / 1e6 : 0; });
          keep(b.subarray(begin, z));
        }
        if (field !== 3 || wire !== 2) return;
        let id = -1;
        let given = null;
        protoFields(b, a, z, (f, w, v, e) => { if (f === 1 && w === 0 && id < 0) id = v; else if (f === 15 && w === 2) given = [v, e]; });
        if (ids.has(id)) {
          keep(b.subarray(begin, z));
          values++;
        } else if (id === message && given) {
          // The event with the parts read alone.
          const some = [];
          protoFields(b, given[0], given[1], (f, w, v, e, start) => {
            let part = -1;
            if (f === 1 && w === 2) protoFields(b, v, e, (f2, w2, v2) => { if (f2 === 1 && w2 === 0 && part < 0) part = v2; });
            if (parts.has(part)) some.push(b.subarray(start, e));
          });
          const head = [1 << 3, ...varintBytes(id), 15 << 3 | 2, ...varintBytes(some.reduce((sum, part) => sum + part.length, 0))];
          keep([3 << 3 | 2, ...varintBytes(some.reduce((sum, part) => sum + part.length, head.length)), ...head]);
          some.forEach(keep);
          values++;
        }
      });
      if (!(ms >= from && ms <= to)) { outside++; return; }
      if (!values) return;
      out.put(kept.subarray(0, used));
      moments++;
      first = first == null ? ms : Math.min(first, ms);
      last = last == null ? ms : Math.max(last, ms);
    });
    return { blocks: moments ? out.blocks() : [], first, last, meta: { moments, outside, cut } };
  }

  /**
   * A Qualcomm phone's DIAG packets from its channel ([trpRecords]), for [trpTrace]. A record's data: 0, the way (1 sent
   * to the modem, 2 from it, 3 the recorder's own), the packet as it went, no HDLC. Taken: what came from the modem,
   * logs (0x10, also behind the multi-SIM header 0x98, so each keeps its SIM) and events. Time: the modem's own clock,
   * which keeps the logs' order to the millisecond; the records' times come up to a second later, and in bursts. Where
   * the modem's clock is off the recorder's by more than a minute (an unset clock), its logs are moved by that offset; a
   * log that strays more than 10 min from it gets the record's time. In time order; a record [0xED] before a pause over
   * 5 min (efira-qdss does not follow its clock past a jump over 10).
   */
  async function trpPackets(file, entry, told, from, to) {
    const arrived = [];   // when each packet reached the recorder, ms since 1970
    const clocks = [];    // the modem's time in a log's header, ms since 1970; NaN for an event
    const packets = [];
    let outside = 0;
    const cut = await trpRecords(file, entry, told, (buf, at, length, ms) => {
      const first = buf[at + 2];
      if (buf[at] !== 0 || buf[at + 1] !== 2 || (first !== 0x10 && first !== 0x60 && first !== 0x98)) return;
      if (ms < from || ms > to) { outside++; return; }
      const packet = buf.slice(at + 2, at + length);
      const log = diagLogAt(packet);
      let clock = NaN;
      if (log >= 0 && packet.length >= log + 16) {
        const head = new DataView(packet.buffer);
        // 1.25 ms units since 6 Jan 1980 in the upper 48 bits of a u64.
        clock = (head.getUint32(log + 12, true) * 65536 + (head.getUint32(log + 8, true) >>> 16)) * 1.25 + 315964800000;
      }
      arrived.push(ms);
      clocks.push(clock);
      packets.push(packet);
    });
    // How far the modem's clock is from the recorder's: the median over the logs (a second or so behind, the time the
    // packets took to arrive, where the clock is set).
    const offsets = new Float64Array(clocks.length);
    let n = 0;
    for (let i = 0; i < clocks.length; i++) if (Number.isFinite(clocks[i])) offsets[n++] = clocks[i] - arrived[i];
    const median = n ? offsets.subarray(0, n).sort()[n >> 1] : 0;
    const unset = Math.abs(median) > 60_000;
    const times = new Float64Array(packets.length);
    let moved = 0;
    for (let i = 0; i < packets.length; i++) {
      const clock = clocks[i];
      if (Number.isFinite(clock) && Math.abs(clock - arrived[i] - median) < 600_000) times[i] = unset ? clock - median : clock;
      else times[i] = arrived[i] + (unset ? 0 : median);
      if (!Number.isFinite(clock) || times[i] === clock) continue;
      // The log's header gets the time it is given here, its 16 lowest bits kept.
      const log = diagLogAt(packets[i]);
      const head = new DataView(packets[i].buffer);
      const units = Math.round((times[i] - 315964800000) / 1.25);
      if (units < 0) continue;
      head.setUint32(log + 8, (units % 65536) * 65536 + (head.getUint32(log + 8, true) & 0xFFFF), true);
      head.setUint32(log + 12, Math.floor(units / 65536), true);
      moved++;
    }
    const order = packets.map((_, i) => i).sort((a, b) => times[a] - times[b] || a - b);
    const out = recordBlocks();
    let runs = order.length ? 1 : 0;
    let last = null;
    for (const i of order) {
      if (last != null && times[i] - last > 300_000) {
        out.put(new Uint8Array([0xED]));
        runs++;
      }
      last = times[i];
      out.put(packets[i]);
    }
    return { blocks: out.blocks(), first: order.length ? times[order[0]] : null, last, meta: { packets: packets.length, runs, outside, clock: Math.round(median), moved, cut } };
  }

  /**
   * A Samsung modem's DM frames from its channel ([trpRecords]), for [trpTrace]. A record's data: 9 (from the modem; 11
   * sent to it), two bytes, the frame whole (7F … 7E). Frames carry the modem's own clock, which no wall time is known
   * of: before the frames that came a second or more after the last mark goes [0xEE][u64 ms, when the recorder had
   * them], from which the service finds the wall time.
   */
  async function trpFrames(file, entry, told, from, to) {
    const out = recordBlocks();
    const mark = new Uint8Array(9);
    mark[0] = 0xEE;
    let frames = 0;
    let outside = 0;
    let first = null;
    let last = null;
    let marked = -Infinity;
    const cut = await trpRecords(file, entry, told, (buf, at, length, ms) => {
      if (buf[at] !== 9 || buf[at + 3] !== 0x7F || buf[at + length - 1] !== 0x7E) return;
      if (ms < from || ms > to) { outside++; return; }
      if (ms - marked >= 1000) {
        new DataView(mark.buffer).setBigUint64(1, BigInt(Math.floor(ms)), true);
        out.put(mark);
        marked = ms;
      }
      out.put(buf.subarray(at + 3, at + length));
      frames++;
      first ??= ms;
      last = ms;
    });
    return { blocks: frames ? out.blocks() : [], first, last, meta: { frames, outside, cut } };
  }

  /** Records [u32 length][bytes] written one after another into blocks of a megabyte, the parts of a Blob: not one a record. */
  function recordBlocks() {
    const done = [];
    let block = new Uint8Array(1 << 20);
    let used = 0;
    return {
      put(bytes) {
        if (used + 4 + bytes.length > block.length) {
          done.push(block.subarray(0, used));
          block = new Uint8Array(Math.max(4 + bytes.length, 1 << 20));
          used = 0;
        }
        new DataView(block.buffer).setUint32(used, bytes.length, true);
        block.set(bytes, used + 4);
        used += 4 + bytes.length;
      },
      blocks() {
        return used ? [...done, block.subarray(0, used)] : done;
      },
    };
  }

  /** Where the phone was: the drive's track (GPX) from [from] to [to], a fix a second at the most, [ms, lat, lon]. */
  function trpPlaces(track, from, to) {
    const point = /<(?:[\w.-]+:)?trkpt\b([^>]*)>([\s\S]*?)<\/(?:[\w.-]+:)?trkpt>/g;
    const fixes = [];
    for (let m; (m = point.exec(track));) {
      const lat = Number((/\blat\s*=\s*["']([^"']+)/.exec(m[1]) || [])[1]);
      const lon = Number((/\blon\s*=\s*["']([^"']+)/.exec(m[1]) || [])[1]);
      const at = Date.parse(xmlValue(m[2], 'time') || '');
      if (!Number.isFinite(lat) || !Number.isFinite(lon) || Math.abs(lat) > 90 || Math.abs(lon) > 180 || (lat === 0 && lon === 0)) continue;
      if (Number.isFinite(at) && at >= from && at <= to) fixes.push([at, lat, lon]);
    }
    fixes.sort((a, b) => a[0] - b[0]);
    const places = [];
    let last = -Infinity;
    for (const [at, lat, lon] of fixes) {
      if (at - last < 1000) continue;
      last = at;
      places.push([at, Math.round(lat * 1e6) / 1e6, Math.round(lon * 1e6) / 1e6]);
    }
    return places;
  }

  /** A .log's magic: 21 4E 53 47. */
  function fieldMagic(b) {
    return !!b && b.length >= 4 && b[0] === 0x21 && b[1] === 0x4E && b[2] === 0x53 && b[3] === 0x47;
  }

  /**
   * A .log (or gzipped: .log.gz), by its first bytes, as they are or inside gzip: its name does
   * not say it (logs travel as «test.log (1).gz»).
   */
  async function isFieldLog(file) {
    try {
      const head = new Uint8Array(await file.slice(0, 4).arrayBuffer());
      if (fieldMagic(head)) return true;
      if (head[0] !== 0x1F || head[1] !== 0x8B) return false;
      const reader = file.stream().pipeThrough(new DecompressionStream('gzip')).getReader();
      let got = new Uint8Array(0);
      while (got.length < 4) {
        const { value, done } = await reader.read();
        if (done) break;
        const both = new Uint8Array(got.length + value.length);
        both.set(got);
        both.set(value, got.length);
        got = both;
      }
      reader.cancel().catch(() => {});
      return fieldMagic(got);
    } catch (err) {
      return false;
    }
  }

  /**
   * A gzipped file's bytes inflated, given to [take] as they come (it says false to stop): every member (a file can be
   * several gzip members one after another: such a log is written a megabyte at a time), and of a file cut
   * short (copied while it was written) what came before the cut. DecompressionStream reads one member and fails on what
   * follows it, and says not where: the file is fed to it a piece at a time, so where it failed is within the last
   * pieces it took; the next member's head is looked for there, and the member read again up to it (what it gave is not
   * given twice; a failed try only ever gives the member's own first bytes). The file's last megabyte goes in small
   * pieces: where it is cut short, the failure takes along what the last piece gave and was not read yet.
   * [told]: the share of the file read.
   */
  async function gunzipped(file, told, take) {
    const PIECE = 1 << 18;
    const TAIL = 1 << 14;
    let start = 0;
    let shown = 0;
    const tell = (at) => { if (at > shown) { shown = at; told(file.size ? at / file.size : 0); } };
    while (start + 18 <= file.size) {
      const head = new Uint8Array(await file.slice(start, start + 3).arrayBuffer());
      if (head[0] !== 0x1F || head[1] !== 0x8B || head[2] !== 8) return;
      let given = 0;
      const member = start;
      // The member from its head up to [end], its bytes ([given] skipped) to [take]: whether it ended there whole, and
      // how far into the file it was fed (a piece or two ahead of where it is, at the most: nothing more is queued).
      const run = async (end) => {
        let fed = member;
        let made = 0;
        const pieces = new ReadableStream({
          async pull(ctl) {
            if (fed >= end) { ctl.close(); return; }
            const to = Math.min(end, fed + (file.size - fed > 1 << 20 ? PIECE : TAIL));
            const bytes = new Uint8Array(await file.slice(fed, to).arrayBuffer());
            fed = to;
            tell(fed);
            ctl.enqueue(bytes);
          },
        }, { highWaterMark: 0 });
        const reader = pieces.pipeThrough(new DecompressionStream('gzip')).getReader();
        try {
          for (;;) {
            let got;
            try {
              got = await reader.read();
            } catch (err) {
              return { ok: false, fed };
            }
            if (got.done) return { ok: true, fed };
            const value = got.value;
            const skip = Math.min(value.length, Math.max(0, given - made));
            made += value.length;
            if (skip < value.length) {
              given += value.length - skip;
              if ((await take(skip ? value.subarray(skip) : value)) === false) return { stop: true };
            }
          }
        } finally {
          reader.cancel().catch(() => {});
        }
      };
      const whole = await run(file.size);
      if (whole.stop || whole.ok) return;
      // The next member's head within the last pieces fed, nearest first; none: the file is cut short, or damaged.
      const from = Math.max(member + 18, whole.fed - 4 * PIECE);
      const near = new Uint8Array(await file.slice(from, whole.fed).arrayBuffer());
      let next = -1;
      for (let i = 0; i + 10 <= near.length && next < 0; i++) {
        if (near[i] !== 0x1F || near[i + 1] !== 0x8B || near[i + 2] !== 8 || near[i + 3] & 0xE0) continue;
        const tried = await run(from + i);
        if (tried.stop) return;
        if (tried.ok) next = from + i;
      }
      if (next < 0) return;
      start = next;
    }
  }

  /** A file's own bytes given to [take] as they come (it says false to stop); [told]: the share read. */
  async function plainChunks(file, told, take) {
    const reader = file.stream().getReader();
    let read = 0;
    try {
      for (;;) {
        const { value, done } = await reader.read();
        if (done) return;
        read += value.length;
        told(file.size ? read / file.size : 0);
        if ((await take(value)) === false) return;
      }
    } finally {
      reader.cancel().catch(() => {});
    }
  }

  /** A varint of [b] at [i] (little-endian groups of seven bits): [value, where the next byte is]; null when cut short. */
  function varintAt(b, i) {
    let value = 0;
    for (let shift = 0; shift < 70; shift += 7) {
      if (i >= b.length) return null;
      const x = b[i++];
      value += (x & 0x7F) * 2 ** shift;
      if (!(x & 0x80)) return [value, i];
    }
    return [-1, i];
  }

  /** [value] as a varint. */
  function varintBytes(value) {
    const out = [];
    do {
      const low = value % 128;
      value = Math.floor(value / 128);
      out.push(value ? low | 0x80 : low);
    } while (value);
    return out;
  }

  /**
   * What the page sends of a .log: the log again with only what the desktop viewers' converter reads of
   * it (efira.raw.FieldLog there; the service runs it) — the magic; a head naming the modem and the phone (maker, model,
   * Android's SDK level, the modem's firmware) and when it began; the start records; the modem's own records (DIAG logs,
   * DM frames or the MediaTek logger's stream); standalone SIP messages (0x16, SMS left out); sanitized Android records
   * for cell identity fallback (0x42 ScheduleCellInfo radio fields, binary 0x00/0x05) and SIM slots and operator names
   * (subscriptionsChanged, serviceState). Phone and SIM identities, call states, SMS and the app's own records stay here;
   * places go in the meta, a fix a second at the most, as a .trp's do: Android's own, else the GPS receiver's sentences
   * (RMC, GGA).
   * The log: 21 4E 53 47, [varint n][n bytes of XML], then records [u8 module][varint SIM][varint µs since the start]
   * [u8 type][varint flag][varint length][data]; type 00 the start (u64 µs since 1970), 03 a masked DIAG log (logs of
   * 2020 to 2023), 10 a DIAG log, 16 a SIP message,
   * 18 a DM frame, 19 the MediaTek logger's stream, 30 a GPS sentence, 35 Android's ([kind][JSON], kind 40…44; binary
   * 00/05/20 in logs of 2021).
   * The modem's records are those of its module (the head's index, 1). Of module FF (the other processors) only the DIAG
   * logs of NR (0xB800–0xBFFF) are sent: a Snapdragon 855's 5G modem, an X50, is there.
   * Out: { body: gzip("EFIRADG1" [u32 meta length][meta JSON]) + gzip(the log), modem }; or an Error to show.
   */
  async function fieldLogTrace(file, told) {
    const first = new Uint8Array(await file.slice(0, 2).arrayBuffer());

    const pack = new CompressionStream('gzip');
    const writer = pack.writable.getWriter();
    const packed = new Response(pack.readable).blob();
    // Dropped when reading fails: not an error of its own.
    packed.catch(() => {});
    const block = new Uint8Array(1 << 20);
    let used = 0;
    let kept = 0;
    const put = async (bytes) => {
      if (used + bytes.length > block.length && used) {
        await writer.write(block.slice(0, used));
        used = 0;
      }
      if (bytes.length > block.length) await writer.write(bytes.slice());
      else { block.set(bytes, used); used += bytes.length; }
      kept += bytes.length;
      if (kept > 500 * 1048576) throw new Error('The modem’s records of this log come to more than 500 MB, more than the site reads: Efira Viewer for Mac or Windows opens it.');
    };

    const VENDORS = { ModuleQualcomm: ['qualcomm', 0x10], ModuleExynos: ['shannon', 0x18], ModuleMediatek: ['mediatek', 0x19] };
    let modem = null;
    let modemType = -1;
    let modemModule = 1;
    let headStart = -1;
    let start = -1;
    let left = new Uint8Array(0);
    let head = false;
    let cut = false;
    let records = 0;
    let modemRecords = 0;
    let slots = null;
    const subToSlot = {};
    const simCarriers = {};
    const lastOperator = {};
    const lastCells = {};
    const lastBinary = {};
    const CELL_FIELDS = ['type', 'mcc', 'mnc', 'tac', 'lac', 'eci', 'nci', 'ci', 'pci', 'psc', 'bsic', 'earfcn', 'arfcn', 'uarfcn', 'bandWidth', 'registered'];
    const places = [];
    const binary = [];
    const rmc = [];
    const gga = [];
    const text = new TextDecoder();
    const encoder = new TextEncoder();
    const cleanName = (raw) => {
      if (typeof raw !== 'string') return '';
      const t = raw.trim();
      return (!t || t.toLowerCase() === 'null') ? '' : t;
    };
    const sameBytes = (a, b) => {
      if (!b || a.length !== b.length) return false;
      for (let i = 0; i < a.length; i++) if (a[i] !== b[i]) return false;
      return true;
    };
    const forwardSip = (b, q, end) => {
      const len = end - q;
      if (len < 16) return false;
      const dv = new DataView(b.buffer, b.byteOffset + q, len);
      if (dv.getUint16(0, true) !== 1) return false;
      const isResp = b[q + 2];
      const dir = b[q + 3];
      if ((isResp !== 0 && isResp !== 1) || (dir !== 0 && dir !== 1)) return false;
      let o = 7;
      const skip = () => {
        if (o < 0 || o >= len) { o = -1; return false; }
        o += 1 + b[q + o];
        if (o > len) { o = -1; return false; }
        return true;
      };
      if (!skip()) return false;
      o += 2;
      if (!skip()) return false;
      o += 2;
      if (!skip() || o + 4 > len) return false;
      o += 4;
      if (isResp) {
        if (o + 4 > len) return false;
        o += 4;
        if (!skip()) return false;
      }
      if (o + 4 > len) return false;
      const tlen = dv.getUint32(o, true);
      o += 4;
      if (tlen <= 0 || tlen > 0xFFFF || o + tlen > len) return false;
      const head = text.decode(b.subarray(q + o, q + o + Math.min(tlen, 16)));
      if (head.startsWith('MESSAGE ')) return false;
      return true;
    };
    const fix = (to, at, lat, lon) => {
      if (!Number.isFinite(at) || !Number.isFinite(lat) || !Number.isFinite(lon) || Math.abs(lat) > 90 || Math.abs(lon) > 180 || (lat === 0 && lon === 0)) return;
      to.push([at, lat, lon]);
    };
    // Android's record: a place, the SIMs' slots and names, or sanitized telephony fallback (returned as 0x35 records to send).
    const android = (b, at, end, us, rawUs, rawSim) => {
      const kind = b[at];
      if (kind < 0x40 || kind > 0x44) {
        if (kind === 0x20 && end - at >= 49) {
          const dv = new DataView(b.buffer, b.byteOffset + at, end - at);
          fix(binary, Number(dv.getBigUint64(41, true) / 1000n), dv.getFloat64(5, true), dv.getFloat64(13, true));
        } else if (kind === 0x05 && end - at >= 21 && b[at + 1] === 1) {
          const plmnLen = b[at + 20];
          if ((plmnLen === 5 || plmnLen === 6) && end - at >= 21 + plmnLen) {
            const slice = b.subarray(at, at + 21 + plmnLen);
            if (!sameBytes(slice, lastBinary[0x05])) {
              lastBinary[0x05] = slice.slice();
              return [slice];
            }
          }
        } else if (kind === 0x00 && end - at >= 10 && b[at + 1] === 1) {
          const slice = b.subarray(at, end);
          if (!sameBytes(slice, lastBinary[0x00])) {
            lastBinary[0x00] = slice.slice();
            return [slice];
          }
        }
        return null;
      }
      const json = text.decode(b.subarray(at + 1, end));
      const place = json.includes('"latitude"');
      const sims = json.includes('"defaultDataSubscriptionId"') || json.includes('"subscriptions"');
      const telephony = kind === 0x42 && (json.includes('"cells"') || json.includes('"operator-long"') || json.includes('"operator-short"'));
      if (!place && !sims && !telephony) return null;
      let said;
      try { said = JSON.parse(json); } catch (err) { return null; }
      if (!said || typeof said !== 'object') return null;
      if (sims && Array.isArray(said.subscriptions)) {
        for (const s of said.subscriptions) {
          if (!s || typeof s !== 'object') continue;
          const slot = s.simSlotIndex;
          if (slot !== 0 && slot !== 1) continue;
          if ('subscriptionId' in s && s.subscriptionId !== null) subToSlot[String(s.subscriptionId)] = slot;
          const name = cleanName(s.carrierName) || cleanName(s.displayName);
          if (name) simCarriers[slot] = name;
        }
        if (!slots && 'defaultDataSubscriptionId' in said) {
          const data = String(said.defaultDataSubscriptionId);
          const sub = said.subscriptions.find((s) => s && 'subscriptionId' in s && String(s.subscriptionId) === data);
          if (sub && (sub.simSlotIndex === 0 || sub.simSlotIndex === 1)) slots = { sub: said.defaultDataSubscriptionId, slot: sub.simSlotIndex };
        }
      }
      let out = null;
      if (telephony) {
        const ev = said.event || '';
        if (ev === 'serviceState' || 'operator-long' in said || 'operator-short' in said) {
          const name = cleanName(said['operator-long']) || cleanName(said['operator-short']);
          let slot = (said.slotId === 0 || said.slotId === 1) ? said.slotId : -1;
          if (slot < 0 && 'subId' in said && said.subId !== null && String(said.subId) in subToSlot) slot = subToSlot[String(said.subId)];
          if (slot < 0 && said.default && slots) slot = slots.slot;
          if (name && (slot === 0 || slot === 1) && lastOperator[slot] !== name) {
            lastOperator[slot] = name;
            const body = encoder.encode(JSON.stringify({ event: 'serviceState', slotId: slot, 'operator-long': name }));
            const rec = new Uint8Array(1 + body.length);
            rec[0] = 0x42;
            rec.set(body, 1);
            out = out || [];
            out.push(rec);
          }
        }
        if ((ev === 'ScheduleCellInfo' || Array.isArray(said.cells)) && Array.isArray(said.cells)) {
          const keptCells = [];
          for (const c of said.cells) {
            if (!c || typeof c !== 'object') continue;
            if (!('mcc' in c || 'tac' in c || 'lac' in c || 'eci' in c || 'nci' in c || 'ci' in c || 'bandWidth' in c)) continue;
            const clean = {};
            for (const f of CELL_FIELDS) if (f in c && c[f] !== null && c[f] !== undefined) clean[f] = c[f];
            if ('type' in clean) keptCells.push(clean);
          }
          if (keptCells.length) {
            const slotKey = (said.slotId === 0 || said.slotId === 1) ? said.slotId : rawSim;
            const serialized = JSON.stringify({ event: 'ScheduleCellInfo', cells: keptCells });
            if (lastCells[slotKey] !== serialized) {
              lastCells[slotKey] = serialized;
              const body = encoder.encode(serialized);
              const rec = new Uint8Array(1 + body.length);
              rec[0] = 0x42;
              rec.set(body, 1);
              out = out || [];
              out.push(rec);
            }
          }
        }
      }
      if (place && said.event === 'change' && 'latitude' in said && 'longitude' in said) {
        let time = Number(said.time);
        if (!(time && Number.isFinite(time))) time = us / 1e6;
        const seconds = time > 1e11 ? time / 1000 : time;
        fix(places, Math.floor(Math.round(seconds * 1e6) / 1000), Number(said.latitude), Number(said.longitude));
      }
      return out;
    };
    // A GPS sentence: RMC with a valid fix (its own UTC date and time), GGA with a fix (its time of day, on the record's
    // day); its checksum, where it has one, must hold.
    const degrees = (value, side) => {
      if (!value) return NaN;
      const v = Number(value);
      const whole = Math.floor(v / 100);
      const d = whole + (v - whole * 100) / 60;
      return side === 'S' || side === 'W' ? -d : d;
    };
    const ofDay = (t) => Number(t.slice(0, 2)) * 3600000 + Number(t.slice(2, 4)) * 60000 + Math.round(Number(t.slice(4)) * 1000);
    const nmea = (b, at, end, us) => {
      const line = text.decode(b.subarray(at, end)).trim();
      if (line.length < 6 || line[0] !== '$') return;
      const star = line.indexOf('*');
      const body = line.slice(1, star > 0 ? star : line.length);
      if (star > 0) {
        let sum = 0;
        for (let i = 0; i < body.length; i++) sum ^= body.charCodeAt(i);
        if (parseInt(line.slice(star + 1, star + 3), 16) !== sum) return;
      }
      const f = body.split(',');
      const kind = f[0].length === 5 ? f[0].slice(2) : '';
      if (kind === 'RMC' && f.length >= 10 && f[2] === 'A' && f[9].length === 6 && f[1].length >= 6) {
        const year = Number(f[9].slice(4, 6));
        const day = Date.UTC(year < 80 ? 2000 + year : 1900 + year, Number(f[9].slice(2, 4)) - 1, Number(f[9].slice(0, 2)));
        fix(rmc, day + ofDay(f[1]), degrees(f[3], f[4]), degrees(f[5], f[6]));
      } else if (kind === 'GGA' && f.length >= 7 && f[6] && f[6] !== '0' && f[1].length >= 6) {
        const now = Math.floor(us / 1000);
        let ms = Math.floor(now / 86400000) * 86400000 + ofDay(f[1]);
        if (ms - now > 43200000) ms -= 86400000;
        else if (now - ms > 43200000) ms += 86400000;
        fix(gga, ms, degrees(f[2], f[3]), degrees(f[4], f[5]));
      }
    };

    // A piece of the log, after the bytes [left] of the last: its records; false when the rest is not read (damaged).
    const eat = async (chunk) => {
      const buf = left.length ? new Uint8Array(left.length + chunk.length) : chunk;
      if (left.length) { buf.set(left); buf.set(chunk, left.length); }
      let p = 0;
      if (!head) {
        if (buf.length < 4) { left = buf; return true; }
        if (!fieldMagic(buf)) throw new Error('This is not a field-test log.');
        const n = varintAt(buf, 4);
        if (!n) { left = buf; return true; }
        if (n[0] < 0 || n[0] > 64 * 1048576) throw new Error('The head of this log is damaged.');
        if (n[1] + n[0] > buf.length) { left = buf; return true; }
        const xml = text.decode(buf.subarray(n[1], n[1] + n[0]));
        const module = (/<type>\s*(Module\w+)\s*<\/type>/.exec(xml) || [])[1];
        if (!module) throw new Error('This log names no modem.');
        if (!VENDORS[module]) {
          const name = module.replace(/^Module/, '');
          throw new Error('This log is of a ' + (/^hisilicon$/i.test(name) ? 'HiSilicon' : name) + ' modem: its records are not read.');
        }
        [modem, modemType] = VENDORS[module];
        for (const block of xml.matchAll(/<module>([\s\S]*?)<\/module>/g)) {
          if (!/<type>\s*Module\w+\s*<\/type>/.test(block[1])) continue;
          const index = /<index>\s*(\d{1,3})\s*<\/index>/.exec(block[1]);
          if (index) modemModule = Number(index[1]);
          break;
        }
        const host = xmlBlock(xml, 'host');
        const startText = (/<(?:root|config)\b[^>]*\sstart="([^"]+)"/.exec(xml) || [])[1];
        const began = Date.parse(startText || '');
        if (Number.isFinite(began)) headStart = began * 1000;
        const esc = (t) => t.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;');
        let mine = '<root' + (startText ? ' start="' + esc(startText) + '"' : '') + '><test><modules><module><index>' + modemModule + '</index><type>' + module + '</type></module></modules></test><host>';
        for (const tag of ['manufacturer', 'model', 'sdk_int', 'radio']) {
          let value = xmlValue(host, tag);
          if (value && tag === 'radio') value = value.split(',')[0].trim();
          if (value) mine += '<' + tag + '>' + esc(value.slice(0, 128)) + '</' + tag + '>';
        }
        mine += '</host></root>';
        const bytes = new TextEncoder().encode(mine);
        await put(new Uint8Array([0x21, 0x4E, 0x53, 0x47, ...varintBytes(bytes.length)]));
        await put(bytes);
        head = true;
        p = n[1] + n[0];
      }
      while (p < buf.length) {
        const at = p;
        let q = p + 1;
        const sim = varintAt(buf, q); if (!sim) break; q = sim[1];
        const us = varintAt(buf, q); if (!us) break; q = us[1];
        if (q >= buf.length) break;
        const type = buf[q++];
        const flag = varintAt(buf, q); if (!flag) break; q = flag[1];
        const length = varintAt(buf, q); if (!length) break; q = length[1];
        if (sim[0] < 0 || us[0] < 0 || flag[0] < 0 || length[0] < 0 || length[0] > 64 * 1048576) { cut = true; p = buf.length; break; }
        if (q + length[0] > buf.length) break;
        const end = q + length[0];
        if (type === 0x00 && length[0] === 8) start = Number(new DataView(buf.buffer, buf.byteOffset + q, 8).getBigUint64(0, true));
        const when = (start >= 0 ? start : Math.max(0, headStart)) + us[0];
        // 03: a DIAG log behind a mask (efira.raw.FieldLog takes it off).
        const modems = (type === modemType || (type === 0x03 && modemType === 0x10)) && buf[at] === modemModule;
        const second = type === 0x10 && modemType === 0x10 && buf[at] === 0xFF && modemModule !== 0xFF && length[0] >= 12
            && (buf[q + 2] | buf[q + 3] << 8) >>> 11 === 0xB800 >>> 11;
        if (type === 0x00 || modems || second) {
          await put(buf.subarray(at, end));
          if (modems) modemRecords++;
        } else if (type === 0x16 && buf[at] !== 0xFF && length[0] >= 16) {
          if (forwardSip(buf, q, end)) await put(buf.subarray(at, end));
        } else if (type === 0x35 && length[0] >= 1) {
          const extra = android(buf, q, end, when, us[0], sim[0]);
          if (extra) {
            const simBytes = varintBytes(sim[0]);
            const usBytes = varintBytes(us[0]);
            for (const rec of extra) {
              await put(new Uint8Array([0, ...simBytes, ...usBytes, 0x35, 0, ...varintBytes(rec.length), ...rec]));
            }
          }
        } else if (type === 0x30 && length[0] >= 6) {
          nmea(buf, q, end, when);
        }
        records++;
        p = end;
      }
      if (cut) return false;
      left = buf.slice(p);
      return true;
    };
    try {
      await (first[0] === 0x1F && first[1] === 0x8B ? gunzipped : plainChunks)(file, told, eat);
    } catch (err) {
      writer.abort(err).catch(() => {});
      throw err;
    }
    if (!head) throw new Error('This log ends before its head: it is not whole.');
    if (!modemRecords) throw new Error('This log has no records of its modem.');
    if (slots || Object.keys(simCarriers).length) {
      const subs = [];
      if (slots) {
        const entry = { subscriptionId: slots.sub, simSlotIndex: slots.slot };
        if (simCarriers[slots.slot]) entry.carrierName = simCarriers[slots.slot];
        subs.push(entry);
      }
      for (const slotKey of Object.keys(simCarriers)) {
        const slotNum = Number(slotKey);
        if (slots && slotNum === slots.slot) continue;
        subs.push({ simSlotIndex: slotNum, carrierName: simCarriers[slotNum] });
      }
      const metaSubs = slots ? { defaultDataSubscriptionId: slots.sub, subscriptions: subs } : { subscriptions: subs };
      const json = encoder.encode(JSON.stringify(metaSubs));
      await put(new Uint8Array([0, 0, 0, 0x35, 0, ...varintBytes(json.length + 1), 0x40, ...json]));
    }
    if (used) await writer.write(block.slice(0, used));
    await writer.close();
    const log = await packed;

    const found = places.length ? places : binary.length ? binary : rmc.length ? rmc : gga;
    found.sort((a, b) => a[0] - b[0]);
    const thinned = [];
    let last = -Infinity;
    for (const [at, lat, lon] of found) {
      if (at - last < 1000) continue;
      last = at;
      thinned.push([at, Math.round(lat * 1e6) / 1e6, Math.round(lon * 1e6) / 1e6]);
    }
    const began = start >= 0 ? start / 1000 : headStart >= 0 ? headStart / 1000 : Date.now();
    const offset = -new Date(began).getTimezoneOffset();
    const zone = (offset < 0 ? '-' : '+') + String(Math.floor(Math.abs(offset) / 60)).padStart(2, '0') + String(Math.abs(offset) % 60).padStart(2, '0');
    const meta = { kind: 'log', modem, name: file.name, records, modemRecords, kept, cut, zone };
    if (thinned.length) meta.places = thinned;
    const said = new TextEncoder().encode(JSON.stringify(meta));
    const size = new Uint8Array(4);
    new DataView(size.buffer).setUint32(0, said.length, true);
    const front = await new Response(new Blob([new TextEncoder().encode('EFIRADG1'), size, said]).stream().pipeThrough(new CompressionStream('gzip'))).blob();
    return { body: new Blob([front, log]), modem };
  }

  /**
   * A GPX track's fixes, [ms since 1970, lat, lon] in the order of the file: its track points with their times, as any
   * tracker app writes them. Route and way points are plans, not where the phone was: left out. An Error to show where
   * the file is no GPX, or has no point with a time.
   */
  async function readTrack(file) {
    const doc = new DOMParser().parseFromString(await file.text(), 'application/xml');
    if (doc.getElementsByTagName('parsererror').length || !doc.documentElement || doc.documentElement.localName !== 'gpx') {
      throw new Error(file.name + ' is not a GPX track.');
    }
    const fixes = [];
    let untimed = 0;
    for (const point of doc.getElementsByTagNameNS('*', 'trkpt')) {
      const lat = Number(point.getAttribute('lat'));
      const lon = Number(point.getAttribute('lon'));
      if (!Number.isFinite(lat) || !Number.isFinite(lon) || Math.abs(lat) > 90 || Math.abs(lon) > 180 || (lat === 0 && lon === 0)) continue;
      const time = [...point.children].find((c) => c.localName === 'time');
      const at = time ? Date.parse(time.textContent.trim()) : NaN;
      if (Number.isFinite(at) && at > 0) fixes.push([at, lat, lon]);
      else untimed++;
    }
    if (!fixes.length) {
      throw new Error(file.name + (untimed ? ' has no times on its points: the log needs them to know where each moment was.' : ' has no track points.'));
    }
    return fixes;
  }

  /** A moment as the page says it in a message: «8 Dec, 17:22». */
  function shortTime(ms) {
    return new Date(ms).toLocaleString('en-GB', { day: 'numeric', month: 'short', hour: '2-digit', minute: '2-digit' });
  }

  /**
   * What the page sends of an iPhone's sysdiagnose: the modem's DIAG trace alone (Iphone.java on the service makes it a
   * log). An iPhone with a Qualcomm modem and Apple's «Baseband» logging profile keeps the modem's own trace in the
   * archive — logs/Baseband/log-bb-…-qdss/0x….bin, files of 1 MB of CoreSight frames. The archive is read here as it
   * streams by (gzip, then tar); of each trace file the frames of trace ID 50 are taken, their 16-byte units put
   * together into DIAG packets (the X105's .qdss read the same way), and only the
   * plain logs (0x10) and events (0x60) are kept, with the SIM header in front where there is one. The enciphered logs,
   * the modem's text traces and everything else in the archive — the phone's own logs, its people and places — never
   * leave the browser. Beside them, from the archive: the model (remotectl_dumpstate.txt), iOS (SystemVersion.plist),
   * the modem's radio type and firmware (trace.info), the UTC offset of the archive's name.
   * Out: what one archive holds — its trace's packets in order and where they begin (ms since 1970), its QMI packets
   * with their times, the meta —, or an Error to show. [iphoneTrace] puts one or several of them into what is sent.
   */
  async function readSysdiagnose(file, told) {
    const traces = new Map();   // trace file → its kept packets
    const qmi = [];             // the system log's QMI packets: [boot, continuous time, SIM, packet]
    const sipLines = [];        // the SIP dump's lines of iOS's IMS: [boot, continuous time, SIM, line]
    const syncs = [];           // the system log's timesync files
    const meta = { name: file.name };
    const zone = /_\d{4}\.\d{2}\.\d{2}_\d{2}-\d{2}-\d{2}([+-]\d{4})_/.exec(file.name);
    if (zone) meta.zone = zone[1];
    let otherModem = false;
    let read = 0;
    const counted = new TransformStream({ transform(chunk, ctl) { read += chunk.length; ctl.enqueue(chunk); } });
    const reader = file.stream().pipeThrough(counted).pipeThrough(new DecompressionStream('gzip')).getReader();
    // The bytes not used yet, as they came.
    const queue = [];
    let queued = 0;
    async function more() {
      const { value, done } = await reader.read();
      if (done) return false;
      queue.push(value);
      queued += value.length;
      told(read / file.size);
      return true;
    }
    async function take(n) {
      while (queued < n) if (!(await more())) return null;
      const out = new Uint8Array(n);
      let at = 0;
      while (at < n) {
        const head = queue[0];
        const part = Math.min(head.length, n - at);
        out.set(head.subarray(0, part), at);
        at += part;
        if (part === head.length) queue.shift(); else queue[0] = head.subarray(part);
      }
      queued -= n;
      return out;
    }
    async function skip(n) {
      while (n > 0) {
        if (!queued && !(await more())) return false;
        const head = queue[0];
        const part = Math.min(head.length, n);
        if (part === head.length) queue.shift(); else queue[0] = head.subarray(part);
        queued -= part;
        n -= part;
      }
      return true;
    }
    const text = (b, from, length) => {
      let end = from;
      while (end < from + length && b[end]) end++;
      return new TextDecoder().decode(b.subarray(from, end));
    };
    const octal = (b, from, length) => parseInt(text(b, from, length).trim() || '0', 8);
    let paxPath = null;
    let longName = null;
    for (;;) {
      const head = await take(512);
      if (!head || head.every((v) => v === 0)) break;
      if (text(head, 257, 5) !== 'ustar') throw new Error('This is not a sysdiagnose archive.');
      const size = octal(head, 124, 12);
      const type = String.fromCharCode(head[156] || 48);
      const padded = Math.ceil(size / 512) * 512;
      if (type === 'x' || type === 'L') {
        const data = await take(padded);
        if (!data) break;
        const body = new TextDecoder().decode(data.subarray(0, size));
        if (type === 'L') longName = body.replace(/\0+$/, '');
        else for (const record of body.split('\n')) {
          const at = record.indexOf(' path=');
          if (at > 0) paxPath = record.slice(at + 6);
        }
        continue;
      }
      const prefix = text(head, 345, 155);
      const path = paxPath || longName || (prefix ? prefix + '/' : '') + text(head, 0, 100);
      paxPath = null;
      longName = null;
      const base = path.slice(path.lastIndexOf('/') + 1);
      const trace = /\/logs\/Baseband\/(log-bb-[^/]+)\/(0x[0-9A-Fa-f]+\.bin)$/.exec(path);
      const journal = /\/system_logs\.logarchive\/(Persist|Special|HighVolume)\/[0-9a-fA-F]+\.tracev3$/.test(path);
      const sync = /\/system_logs\.logarchive\/timesync\/[0-9a-fA-F]+\.timesync$/.test(path);
      const wanted = type === '0' && !base.startsWith('._') && (trace || journal || sync || /\/logs\/Baseband\/log-bb-[^/]+\/trace\.info$/.test(path) ||
        /\/logs\/SystemVersion\/SystemVersion\.plist$/.test(path) || /\/remotectl_dumpstate\.txt$/.test(path));
      if (!wanted) {
        if (!(await skip(padded))) break;
        continue;
      }
      const data = await take(padded);
      if (!data) break;
      const bytes = data.subarray(0, size);
      if (trace) {
        if (!trace[1].endsWith('-qdss')) { otherModem = true; continue; }
        traces.set(trace[1] + '/' + trace[2], qdssPackets(bytes));
      } else if (journal) {
        try { tracevQmi(bytes, qmi, sipLines); } catch (err) { /* a file the reader does not follow: the others still count */ }
      } else if (sync) {
        syncs.push(bytes.slice());
      } else if (base === 'trace.info') {
        try {
          const info = JSON.parse(new TextDecoder().decode(bytes))['ABM Common Information'] || {};
          meta.radio = info['Radio Type'];
          meta.baseband = info['Baseband Version'];
        } catch (err) { /* the trace is read without it */ }
      } else if (base === 'SystemVersion.plist') {
        const plist = new TextDecoder().decode(bytes);
        const value = (key) => { const m = new RegExp('<key>' + key + '</key>\\s*<string>([^<]{1,32})</string>').exec(plist); return m && m[1]; };
        meta.ios = value('ProductVersion');
        meta.build = value('ProductBuildVersion');
      } else {
        const model = /Product Type:\s*(iPhone\d{1,2},\d{1,2})/.exec(new TextDecoder().decode(bytes));
        if (model) meta.product = model[1];
      }
    }
    reader.cancel().catch(() => {});
    const trace = [];
    for (const key of [...traces.keys()].sort()) for (const packet of traces.get(key)) trace.push(packet);
    // Where the trace begins: its first log stamped by a clock that was set (a modem not set yet stamps from 1980).
    let start = null;
    for (const packet of trace) {
      const q = packet.length >= 8 && packet[0] === 0x98 ? packet.subarray(8) : packet;
      if (q.length < 16 || q[0] !== 0x10) continue;
      const ts = new DataView(q.buffer, q.byteOffset, q.byteLength).getBigUint64(8, true);
      const ms = 315964800000 + Number(ts >> 16n) * 1.25;
      if (ms > 1262304000000) { start = ms; break; }
    }
    const boots = timesync(syncs);
    const sip = sipMessages(sipLines, boots);
    const messages = [];
    for (const [boot, ct, sim, bytes] of qmi) {
      const ms = wallMs(boots, boot, ct);
      if (ms != null) messages.push([ms, sim, bytes]);
    }
    return { trace, start, qmi: messages, sip, meta, otherModem };
  }

  /**
   * One or several sysdiagnoses as what is sent ([readSysdiagnose] reads each): their traces one after another in time,
   * each closed by a record [0xED] (efira-qdss starts its clock again: archives are minutes or hours apart), then the
   * QMI packets of all their system logs, each once — the archives' hours overlap, and the same packet (its SIM, time
   * and bytes) is in both — as records [0xEF][u8 SIM][u64 ms since 1970][the QMUX packet], in time order.
   * With [tracks] (GPX files), the meta's "places": their fixes over the log's time and ten minutes either side, one a
   * second at the most — the rest of a day's track stays here.
   * Out: "EFIRADG1" [u32 meta length][meta JSON], then [u32 length][packet]…, gzipped; or an Error to show.
   */
  async function iphoneTrace(files, told, tracks = []) {
    // The tracks first: one that is not a track says so before the archives' half a minute of reading.
    let fixes = [];
    for (const track of tracks) fixes = fixes.concat(await readTrack(track));
    const archives = [];
    for (let i = 0; i < files.length; i++) {
      try {
        archives.push(await readSysdiagnose(files[i], (part) => told((i + part) / files.length, i)));
      } catch (err) {
        throw new Error(files.length > 1 ? files[i].name + ': ' + (err && err.message ? err.message : 'it could not be read.') : err.message);
      }
    }
    const parts = [];
    let packets = 0;
    const put = (packet) => {
      const length = new Uint8Array(4);
      new DataView(length.buffer).setUint32(0, packet.length, true);
      parts.push(length, packet);
      packets++;
    };
    const traced = archives.filter((a) => a.trace.length).sort((a, b) => (a.start || 0) - (b.start || 0));
    for (const archive of traced) {
      for (const packet of archive.trace) put(packet);
      put(new Uint8Array([0xED]));
    }
    // A packet's fingerprint: FNV-1a of its bytes, with its SIM and time.
    const seen = new Set();
    const messages = [];
    for (const archive of archives) {
      for (const [ms, sim, bytes] of archive.qmi) {
        let h = 0x811c9dc5;
        for (let k = 0; k < bytes.length; k++) h = Math.imul(h ^ bytes[k], 16777619);
        const key = sim + ':' + ms + ':' + bytes.length + ':' + (h >>> 0);
        if (seen.has(key)) continue;
        seen.add(key);
        messages.push([ms, sim, bytes]);
      }
    }
    messages.sort((a, b) => a[0] - b[0]);
    for (const [ms, sim, bytes] of messages) {
      const record = new Uint8Array(10 + bytes.length);
      record[0] = 0xEF;
      record[1] = sim;
      new DataView(record.buffer).setBigUint64(2, BigInt(ms), true);
      record.set(bytes, 10);
      put(record);
    }
    // iOS's own SIP (calls, registration; SMS stays here), each once across archives: [0xEC][u8 SIM][u64 ms][u8 from the
    // phone][the message as text].
    const said = new Set();
    const sip = [];
    for (const archive of archives) {
      for (const [ms, sim, up, text] of archive.sip || []) {
        const key = sim + ':' + ms + ':' + up + ':' + text.length + ':' + text.slice(0, 80);
        if (said.has(key)) continue;
        said.add(key);
        sip.push([ms, sim, up, text]);
      }
    }
    sip.sort((a, b) => a[0] - b[0]);
    for (const [ms, sim, up, text] of sip) {
      const bytes = new TextEncoder().encode(text);
      const record = new Uint8Array(11 + bytes.length);
      record[0] = 0xEC;
      record[1] = sim;
      new DataView(record.buffer).setBigUint64(2, BigInt(ms), true);
      record[10] = up;
      record.set(bytes, 11);
      put(record);
    }
    if (!traced.length && !messages.length) {
      throw new Error(archives.some((a) => a.otherModem)
        ? 'This iPhone’s modem writes a trace the site cannot read yet: only iPhones with a Qualcomm modem are read.'
        : (files.length > 1 ? 'These sysdiagnoses have' : 'This sysdiagnose has') + ' no modem trace and no modem messages. Install Apple’s Baseband logging profile on the iPhone, then take the sysdiagnose again.');
    }
    // Where the phone was: the fixes over the log's time (the system log's messages, a trace's minute from its start).
    let places = [];
    if (fixes.length) {
      const times = traced.filter((a) => a.start).flatMap((a) => [a.start, a.start + 60_000]);
      if (messages.length) times.push(messages[0][0], messages[messages.length - 1][0]);
      const from = Math.min(...times) - 600_000;
      const to = Math.max(...times) + 600_000;
      fixes.sort((a, b) => a[0] - b[0]);
      let last = -Infinity;
      for (const [at, lat, lon] of fixes) {
        if (at < from || at > to || at - last < 1000) continue;
        last = at;
        places.push([at, Math.round(lat * 1e6) / 1e6, Math.round(lon * 1e6) / 1e6]);
      }
      if (!places.length) {
        throw new Error('The track goes from ' + shortTime(fixes[0][0]) + ' to ' + shortTime(fixes[fixes.length - 1][0]) + ', the log from '
          + shortTime(from + 600_000) + ' to ' + shortTime(to - 600_000) + ': none of its points is of the log’s time. Drop the track of that day.');
      }
    }
    // The phone as the newest archive tells it; the time zone of the first.
    const meta = Object.assign({}, ...archives.map((a) => a.meta));
    meta.zone = archives.map((a) => a.meta.zone).find(Boolean);
    meta.name = files.map((f) => f.name).join(', ');
    meta.archives = files.length;
    meta.traces = traced.length;
    meta.qmi = messages.length;
    meta.sip = sip.length;
    if (places.length) {
      meta.tracks = tracks.length;
      meta.places = places;
    }
    const head = new TextEncoder().encode(JSON.stringify(meta));
    const size = new Uint8Array(4);
    new DataView(size.buffer).setUint32(0, head.length, true);
    const plain = new Blob([new TextEncoder().encode('EFIRADG1'), size, head, ...parts]);
    return new Response(plain.stream().pipeThrough(new CompressionStream('gzip'))).blob();
  }

  /**
   * The plain DIAG logs and events of one trace file. CoreSight formatter frames (16 bytes: 15 data or ID bytes and the
   * aux byte) → the bytes of trace ID 50 → 16-byte units, the first byte [channel:3][start:1][type:4] (3 data):
   * a start unit is [hdr][flags][u16 length][12 bytes], the packet length + 4 bytes + as many as flags 0x40, 0x20, 0x10
   * say (4, 2, 1: bytes before the packet — an iPhone's NAS logs come so, cut in parts: 0x44 four, 0x65 six, 0x35 three;
   * uncounted, the end of a part was lost and its last unit's words put back wrong, «internet.v6.telek», a Detach
   * Request's GUTI shuffled, the bearer of an Attach Accept unnamed); while 240 or
   * more remain, groups of 15 units [hdr][15 bytes] whose first byte is displaced into a 16th unit; then units of 12
   * bytes after three zeros, and a last one under 12 with its 4-byte words in reverse. Flags & 7: 1 a whole packet,
   * 3 / 4 / 5 its first, middle, last part. A packet whose first word is not zero is a text trace, left out.
   */
  function qdssPackets(frames) {
    const st = new Uint8Array(frames.length);
    let n = 0;
    let cur = 0;
    for (let k = 0; k + 16 <= frames.length; k += 16) {
      const aux = frames[k + 15];
      for (let i = 0; i < 8; i++) {
        const even = frames[k + 2 * i];
        const odd = i < 7 ? frames[k + 2 * i + 1] : 0;
        if (even & 1) {
          const id = even >> 1;
          if ((aux >> i) & 1) { if (i < 7 && cur === 50) st[n++] = odd; cur = id; } else { cur = id; if (i < 7 && cur === 50) st[n++] = odd; }
        } else {
          if (cur === 50) st[n++] = even | ((aux >> i) & 1);
          if (i < 7 && cur === 50) st[n++] = odd;
        }
      }
    }
    // Where the units start: the offset whose every 16th byte is most often a unit's header.
    let offset = 0;
    let best = -1;
    for (let r = 0; r < 16; r++) {
      let good = 0;
      for (let k = r; k < Math.min(n, 4000000); k += 16) if ((st[k] & 15) === 2 || (st[k] & 15) === 3) good++;
      if (good > best) { best = good; offset = r; }
    }
    const kept = [];
    const keep = (d) => {
      const q = d.length >= 8 && d[0] === 0x98 ? d.subarray(8) : d;
      if (q.length && (q[0] === 0x10 || q[0] === 0x60)) kept.push(d);
    };
    const pieces = new Map();
    const state = new Map();
    const add = (s, bytes) => { s.data.set(bytes, s.len); s.len += bytes.length; };
    for (let k = offset; k + 16 <= n; k += 16) {
      const h = st[k];
      if ((h & 15) !== 3) continue;
      const ch = h >> 5;
      let s;
      if (h & 0x10) {
        const flag = st[k + 1];
        const total = (st[k + 2] | st[k + 3] << 8) + 4 + (flag >> 4 & 7);
        s = { flag, total, data: new Uint8Array(total + 16), len: 0, group: [] };
        add(s, st.subarray(k + 4, k + 16));
        state.set(ch, s);
      } else {
        s = state.get(ch);
        if (!s) continue;
        if (s.group.length || s.total - s.len >= 240) {
          if (s.group.length < 15) s.group.push(st.subarray(k + 1, k + 16));
          else {
            const over = st.subarray(k + 1, k + 16);
            for (let i = 0; i < 15; i++) { s.data[s.len++] = over[i]; add(s, s.group[i]); }
            s.group = [];
          }
        } else if (s.total - s.len < 12) {
          const left = s.total - s.len;
          const words = (left + 3) >> 2;
          const turned = new Uint8Array(words * 4);
          for (let i = 0; i < words; i++) turned.set(st.subarray(k + 4 + 4 * i, k + 8 + 4 * i), (words - 1 - i) * 4);
          add(s, turned.subarray(0, left));
        } else add(s, st.subarray(k + 4, k + 16));
      }
      if (s.len < s.total || s.group.length) continue;
      state.delete(ch);
      const p = s.data.subarray(0, s.total);
      if (p[0] || p[1] || p[2] || p[3]) continue;
      const data = p.subarray(4 + (s.flag >> 4 & 7));
      const kind = s.flag & 7;
      if (kind === 1) keep(data);
      else if (kind === 3) pieces.set(ch, [data]);
      else if ((kind === 4 || kind === 5) && pieces.has(ch)) {
        pieces.get(ch).push(data);
        if (kind === 5) {
          const parts = pieces.get(ch);
          pieces.delete(ch);
          const whole = new Uint8Array(parts.reduce((sum, part) => sum + part.length, 0));
          let at = 0;
          for (const part of parts) { whole.set(part, at); at += part.length; }
          keep(whole);
        }
      }
    }
    return kept;
  }

  /**
   * CommCenter's QMI packets out of an iPhone's system log (a sysdiagnose's system_logs.logarchive), for Iphone.java: an
   * iPhone with the Baseband logging profile logs every QMI message between iOS and a Qualcomm modem as
   * «QMI: Svc=0x%02x(%s) %s MsgId=0x%04x [Sim=%d] Bin=[%{public,libTelephonyDecoder:QMI}.*P]» — the packet itself as a
   * binary argument. Read here without Apple's format strings: a log entry whose items are two numbers (the service, the
   * message), two strings, maybe a third number (the SIM) and binary data that is a whole QMUX packet of that service
   * ([0x01][u16 length = the rest][flags][service]…) is one. On an iOS 27.2.1 sysdiagnose this finds
   * the same 11 750 packets as `log show` (service, message, SIM, bytes; the time within a millisecond).
   *
   * The files (all little-endian): tracev3 = chunks [u32 tag][u32 subtag][u64 size] 8-byte aligned — 0x1000 the header
   * (the boot's UUID at 144), 0x600D a chunk set: one compressed stream (LZBITMAP «ZBM» on iOS 27, LZ4 «bv41» blocks
   * before) holding chunks again, of them 0x6001 firehose: [u64, u32 the process][…][u16 public size at 32][u64 base
   * continuous time at 40], entries from 48, 8-byte aligned: [u8 type][u8 log type][u16 flags][u32 format][u64 thread]
   * [u48 time delta][u16 size][body]. timesync: records [u16 signature][u16 size]: 0xBBB0 a boot (UUID at 8, timebase
   * at 24, wall ns at 32), 0x7354 a sync point (continuous time at 8, wall ns at 16).
   */
  function lzbitmap(src, at) {
    if (src[at] !== 0x5A || src[at + 1] !== 0x42 || src[at + 2] !== 0x4D) throw new Error('not LZBITMAP');
    const flag = src[at + 3];
    const rle = !(flag & 0x04);
    const entries = rle ? 12 : 13;
    const u24 = (b, i) => b[i] | b[i + 1] << 8 | b[i + 2] << 16;
    // The output's size first: every chunk says its own.
    let size = 0;
    for (let p = at + 4; ; ) {
      const c = u24(src, p);
      const d = u24(src, p + 3);
      if (!d || c < 6) break;
      size += d;
      p += c;
    }
    const out = new Uint8Array(size);
    let n = 0;
    let p = at + 4;
    const table = new Int32Array(16);
    const nib = new Uint8Array(1 << 16);
    for (;;) {
      const csize = u24(src, p);
      const dsize = u24(src, p + 3);
      if (!dsize) return out;
      if (csize === dsize + 6) {
        out.set(src.subarray(p + 6, p + 6 + dsize), n);
        n += dsize;
        p += csize;
        continue;
      }
      const end = n + dsize;
      let lit = p + 15;
      let dp = p + u24(src, p + 6);
      let bp = p + u24(src, p + 9);
      const tokens = p + u24(src, p + 12);
      const last17 = p + csize - 17;
      // The table: 10 bits an entry from the last 17 bytes, LSB first — a bitmap and a distance code.
      for (let i = 0; i < entries; i++) {
        let v = 0;
        for (let bit = 0; bit < 10; bit++) {
          const at2 = 10 * i + bit;
          v |= ((src[last17 + (at2 >> 3)] >> (at2 & 7)) & 1) << bit;
        }
        table[i] = v;
      }
      let count = 0;
      for (let i = tokens; i < last17; i++) { nib[count++] = src[i] & 15; nib[count++] = src[i] >> 4; }
      let ni = 0;
      let distance = 8;
      while (n < end) {
        const t = nib[ni++];
        let repeat = 1;
        if (rle && end - n > 8 && ni < count && nib[ni] === 15) {
          ni++;
          repeat = 4;
          for (;;) { const v = nib[ni++]; repeat += v; if (v !== 15) break; }
        }
        for (let r = 0; r < repeat && n < end; r++) {
          let bitmap;
          let code;
          if (t <= 2) { bitmap = src[bp++]; code = t; } else { bitmap = table[t - 3] & 0xFF; code = table[t - 3] >> 8; }
          if (code === 1) distance = src[dp++];
          else if (code === 2) { distance = src[dp] | src[dp + 1] << 8; dp += 2; }
          for (let bit = 0; bit < 8 && n < end; bit++) {
            if ((bitmap >> bit) & 1) out[n++] = src[lit++];
            else {
              if (!distance || distance > n) throw new Error('LZBITMAP: bad distance');
              out[n] = out[n - distance];
              n++;
            }
          }
        }
      }
      p += csize;
    }
  }

  /** LZ4 blocks as logd wrote chunk sets before iOS 27: «bv41» [u32 out][u32 in][LZ4 block], «bv4-» raw, «bv4$» the end. */
  function lz4blocks(src, at, end) {
    const parts = [];
    let total = 0;
    let p = at;
    while (p + 4 <= end) {
      const tag = String.fromCharCode(src[p], src[p + 1], src[p + 2], src[p + 3]);
      const dv = new DataView(src.buffer, src.byteOffset);
      if (tag === 'bv4$') break;
      if (tag === 'bv4-') {
        const size = dv.getUint32(p + 4, true);
        parts.push(src.subarray(p + 8, p + 8 + size));
        total += size;
        p += 8 + size;
      } else if (tag === 'bv41') {
        const size = dv.getUint32(p + 4, true);
        const packed = dv.getUint32(p + 8, true);
        const out = new Uint8Array(size);
        let i = p + 12;
        const stop = i + packed;
        let o = 0;
        while (i < stop) {
          const token = src[i++];
          let literals = token >> 4;
          if (literals === 15) { let b; do { b = src[i++]; literals += b; } while (b === 255); }
          out.set(src.subarray(i, i + literals), o);
          i += literals;
          o += literals;
          if (i >= stop) break;
          const offset = src[i] | src[i + 1] << 8;
          i += 2;
          let length = token & 15;
          if (length === 15) { let b; do { b = src[i++]; length += b; } while (b === 255); }
          length += 4;
          for (let k = 0; k < length; k++) { out[o] = out[o - offset]; o++; }
        }
        parts.push(out);
        total += size;
        p = stop;
      } else throw new Error('LZ4: unknown block');
    }
    const out = new Uint8Array(total);
    let o = 0;
    for (const part of parts) { out.set(part, o); o += part.length; }
    return out;
  }

  /**
   * The QMI packets of one tracev3 file: [boot UUID, continuous time, SIM or 0, the QMUX packet]; and into [sip] the lines
   * of the SIP dump of iOS's own IMS (subsystem com.apple.ipTelephony, category sip.dump.ims.<SIM>.<n>), which the
   * chunkset's catalog names (sipDumps).
   */
  function tracevQmi(file, found, sip) {
    const dv = new DataView(file.buffer, file.byteOffset, file.byteLength);
    let boot = null;
    let dumps = null;
    const hex = (b, from, n) => { let s = ''; for (let i = 0; i < n; i++) s += (b[from + i] | 256).toString(16).slice(1); return s; };
    for (let at = 0; at + 16 <= file.length; ) {
      const tag = dv.getUint32(at, true);
      const size = dv.getUint32(at + 8, true);
      if (tag === 0x1000) boot = hex(file, at + 144, 16);
      else if (tag === 0x600D && boot) {
        const from = at + 16;
        let data;
        try {
          data = file[from] === 0x5A && file[from + 1] === 0x42 && file[from + 2] === 0x4D ? lzbitmap(file, from) : lz4blocks(file, from, from + size);
        } catch (err) { data = null; }
        if (data) firehoseQmi(data, boot, found, dumps, sip);
      } else if (tag === 0x600B) {
        try { dumps = sipDumps(file, dv, at); } catch (err) { dumps = null; }
      }
      at = (at + 16 + size + 7) & ~7;
    }
  }

  function firehoseQmi(data, boot, found, dumps, sip) {
    const dv = new DataView(data.buffer, data.byteOffset, data.byteLength);
    for (let at = 0; at + 16 <= data.length; ) {
      const tag = dv.getUint32(at, true);
      const size = dv.getUint32(at + 8, true);
      if (tag === 0x6001 && at + 48 <= data.length) {
        // The process the entries are of (its two numbers, as the catalog has them): its SIP dump's subsystems.
        const proc = dumps ? dumps.get(dv.getBigUint64(at + 16, true) + ':' + dv.getUint32(at + 24, true)) : null;
        const pub = dv.getUint16(at + 32, true);
        const base = dv.getBigUint64(at + 40, true);
        const end = Math.min(at + 16 + pub, data.length);
        for (let p = at + 48; p + 24 <= end; ) {
          const type = data[p];
          if (!type) break;
          const flags = dv.getUint16(p + 2, true);
          const body = dv.getUint16(p + 22, true);
          if (type === 0x04) {
            const delta = BigInt(dv.getUint32(p + 16, true)) + (BigInt(dv.getUint16(p + 20, true)) << 32n);
            const packet = qmiItems(data, dv, p + 24, p + 24 + body, flags);
            // The network service's (NAS: cells, levels, registration) alone, the only one the log is made of: SMS (WMS),
            // calls (VOICE), the SIM (UIM), the device (DMS) and the rest stay here.
            if (packet && packet.bytes[4] === QMI_NAS) found.push([boot, base + delta, packet.sim, packet.bytes]);
            else if (packet && packet.bytes[4] === QMI_MEDIA) {
              const kept = mediaCodec(packet.bytes);
              if (kept) found.push([boot, base + delta, packet.sim, kept]);
            } else if (!packet && proc && sip) {
              const line = dumpLine(data, dv, p + 24, p + 24 + body, flags, proc);
              if (line) sip.push([boot, base + delta, line[0], line[1]]);
            }
          }
          p = (p + 24 + body + 7) & ~7;
        }
      }
      at = (at + 16 + size + 7) & ~7;
    }
  }

  /**
   * A tracev3 catalog (0x600B): for each process (its two numbers) the subsystems of its SIP dump, number → SIM (from
   * the category sip.dump.ims.<SIM>.<n>). After the header (24 bytes) the UUIDs, the subsystems' strings, then each
   * process: 40 bytes (its numbers at 8 and 16, how many UUIDs at 32), 16 a UUID, the subsystems' count (and 4 more),
   * 6 bytes a subsystem (its number, the offsets of its subsystem and category strings), padded to 8.
   */
  function sipDumps(file, dv, at) {
    const base = at + 16;
    const stringsAt = base + 24 + dv.getUint16(base, true);
    let p = base + 24 + dv.getUint16(base + 2, true);
    const count = dv.getUint16(base + 4, true);
    const text = (from) => { let e = from; while (e < file.length && file[e]) e++; return new TextDecoder().decode(file.subarray(from, e)); };
    const out = new Map();
    for (let i = 0; i < count; i++) {
      const key = dv.getBigUint64(p + 8, true) + ':' + dv.getUint32(p + 16, true);
      p += 40 + dv.getUint32(p + 32, true) * 16;
      const subsystems = dv.getUint32(p, true);
      p += 8;
      for (let k = 0; k < subsystems; k++, p += 6) {
        if (text(stringsAt + dv.getUint16(p + 2, true)) !== 'com.apple.ipTelephony') continue;
        const m = /^sip\.dump\.ims\.(\d+)\./.exec(text(stringsAt + dv.getUint16(p + 4, true)));
        if (!m) continue;
        if (!out.has(key)) out.set(key, new Map());
        out.get(key).set(dv.getUint16(p, true), +m[1]);
      }
      p += (8 - (subsystems * 6) % 8) % 8;
    }
    return out;
  }

  /** A log entry of the SIP dump: [SIM, its one line]; null for any other entry. The entry's layout as qmiItems. */
  function dumpLine(data, dv, p, end, flags, proc) {
    if (flags & 0x0800 || flags & 0x1000 || !(flags & 0x0200)) return null;
    if (flags & 0x0001) p += 8;
    if (flags & 0x0040) p += 4;
    if (flags & 0x0100) p += 4;
    p += 4;
    const kind = flags & 0x000E;
    if (kind === 0x4) p += flags & 0x20 ? 2 : 0;
    else if (kind === 0x8) p += 2;
    else if (kind === 0xA) p += 16;
    else if (kind === 0xC) p += (flags & 0x20 ? 2 : 0) + 2;
    else if (kind !== 0x2) return null;
    if (p + 2 > end) return null;
    const sim = proc.get(dv.getUint16(p, true));
    if (sim == null) return null;
    p += 2;
    if (flags & 0x0400) p += 1;
    if (p + 2 > end || data[p + 1] !== 1) return null;
    p += 2;
    if (p + 6 > end || (data[p] !== 0x20 && data[p] !== 0x22)) return null;
    const length = dv.getUint16(p + 4, true);
    p += 6;
    if (p + length > end) return null;
    let e = p + length;
    while (e > p && data[e - 1] === 0) e--;
    return [sim, new TextDecoder().decode(data.subarray(p, e))];
  }

  /**
   * The SIP dump's lines made messages, [ms, SIM, from the phone (1) or to it (0), the text]: a line «==== [a]:port --> or
   * <-- [b]:port <method or status> (transport) ====» opens one, a line of «=» closes it. SMS (MESSAGE, and the answers to
   * it by their CSeq) stays here: only calls and registration leave the browser.
   */
  function sipMessages(lines, boots) {
    const timed = [];
    for (const [boot, ct, sim, line] of lines) {
      const ms = wallMs(boots, boot, ct);
      // iOS writes each line with its CR: the message is joined again with CRLF below.
      if (ms != null) timed.push([ms, sim, line.replace(/[\r\n]+$/, '')]);
    }
    // In time order; the lines of one message share their moment, and a stable sort keeps them as they came.
    timed.sort((a, b) => a[0] - b[0]);
    const out = [];
    let open = null;
    const close = () => {
      if (!open) return;
      const text = open.lines.join('\r\n');
      const sms = open.what === 'MESSAGE' || /^CSeq:\s*\d+\s+MESSAGE\b/im.test(text);
      if (!sms && open.lines.length) out.push([open.ms, open.sim, open.up, text]);
      open = null;
    };
    for (const [ms, sim, line] of timed) {
      const head = /^==== \[[^\]]*\]:\d+ (-->|<--) \[[^\]]*\]:\d+ (\S+) .*====$/.exec(line);
      if (head) { close(); open = { ms, sim, up: head[1] === '-->' ? 1 : 0, what: head[2], lines: [] }; continue; }
      if (/^=+$/.test(line)) { close(); continue; }
      if (open && open.sim === sim) open.lines.push(line);
    }
    close();
    return out;
  }

  /** QMI's network service: the system log's QMI that leaves the browser is its messages only, and the codec's (below). */
  const QMI_NAS = 0x03;
  /** The media of iOS's IMS calls (service 0x52): its messages carry addresses and the other party's number too. */
  const QMI_MEDIA = 0x52;

  /**
   * A message of the call's media that tells its codec, with only that: the codec settings (0x0043: 0x13 payload type,
   * frame length and clock, 0x14 the codec and its mode, 0x15 its options) and the ends of a session (0x0042, 0x004C,
   * 0x004F), with no value. The addresses, ports and the other party's SIP address stay here. Null for any other message.
   */
  function mediaCodec(bytes) {
    const message = bytes[9] | bytes[10] << 8;
    const keep = message === 0x0043 ? [0x02, 0x13, 0x14, 0x15] : message === 0x0042 || message === 0x004C || message === 0x004F ? [0x02] : null;
    if (!keep) return null;
    const parts = [];
    for (let p = 13; p + 3 <= bytes.length; ) {
      const size = bytes[p + 1] | bytes[p + 2] << 8;
      if (p + 3 + size > bytes.length) return null;
      if (keep.includes(bytes[p])) parts.push(bytes.subarray(p, p + 3 + size));
      p += 3 + size;
    }
    const values = parts.reduce((n, v) => n + v.length, 0);
    const out = new Uint8Array(13 + values);
    out.set(bytes.subarray(0, 13));
    out[1] = (out.length - 1) & 0xFF;
    out[2] = (out.length - 1) >> 8;
    out[11] = values & 0xFF;
    out[12] = values >> 8;
    let at = 13;
    for (const v of parts) { out.set(v, at); at += v.length; }
    return out;
  }

  /** A log entry's items when they are a QMI packet's (see above); null otherwise. */
  function qmiItems(data, dv, p, end, flags) {
    if (flags & 0x0800 || flags & 0x1000) return null;   // its data elsewhere (oversize), or a backtrace: never a QMI line
    if (flags & 0x0001) p += 8;
    if (flags & 0x0040) p += 4;
    if (flags & 0x0100) p += 4;
    p += 4;
    const kind = flags & 0x000E;
    if (kind === 0x4) p += flags & 0x20 ? 2 : 0;
    else if (kind === 0x8) p += 2;
    else if (kind === 0xA) p += 16;
    else if (kind === 0xC) p += (flags & 0x20 ? 2 : 0) + 2;
    else if (kind !== 0x2) return null;
    if (flags & 0x0200) p += 2;
    if (flags & 0x0400) p += 1;
    if (p + 2 > end) return null;
    const count = data[p + 1];
    p += 2;
    if (count < 5 || count > 8) return null;
    const numbers = [];
    let strings = 0;
    const sized = [];   // the sizes of the values that follow the items, in order; -1 the data's
    for (let i = 0; i < count; i++) {
      if (p + 2 > end) return null;
      const t = data[p];
      const s = data[p + 1];
      p += 2;
      if (t === 0x00 || t === 0x02) {
        if (p + s > end || s > 4) return null;
        let v = 0;
        for (let k = s - 1; k >= 0; k--) v = v * 256 + data[p + k];
        numbers.push(v);
        p += s;
      } else if (t === 0x10 || t === 0x12) p += s;
      else {
        if (p + 4 > end) return null;
        const length = dv.getUint16(p + 2, true);
        p += 4;
        if (t === 0x20 || t === 0x22) { strings++; sized.push(length); } else if (t === 0x30 || t === 0x32) sized.push(-1 - length);
        else return null;
      }
    }
    if (numbers.length < 2 || numbers.length > 3 || strings !== 2) return null;
    let bytes = null;
    for (const s of sized) {
      const length = s < 0 ? -1 - s : s;
      if (s < 0) bytes = data.subarray(p, p + length);
      p += length;
    }
    if (!bytes || bytes.length < 13 || p > end) return null;
    if (bytes[0] !== 1 || (bytes[1] | bytes[2] << 8) !== bytes.length - 1 || bytes[4] !== numbers[0]) return null;
    return { sim: numbers.length === 3 ? numbers[2] : 0, bytes: bytes.slice() };
  }

  /** Boot UUID → its timebase and sync points (continuous time, wall ns), sorted. */
  function timesync(files) {
    const boots = new Map();
    for (const file of files) {
      const dv = new DataView(file.buffer, file.byteOffset, file.byteLength);
      let cur = null;
      for (let at = 0; at + 4 <= file.length; ) {
        const sig = dv.getUint16(at, true);
        const size = dv.getUint16(at + 2, true);
        if (!size) break;
        if (sig === 0xBBB0 && at + 48 <= file.length) {
          let uuid = '';
          for (let i = 0; i < 16; i++) uuid += (file[at + 8 + i] | 256).toString(16).slice(1);
          if (!boots.has(uuid)) boots.set(uuid, { numer: dv.getUint32(at + 24, true), denom: dv.getUint32(at + 28, true), points: [] });
          cur = boots.get(uuid);
          cur.points.push([0n, dv.getBigInt64(at + 32, true)]);
        } else if (sig === 0x7354 && cur && at + 32 <= file.length) {
          cur.points.push([dv.getBigUint64(at + 8, true), dv.getBigInt64(at + 16, true)]);
        } else if (sig !== 0x7354 && sig !== 0xBBB0) break;
        at += size;
      }
    }
    for (const boot of boots.values()) boot.points.sort((a, b) => (a[0] < b[0] ? -1 : a[0] > b[0] ? 1 : 0));
    return boots;
  }

  /** A continuous time of a boot as milliseconds since 1970: from the last sync point before it. */
  function wallMs(boots, uuid, ct) {
    const boot = boots.get(uuid);
    if (!boot || !boot.points.length) return null;
    let lo = 0;
    let hi = boot.points.length - 1;
    while (lo < hi) { const mid = (lo + hi + 1) >> 1; if (boot.points[mid][0] <= ct) lo = mid; else hi = mid - 1; }
    const [baseCt, baseWall] = boot.points[lo];
    const ns = baseWall + (ct - baseCt) * BigInt(boot.numer) / BigInt(boot.denom);
    return Number(ns / 1000000n);
  }

  /** Which phone of a .trp to open, when it has several: a button each after the status line; the one pressed. */
  function pickPhone(phones) {
    return new Promise((resolve) => {
      say('This .trp has ' + phones.length + ' phones. Which to open:');
      phones.forEach((phone, i) => {
        const button = el('button', 'pick', [phone.label, phone.model].filter(Boolean).join(' · ') || 'Phone ' + (i + 1));
        button.type = 'button';
        button.style.animationDelay = i * 50 + 'ms';
        button.addEventListener('click', () => resolve(phone));
        state.append(button);
      });
    });
  }

  async function send(files) {
    if (sending) return;
    // A .log is told by its bytes: its name may be anything ending in .log or .gz.
    sending = true;
    const field = files.length === 1 && !isTrp(files[0]) && !isSysdiagnose(files[0]) && !isTrack(files[0]) && await isFieldLog(files[0]);
    sending = false;
    const iphones = files.filter(isSysdiagnose);
    const tracks = files.filter(isTrack);
    const trp = files.some(isTrp);
    if (trp && files.length > 1) return say('Drop a .trp by itself: its track is in it.', true);
    if (files.length > 1 && files.some((f) => /\.log(\.gz)?$/i.test(f.name))) return say('Drop a .log by itself: its places are in it.', true);
    if (tracks.length && !iphones.length) return say('A .gpx track goes with an iPhone’s sysdiagnose: drop them together. A log from the app has its places already.', true);
    if (iphones.length && iphones.length + tracks.length < files.length) return say('Drop sysdiagnoses by themselves, with a .gpx track if you have one: a .mlog opens on its own.', true);
    if (!iphones.length && files.length > 1) return say('One .mlog at a time; several iPhone sysdiagnoses go together.', true);
    sending = true;
    const file = files[0];
    let body = file;
    const iphone = iphones.length > 0;
    // Several archives: one log, named by how many and the first and last archive's time.
    const stamp = (f) => { const m = /_(\d{4}\.\d{2}\.\d{2})_(\d{2}-\d{2}-\d{2})/.exec(f.name); return m ? m[1] + ' ' + m[2] : ''; };
    const sorted = [...iphones].sort((a, b) => stamp(a).localeCompare(stamp(b)));
    const sentName = iphones.length > 1 ? 'sysdiagnose ×' + iphones.length + ' (' + stamp(sorted[0]) + ' - ' + stamp(sorted[sorted.length - 1]) + ')'
      : iphone ? iphones[0].name : file.name;
    const total = iphones.reduce((sum, f) => sum + f.size, 0);
    if (field) {
      try {
        say('Reading ' + file.name + '…');
        bar(0);
        body = (await fieldLogTrace(file, (part) => bar(part))).body;
      } catch (err) {
        sending = false;
        bar();
        return say(err && err.message ? err.message : 'This log could not be read.', true);
      }
      if (body.size > MOST) {
        sending = false;
        bar();
        return say('The modem’s records of this log come to ' + Math.ceil(body.size / 1048576) + ' MB packed, more than the 64 MB the site takes: Efira Viewer for Mac or Windows opens it.', true);
      }
    } else if (trp) {
      try {
        say('Reading the .trp…');
        const listed = await trpPhones(file);
        let phone = listed.phones[0];
        if (listed.phones.length > 1) {
          // Another file dropped meanwhile takes the buttons away: this one then never goes on.
          sending = false;
          phone = await pickPhone(listed.phones);
          sending = true;
          say('Reading the .trp…');
        }
        bar(0);
        body = (await trpTrace(file, (part) => bar(part), listed, phone)).body;
      } catch (err) {
        sending = false;
        bar();
        return say(err && err.message ? err.message : 'This .trp could not be read.', true);
      }
      if (body.size > MOST) {
        sending = false;
        bar();
        return say('What is read of this .trp comes to ' + Math.ceil(body.size / 1048576) + ' MB packed, more than the 64 MB the site takes.', true);
      }
    } else if (iphone) {
      try {
        say(tracks.length ? 'Reading the track…' : iphones.length > 1 ? 'Reading sysdiagnose 1 of ' + iphones.length + '…' : 'Reading the sysdiagnose…');
        bar(0);
        let shown = -1;
        body = await iphoneTrace(sorted, (part, index) => {
          bar(part);
          if (index !== shown) { shown = index; say(iphones.length > 1 ? 'Reading sysdiagnose ' + (index + 1) + ' of ' + iphones.length + '…' : 'Reading the sysdiagnose…'); }
        }, tracks);
      } catch (err) {
        sending = false;
        bar();
        return say(err && err.message ? err.message : 'This sysdiagnose could not be read.', true);
      }
    } else {
      try {
        say('Preparing ' + file.name + '…');
        body = await withoutDiag(file);
      } catch (err) {
        body = file;
      }
    }
    if (body.size > MOST || body.size < 8) {
      sending = false;
      bar();
      return say(reason(body.size > MOST ? 413 : 415), true);
    }
    const xhr = new XMLHttpRequest();
    xhr.open('POST', iphone || trp || field ? '/api/mlog/iphone' : '/api/mlog/view');
    xhr.setRequestHeader('X-Efira-Mlog', '1');
    xhr.setRequestHeader('Content-Type', 'application/octet-stream');
    xhr.setRequestHeader('X-Efira-Name', encodeURIComponent(sentName));
    xhr.upload.onprogress = (e) => { if (e.lengthComputable) bar(e.loaded / e.total); };
    xhr.upload.onload = () => { bar(null); say(iphone || trp || field ? 'Making a log of it…' : 'Reading ' + file.name + '…'); };
    xhr.onload = () => {
      sending = false;
      const body = parse(xhr.responseText);
      if (xhr.status === 200 && body && body.token) {
        token = body.token;
        name = body.name || name;
        if (entered) handOff();
        else fetchLog();
      } else {
        bar();
        say(reason(xhr.status, body), true);
      }
    };
    xhr.onerror = () => { sending = false; bar(); say(reason(0), true); };
    bar(0);
    say(iphone ? 'Uploading the modem’s part (' + (body.size / 1048576).toFixed(1) + ' MB of ' + (total / 1048576).toFixed(0) + ' MB)…'
      : trp ? 'Uploading the modem’s packets (' + (body.size / 1048576).toFixed(1) + ' MB)…'
      : field ? 'Uploading the modem’s records (' + (body.size / 1048576).toFixed(1) + ' MB of ' + Math.ceil(file.size / 1048576) + ' MB)…'
      : 'Uploading ' + file.name + (body !== file ? ' without its raw packets' : '') + '…');
    xhr.send(body);
  }

  lock.addEventListener('submit', async (e) => {
    e.preventDefault();
    const input = $('pw');
    const button = $('unlock');
    if (!input.value) return input.focus();
    button.setAttribute('aria-busy', 'true');
    input.removeAttribute('aria-invalid');
    say('Checking the password…');
    bar(null);
    let status = 0;
    let body = null;
    try {
      const answer = await fetch('/api/mlog/' + LINK + '/open', {
        method: 'POST',
        headers: { 'X-Efira-Mlog': '1', 'Content-Type': 'application/json' },
        body: JSON.stringify({ password: input.value }),
      });
      status = answer.status;
      body = parse(await answer.text());
    } catch (err) { status = 0; }
    button.removeAttribute('aria-busy');
    if (status === 200 && body && body.token) {
      token = body.token;
      name = body.name || name;
      expires = body.expires || 0;
      showOpening(body.name || 'Shared modem log', body.size);
      fetchLog();
      return;
    }
    bar();
    say(reason(status, body), true);
    if (status === 403) {
      input.setAttribute('aria-invalid', 'true');
      input.classList.remove('shake');
      void input.offsetWidth;
      input.classList.add('shake');
      input.select();
    }
  });

  /** The service's answer to [path]; [keeping]: asked by the page itself to keep the log open, not by its user. */
  async function ask(path, keeping) {
    const sent = Date.now();
    let answer;
    try {
      answer = await fetch(path, { headers: { 'X-Efira-Token': token } });
    } catch (err) {
      const failed = new Error(path);
      failed.status = 0;
      throw failed;
    }
    if (answer.status !== 200) {
      const failed = new Error(path);
      failed.status = answer.status;
      failed.body = await answer.text();
      if (log && (failed.status === 401 || failed.status === 410)) closed();
      throw failed;
    }
    logUsed(sent, keeping);
    return answer.json();
  }

  // ── «Opening» (after the right password): a plain fill over the window, the log's name, a band from edge to edge.
  // The server reading the log is judged by its size (about 0.18 s a MB: the 15 MB of 4:45 in 2.7 s), the band going
  // to 70 % and slowing as it nears it; then the charts and the map, to 95 %; then the log ──
  const opening = { shown: false, p: 0, stage: 0, t0: 0, t1: 0, read: 0, rest: 0 };
  let openingFrame = 0;

  function showOpening(title, size) {
    const box = $('opening');
    const mb = (size || 8 << 20) / 1048576;
    Object.assign(opening, { shown: true, p: 0, t0: performance.now(), read: 700 + mb * 180, rest: 250 + mb * 40 });
    $('op-name').textContent = title;
    stageOpening(0);
    box.hidden = false;
    void box.offsetWidth;
    box.classList.add('on');
    const tick = (now) => {
      if (!opening.shown) return;
      let p = 1;
      if (opening.stage === 0) p = 0.7 * (1 - Math.exp(-2.5 * (now - opening.t0) / opening.read));
      else if (opening.stage === 1) p = 0.75 + 0.2 * (1 - Math.exp(-3 * (now - opening.t1) / opening.rest));
      opening.p = Math.max(opening.p, p);
      $('op-fill').style.width = (opening.p * 100).toFixed(2) + '%';
      $('op-pct').textContent = Math.round(opening.p * 100) + ' %';
      openingFrame = requestAnimationFrame(tick);
    };
    cancelAnimationFrame(openingFrame);
    openingFrame = requestAnimationFrame(tick);
  }

  function stageOpening(stage) {
    opening.stage = stage;
    if (stage === 1) opening.t1 = performance.now();
    $('op-stage').textContent = ['Reading the log…', 'Loading the charts and the map…', 'Opening…'][stage];
  }

  /** Away: faded over the log ([quick]: at once, back to the password with a reason). */
  function hideOpening(quick) {
    opening.shown = false;
    cancelAnimationFrame(openingFrame);
    const box = $('opening');
    box.classList.remove('on');
    setTimeout(() => { box.hidden = true; }, quick ? 0 : 320);
  }

  async function fetchLog() {
    bar(null);
    say('Reading the log…');
    let read;
    try {
      read = await ask('/api/mlog/log');
      if (opening.shown) stageOpening(1);
      figured = null;
      called = null;
      if (read.readings || read.places || read.indoor) series = await ask('/api/mlog/series');
    } catch (failed) {
      if (opening.shown) hideOpening(true);
      bar();
      say(reason(failed.status || 0, parse(failed.body || '')), true, failed.status === 401 || failed.status === 410 ? 'Open it again' : null);
      return;
    }
    log = read;
    if (opening.shown) {
      stageOpening(2);
      opening.p = 1;
      await sleep(220);
    }
    bar();
    say('');
    enter();
    if (opening.shown) hideOpening();
  }

  // ── A log left alone ────────────────────────────────────────────────
  // The service closes a log nobody has asked it about for IDLE_MS. The page counts its user's actions instead: most of
  // them (reading a message, scrolling a list, moving the map) ask nothing, so after one the page asks by itself, at
  // most every KEEP_MS. With no action for IDLE_MS − WARN_MS a line counts down to the close. By the wall clock:
  // timers stand still while a computer sleeps and run late in a hidden tab.
  const IDLE_MS = 5 * 60_000;   // Workers.IDLE_MS
  const WARN_MS = 60_000;
  const KEEP_MS = 30_000;
  const idle = { on: false, askedAt: 0, actedAt: 0, keepingAt: 0, keeping: false, shown: '', timer: 0, title: '', x: -1, y: -1 };

  /** The service answered a question sent at [sent]. Its own count began no earlier, so ours never runs past it. */
  function logUsed(sent, keeping) {
    idle.askedAt = Math.max(idle.askedAt, sent);
    if (!keeping) idle.actedAt = Math.max(idle.actedAt, sent);
    idleTick();
  }

  function idleLeft(now) {
    return IDLE_MS - Math.max(now - idle.actedAt, now - idle.askedAt);
  }

  function idleTick() {
    if (!idle.on) return;
    clearTimeout(idle.timer);
    const now = Date.now();
    if (playing && !document.hidden) idle.actedAt = now;
    if (idle.actedAt > idle.askedAt && now - idle.askedAt >= KEEP_MS) keepLog();
    const left = idleLeft(now);
    if (left <= 0) {
      closed();
      return;
    }
    if (left <= WARN_MS) warnIdle(left);
    else if (idle.shown) hideIdle();
    // While warning, at each whole second of the count; before, when the warning is due, or sooner for the two lines above.
    idle.timer = setTimeout(idleTick, left <= WARN_MS ? left % 1000 || 1000 : Math.min(5000, left - WARN_MS));
  }

  /** A question of the cheapest kind, for the service to go on keeping the log; again in 5 s if it failed. */
  async function keepLog() {
    const now = Date.now();
    if (idle.keeping || now - idle.keepingAt < 5000) return;
    idle.keeping = true;
    idle.keepingAt = now;
    try {
      await ask(hasReadings ? '/api/mlog/at/' + Math.round(moment) : rows.length ? '/api/mlog/m/' + rows[0].i : '/api/mlog/series', true);
    } catch (failed) { /* closed: ask() has said so; no connection: the count goes on */ } finally {
      idle.keeping = false;
    }
  }

  /** Something done on the page. Under the warning the pointer passing by does not count: the line would go from under it. */
  function acted(e) {
    if (!idle.on) return;
    if (e.type === 'pointermove') {
      // A page that moves under a resting pointer sends these too.
      const still = e.clientX === idle.x && e.clientY === idle.y;
      idle.x = e.clientX;
      idle.y = e.clientY;
      if (still || idle.shown) return;
    } else if (e.type === 'keydown' && /^(Meta|Control|Alt|Shift)$/.test(e.key)) {
      return;
    }
    // Back after a sleep, before the timer: the log may be closed already, and an action does not bring it back.
    if (idleLeft(Date.now()) > 0) idle.actedAt = Date.now();
    if (idle.shown) {
      idle.keepingAt = 0;
      keepLog();
    }
    if (idle.shown || Date.now() - idle.askedAt >= KEEP_MS) idleTick();
  }
  for (const type of ['pointerdown', 'pointermove', 'wheel', 'touchmove', 'keydown']) window.addEventListener(type, acted, { capture: true, passive: true });
  document.addEventListener('visibilitychange', () => {
    if (!document.hidden && idle.title && idle.shown) document.title = idle.title;
    if (!idle.on) return;
    if (!document.hidden && !idle.shown && idleLeft(Date.now()) > WARN_MS) idle.actedAt = Date.now();
    idleTick();
  });
  // Space on its button presses it, not the player.
  $('idle').addEventListener('keydown', (e) => e.stopPropagation());
  $('idle-do').addEventListener('click', () => {
    if (idle.shown === 'closed') quietly(() => location.reload());
  });

  /** The line says it, in [state] 'warning' or 'closed': it comes in, or its words change and its size follows. */
  function sayIdle(state, text, button) {
    const box = $('idle');
    const was = idle.shown;
    idle.shown = state;
    const put = () => {
      $('idle-text').textContent = text;
      $('idle-do').textContent = button;
      box.classList.toggle('closed', state === 'closed');
    };
    if (!was) {
      put();
      showLayer(box);
      return;
    }
    const from = { width: box.offsetWidth + 'px', height: box.offsetHeight + 'px' };
    const inner = $('idle-in');
    put();
    if (matchMedia('(prefers-reduced-motion: reduce)').matches) return;
    box.animate([from, { width: box.offsetWidth + 'px', height: box.offsetHeight + 'px' }], { duration: 220, easing: 'cubic-bezier(.2, 0, 0, 1)' });
    inner.animate([{ opacity: 0 }, { opacity: 1 }], { duration: 220, easing: 'ease-out' });
  }

  function warnIdle(left) {
    const seconds = Math.ceil(left / 1000);
    const clock = Math.floor(seconds / 60) + ':' + String(seconds % 60).padStart(2, '0');
    if (idle.shown !== 'warning') {
      $('idle-bar').style.transition = 'none';
      $('idle-bar').style.transform = 'scaleX(' + Math.min(1, left / WARN_MS) + ')';
      $('idle-said').textContent = 'No activity: the log closes in a minute.';
      sayIdle('warning', 'No activity. The log closes in', 'Keep it open');
      $('idle-bar').style.transition = '';
    }
    $('idle-clock').textContent = clock;
    // Where it will be a second from now: the transition takes that second.
    $('idle-bar').style.transform = 'scaleX(' + Math.max(0, seconds - 1) * 1000 / WARN_MS + ')';
    if (document.hidden) document.title = 'Closes in ' + clock + ' · ' + idle.title;
  }

  function hideIdle() {
    idle.shown = '';
    $('idle-said').textContent = '';
    hideLayer($('idle'));
    document.title = idle.title;
  }

  /** The service closed the log, or is about to: the line with the way back. */
  function closed() {
    if (idle.shown === 'closed') return;
    idle.on = false;
    clearTimeout(idle.timer);
    pause();
    $('idle-said').textContent = reason(410);
    sayIdle('closed', reason(410), 'Open it again');
    if (document.hidden) document.title = 'Closed · ' + idle.title;
  }

  // ── Closing the log, opening another ────────────────────────────────
  // The page is built for one log: closing it loads the page to open one again, with nothing of the old log (the
  // server lets that one go after its 5 minutes). The window fades to the paper first; /splash.js, finding efira-quiet
  // set under 10 s before, plays no splash and fades the page in. A log read in by a page that showed one waits in
  // efira-next for the page loaded after it.
  const NEXT = 'efira-next';

  /** The page loaded again quietly: [go] once the window has faded. */
  function quietly(go) {
    if (document.body.classList.contains('leaving')) return;
    try { sessionStorage.setItem('efira-quiet', String(Date.now())); } catch (e) { /* no storage: the splash plays */ }
    document.body.classList.add('leaving');
    setTimeout(go, matchMedia('(prefers-reduced-motion: reduce)').matches ? 0 : 180);
  }

  /** ✕ and ⋯ → Close log: the page to open a log; a link's log goes to /viewer, where one's own opens. */
  function closeLog() {
    pause();
    closePhoneMenus();
    quietly(() => (MODE === 'open' ? location.replace(location.pathname) : location.assign('/viewer')));
  }

  /** The log read in ([token]) opens on the page loaded again. */
  function handOff() {
    try {
      sessionStorage.setItem(NEXT, JSON.stringify({ token, name, at: Date.now() }));
    } catch (e) {
      bar();
      return say('This browser keeps nothing for the page loaded again: reload it and drop the log there.', true);
    }
    quietly(() => location.replace(location.pathname));
  }

  /** On a page loaded by handOff: the log it read in. */
  function takeHandOff() {
    let next = null;
    try {
      next = parse(sessionStorage.getItem(NEXT) || '');
      sessionStorage.removeItem(NEXT);
    } catch (e) { return false; }
    if (!next || typeof next.token !== 'string' || !(Date.now() - next.at < 60000)) return false;
    token = next.token;
    name = next.name || name;
    fetchLog();
    return true;
  }

  /** The log on screen (not the page to open one). */
  function logShown() {
    return !!log && !$('app').hidden;
  }

  // A file held over the log shown: on /viewer it would open instead (a card over the window says so); a link's page,
  // or the log under a sheet, takes none. Either way the browser does not open the file itself. The card goes when no
  // dragover has come for 150 ms (dragleave fires on every child).
  let overTimer = 0;
  function overLog(e) {
    if (!e.dataTransfer || ![...e.dataTransfer.types].includes('Files')) return;
    e.preventDefault();
    const takes = MODE === 'open' && !sending && !['sheet', 'custom', 'news', 'sigfilter'].some((id) => !$(id).hidden);
    e.dataTransfer.dropEffect = takes ? 'copy' : 'none';
    $('app').classList.toggle('drop-over', takes);
    clearTimeout(overTimer);
    overTimer = setTimeout(() => $('app').classList.remove('drop-over'), 150);
  }

  function dropOnLog(e) {
    if (!e.dataTransfer || ![...e.dataTransfer.types].includes('Files')) return;
    e.preventDefault();
    clearTimeout(overTimer);
    const app = $('app');
    const takes = app.classList.contains('drop-over');
    app.classList.remove('drop-over');
    const files = [...e.dataTransfer.files];
    if (takes && files.length) swapTo(files);
  }

  /** A log dropped on the one shown: that one closes in place, this one goes up from the page to open one. */
  function swapTo(files) {
    pause();
    idle.on = false;
    if (idle.shown) hideIdle();
    closePhoneMenus();
    const app = $('app');
    app.classList.add('going');
    setTimeout(() => {
      app.hidden = true;
      app.classList.remove('going');
      document.body.classList.remove('in-app');
      document.title = gateTitle;
      const page = $('page');
      page.hidden = false;
      page.classList.add('coming');
      page.addEventListener('animationend', () => page.classList.remove('coming'), { once: true });
      window.scrollTo(0, 0);
      send(files);
    }, matchMedia('(prefers-reduced-motion: reduce)').matches ? 0 : 180);
  }

  // ── Times ───────────────────────────────────────────────────────────
  let clockFormat;
  let dayFormat;

  /**
   * A log's zone as Intl knows it: an offset («GMT+01:00», a log made of an iPhone's or a .trp) is not one of its names,
   * and the log's times showed in the zone of who looked. Whole hours as Etc/GMT, whose sign is the other way round.
   */
  function zoneName(zone) {
    const m = /^(?:GMT|UTC)([+-])(\d\d):(\d\d)$/.exec(zone || '');
    if (!m) return zone;
    if (m[3] !== '00') return m[1] + m[2] + ':' + m[3];
    return +m[2] ? 'Etc/GMT' + (m[1] === '+' ? '-' : '+') + Number(m[2]) : 'UTC';
  }

  function formats(zone) {
    const clockOptions = { hour: '2-digit', minute: '2-digit', second: '2-digit', hourCycle: 'h23' };
    const dayOptions = { day: 'numeric', month: 'short', year: 'numeric', hour: '2-digit', minute: '2-digit', hourCycle: 'h23' };
    try {
      clockFormat = new Intl.DateTimeFormat('en-GB', Object.assign({ timeZone: zone }, clockOptions));
      dayFormat = new Intl.DateTimeFormat('en-GB', Object.assign({ timeZone: zone }, dayOptions));
    } catch (e) {
      clockFormat = new Intl.DateTimeFormat('en-GB', clockOptions);
      dayFormat = new Intl.DateTimeFormat('en-GB', dayOptions);
    }
  }

  function clock(at) {
    return clockFormat.format(at) + '.' + String(((Math.round(at) % 1000) + 1000) % 1000).padStart(3, '0');
  }

  function span(ms) {
    const s = Math.max(0, Math.round(ms / 1000));
    if (s < 60) return s + ' s';
    const m = Math.round(s / 60);
    if (m < 60) return m + ' min';
    return Math.floor(m / 60) + ' h' + (m % 60 ? ' ' + (m % 60) + ' min' : '');
  }

  /** «1:04:07» or «4:07»: a position in the log, as the app's player writes it. */
  function position(ms) {
    const s = Math.max(0, Math.floor(ms / 1000));
    const h = Math.floor(s / 3600);
    const m = Math.floor((s % 3600) / 60);
    const sec = String(s % 60).padStart(2, '0');
    return h ? h + ':' + String(m).padStart(2, '0') + ':' + sec : m + ':' + sec;
  }

  // ── The log open: the app's window ─────────────────────────────────
  const KIND = { LTE: 'l-lte', NR: 'l-nr', EMM: 'l-mm', MM5G: 'l-mm', GMM: 'l-mm', MM: 'l-mm', ESM: 'l-sm', SM5G: 'l-sm', SM: 'l-sm', CC: 'l-sm', SMS: 'l-sm', SS: 'l-sm', SIP: 'l-sip', RR: 'l-2g', RMAC: 'l-2g', UMTS: 'l-2g' };
  const GROUPS = [
    ['LTE RRC', ['LTE']],
    ['NR RRC', ['NR']],
    ['NAS', ['EMM', 'ESM', 'MM5G', 'SM5G']],
    ['SIP', ['SIP']],
    ['2G / 3G', ['RR', 'RMAC', 'UMTS', 'GMM', 'SM', 'MM', 'CC', 'SMS', 'SS']],
  ];

  function enter() {
    entered = true;
    log.zone = zoneName(log.zone);
    formats(log.zone);
    document.body.classList.remove('locked');
    if ($('preview')) $('preview').remove();
    document.body.classList.add('in-app');
    $('page').hidden = true;
    $('app').hidden = false;
    $('app').classList.add('coming');
    $('app').addEventListener('animationend', (e) => { if (e.target === e.currentTarget) $('app').classList.remove('coming'); });
    $('app-open').hidden = !ANDROID;
    $('title').textContent = log.device || 'Modem log';
    document.title = (log.device || 'Modem log') + ' — modem log';
    Object.assign(idle, { on: true, title: document.title, actedAt: Date.now() });
    const meta = $('meta');
    const basebands = log.baseband ? [...new Set(log.baseband.split(',').map((b) => b.trim()).filter(Boolean))].join(' / ') : '';
    // An anonymous copy's date is made up (AnonymousLog): left out, as the app leaves it.
    const parts = [log.chip, basebands, log.from && !log.anonymous ? dayFormat.format(log.from) : '', log.to > log.from ? span(log.to - log.from) : '', log.android ? 'Android ' + log.android : '',
      // An iPhone's sysdiagnose made into a log here (Iphone.java): iOS where Android would be, and no app wrote it.
      !log.android && /^iOS /.test(log.firmware || '') ? log.firmware : '', log.app ? 'Efira ' + log.app : ''];
    if (expires) parts.push('link until ' + new Intl.DateTimeFormat('en-GB', { day: 'numeric', month: 'short' }).format(expires));
    meta.textContent = parts.filter(Boolean).join(' · ');
    metaLine = meta.textContent;
    if (log.anonymous) {
      const anon = el('span', 'anon', 'Anonymous');
      anon.title = 'Written by Efira without the place and the identities';
      meta.append(' ', anon);
    }

    const layers = log.layers || [];
    rows = (log.m || []).map((m, i) => {
      const layer = layers[m[2]] || '?';
      const facts = m[8] || [];
      const hay = [m[5], m[4] || '', SEARCH.cell(m[6], m[7], layer === 'UMTS'), layer, ...facts.map((f) => f[0]), m[10] || ''].join(' ').toLowerCase();
      return { i, at: m[0], sim: m[1], layer, dir: m[3], ch: m[4], line: m[5], pci: m[6], arfcn: m[7], facts, hay, runs: SEARCH.runs(m[5], m[10]), k: m[9] == null ? -1 : m[9] };
    });
    readKinds();
    events = (log.e || []).map((e) => ({ at: e[0], sim: e[1], title: e[2], detail: e[3] }));
    rowTimes = rows.map((r) => r.at);

    const sims = series && series.sims ? Object.keys(series.sims).map(Number).sort() : [];
    hasReadings = sims.length > 0;
    hasMap = !!(series && series.places && series.places.length);
    hasIndoor = !!(series && series.indoor && series.indoor.walks && series.indoor.walks.length);
    $('get-more').hidden = !hasMap && !hasReadings;
    for (const item of $('getmenu').querySelectorAll('[data-get]')) item.hidden = ['stats', 'report'].includes(item.dataset.get) ? !hasReadings : !hasMap;
    const readings = [];
    for (const c of Object.values((series && series.sims) || {})) readings.push(...c.t);
    readings.sort((a, b) => a - b);
    stepTimes = readings.filter((t, i) => i === 0 || t !== readings[i - 1]);
    if (!stepTimes.length) stepTimes = rows.map((r) => r.at);
    start = Math.min(log.from || Infinity, stepTimes[0] || Infinity, rows.length ? rows[0].at : Infinity);
    end = Math.max(log.to || 0, stepTimes.length ? stepTimes[stepTimes.length - 1] : 0, rows.length ? rows[rows.length - 1].at : 0);
    if (!isFinite(start)) start = log.from || 0;
    if (end <= start) end = start + 1000;
    moment = stepTimes.length ? stepTimes[0] : start;
    dataSim = busierSim();

    // The SIM the charts, the map and the timeline's strip show (the app's «1 ⇅ 2»): only with two.
    if (sims.length > 1) {
      const seg = $('datasim');
      seg.hidden = false;
      seg.classList.add('sims');
      seg.append(simIcon());
      for (const s of sims) {
        const button = el('button', null, String(s));
        button.type = 'button';
        button.dataset.v = String(s);
        button.setAttribute('aria-label', 'SIM ' + s);
        button.addEventListener('click', () => setDataSim(s));
        button.append(dataArrows());
        seg.append(button);
      }
      markDataSim();
      // The Charts tab's «Both SIMs»: the other SIM on the same charts.
      const both = $('ch-both');
      both.hidden = false;
      both.addEventListener('click', () => {
        bothSims = !bothSims;
        both.setAttribute('aria-pressed', String(bothSims));
        charts = [];
        buildCharts();
      });
    }

    buildSignalling();
    buildEvents();
    buildSpans();
    wireMap();
    wireSplit('split-modem', 'modem');
    wireSplit('split-map', 'map');
    wirePhone();
    $('p-dur').textContent = position(end - start);
    // A link with a moment after # opens there (the SIM and the tab with it); the button copies such a link (links only:
    // a log only looked at is kept nowhere).
    const wanted = openAtHash();
    markDataSim();
    $('p-link').hidden = !LINK;
    window.addEventListener('resize', () => requestAnimationFrame(arrange));
    arrange();
    if (wanted) showTab(wanted);
    changed();
  }

  /** The app's SIM card (its drawable ic_sim, Hugeicons Simcard02, MIT) at the start of a SIM switch, as in the app's. */
  function simIcon() {
    const box = el('span', 'simic');
    box.setAttribute('aria-hidden', 'true');
    box.innerHTML = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round">'
      + '<path d="M3 11.8584C3 7.28199 3 4.99376 4.38674 3.54394C4.43797 3.49038 4.49038 3.43797 4.54394 3.38674C5.99376 2 8.28199 2 12.8584 2C13.943 2 14.4655 2.00376 14.9628 2.18936C15.4417 2.3681 15.8429 2.70239 16.6452 3.37099L18.8411 5.20092C19.9027 6.08561 20.4335 6.52795 20.7168 7.13266C21 7.73737 21 8.42833 21 9.81025V13C21 16.7497 21 18.6246 20.0451 19.9389C19.7367 20.3634 19.3634 20.7367 18.9389 21.0451C17.6246 22 15.7497 22 12 22C8.25027 22 6.3754 22 5.06107 21.0451C4.6366 20.7367 4.26331 20.3634 3.95491 19.9389C3 18.6246 3 16.7497 3 13V11.8584Z"/>'
      + '<path d="M7 14.5C7 16.1499 7 16.9749 7.43934 17.4874C7.87868 18 8.58579 18 10 18H14C15.4142 18 16.1213 18 16.5607 17.4874C17 16.9749 17 16.1499 17 14.5M7 14.5C7 12.8501 7 12.0251 7.43934 11.5126C7.87868 11 8.58579 11 10 11H14C15.4142 11 16.1213 11 16.5607 11.5126C17 12.0251 17 12.8501 17 14.5M7 14.5H9M17 14.5H15"/></svg>';
    return box;
  }

  /**
   * Android's mobile data arrows (up, then down; the app's ic_mobile_data, after Hugeicons ArrowUpDownIcon, MIT) after a
   * SIM's number in the switch: shown on the SIM the log says mobile data went through at the moment (markCarrying).
   */
  function dataArrows() {
    const box = el('span', 'dat');
    box.setAttribute('aria-hidden', 'true');
    box.innerHTML = '<svg viewBox="0 0 10 14" fill="none" stroke="currentColor" stroke-width="1.25" stroke-linecap="round" stroke-linejoin="round">'
      + '<path d="M2.6 12.6V1.4M2.6 1.4L0.6 3.6M2.6 1.4L4.6 3.6"/><path d="M7.4 1.4V12.6M7.4 12.6L5.4 10.4M7.4 12.6L9.4 10.4"/></svg>';
    return box;
  }

  /**
   * The SIM mobile data went through at the moment, as the log tells ([slot] −1 or absent: none, or the log does not say —
   * no SIM is marked then): its arrows open after its number, as the app's switch shows a held page (LoggedDataSim).
   */
  function markCarrying(slot) {
    const seg = $('datasim');
    if (!seg || seg.hidden) return;
    for (const b of seg.querySelectorAll('button')) {
      const carries = slot != null && slot >= 0 && Number(b.dataset.v) === slot + 1;
      b.classList.toggle('carry', carries);
      b.setAttribute('aria-label', 'SIM ' + b.dataset.v + (carries ? ', mobile data' : ''));
    }
  }

  /** The SIM that moved the most data, then the one with more readings: what the charts begin with. */
  function busierSim() {
    let best = 1;
    let score = -1;
    for (const [key, c] of Object.entries((series && series.sims) || {})) {
      const moved = (c.down || []).filter((v) => v > 0.05).length;
      const heard = (c.rsrp || c.rssi || []).filter((v) => v != null).length;
      if (moved * 10 + heard > score) {
        score = moved * 10 + heard;
        best = Number(key);
      }
    }
    return best;
  }

  function setDataSim(s) {
    if (s !== dataSim) swapTrack();
    dataSim = s;
    markDataSim();
    if (lastMoment) renderMoment(lastMoment);
    charts = [];
    cellOrder = null;
    stripCache = null;
    trackDirty = true;
    handoverMarks = null;
    if (tab === 'ch') buildCharts();
    buildTabs();
    showTab(tab);
    if (pageShown()) {
      drawPage(null);
      askMoment(true);
    }
    mapLegend();
    changed();
  }

  function markDataSim() {
    for (const b of $('datasim').querySelectorAll('button')) b.setAttribute('aria-pressed', String(Number(b.dataset.v) === dataSim));
  }

  function columns(s) {
    return series && series.sims ? series.sims[String(s)] : null;
  }

  // ── The layout: what goes where at this width ───────────────────────
  function arrange() {
    const w = window.innerWidth;
    const next = w >= 1360 ? 'wide' : w >= 900 ? 'medium' : 'narrow';
    const app = $('app');
    app.classList.remove('wide', 'medium', 'narrow');
    app.classList.add(next);
    app.classList.toggle('nomap', !hasMap);
    app.classList.toggle('nomodem', !hasReadings);
    const modemInPane = next === 'wide' && hasReadings;
    const mapInPane = hasMap && next !== 'narrow';
    $('pane-modem').hidden = !modemInPane;
    $('pane-map').hidden = !mapInPane;
    $('split-modem').hidden = !modemInPane;
    $('split-map').hidden = !mapInPane;
    // A phone: the serving cell's panel on every page and the floating bar (the app's); the dots and the page's title by tab.
    $('serving').hidden = !(next === 'narrow' && hasReadings);
    $('fnav').hidden = next !== 'narrow';
    if (next !== 'narrow') {
      stashReset();
      closePhoneMenus();
      $('app').classList.remove('on-map');
      placeTitle(null);
      for (const part of [$('pgt'), $('dots')]) {
        for (const running of part.getAnimations()) running.cancel();
        delete part.dataset.going;
        part.hidden = true;
      }
    }
    (modemInPane ? $('pane-modem') : $('v-mod')).append($('modem'));
    (mapInPane ? $('pane-map') : $('v-map')).append($('mapbox'));
    mapUnder();
    const changedLayout = next !== layout;
    layout = next;
    sizePanes();
    if (changedLayout) buildTabs();
    stripCache = null;
    showTab(tab);
    if (changedLayout && next === 'narrow') {
      markFnav(true);
      servingPanel(lastMoment);
    }
    if (next === 'narrow') stashApply();
  }

  // ── The map under the bars: it runs on under the head (and the tabs, when it is a tab) and the player, which are glass,
  // so it shows through them blurred; its panels, its middle and the track's fit keep to the part not covered ──
  let mapOver = { top: 0, bottom: 0 };
  let barsWatched = false;

  function mapUnder() {
    const box = $('mapbox');
    if (!barsWatched) {
      barsWatched = true;
      // The head can grow (a long name wraps on a phone), the player too: measured again then.
      const watch = new ResizeObserver(() => {
        const was = mapOver;
        mapUnder();
        if ((was.top !== mapOver.top || was.bottom !== mapOver.bottom) && mapShown() && mapView) mapResized();
      });
      for (const id of ['app-head', 'tabs', 'player', 'serving', 'pgt', 'dots', 'fnav', 'p-room']) watch.observe($(id));
    }
    barsUnder();
    // From the place it is given (its pane, or the Map tab under the tabs) up to the page's top and down to its bottom;
    // a place not shown (the Map tab while another is) is measured when it is.
    const place = box.parentElement.getBoundingClientRect();
    const app = $('app').getBoundingClientRect();
    if (!place.height) return;
    const top = Math.round(place.top - app.top);
    // Down to the page's bottom; covered as far as that, or (a phone, its pages under the bars) as the bars reach.
    const extend = Math.round(app.bottom - place.bottom);
    const bottom = Math.max(extend, layout === 'narrow' ? barsReach() : 0);
    if (top === mapOver.top && bottom === mapOver.bottom && extend === mapOver.extend && box.style.top) return;
    mapOver = { top, bottom, extend };
    box.style.top = -top + 'px';
    box.style.bottom = -extend + 'px';
    box.style.setProperty('--over-top', top + 'px');
    box.style.setProperty('--over-bottom', bottom + 'px');
  }

  /** How far up from the page's bottom the bars over it reach on a phone: the dots (shown), the player, the floating bar. */
  function barsReach() {
    const app = $('app').getBoundingClientRect();
    const dots = $('dots');
    const top = !dots.hidden && dots.offsetHeight ? dots.getBoundingClientRect().top : $(layout === 'narrow' ? 'p-room' : 'player').getBoundingClientRect().top;
    return Math.max(0, Math.round(app.bottom - top));
  }

  /**
   * A phone, as the app: the pages run on to the screen's bottom under the glass of the dots, the player and the floating
   * bar; their lists and pages get that much room at their ends (--under), so that their last lines scroll up into sight.
   */
  function barsUnder() {
    const under = layout === 'narrow' ? barsReach() : 0;
    const body = $('app-body');
    if (body.style.getPropertyValue('--under') !== under + 'px') body.style.setProperty('--under', under + 'px');
  }

  /** How far the middle of the map's uncovered part is below the middle of the whole map. */
  function overShift() {
    return (mapOver.top - mapOver.bottom) / 2;
  }

  // ── The panes' widths: dragged at their borders, kept for next time (this browser) ──
  // «Modem» by default as wide as its widest table needs (the carriers': twelve columns), the map a third; when the
  // window is narrower than that, both give way alike, the lists in the middle keeping MIDDLE at least.
  const MIDDLE = 400;
  const MODEM_W = { least: 340, wanted: 620 };
  const MAP_W = { least: 300 };
  const panes = stored('efira.mlog.panes');
  let panesFrame = 0;

  function mapKey() {
    return layout === 'wide' ? 'map' : 'mapMedium';
  }

  function sizePanes() {
    const body = $('app-body');
    const width = body.clientWidth || window.innerWidth;
    const withModem = !$('pane-modem').hidden;
    const withMap = !$('pane-map').hidden;
    let modem = withModem ? Math.max(MODEM_W.least, panes.modem || MODEM_W.wanted) : 0;
    let map = withMap ? Math.max(MAP_W.least, panes[mapKey()] || Math.max(380, Math.round(width * (layout === 'wide' ? 0.34 : 0.4)))) : 0;
    const over = modem + map + MIDDLE - width;
    if (over > 0) {
      const modemSlack = withModem ? modem - MODEM_W.least : 0;
      const mapSlack = withMap ? map - MAP_W.least : 0;
      const slack = modemSlack + mapSlack;
      if (slack > 0) {
        const cut = Math.min(over, slack);
        modem -= Math.round(cut * modemSlack / slack);
        map -= Math.round(cut * mapSlack / slack);
      }
    }
    body.style.setProperty('--modem-w', modem + 'px');
    body.style.setProperty('--map-w', map + 'px');
    for (const [id, value] of [['split-modem', modem], ['split-map', map]]) $(id).setAttribute('aria-valuenow', String(value));
  }

  /** [which] pane ('modem' or 'map') [width] wide, as far as the other and the middle let it. */
  function setPane(which, width) {
    const body = $('app-body');
    const other = which === 'modem' ? $('pane-map') : $('pane-modem');
    const room = body.clientWidth - (other.hidden ? 0 : other.getBoundingClientRect().width) - MIDDLE;
    const least = which === 'modem' ? MODEM_W.least : MAP_W.least;
    panes[which === 'modem' ? 'modem' : mapKey()] = Math.round(Math.max(least, Math.min(room, width)));
    sizePanes();
    panesChanged();
  }

  /** The panes took other widths: the map and the charts drawn for them (once a frame while dragged). */
  function panesChanged() {
    if (panesFrame) return;
    panesFrame = requestAnimationFrame(() => {
      panesFrame = 0;
      if (mapShown() && mapView) mapResized();
      if (tab === 'ch') drawCharts();
      if (pageShown()) drawPageCharts();
    });
  }

  function wireSplit(id, which) {
    const split = $(id);
    const pane = () => $(which === 'modem' ? 'pane-modem' : 'pane-map');
    // Dragging away from the pane makes it wider: right for «Modem» at the left, left for the map at the right.
    const sign = which === 'modem' ? 1 : -1;
    split.addEventListener('pointerdown', (e) => {
      if (e.button !== 0) return;
      e.preventDefault();
      split.setPointerCapture(e.pointerId);
      split.classList.add('drag');
      document.body.classList.add('resizing');
      const from = e.clientX;
      const was = pane().getBoundingClientRect().width;
      const move = (ev) => setPane(which, was + sign * (ev.clientX - from));
      const up = () => {
        split.classList.remove('drag');
        document.body.classList.remove('resizing');
        split.removeEventListener('pointermove', move);
        split.removeEventListener('pointerup', up);
        split.removeEventListener('pointercancel', up);
        store('efira.mlog.panes', panes);
      };
      split.addEventListener('pointermove', move);
      split.addEventListener('pointerup', up);
      split.addEventListener('pointercancel', up);
    });
    // A double click: back to the width it had at first.
    split.addEventListener('dblclick', () => {
      delete panes[which === 'modem' ? 'modem' : mapKey()];
      store('efira.mlog.panes', panes);
      sizePanes();
      panesChanged();
    });
    split.addEventListener('keydown', (e) => {
      if (e.key !== 'ArrowLeft' && e.key !== 'ArrowRight') return;
      e.preventDefault();
      e.stopPropagation();
      const by = (e.shiftKey ? 80 : 20) * (e.key === 'ArrowRight' ? 1 : -1) * sign;
      setPane(which, pane().getBoundingClientRect().width + by);
      store('efira.mlog.panes', panes);
    });
  }

  /** The tabs the log has, in the app's order of pages (tabOrder); Summary after Events, the map (a phone's) last. */
  function tabList() {
    const there = new Map();
    if (hasReadings && layout !== 'wide') there.set('mod', ['Modem', null]);
    there.set('sig', ['Signalling', rows.length]);
    there.set('ev', ['Events', events.length]);
    if (hasReadings) there.set('ch', ['Charts', null]);
    for (const page of pageTabs()) there.set(page.key, [page.label, null]);
    const list = [];
    for (const app of tabOrder(dataSim)) {
      const key = APP_TABS[app];
      if (!there.has(key)) continue;
      list.push([key, ...there.get(key)]);
      there.delete(key);
    }
    // What the order has not (the signalling of a log without root): before Events.
    const evAt = list.findIndex(([key]) => key === 'ev');
    list.splice(evAt < 0 ? list.length : evAt, 0, ...[...there].map(([key, value]) => [key, ...value]));
    if (hasReadings || rows.length) list.splice(list.findIndex(([key]) => key === 'ev') + 1, 0, ['sum', 'Summary', null]);
    // The walks on floor plans (the app's «⋯ → Indoor»): after Summary, or last.
    if (hasIndoor) {
      const sumAt = list.findIndex(([key]) => key === 'sum');
      list.splice(sumAt < 0 ? list.length : sumAt + 1, 0, ['in', 'Indoor', null]);
    }
    if (hasMap && layout === 'narrow') list.push(['map', 'Map', null]);
    return list;
  }

  // ── The tabs' arrows: shown at an end while there are more tabs that way; a press moves the tabs by most of their width ──
  let tabsWired = false;

  function tabArrows() {
    const tabs = $('tabs');
    const back = tabs.scrollLeft > 2;
    const on = tabs.scrollLeft + tabs.clientWidth < tabs.scrollWidth - 2;
    $('tabbar').classList.toggle('more-back', back);
    $('tabbar').classList.toggle('more-on', on);
    $('tabs-back').hidden = !back;
    $('tabs-on').hidden = !on;
  }

  function wireTabArrows() {
    if (tabsWired) return;
    tabsWired = true;
    const tabs = $('tabs');
    const move = (sign) => tabs.scrollBy({ left: sign * Math.max(120, tabs.clientWidth * 0.7), behavior: matchMedia('(prefers-reduced-motion: reduce)').matches ? 'auto' : 'smooth' });
    $('tabs-back').addEventListener('click', () => move(-1));
    $('tabs-on').addEventListener('click', () => move(1));
    tabs.addEventListener('scroll', tabArrows, { passive: true });
    new ResizeObserver(tabArrows).observe(tabs);
  }

  /** The tab picked kept in sight: brought in from beyond an end, with room for the arrow there. */
  function tabInSight() {
    const tabs = $('tabs');
    const picked = tabs.querySelector('[aria-pressed="true"]');
    if (!picked || tabs.scrollWidth <= tabs.clientWidth) return;
    const room = 40;
    const left = picked.offsetLeft - tabs.offsetLeft;
    const right = left + picked.offsetWidth;
    if (left - room < tabs.scrollLeft) tabs.scrollLeft = Math.max(0, left - room);
    else if (right + room > tabs.scrollLeft + tabs.clientWidth) tabs.scrollLeft = right + room - tabs.clientWidth;
  }

  function buildTabs() {
    wireTabArrows();
    const tabs = $('tabs');
    tabs.replaceChildren();
    for (const [key, label, count] of tabList()) {
      const button = el('button', null, label);
      button.type = 'button';
      button.setAttribute('role', 'tab');
      button.dataset.tab = key;
      if (count != null) button.append(' ', el('span', null, count.toLocaleString('en')));
      button.addEventListener('click', () => showTab(key));
      tabs.append(button);
    }
    buildDots();
    tabsSet = undefined;
    markTabModes();
  }

  function showTab(key, swiped) {
    const keys = tabList().map(([k]) => k);
    if (!keys.includes(key)) key = keys.includes('mod') ? 'mod' : 'sig';
    const from = tab;
    tab = key;
    for (const b of $('tabs').children) b.setAttribute('aria-pressed', String(b.dataset.tab === key));
    tabInSight();
    tabArrows();
    const view = pageOf(key) ? 'pg' : key;
    for (const k of ['sig', 'ev', 'ch', 'mod', 'map', 'pg', 'sum', 'in']) $('v-' + k).hidden = k !== view;
    // A phone: the map and Summary are the floating bar's sections, which cross-fade as the app's; the pages turn.
    if (from && from !== key) {
      if (layout === 'narrow' && (SECTIONS.has(key) || SECTIONS.has(from))) fadeIn($('v-' + view));
      else slideIn($('v-' + view), keys.indexOf(key) - keys.indexOf(from), swiped);
    }
    if (layout === 'narrow') phoneChrome(from);
    if (key === 'sum') {
      buildSummary();
      sameHeading($('sum'));
    }
    if (key === 'in') showIndoor();
    if (pageOf(key)) {
      drawPage(lastMoment && lastMoment.pagesFor === dataSim ? lastMoment : null);
      requestAnimationFrame(drawPageCharts);
    }
    if (key === 'sig') sigList.show();
    if (key === 'ev') evList.show();
    if (key === 'ch') buildCharts();
    if (mapShown()) {
      if (!mapView) fitMap();
      mapResized();
    }
    if (modemShown() || pageShown() || servingShown()) askMoment(true);
    changed();
  }

  /**
   * The page come in from the side its tab is on, as the app's pager turns: a little way and fading in, quick and eased
   * out; a new turn while one is running starts from where that one is.
   */
  function slideIn(view, towards, swiped) {
    if (!towards || !view.animate || matchMedia('(prefers-reduced-motion: reduce)').matches) return;
    // Turned by a finger (a phone), the page comes from further: on from where the one before went out.
    const shift = Math.sign(towards) * (swiped ? Math.min(110, view.clientWidth * 0.28) : Math.min(48, view.clientWidth * 0.06));
    for (const running of view.getAnimations()) running.cancel();
    view.animate([{ transform: 'translateX(' + shift + 'px)', opacity: 0 }, { transform: 'none', opacity: 1 }], { duration: 260, easing: 'cubic-bezier(.2, 0, 0, 1)' });
  }

  function modemShown() {
    return hasReadings && (layout === 'wide' || tab === 'mod');
  }

  function mapShown() {
    return hasMap && (layout !== 'narrow' || tab === 'map');
  }

  // ── A phone, as the app: the title bar (the mode, the log and the network; the SIMs, ⋯), the serving cell's panel on
  // every page, the pages turned by a swipe or along their dots under a title, the replay bar, the floating bar with the
  // pages, the map, Summary (its Info) and Customization (its gear) ──
  /** The floating bar's sections that are not pages: they cross-fade, and have neither the dots nor a page's title. */
  const SECTIONS = new Set(['map', 'sum']);
  /** The page shown last: where the floating bar's pages button goes back to. */
  let lastPage = '';
  /** The log's line under its name (the head's meta), for the ⋯ menu's head on a phone. */
  let metaLine = '';

  function servingShown() {
    return layout === 'narrow' && hasReadings;
  }

  /** The tabs a phone turns through, as the app's pager: all but the map and Summary. */
  function pagerList() {
    return tabList().filter(([key]) => !SECTIONS.has(key));
  }

  /** A page's heading as the app titles it in the mode of the moment («SA Cell Graphing», «Signaling»); the others' tab name. */
  function phoneTitle(key) {
    const app = TAB_APPS[key];
    if (app && hasReadings) return pageTitle(app, setAt(dataSim, moment) || logSets(dataSim)[0] || 'lte');
    const found = tabList().find(([k]) => k === key);
    return found ? found[1] : '';
  }

  /** A view come in by a cross-fade (the floating bar's sections, as the app's). */
  function fadeIn(view) {
    if (!view.animate || matchMedia('(prefers-reduced-motion: reduce)').matches) return;
    for (const running of view.getAnimations()) running.cancel();
    view.animate([{ opacity: 0 }, { opacity: 1 }], { duration: 200, easing: 'cubic-bezier(.2, 0, 0, 1)' });
  }

  /** The title bar, the panel, the dots and the floating bar after the tab changed ([from] the one before). */
  function phoneChrome(from) {
    const section = SECTIONS.has(tab);
    if (!section) lastPage = tab;
    $('app').classList.toggle('on-map', tab === 'map');
    // The page's title is the page's own, as the app's: it scrolls away with a page that scrolls whole; over a list (with
    // its tools) it stays.
    const host = { mod: $('v-mod'), sum: $('v-sum') }[tab] || (pageOf(tab) ? $('v-pg') : null);
    placeTitle(host);
    if (host && from && from !== tab) host.scrollTop = 0;
    showPart($('dots'), !section && pagerList().length > 1);
    showPart($('pgt'), tab !== 'map');
    markDots();
    const keys = pagerList().map(([k]) => k);
    pageHeading(from && from !== tab && !SECTIONS.has(from) && !section ? keys.indexOf(tab) - keys.indexOf(from) : 0);
    markFnav(false);
  }

  /** A part of a phone's page shown or put away by a fade, with the section's cross-fade (the dots, the page's title). */
  function showPart(part, show) {
    const going = part.dataset.going === '1';
    if (show ? !part.hidden && !going : part.hidden) return;
    const quick = matchMedia('(prefers-reduced-motion: reduce)').matches || !part.animate;
    for (const running of part.getAnimations()) running.cancel();
    delete part.dataset.going;
    if (show) {
      part.hidden = false;
      if (!quick) part.animate([{ opacity: 0 }, { opacity: 1 }], { duration: 200, easing: 'cubic-bezier(.2, 0, 0, 1)' });
    } else if (quick) {
      part.hidden = true;
    } else {
      part.dataset.going = '1';
      part.animate([{ opacity: 1 }, { opacity: 0 }], { duration: 140, easing: 'cubic-bezier(.4, 0, 1, 1)' }).onfinish = () => {
        delete part.dataset.going;
        part.hidden = true;
      };
    }
  }

  /** A phone titles the page over it (pageHeading): the page's own first heading, the same words, not twice. */
  function sameHeading(box) {
    const first = box.firstElementChild;
    if (layout === 'narrow' && first && first.classList.contains('pg-h') && first.textContent === phoneTitle(tab)) first.classList.add('dup');
  }

  /** The page's title at the top of [host] (a page that scrolls whole), or over the tabs' place (a list, the map). */
  function placeTitle(host) {
    const pgt = $('pgt');
    if (host) {
      if (host.firstElementChild !== pgt) host.prepend(pgt);
    } else if (pgt.parentElement !== $('pane-main')) $('pane-main').insertBefore(pgt, $('tabbar'));
  }

  /** The page's title over it; [towards] the side it came from (it slides in with the page), 0: in place. */
  function pageHeading(towards) {
    const text = $('pgt-n');
    const title = phoneTitle(tab);
    if (text.textContent === title && !towards) return;
    text.textContent = title;
    $('pgt-b').setAttribute('aria-label', title + ': the pages');
    // In the page (it scrolls with it) the title comes in with the page itself.
    if (!towards || !text.animate || text.closest('.view') || matchMedia('(prefers-reduced-motion: reduce)').matches) return;
    for (const running of text.getAnimations()) running.cancel();
    text.animate([{ transform: 'translateX(' + Math.sign(towards) * 18 + 'px)', opacity: 0 }, { transform: 'none', opacity: 1 }], { duration: 240, easing: 'cubic-bezier(.2, 0, 0, 1)' });
  }

  /**
   * The app's title bar (TitleBar): the mode the SIM picked is in and its aggregation as the title, «NR-SA 2xCA»; under it
   * the log's name and the network. No serving cell: «No service» in red, and since when it had one.
   */
  function titleBar(d, s) {
    const title = $('tb-t');
    const line = [name];
    let bad = false;
    title.replaceChildren();
    if (!hasReadings || !s) {
      title.textContent = hasReadings ? 'Modem' : log.device || 'Modem log';
    } else {
      const primary = primaryOf(s);
      const mode = modeTitleOf(s, d.source);
      if (!primary || s.staleAt) {
        title.textContent = 'No service';
        bad = true;
        if (s.staleAt) line.push('last cell ' + clock(s.staleAt));
      } else {
        title.textContent = mode ? mode[0] : primary.rat;
        if (mode && mode[1]) title.append(el('span', 'agg', ' ' + mode[1]));
      }
      if (s.limited) line.push('Limited service');
      const plmn = primary && primary.mcc ? primary.mcc + ' / ' + primary.mnc : '';
      line.push(s.carrier || plmn);
    }
    title.classList.toggle('bad', bad);
    $('tb-l').textContent = line.filter(Boolean).join(' · ');
  }

  /**
   * The app's ServingPanel: the channel, PCI and the two levels as bars; under them the network, band, TAC and the cell's
   * identity — of the SIM picked in the head. Beside an LTE anchor the NR leg on top, the anchor's TAC and identity under it.
   */
  function servingPanel(d) {
    if (layout !== 'narrow') return;
    const s = d ? (d.sims || []).find((x) => x.slot + 1 === dataSim) : null;
    titleBar(d, s);
    if (!hasReadings) return;
    const box = $('serving');
    box.classList.toggle('stale', !!(s && s.staleAt));
    const anchor = s ? primaryOf(s) : null;
    if (!anchor) {
      const why = !d ? 'Waiting for the moment’s reading' : d.readingAt == null ? 'No reading yet at this moment'
        : !s ? 'No reading of SIM ' + dataSim + ' at this moment' : s.limited ? 'Limited service: emergency calls only' : 'No service';
      box.replaceChildren(el('p', 'sv-none', why));
      return;
    }
    const leg = anchor.rat === 'LTE' ? secondaryOf(s).find((x) => x.rat === 'NR') || null : null;
    const c = leg || anchor;
    const nr = c.rat === 'NR';
    const sim = s.slot + 1;
    const cell = (label, value) => {
      const box2 = el('div', 'sv-c');
      const b = el('b', value == null || value === '' ? 'dash' : null);
      if (value instanceof Node) b.append(value);
      else b.textContent = value == null || value === '' ? DASH : value;
      box2.append(el('span', null, label), b);
      return box2;
    };
    // NR without its SS levels (Android, some modems beside an LTE anchor): the CSI ones, named so.
    const csiPower = nr && c.rsrp == null && c.csiRsrp != null;
    const csiQuality = nr && c.sinr == null && c.csiSinr != null;
    const power = csiPower ? c.csiRsrp : c.rat === 'GSM' ? c.rssi ?? c.rsrp : c.rsrp ?? c.rssi;
    const powerLabel = csiPower ? 'CSI-RSRP' : nr ? 'SS-RSRP' : c.rat === 'LTE' ? 'RSRP' : c.rat === 'GSM' ? 'RxLev' : 'RSCP';
    const powerBar = tableBar(c.rat === 'GSM' ? 'RXLEV' : c.rat === 'UMTS' ? 'RSCP' : 'RSRP', power, c.rat, ' dBm');
    let quality;
    if (c.rat === 'GSM') {
      const ci = s.diag && s.diag.gsm && s.diag.gsm.ci != null ? s.diag.gsm.ci : c.sinr;
      quality = cell('C/I', ci != null ? number(ci, 1) + ' dB' : null);
    } else if (c.rat === 'UMTS') {
      quality = cell('Ec/No', tableBar('ECN0', c.rsrq, 'UMTS', ' dB'));
    } else {
      // The signal report's SINR (no root), not measured now: marked, as the cell table's note says.
      const value = csiQuality ? c.csiSinr : c.sinr;
      quality = cell(csiQuality ? 'CSI-SINR' : nr ? 'SS-SINR' : 'SINR', levelBar('SINR', value, value == null ? null : number(value, Number.isInteger(value) ? 0 : 1) + (!csiQuality && c.sinrReported ? '* dB' : ' dB'), c.rat));
    }
    const top = el('div', 'sv-row');
    top.append(
      cell(nr ? 'SSB-ARFCN' : { LTE: 'EARFCN', UMTS: 'UARFCN' }[c.rat] || 'ARFCN', c.arfcn),
      cell({ UMTS: 'PSC', GSM: 'BSIC' }[c.rat] || 'PCI', pciText(c.rat, c.pci)),
      cell(powerLabel, powerBar),
      quality,
    );
    const under = el('div', 'sv-row');
    under.append(
      cell('PLMN', anchor.mcc != null && anchor.mnc != null ? anchor.mcc + ' / ' + anchor.mnc : null),
      cell('Band', c.band),
      cell(areaLabel(anchor.rat), areaText(anchor.rat, anchor.tac)),
      cell(cellLabel(anchor.rat), cellText(anchor.rat, anchor.cellId, sim)),
    );
    box.replaceChildren(top, under);
    fitServing(box);
  }

  /** The panel's values too wide for their column set smaller, as the app's FitText. */
  function fitServing(box) {
    fitText([...box.querySelectorAll('.sv-c > b')].map((b) => b.querySelector('.bar') || b), FIT_LEAST);
  }

  /**
   * Texts too wide for their place set smaller, as the app's FitText, down to [least] of their size: all read first, then
   * all written (one layout).
   */
  function fitText(boxes, least) {
    // A bar's text is in the middle of it: what it needs is its text's own width (its overflow goes out to both sides).
    const needs = boxes.map((b) => (b.classList.contains('bar') && b.firstElementChild ? b.firstElementChild.scrollWidth : b.scrollWidth));
    const sizes = boxes.map((b, k) => (b.clientWidth && needs[k] > b.clientWidth + 0.5 ? [b.clientWidth / needs[k] * 0.97, parseFloat(getComputedStyle(b).fontSize)] : null));
    boxes.forEach((b, k) => {
      if (sizes[k]) b.style.fontSize = (sizes[k][1] * Math.max(least, sizes[k][0])).toFixed(2) + 'px';
    });
  }

  // ── The dots: a page a dot, the shown one in the accent; a tap goes to a dot's page, a finger along them from page to
  // page with its name over them (the app's PageDotsRow: one page per 13–20 px of the way, 190 px from first to last) ──
  function buildDots() {
    const cap = $('dcap');
    cap.replaceChildren();
    for (const [key, label] of pagerList()) {
      const dot = el('i');
      dot.dataset.tab = key;
      dot.setAttribute('role', 'tab');
      dot.setAttribute('aria-label', label);
      cap.append(dot);
    }
    markDots();
  }

  function markDots() {
    for (const dot of $('dcap').children) {
      const on = dot.dataset.tab === tab;
      dot.classList.toggle('on', on);
      dot.setAttribute('aria-selected', String(on));
    }
  }

  let tipTimer = 0;

  /** The shown page's name over its dot while a finger is on them; [show] false: gone a little later. */
  function dotTip(show) {
    const tip = $('dtip');
    clearTimeout(tipTimer);
    if (!show) {
      tipTimer = setTimeout(() => {
        if (matchMedia('(prefers-reduced-motion: reduce)').matches || !tip.animate) tip.hidden = true;
        else tip.animate([{ opacity: 1 }, { opacity: 0 }], { duration: 160, easing: 'ease-in' }).onfinish = () => { tip.hidden = true; };
      }, 650);
      return;
    }
    for (const running of tip.getAnimations()) running.cancel();
    const dot = $('dcap').querySelector('.on');
    if (!dot) return;
    tip.textContent = phoneTitle(tab);
    tip.hidden = false;
    const box = $('dots').getBoundingClientRect();
    const at = dot.getBoundingClientRect();
    const half = tip.offsetWidth / 2 + 8;
    const x = Math.max(half, Math.min(box.width - half, at.left + at.width / 2 - box.left));
    tip.style.left = x + 'px';
  }

  function wireDots() {
    const cap = $('dcap');
    let held = null;
    cap.addEventListener('pointerdown', (e) => {
      if (e.button !== 0) return;
      e.preventDefault();
      cap.setPointerCapture(e.pointerId);
      const list = pagerList().map(([k]) => k);
      const at = Math.max(0, list.indexOf(tab));
      held = { x: e.clientX, last: e.clientX, own: at, page: at, moved: false, list };
    });
    cap.addEventListener('pointermove', (e) => {
      if (!held) return;
      if (!held.moved) {
        if (Math.abs(e.clientX - held.x) < 4) return;
        held.moved = true;
        held.last = e.clientX;
        cap.classList.add('held');
        dotTip(true);
        return;
      }
      const n = held.list.length;
      const step = Math.max(13, Math.min(20, 190 / Math.max(1, n - 1)));
      held.own = Math.max(0, Math.min(n - 1, held.own + (e.clientX - held.last) / step));
      held.last = e.clientX;
      // A little past the half way to the next: one held on the border does not flicker.
      if (Math.abs(held.own - held.page) > 0.56) {
        held.page = Math.round(held.own);
        showTab(held.list[held.page]);
        dotTip(true);
      }
    });
    const up = (e) => {
      if (!held) return;
      const was = held;
      held = null;
      cap.classList.remove('held');
      if (!was.moved && e.type === 'pointerup') {
        // A tap: the dot nearest to it.
        let best = -1;
        let far = Infinity;
        [...cap.children].forEach((dot, i) => {
          const r = dot.getBoundingClientRect();
          const d = Math.abs(r.left + r.width / 2 - e.clientX);
          if (d < far) {
            far = d;
            best = i;
          }
        });
        if (best >= 0 && was.list[best]) showTab(was.list[best]);
        dotTip(true);
      }
      dotTip(false);
    };
    cap.addEventListener('pointerup', up);
    cap.addEventListener('pointercancel', up);
  }

  // ── A finger across a page turns it, as the app's pager: the page follows it (held back at the ends), then goes out to
  // that side as the next comes in, or springs back. So do two fingers across a trackpad and a drag with the mouse (a
  // phone's layout on a computer). Not where something else takes the gesture sideways. ──
  /** The page shown, as a finger moves it: [shift] px aside, fading the further it goes. */
  function holdPage(view, shift, width) {
    view.style.transform = 'translateX(' + shift.toFixed(1) + 'px)';
    view.style.opacity = String(1 - Math.min(0.55, Math.abs(shift) / width));
  }

  /** Let go short of a turn: the page springs back. */
  function springBack(view) {
    const from = { transform: view.style.transform || 'none', opacity: view.style.opacity || '1' };
    view.style.transform = '';
    view.style.opacity = '';
    if (!view.animate || matchMedia('(prefers-reduced-motion: reduce)').matches) return;
    view.animate([from, { transform: 'none', opacity: 1 }], { duration: 220, easing: 'cubic-bezier(.2, 0, 0, 1)' });
  }

  /** A turn: the page goes on out to the side it was moved to ([sign]), and [key]'s comes in from the other. */
  function turnPage(view, sign, key) {
    const width = $('views').clientWidth || 1;
    const go = () => {
      for (const running of view.getAnimations()) running.cancel();
      view.style.transform = '';
      view.style.opacity = '';
      showTab(key, true);
    };
    if (!view.animate || matchMedia('(prefers-reduced-motion: reduce)').matches) return go();
    const from = { transform: view.style.transform || 'none', opacity: view.style.opacity || '1' };
    view.animate([from, { transform: 'translateX(' + sign * Math.min(width * 0.32, 130) + 'px)', opacity: 0 }],
      { duration: 110, easing: 'cubic-bezier(.4, 0, 1, 1)', fill: 'forwards' }).onfinish = go;
  }

  function wireSwipe() {
    const views = $('views');
    let g = null;
    let swipedAt = 0;
    const takenSideways = (target) => {
      if (target.closest('.timeline, .inbox, .mapbox, input, textarea, select, .po, .sigfilter')) return true;
      for (let node = target; node && node !== views; node = node.parentElement) {
        if (node.scrollWidth > node.clientWidth + 1 && /auto|scroll/.test(getComputedStyle(node).overflowX)) return true;
      }
      return false;
    };
    const turnable = () => layout === 'narrow' && !SECTIONS.has(tab);
    const shownView = () => $('v-' + (pageOf(tab) ? 'pg' : tab));
    views.addEventListener('pointerdown', (e) => {
      g = null;
      if (!turnable() || !e.isPrimary || (e.pointerType === 'mouse' && e.button !== 0) || takenSideways(e.target)) return;
      g = { id: e.pointerId, mouse: e.pointerType === 'mouse', x: e.clientX, y: e.clientY, on: false, samples: [[e.clientX, performance.now()]] };
    });
    views.addEventListener('pointermove', (e) => {
      if (!g || e.pointerId !== g.id) return;
      const dx = e.clientX - g.x;
      const dy = e.clientY - g.y;
      if (!g.on) {
        if (Math.abs(dy) > 10 && Math.abs(dy) >= Math.abs(dx)) {
          g = null;
          return;
        }
        if (Math.abs(dx) < 12 || Math.abs(dx) < Math.abs(dy) * 1.3) return;
        g.on = true;
        g.from = e.clientX;
        g.list = pagerList().map(([k]) => k);
        g.at = g.list.indexOf(tab);
        g.view = shownView();
        for (const running of g.view.getAnimations()) running.cancel();
        try { views.setPointerCapture(e.pointerId); } catch (err) { /* gone already */ }
        // A mouse dragged across text would select it.
        if (g.mouse) {
          window.getSelection().removeAllRanges();
          document.body.classList.add('swiping');
        }
      }
      const d = e.clientX - g.from;
      const next = g.at - Math.sign(d);
      // No page that way: held back, as at the pager's ends.
      g.d = d;
      g.samples.push([e.clientX, performance.now()]);
      if (g.samples.length > 5) g.samples.shift();
      holdPage(g.view, next < 0 || next >= g.list.length ? d * 0.25 : d, views.clientWidth || 1);
    });
    const end = (e) => {
      if (!g || e.pointerId !== g.id) return;
      const was = g;
      g = null;
      document.body.classList.remove('swiping');
      if (!was.on) return;
      swipedAt = performance.now();
      const width = views.clientWidth || 1;
      const [x0, t0] = was.samples[0];
      const [x1, t1] = was.samples[was.samples.length - 1];
      const speed = t1 > t0 ? (x1 - x0) / (t1 - t0) : 0;
      const next = was.at - Math.sign(was.d || 0);
      const turn = e.type === 'pointerup' && next >= 0 && next < was.list.length && was.d &&
        (Math.abs(was.d) > width * 0.22 || (Math.abs(speed) > 0.35 && Math.sign(speed) === Math.sign(was.d)));
      if (turn) turnPage(was.view, Math.sign(was.d), was.list[next]);
      else springBack(was.view);
    };
    views.addEventListener('pointerup', end);
    views.addEventListener('pointercancel', end);
    // The click that ends a swipe is not a tap on what it began on.
    views.addEventListener('click', (e) => {
      if (performance.now() - swipedAt < 350) {
        e.stopPropagation();
        e.preventDefault();
      }
    }, true);

    // Two fingers across a trackpad (or a sideways wheel): the page follows them and turns once they have gone far
    // enough; the rest of that stroke, its momentum too, turns no more. A stroke that began scrolling something sideways
    // (a wide table) stays that one's to its end.
    let w = null;
    const wheelEnd = () => {
      if (w && w.view && !w.done) springBack(w.view);
      w = null;
    };
    const canScroll = (target, dx) => {
      for (let node = target; node && node !== views; node = node.parentElement) {
        if (node.scrollWidth <= node.clientWidth + 1 || !/auto|scroll/.test(getComputedStyle(node).overflowX)) continue;
        if (dx > 0 ? node.scrollLeft + node.clientWidth < node.scrollWidth - 1 : node.scrollLeft > 0) return true;
      }
      return false;
    };
    views.addEventListener('wheel', (e) => {
      if (!turnable() || e.ctrlKey) return;
      const dx = e.deltaMode === 1 ? e.deltaX * 16 : e.deltaX;
      const dy = e.deltaMode === 1 ? e.deltaY * 16 : e.deltaY;
      if (!w) {
        if (!dx || Math.abs(dx) <= Math.abs(dy) * 1.2 || e.target.closest('.timeline, .inbox, .mapbox')) return;
        w = { own: !canScroll(e.target, dx), acc: 0, done: false };
        if (w.own) {
          w.list = pagerList().map(([k]) => k);
          w.at = w.list.indexOf(tab);
          w.view = shownView();
          for (const running of w.view.getAnimations()) running.cancel();
        }
      }
      clearTimeout(w.timer);
      w.timer = setTimeout(wheelEnd, 180);
      if (!w.own) return;
      // Not the browser's: no page scrolled sideways, no going back in its history.
      e.preventDefault();
      if (w.done) return;
      w.acc -= dx;
      const width = views.clientWidth || 1;
      const next = w.at - Math.sign(w.acc);
      const edge = next < 0 || next >= w.list.length;
      holdPage(w.view, edge ? w.acc * 0.25 : w.acc, width);
      if (!edge && Math.abs(w.acc) > Math.min(width * 0.28, 120)) {
        w.done = true;
        swipedAt = performance.now();
        turnPage(w.view, Math.sign(w.acc), w.list[next]);
      }
    }, { passive: false });
  }

  // ── The floating bar: the pages, the map, Summary; its gear opens Customization. Its lens goes to the section shown ──
  function markFnav(still) {
    const fnav = $('fnav');
    if (fnav.hidden) return;
    const section = tab === 'map' ? 'map' : tab === 'sum' ? 'info' : 'pages';
    fnav.querySelector('[data-sec="map"]').hidden = !hasMap;
    fnav.querySelector('[data-sec="info"]').hidden = !tabList().some(([k]) => k === 'sum');
    let on = null;
    for (const b of fnav.querySelectorAll('button[data-sec]')) {
      const is = b.dataset.sec === section;
      b.classList.toggle('on', is);
      if (b.dataset.sec !== 'gear') b.setAttribute('aria-pressed', String(is));
      if (is) on = b;
    }
    const lens = $('lens');
    if (!on) return;
    lens.classList.toggle('still', !!still);
    lens.style.transform = 'translateX(' + on.offsetLeft + 'px)';
    if (still) requestAnimationFrame(() => lens.classList.remove('still'));
  }

  function wireFnav() {
    for (const b of $('fnav').querySelectorAll('button[data-sec]')) {
      b.addEventListener('click', () => {
        const section = b.dataset.sec;
        if (section === 'gear') return openCustom();
        if (section === 'map') return showTab('map');
        if (section === 'info') return showTab('sum');
        const list = pagerList().map(([k]) => k);
        // Back to the page left, else the cell table, as the app's pager opens.
        showTab(list.includes(lastPage) ? lastPage : list.includes('mod') ? 'mod' : list[0]);
      });
    }
  }

  // ── The ⋯ menu (the head's buttons on a phone: the file, the app, what's new) and the pages' menu under their title ──
  function popMenu(menu, show, origin) {
    const quick = matchMedia('(prefers-reduced-motion: reduce)').matches || !menu.animate;
    for (const running of menu.getAnimations()) running.cancel();
    if (show) {
      menu.hidden = false;
      if (!quick) menu.animate([{ opacity: 0, transform: 'translateY(-6px) scale(.97)' }, { opacity: 1, transform: 'none' }], { duration: 170, easing: 'cubic-bezier(.2, 0, 0, 1)' });
    } else if (!menu.hidden) {
      if (quick) menu.hidden = true;
      else menu.animate([{ opacity: 1 }, { opacity: 0, transform: 'translateY(-4px) scale(.98)' }], { duration: 120, easing: 'cubic-bezier(.4, 0, 1, 1)' }).onfinish = () => { menu.hidden = true; };
    }
    if (origin) origin.setAttribute('aria-expanded', String(show));
  }

  function menuItem(label, note, act) {
    const b = el('button', null);
    b.type = 'button';
    b.setAttribute('role', 'menuitem');
    b.append(el('span', null, label));
    if (note) b.append(el('small', null, note));
    b.addEventListener('click', () => {
      closePhoneMenus();
      act();
    });
    return b;
  }

  function moreMenu(open) {
    const menu = $('moremenu');
    const button = $('more-b');
    const show = open != null ? open : menu.hidden || !!menu.getAnimations().length;
    if (show) {
      pagesMenu(false);
      const head = el('div', 'mm-h');
      head.append(el('b', null, log.device || 'Modem log'), el('span', null, metaLine));
      if (log.anonymous) head.append(el('span', 'anon', 'Anonymous'));
      const items = [head, menuItem('Download', '.mlog', downloadLog)];
      if (hasReadings) items.push(menuItem('Statistics', '.csv', statsCsv), menuItem('Report', '.pdf', printReport));
      if (hasMap) items.push(menuItem('Track with readings', '.csv', trackCsv), menuItem('Track', '.gpx', trackGpx), menuItem('Track in the map’s colours', '.kml', trackKml));
      if (ANDROID) items.push(menuItem('Open in Efira', null, () => $('app-open').click()));
      items.push(menuItem('What’s new', 'v' + VIEWER, openNews), menuItem('Close log', null, closeLog));
      menu.replaceChildren(...items);
      const r = button.getBoundingClientRect();
      menu.style.top = Math.round(r.bottom + 6) + 'px';
      menu.style.right = Math.max(8, Math.round(window.innerWidth - r.right)) + 'px';
      menu.style.left = '';
    }
    popMenu(menu, show, button);
    if (show) menu.querySelector('button').focus({ preventScroll: true });
  }

  function pagesMenu(open) {
    const menu = $('pgmenu');
    const button = $('pgt-b');
    const show = open != null ? open : menu.hidden || !!menu.getAnimations().length;
    if (show) {
      moreMenu(false);
      const set = hasReadings ? setAt(dataSim, moment) : null;
      const there = new Set(set ? setPages(set) : []);
      const items = pagerList().map(([key, , count]) => {
        const b = menuItem(phoneTitle(key), count != null ? count.toLocaleString('en') : null, () => showTab(key));
        const app = TAB_APPS[key];
        b.classList.toggle('cur', key === tab);
        b.classList.toggle('off', !!set && !!app && (!there.has(app) || callOver(app, dataSim, moment)));
        return b;
      });
      menu.replaceChildren(...items);
      menu.hidden = false;
      const r = button.getBoundingClientRect();
      const w = menu.offsetWidth;
      menu.style.top = Math.round(r.bottom + 6) + 'px';
      menu.style.left = Math.round(Math.max(12, Math.min(window.innerWidth - w - 12, r.left + r.width / 2 - w / 2))) + 'px';
      menu.style.right = 'auto';
      const cur = menu.querySelector('.cur');
      if (cur) menu.scrollTop = Math.max(0, cur.offsetTop - menu.clientHeight / 2 + cur.offsetHeight / 2);
    }
    popMenu(menu, show, button);
    if (show) (menu.querySelector('.cur') || menu.querySelector('button')).focus({ preventScroll: true });
  }

  function closePhoneMenus() {
    if (!$('moremenu').hidden) moreMenu(false);
    if (!$('pgmenu').hidden) pagesMenu(false);
  }


  // ── The replay bar swiped away to a side, as the app's StashedPopup (iOS's picture in picture): it follows the finger,
  // up and down too; let go past half its way or thrown, it goes over the edge, its room closes and a tab is left there
  // at the height it was let go of; a tap on the tab or a pull of it brings the bar back to its place ──
  /** iOS's spring of picture in picture (damping 0.82, response 0.48 s); the room's and the tab's without a bounce. */
  const STASH_K = 171;
  const STASH_C = 2 * 0.82 * Math.sqrt(STASH_K);
  const ROOM_C = 2 * Math.sqrt(STASH_K);
  const TAB_K = 439;
  const TAB_C = 2 * Math.sqrt(TAB_K);
  /** How far the tab sticks out of the edge, how tall it is; how far past the edge (or back past its place) the bar runs. */
  const TAB_W = 28;
  const TAB_H = 80;
  const st = { side: 0, out: 0, vOut: 0, outTo: 0, y: 0, vY: 0, yTo: 0, loose: false, room: 1, vRoom: 0, tab: 0, vTab: 0, tabTo: 0, held: false, from: 0, wanted: 0, frame: 0, last: 0 };

  /** Where the bar is laid out, px in the page: its place's top is the floating bar's top less its height. */
  function stashBox() {
    const app = $('app').getBoundingClientRect();
    const player = $('player');
    const w = player.offsetWidth || 1;
    const h = player.offsetHeight || 1;
    const left = player.offsetLeft;
    return { w, h, left, place: $('fnav').getBoundingClientRect().top - app.top - h, right: Math.max(1, app.width - left), back: Math.max(1, left + w), app };
  }

  function travel(g, out) {
    return out < 0 ? g.back : g.right;
  }

  /** How far past its end the spring carried it: freely 6 px, then slowed down to 13 at most (the app's pastEnd). */
  function pastEnd(over) {
    return over <= 6 ? over : 6 + 7 * (1 - Math.exp(-(over - 6) / 7));
  }

  /** How far the bar's left edge is off its place, px. */
  function stashX(g) {
    const way = Math.abs(st.out) * travel(g, st.out);
    const all = travel(g, st.out);
    const x = way > all ? all + pastEnd(way - all) : st.out * st.from < 0 ? pastEnd(way) : way;
    return x * Math.sign(st.out);
  }

  function stashApply() {
    const player = $('player');
    const tab = $('p-tab');
    if (layout !== 'narrow') {
      player.style.transform = '';
      player.style.removeProperty('--veil');
      player.style.removeProperty('--haze');
      tab.hidden = true;
      return;
    }
    const g = stashBox();
    const x = stashX(g);
    const top = st.loose ? st.y - g.h / 2 : g.place + st.y;
    const dy = top - g.place;
    player.style.transform = Math.abs(x) > 0.01 || Math.abs(dy) > 0.01 ? 'translate(' + x.toFixed(2) + 'px, ' + dy.toFixed(2) + 'px)' : '';
    // Going over the edge, what is on the bar blurs and then fades into its glass (the app's haze and veil).
    const over = (Math.abs(x) - Math.max(0, travel(g, st.out) - g.w)) / g.w;
    const veil = Math.max(0, Math.min(1, (over - 0.18) / 0.7));
    const haze = Math.max(0, Math.min(1, (over - 0.1) / 0.8));
    if (haze > 0) {
      player.style.setProperty('--veil', (1 - veil).toFixed(3));
      player.style.setProperty('--haze', 'blur(' + (12 * haze).toFixed(1) + 'px)');
    } else {
      player.style.removeProperty('--veil');
      player.style.removeProperty('--haze');
    }
    $('app').style.setProperty('--room', (g.h * st.room).toFixed(2) + 'px');
    const shown = st.tab;
    tab.hidden = !(st.side !== 0 || shown > 0.001);
    if (tab.hidden) return;
    const right = st.out > 0;
    tab.classList.toggle('right', right);
    tab.classList.toggle('left', !right);
    // Out of the bar's inner edge as far as [shown]; the rest of it lies under the bar, over the edge.
    const reach = TAB_W * shown;
    const lx = right ? g.left + x - reach : g.left + x + g.w + reach - tab.offsetWidth;
    tab.style.transform = 'translate(' + lx.toFixed(2) + 'px, ' + (top + g.h / 2 - TAB_H / 2).toFixed(2) + 'px)';
    tab.style.opacity = String(Math.min(1, shown * 1.5));
  }

  /** The tab comes out as the edge is near, and goes in as the bar leaves it: the faster the bar, the earlier. */
  function tabFor(g) {
    const all = travel(g, st.out);
    const speed = st.held ? 0 : st.vOut * st.side * all;
    const near = st.out !== 0 && (1 - Math.abs(st.out)) * all < 50 + Math.max(0, speed - 550) * 0.05;
    st.tabTo = near ? 1 : 0;
  }

  function spring(value, speed, target, k, c, dt) {
    let x = value;
    let v = speed;
    for (let t = dt; t > 1e-6; t -= 1 / 240) {
      const h = Math.min(t, 1 / 240);
      v += (-k * (x - target) - c * v) * h;
      x += v * h;
    }
    return [x, v];
  }

  function stashStep(dt) {
    const g = stashBox();
    if (!st.held) {
      [st.out, st.vOut] = spring(st.out, st.vOut, st.outTo, STASH_K, STASH_C, dt);
      [st.y, st.vY] = spring(st.y, st.vY, st.yTo, STASH_K, STASH_C, dt);
      tabFor(g);
    }
    const roomTo = st.side === 0 ? 1 : 0;
    [st.room, st.vRoom] = spring(st.room, st.vRoom, roomTo, STASH_K, ROOM_C, dt);
    st.room = Math.max(0, Math.min(1, st.room));
    [st.tab, st.vTab] = spring(st.tab, st.vTab, st.tabTo, TAB_K, TAB_C, dt);
    st.tab = Math.max(0, Math.min(1, st.tab));
    const all = travel(g, st.out);
    const moving = !st.held && (Math.abs(st.out - st.outTo) * all > 0.1 || Math.abs(st.vOut) * all > 2 || Math.abs(st.y - st.yTo) > 0.1 || Math.abs(st.vY) > 2);
    return moving || Math.abs(st.room - roomTo) > 0.0005 || Math.abs(st.tab - st.tabTo) > 0.0005;
  }

  /** Frame after frame until all is there. */
  function stashRun() {
    if (st.frame) return;
    if (matchMedia('(prefers-reduced-motion: reduce)').matches) {
      if (!st.held) {
        st.out = st.outTo;
        st.y = st.yTo;
        st.tabTo = st.side !== 0 ? 1 : 0;
      }
      st.room = st.side === 0 ? 1 : 0;
      st.tab = st.tabTo;
      stashApply();
      return;
    }
    st.last = performance.now();
    const tick = (now) => {
      const dt = Math.min(0.05, Math.max(0, (now - st.last) / 1000));
      st.last = now;
      const going = stashStep(dt);
      if (!going) {
        st.room = st.side === 0 ? 1 : 0;
        st.tab = st.tabTo;
        if (!st.held) {
          st.out = st.outTo;
          st.y = st.yTo;
          st.vOut = st.vY = 0;
          st.from = 0;
        }
        st.frame = 0;
        stashApply();
        return;
      }
      stashApply();
      st.frame = requestAnimationFrame(tick);
    };
    st.frame = requestAnimationFrame(tick);
  }

  /** Where a bar let go of goes: 0 to its place, ±1 over an edge (a throw counts as the way it would still go; the app's sideAfter). */
  function sideAfter(out, speed, from) {
    const thrown = out + speed * 0.2;
    const goes = (side) => thrown * side > (from === side ? 0.85 : 0.45) && out * side > 0;
    return goes(1) ? 1 : goes(-1) ? -1 : 0;
  }

  function stashGrab() {
    const g = stashBox();
    st.held = true;
    st.out = stashX(g) / travel(g, st.out);
    st.from = 0;
    st.vOut = 0;
    st.vY = 0;
  }

  function stashSettle(outTo, yTo, vx, vy) {
    const g = stashBox();
    st.held = false;
    st.from = outTo === 0 ? Math.sign(st.out) : 0;
    st.outTo = outTo;
    st.yTo = yTo;
    st.vOut = vx / travel(g, outTo || st.out);
    st.vY = vy;
    stashRun();
  }

  /** Back to its place at the bottom, whatever height it was tucked at. */
  function stashBack(vx = 0, vy = 0) {
    if (st.side === 0 && st.out === 0 && st.y === 0 && !st.held) return;
    const g = stashBox();
    if (st.loose) {
      st.y = st.y - g.h / 2 - g.place;
      st.loose = false;
    }
    st.side = 0;
    stashSettle(0, 0, vx, vy);
  }

  function stashTuck(to, vx, vy) {
    const g = stashBox();
    if (!st.loose) {
      st.y = g.place + st.y + g.h / 2;
      st.loose = true;
    }
    st.side = to;
    // On the way the finger had it going; between the page's top and the bars that stay.
    st.wanted = st.y + vy * 0.1;
    const head = $('serving').hidden ? $('app-head') : $('serving');
    const topmost = head.getBoundingClientRect().bottom - g.app.top + 8 + TAB_H / 2;
    const dots = $('dots');
    const lowest = $('fnav').getBoundingClientRect().top - g.app.top - (dots.hidden ? 0 : dots.offsetHeight) - 8 - TAB_H / 2;
    stashSettle(to, Math.max(topmost, Math.min(lowest, st.wanted)), vx, vy);
  }

  function stashRelease(vx, vy) {
    const g = stashBox();
    st.held = false;
    const to = sideAfter(st.out, vx / travel(g, st.out), st.side);
    if (to === 0) stashBack(vx, vy);
    else stashTuck(to, vx, vy);
  }

  /** In its place at once (a wider window, or the log gone). */
  function stashReset() {
    cancelAnimationFrame(st.frame);
    Object.assign(st, { side: 0, out: 0, vOut: 0, outTo: 0, y: 0, vY: 0, yTo: 0, loose: false, room: 1, vRoom: 0, tab: 0, vTab: 0, tabTo: 0, held: false, from: 0, frame: 0 });
    stashApply();
  }

  /**
   * A finger on the bar (not on its timeline, which drags itself) taken sideways, or on the tab any way: from then on the
   * bar follows it, up and down as well; let go, it goes over an edge or back. A tap on the tab brings it back.
   */
  function wireStash() {
    const player = $('player');
    const tab = $('p-tab');
    let drag = null;
    let draggedAt = 0;
    const begin = (e, onTab) => {
      if (layout !== 'narrow' || !e.isPrimary || (e.pointerType === 'mouse' && e.button !== 0)) return;
      if (!onTab && e.target.closest('.timeline')) return;
      drag = { id: e.pointerId, el: onTab ? tab : player, onTab, x: e.clientX, y: e.clientY, lastX: e.clientX, lastY: e.clientY, taken: false, samples: [[e.clientX, e.clientY, performance.now()]] };
    };
    const move = (e) => {
      if (!drag || e.pointerId !== drag.id) return;
      if (!drag.taken) {
        const dx = e.clientX - drag.x;
        const dy = e.clientY - drag.y;
        if (Math.hypot(dx, dy) < (drag.onTab ? 4 : 8)) return;
        if (!drag.onTab && Math.abs(dx) <= Math.abs(dy)) {
          drag = null;
          return;
        }
        drag.taken = true;
        drag.lastX = e.clientX;
        drag.lastY = e.clientY;
        try { drag.el.setPointerCapture(e.pointerId); } catch (err) { /* gone already */ }
        stashGrab();
        return;
      }
      const g = stashBox();
      st.out = Math.max(-1.15, Math.min(1.15, st.out + (e.clientX - drag.lastX) / travel(g, st.out)));
      st.y += e.clientY - drag.lastY;
      drag.lastX = e.clientX;
      drag.lastY = e.clientY;
      drag.samples.push([e.clientX, e.clientY, performance.now()]);
      if (drag.samples.length > 6) drag.samples.shift();
      tabFor(g);
      stashApply();
      stashRun();
    };
    const end = (e) => {
      if (!drag || e.pointerId !== drag.id) return;
      const was = drag;
      drag = null;
      if (!was.taken) return;
      draggedAt = performance.now();
      // A finger still for a moment before it is lifted throws nothing.
      const [x0, y0, t0] = was.samples[0];
      const [x1, y1, t1] = was.samples[was.samples.length - 1];
      const still = performance.now() - t1 > 60;
      const s = t1 > t0 && !still ? 1000 / (t1 - t0) : 0;
      stashRelease((x1 - x0) * s, (y1 - y0) * s);
    };
    for (const el of [player, tab]) {
      el.addEventListener('pointerdown', (e) => begin(e, el === tab));
      el.addEventListener('pointermove', move);
      el.addEventListener('pointerup', end);
      el.addEventListener('pointercancel', end);
      // The click that ends a drag is not a tap on what it began on.
      el.addEventListener('click', (e) => {
        if (performance.now() - draggedAt < 350) {
          e.stopPropagation();
          e.preventDefault();
        }
      }, true);
    }
    tab.addEventListener('click', () => stashBack());
    new ResizeObserver(() => { if (layout === 'narrow') stashApply(); }).observe(player);
  }

  function wirePhone() {
    wireStash();
    wireDots();
    wireSwipe();
    wireFnav();
    $('more-b').addEventListener('click', () => moreMenu());
    $('pgt-b').addEventListener('click', () => pagesMenu());
    document.addEventListener('pointerdown', (e) => {
      if (!$('moremenu').hidden && !e.target.closest('#moremenu, #more-b')) moreMenu(false);
      if (!$('pgmenu').hidden && !e.target.closest('#pgmenu, #pgt-b')) pagesMenu(false);
    });
    document.addEventListener('keydown', (e) => {
      if (e.key !== 'Escape') return;
      const open = !$('moremenu').hidden ? 'more-b' : !$('pgmenu').hidden ? 'pgt-b' : null;
      if (!open) return;
      e.stopImmediatePropagation();
      closePhoneMenus();
      $(open).focus();
    }, true);
  }

  // ── The moment: one for every part of the page, moved by the player ──
  let frame = 0;

  function setMoment(at) {
    moment = Math.max(start, Math.min(end, at));
    if (playing) reanchor();
    changed();
  }

  function changed() {
    if (frame) return;
    frame = requestAnimationFrame(() => {
      frame = 0;
      render();
    });
  }

  function render() {
    drawPlayer();
    markTabModes();
    if (tab === 'sig') sigList.follow();
    if (tab === 'ev') evList.follow();
    if (tab === 'ch') drawCharts();
    if (pageShown()) drawPageCharts();
    if (mapShown()) mapMoment();
    if (tab === 'in') inMoment(false);
    if (modemShown() || pageShown() || servingShown()) askMoment(false);
  }

  // ── The player ───────────────────────────────────────────────────────
  const SPEEDS = [1, 2, 5, 10, 30, 60];
  const PLAY = 'M8 5.5v13a1 1 0 0 0 1.5.86l10.4-6.5a1 1 0 0 0 0-1.72L9.5 4.64A1 1 0 0 0 8 5.5z';
  const PAUSE = 'M7 5h3.5v14H7zM13.5 5H17v14h-3.5z';
  // Playing, the moment is where the clock says from when it last started (or was moved, or sped up): the speed
  // holds whatever the frame rate (a tab in the background gets a frame a second).
  let anchorMoment = 0;
  let anchorTime = 0;

  function reanchor() {
    anchorMoment = moment;
    anchorTime = performance.now();
  }

  function play() {
    if (moment >= end) moment = start;
    playing = true;
    reanchor();
    updatePlayButton();
    requestAnimationFrame(tick);
  }

  function pause() {
    if (!playing) return;
    // Where the clock had got to, not the last frame drawn (frames may be a second apart in the background).
    moment = Math.min(end, anchorMoment + Math.max(0, performance.now() - anchorTime) * speed);
    playing = false;
    updatePlayButton();
    changed();
  }

  function tick(now) {
    if (!playing) return;
    moment = Math.min(end, anchorMoment + Math.max(0, now - anchorTime) * speed);
    if (moment >= end) pause();
    render();
    if (playing) requestAnimationFrame(tick);
  }

  function updatePlayButton() {
    $('p-tab').style.setProperty('--hue', playing ? (matchMedia('(prefers-color-scheme: dark)').matches ? '26%' : '20%') : '0%');
    $('p-icon').setAttribute('d', playing ? PAUSE : PLAY);
    $('p-play').setAttribute('aria-label', playing ? 'Pause' : 'Play');
    $('p-play').title = (playing ? 'Pause' : 'Play') + ' (Space)';
  }

  function step(direction, ms) {
    pause();
    if (ms) return setMoment(moment + direction * ms);
    const i = upTo(stepTimes, moment);
    const next = direction > 0 ? stepTimes[i] : stepTimes[(stepTimes[i - 1] === moment ? i - 2 : i - 1)];
    if (next != null) setMoment(next);
  }

  function setSpeed(next) {
    speed = next;
    reanchor();
    $('p-speed').textContent = speed + '×';
  }

  $('p-play').addEventListener('click', () => (playing ? pause() : play()));
  $('p-prev').addEventListener('click', () => step(-1));
  $('p-next').addEventListener('click', () => step(1));
  $('p-speed').addEventListener('click', () => setSpeed(SPEEDS[(SPEEDS.indexOf(speed) + 1) % SPEEDS.length]));
  document.addEventListener('keydown', (e) => {
    if (!log || !$('sheet').hidden || layerUp($('news')) || layerUp($('custom'))) return;
    const target = e.target;
    if (target && target.closest && target.closest('input, textarea, select')) return;
    if (e.key === ' ') {
      e.preventDefault();
      playing ? pause() : play();
    } else if (e.key === 'ArrowLeft' || e.key === 'ArrowRight') {
      e.preventDefault();
      step(e.key === 'ArrowRight' ? 1 : -1, e.shiftKey ? 10_000 : 0);
    } else if (e.key === '[' || e.key === ']') {
      const i = SPEEDS.indexOf(speed) + (e.key === ']' ? 1 : -1);
      setSpeed(SPEEDS[Math.max(0, Math.min(SPEEDS.length - 1, i))]);
    } else if (e.key === 'Home' || e.key === 'End') {
      e.preventDefault();
      pause();
      setMoment(e.key === 'Home' ? start : end);
    }
  });

  let stripCache = null;

  function drawPlayer() {
    const now = $('p-now');
    now.textContent = clock(moment);
    if (layout === 'narrow') {
      // As the app's replay bar: the moment, and how far into the log of how long at the right.
      if (!log.anonymous) now.append(el('small', null, dayFormat.format(moment).split(',')[0]));
      $('p-dur').textContent = position(moment - start) + ' / ' + position(end - start);
    } else {
      now.append(el('small', null, position(moment - start) + (log.anonymous ? '' : ' · ' + dayFormat.format(moment).split(',')[0])));
      $('p-dur').textContent = position(end - start);
    }
    const box = $('timeline');
    const canvas = box.querySelector('canvas');
    const w = box.clientWidth;
    const h = box.clientHeight;
    if (!w) return;
    const dpr = window.devicePixelRatio || 1;
    if (canvas.width !== Math.round(w * dpr) || canvas.height !== Math.round(h * dpr)) {
      canvas.width = Math.round(w * dpr);
      canvas.height = Math.round(h * dpr);
    }
    if (!stripCache || stripCache.w !== w || stripCache.h !== h || stripCache.dpr !== dpr) stripCache = buildStrip(w, h, dpr);
    const ctx = canvas.getContext('2d');
    ctx.setTransform(1, 0, 0, 1, 0, 0);
    ctx.clearRect(0, 0, canvas.width, canvas.height);
    ctx.drawImage(stripCache.canvas, 0, 0);
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    const look = getComputedStyle(document.documentElement);
    const accent = look.getPropertyValue('--accent').trim();
    const x = (moment - start) / (end - start) * w;
    ctx.fillStyle = look.getPropertyValue('--tint').trim();
    ctx.beginPath();
    ctx.roundRect(0, 8, Math.max(0, x), h - 16, 6);
    ctx.fill();
    ctx.strokeStyle = accent;
    ctx.lineWidth = 2;
    ctx.beginPath();
    ctx.moveTo(x, 4);
    ctx.lineTo(x, h - 4);
    ctx.stroke();
    ctx.fillStyle = accent;
    ctx.beginPath();
    ctx.arc(x, 5, 4, 0, 2 * Math.PI);
    ctx.fill();
  }

  /**
   * The timeline's still part: a strip of the picked SIM's signal in the app's legend colours along the bottom (where
   * the coverage was good, where it fell), and a tick an event over it, as the app's player marks them.
   */
  function buildStrip(w, h, dpr) {
    const canvas = document.createElement('canvas');
    canvas.width = Math.round(w * dpr);
    canvas.height = Math.round(h * dpr);
    const ctx = canvas.getContext('2d');
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    const look = getComputedStyle(document.documentElement);
    ctx.fillStyle = look.getPropertyValue('--well').trim();
    ctx.beginPath();
    ctx.roundRect(0, 8, w, h - 16, 6);
    ctx.fill();
    const c = columns(dataSim);
    if (c) {
      for (let x = 0; x < w; x += 2) {
        const at = start + (x + 1) / w * (end - start);
        const i = nearestIndex(c, at);
        if (i < 0) continue;
        const value = trackValue(c, i, 'rsrp');
        if (!value) continue;
        ctx.fillStyle = trackColor('rsrp', value, dataSim);
        ctx.fillRect(x, h - 14, 2, 4);
      }
    }
    ctx.strokeStyle = look.getPropertyValue('--muted').trim();
    ctx.globalAlpha = 0.5;
    ctx.lineWidth = 1;
    ctx.beginPath();
    let lastX = -2;
    for (const e of events) {
      const x = Math.round((e.at - start) / (end - start) * w) + 0.5;
      if (x - lastX < 2) continue;
      lastX = x;
      ctx.moveTo(x, 12);
      ctx.lineTo(x, h - 17);
    }
    ctx.stroke();
    ctx.globalAlpha = 1;
    return { canvas, w, h, dpr };
  }

  (function wireTimeline() {
    const box = $('timeline');
    const tt = $('tt');
    let dragging = false;
    const at = (e) => start + Math.max(0, Math.min(1, e.offsetX / box.clientWidth)) * (end - start);
    box.addEventListener('pointerdown', (e) => {
      dragging = true;
      box.setPointerCapture(e.pointerId);
      setMoment(at(e));
    });
    box.addEventListener('pointermove', (e) => {
      if (dragging) setMoment(at(e));
      if (e.pointerType !== 'mouse' && !dragging) return;
      tt.hidden = false;
      tt.textContent = clock(at(e)).slice(0, 8) + ' · ' + position(at(e) - start);
      tt.style.left = Math.max(44, Math.min(box.clientWidth - 44, e.offsetX)) + 'px';
    });
    const stop = () => {
      dragging = false;
    };
    box.addEventListener('pointerup', (e) => {
      stop();
      if (e.pointerType !== 'mouse') tt.hidden = true;
    });
    box.addEventListener('pointercancel', stop);
    box.addEventListener('pointerleave', () => { tt.hidden = true; });
  })();

  // ── Lists: drawn only where in sight; the moment's row marked, the rows after it faint ──
  /**
   * A list of [items] (each with `at`) in [scroll], rows of the height in CSS var [height] made by [row]. Following
   * the moment it keeps the moment's row in sight; a turn of the wheel, a swipe, the keys leave it where the person
   * put it, and «Back to the moment» brings it back.
   */
  /**
   * A list drawn only where it is in sight. Rows of one height (the CSS variable [height]), or with [sizer] each its own:
   * where every row begins is worked out for the width the list has (again when the width changes, or the fonts come).
   */
  /**
   * A list of rows in time, only those in sight laid out. [newestFirst]: whether the newest go on top (the app's
   * «Newest: On top»); the row at the moment is marked, the ones after it faint, either way.
   */
  function makeList(scroll, inner, height, row, back, sizer, newestFirst) {
    const list = { items: [], times: [], now: -1, following: true, painted: [-1, -1], emptyText: 'Nothing here.', offsets: null, width: 0, rev: false, inTime: [] };
    const rowHeight = () => parseFloat(getComputedStyle(document.documentElement).getPropertyValue(height)) || 40;
    list.relayout = () => {
      if (!sizer) return;
      const width = inner.clientWidth;
      if (width !== list.width) taller.clear();
      list.width = width;
      // Hidden (another tab): laid out when it is shown.
      if (!width || !sizer.measure(inner)) {
        list.offsets = null;
        return;
      }
      const offsets = new Float64Array(list.items.length + 1);
      for (let k = 0; k < list.items.length; k++) offsets[k + 1] = offsets[k] + (taller.get(list.items[k]) || sizer.height(list.items[k]));
      list.offsets = offsets;
    };
    // Rows the page laid out taller than worked out (a font's rounding): their own height from then on, at this width.
    const taller = new Map();
    const top = (k) => (list.offsets ? list.offsets[k] : k * rowHeight());
    /** The row at [y] from the list's top. */
    const indexAt = (y) => {
      if (!list.offsets) return Math.floor(y / rowHeight());
      let low = 0;
      let high = list.items.length;
      while (low < high) {
        const middle = (low + high + 1) >> 1;
        if (list.offsets[middle] <= y) low = middle;
        else high = middle - 1;
      }
      return low;
    };
    list.set = (items) => {
      list.rev = !!(newestFirst && newestFirst());
      list.inTime = items.map((x) => x.at);
      list.items = list.rev ? items.slice().reverse() : items;
      list.times = list.items.map((x) => x.at);
      list.now = -2;
      list.relayout();
      list.paint(true);
      list.follow(true);
    };
    list.paint = (force) => {
      if (sizer && inner.clientWidth && (!list.offsets || inner.clientWidth !== list.width)) {
        list.relayout();
        force = true;
      }
      const from = Math.max(0, indexAt(scroll.scrollTop) - 8);
      const to = Math.min(list.items.length, indexAt(scroll.scrollTop + scroll.clientHeight) + 9);
      if (!force && from === list.painted[0] && to === list.painted[1]) return;
      list.painted = [from, to];
      inner.style.height = top(list.items.length) + 'px';
      const frag = document.createDocumentFragment();
      for (let k = from; k < to; k++) {
        const node = row(list.items[k], k);
        node.style.top = top(k) + 'px';
        if (list.offsets) node.style.height = list.offsets[k + 1] - list.offsets[k] + 'px';
        node.dataset.k = String(k);
        if (k === list.now) node.classList.add('now');
        else if (list.later(k)) node.classList.add('after');
        // The message opened last: grey, and still so after it is closed, as the app's row.
        if (list.picked != null && list.items[k] === list.picked) node.classList.add('picked');
        frag.append(node);
      }
      if (!list.items.length) frag.append(empty(list.emptyText));
      inner.replaceChildren(frag);
      // A row that needs more than its place gets it (the rows under it move down), the row at the top staying put.
      if (list.offsets && !force2) {
        let grown = false;
        for (const node of inner.children) {
          const k = Number(node.dataset.k);
          if (Number.isNaN(k)) continue;
          const place2 = list.offsets[k + 1] - list.offsets[k];
          if (node.scrollHeight > place2 + 0.5) {
            taller.set(list.items[k], node.scrollHeight);
            grown = true;
          }
        }
        if (grown) {
          const first = indexAt(scroll.scrollTop);
          const into = scroll.scrollTop - top(first);
          list.relayout();
          scroll.scrollTop = top(first) + into;
          force2 = true;
          list.paint(true);
          force2 = false;
        }
      }
    };
    let force2 = false;
    /** The row of [k] on the list as the one in time (its place in the items given). */
    list.index = (k) => (list.rev ? list.items.length - 1 - k : k);
    /** A row after the moment: below the marked one, or above it with the newest on top. */
    list.later = (k) => (list.rev ? k < list.now : k > list.now);
    list.follow = (force) => {
      const last = upTo(list.inTime, moment) - 1;
      const count = list.items.length;
      // Newest on top: before the first row, all are after it (the mark under the list).
      const now = list.rev ? (last < 0 ? count : count - 1 - last) : last;
      if (now === list.now && !force) return;
      list.now = now;
      for (const node of inner.children) {
        const k = Number(node.dataset.k);
        if (Number.isNaN(k)) continue;
        node.classList.toggle('now', k === now);
        node.classList.toggle('after', list.later(k));
      }
      if (list.following) list.reveal();
    };
    /** The row of [item] marked as the one opened (painted rows at once, others as they come into view). */
    list.pick = (item) => {
      list.picked = item;
      for (const node of inner.children) {
        const k = Number(node.dataset.k);
        if (!Number.isNaN(k)) node.classList.toggle('picked', list.items[k] === item);
      }
    };
    list.reveal = () => {
      const h = rowHeight();
      const at = Math.max(0, Math.min(list.items.length - 1, list.now));
      const y = top(at);
      const tall = top(at + 1) - y || h;
      // On a phone the list runs on under the player's glass: the part of it in sight is the part above it.
      const seen = scroll.clientHeight - (parseFloat(getComputedStyle(scroll).paddingBottom) || 0);
      if (y < scroll.scrollTop + h || y + tall + h > scroll.scrollTop + seen) scroll.scrollTop = Math.max(0, y - seen * 0.35);
      list.paint(false);
    };
    list.show = () => {
      list.paint(true);
      list.follow(true);
    };
    const leave = () => {
      if (!list.following) return;
      list.following = false;
      back.hidden = false;
    };
    scroll.addEventListener('scroll', () => list.paint(false), { passive: true });
    scroll.addEventListener('wheel', leave, { passive: true });
    scroll.addEventListener('touchmove', leave, { passive: true });
    scroll.addEventListener('keydown', (e) => { if (['PageUp', 'PageDown', 'ArrowUp', 'ArrowDown', 'Home', 'End'].includes(e.key)) leave(); });
    scroll.addEventListener('pointerdown', (e) => { if (e.target === scroll) leave(); });
    back.addEventListener('click', () => {
      list.following = true;
      back.hidden = true;
      list.reveal();
    });
    if (sizer) {
      // Another width (a pane dragged, the window, a phone turned): the rows' heights again, the row at the top kept there.
      new ResizeObserver(() => {
        if (!inner.clientWidth || inner.clientWidth === list.width) return;
        const first = indexAt(scroll.scrollTop);
        const into = scroll.scrollTop - top(first);
        list.relayout();
        scroll.scrollTop = top(first) + into;
        list.paint(true);
      }).observe(scroll);
      // The site's fonts in: the texts measured again in them.
      if (document.fonts) {
        document.fonts.ready.then(() => {
          sizer.reset();
          list.relayout();
          list.paint(true);
        });
      }
    }
    return list;
  }

  function empty(text) {
    return el('p', 'empty', text);
  }

  // ── The searches' words, as the app's (SearchWords, L3Kinds, FieldSearch). Windows takes it whole (playback/search.js) ──
  const SEARCH = (() => {
    const LABELLED = /^(pci|psc|nr-?arfcn|[eu]?arfcn)[:=#]?(\d+)?$/;
    const TOGETHER_MIN = 5;
    // Short names by the fields that hold them.
    const FIELDS = {
      pci: ['physCellId'], psc: ['primaryScramblingCode'], tac: ['trackingAreaCode'], lac: ['locationAreaCode'], eci: ['cellIdentity'], nci: ['cellIdentity'],
      arfcn: ['carrierFreq', 'absoluteFrequencySSB', 'absoluteFrequencyPointA', 'ssbFrequency'], earfcn: ['carrierFreq'], scs: ['subcarrierSpacing'],
    };
    const digit = (c) => c >= '0' && c <= '9';
    const apart = (c) => c === ' ' || c === '\t' || c === ':' || c === '-' || c === '_';

    /** Lower-case words of a search; a cell's code or channel with its number is one: «PCI 245», «earfcn:1300» → «arfcn 1300». */
    function words(query) {
      const parts = query.trim().toLowerCase().split(/\s+/).filter(Boolean);
      const out = [];
      for (let i = 0; i < parts.length; i++) {
        const label = LABELLED.exec(parts[i]);
        if (!label) {
          out.push(parts[i]);
          continue;
        }
        const number = label[2] || (/^\d+$/.test(parts[i + 1] || '') ? parts[++i] : '');
        const name = label[1] === 'pci' || label[1] === 'psc' ? label[1] : 'arfcn';
        out.push(number ? name + ' ' + number : name);
      }
      return out;
    }

    /** A cell as words() writes it, for the text searched; in UMTS its code also as «psc». */
    function cell(pci, arfcn, umts) {
      return [pci != null ? 'pci ' + pci : '', pci != null && umts ? 'psc ' + pci : '', arfcn != null ? 'arfcn ' + arfcn : ''].filter(Boolean).join(' ');
    }

    /** Whether [word] is in [text] (lower case), with [start] at a word's start; the number of a block, code or channel whole: «sib1» is not SIB13. */
    function holds(text, word, start) {
      const whole = digit(word.slice(-1)) && (word.startsWith('si') || word.includes(' '));
      for (let at = text.indexOf(word); at >= 0; at = text.indexOf(word, at + 1)) {
        if ((!whole || !digit(text.charAt(at + word.length))) && (!start || at === 0 || !/[\p{L}\p{N}]/u.test(text[at - 1]))) return true;
      }
      return false;
    }

    /** The names of a message's line («Name//Inside : detail») and its [others] without spaces and hyphens from each word on, each after a bar. */
    const known = new Map();
    function runs(line, others) {
      const names = line.split(' : ')[0];
      const key = names + '\n' + (others || '');
      let out = known.get(key);
      if (out == null) {
        out = '';
        for (const name of [...names.split('//'), others || '']) {
          const parts = name.toLowerCase().split(' ').map((p) => p.replace(/[^\p{L}\p{N}]/gu, '')).filter(Boolean);
          parts.forEach((_, i) => { out += '|' + parts.slice(i).join(''); });
        }
        known.set(key, out);
      }
      return out;
    }

    /** Whether [word] begins one of runs(): «rrcreconfiguration», «securitymode». */
    function together(joined, word) {
      if (word.includes(' ')) return false;
      const run = word.replace(/[^\p{L}\p{N}]/gu, '');
      if (run.length < TOGETHER_MIN) return false;
      const whole = digit(run.slice(-1));
      for (let at = joined.indexOf('|' + run); at >= 0; at = joined.indexOf('|' + run, at + 1)) {
        if (!whole || !digit(joined.charAt(at + 1 + run.length))) return true;
      }
      return false;
    }

    // A minus before a number and after a space.
    const signed = (text, at) => text[at] === '-' && at > 0 && text[at - 1] === ' ' && at + 1 < text.length && digit(text[at + 1]);

    /** The end of [name] in [text] from [at] (both lower case), −1 if not there: separators typed stand for any or none, a hyphen not typed is passed over. */
    function looseEnd(text, at, name) {
      let i = at;
      let j = 0;
      while (j < name.length) {
        if (apart(name[j]) && !signed(name, j)) {
          if (i === at) return -1;
          while (j < name.length && apart(name[j]) && !signed(name, j)) j++;
          if (j === name.length) return i;
          while (i < text.length && apart(text[i]) && !(signed(name, j) && signed(text, i))) i++;
          continue;
        }
        if (i >= text.length) return -1;
        if (text[i] !== name[j]) {
          if (i === at || (text[i] !== '-' && text[i] !== '_')) return -1;
          i++;
          if (i >= text.length || text[i] !== name[j]) return -1;
        }
        i++;
        j++;
      }
      return i;
    }

    /**
     * What a search finds in a decoded message's [texts], case aside: per text the [from, to] pairs, in order and apart. The
     * query as typed; the field a short name stands for («pci 245»: «physCellId : 245»); where no text has it as typed, the
     * query with separators aside («qrxlevmin»).
     */
    function fields(texts, query) {
      const asked = query.trim().toLowerCase();
      if (!asked) return texts.map(() => []);
      const lower = texts.map((t) => t.toLowerCase());
      const typed = lower.some((t) => t.includes(asked));
      const name = asked.split(/\s/, 1)[0];
      const names = (Object.hasOwn(FIELDS, name) ? FIELDS[name] : []).map((f) => f.toLowerCase() + asked.slice(name.length));
      // Digits alone are left as typed: apart they would join numbers.
      if (!typed && (asked.match(/[\p{L}\p{N}]/gu) || []).length >= 3 && /\p{L}/u.test(asked)) names.push(asked);
      return lower.map((text) => {
        const seek = [];
        if (typed) seek.push((from) => { const at = text.indexOf(asked, from); return at < 0 ? null : [at, at + asked.length]; });
        for (const n of names) {
          seek.push((from) => {
            for (let at = text.indexOf(n[0], from); at >= 0; at = text.indexOf(n[0], at + 1)) {
              const to = looseEnd(text, at, n);
              if (to >= 0) return [at, to];
            }
            return null;
          });
        }
        const next = seek.map((find) => find(0));
        const out = [];
        for (;;) {
          let best = null;
          for (const n of next) if (n && (!best || n[0] < best[0])) best = n;
          if (!best) return out;
          out.push(best);
          seek.forEach((find, i) => { if (next[i] && next[i][0] < best[1]) next[i] = find(best[1]); });
        }
      });
    }

    return { words, cell, holds, runs, together, fields };
  })();

  // ── The app's «Filter»: the kinds of messages by group, channel (protocol) and name, each on or off ──
  // Kept as the app keeps it (its «modemSignallingHidden»): kinds' ids «GROUP|channel|name», «GROUP|channel|*» for a
  // whole channel, «GROUP|*» for a group — a kind first met in another log stays off with its channel.
  const sfHidden = new Set(Array.isArray(stored('efira.mlog.sigfilter').hidden) ? stored('efira.mlog.sigfilter').hidden : []);
  let sfKinds = [];
  let sfTree = [];
  let sfOff = [];
  const sfOpen = new Set();

  /** The log's kinds and the app's tree of them (log.kinds, log.kindTree; a log read by an older efira.app has none). */
  function readKinds() {
    sfKinds = (log.kinds || []).map((id) => {
      const a = id.indexOf('|');
      const b = id.indexOf('|', a + 1);
      return { id, group: id.slice(0, a), sub: id.slice(a + 1, b), name: id.slice(b + 1) };
    });
    sfTree = (log.kindTree || []).map(([name, title, subs]) => {
      const group = { name, title, wild: name + '|*', subs: [] };
      // [others]: more names a search finds the kinds by; none from an older engine.
      group.subs = subs.map(([sub, names, others]) => ({ title: sub, wild: name + '|' + sub + '|*', kinds: names.map((n, i) => ({ id: name + '|' + sub + '|' + n, group: name, sub, name: n, others: (others && others[i]) || '' })) }));
      group.kinds = group.subs.flatMap((s) => s.kinds);
      return group;
    });
    sfOff = sfKinds.map(sfHides);
    $('sig-filter').hidden = !sfTree.length;
    sfMark();
  }

  function sfHides(kind) {
    return sfHidden.has(kind.id) || sfHidden.has(kind.group + '|' + kind.sub + '|*') || sfHidden.has(kind.group + '|*');
  }

  /** A box of the filter: «on» all of [kinds] shown, «off» none, «some». */
  function sfTick(kinds) {
    const off = kinds.filter(sfHides).length;
    return off === 0 ? 'on' : off === kinds.length ? 'off' : 'some';
  }

  function sfSet(next) {
    sfHidden.clear();
    for (const id of next) sfHidden.add(id);
    store('efira.mlog.sigfilter', { hidden: [...sfHidden].sort() });
    sfOff = sfKinds.map(sfHides);
    sfMark();
    filter();
    if (!$('sigfilter').hidden) {
      sfDraw();
      sfTplDraw();
    }
  }

  function sfMark() {
    $('sig-filter').setAttribute('aria-pressed', String(sfHidden.size > 0));
    $('sf-reset').disabled = !sfHidden.size;
  }

  // L3Filter's toggles: a group or channel all on goes off as a whole, else all on; a kind on or off, a channel with
  // all its kinds off becoming the channel off, a group with all its channels off the group off.
  function sfToggleGroup(group) {
    const next = [...sfHidden].filter((id) => !id.startsWith(group.name + '|'));
    if (sfTick(group.kinds) === 'on') next.push(group.wild);
    sfSet(next);
  }

  function sfToggleSub(group, sub) {
    const prefix = group.name + '|' + sub.title + '|';
    let next = [...sfHidden].filter((id) => !id.startsWith(prefix));
    if (sfTick(sub.kinds) === 'on') {
      next.push(sub.wild);
      sfSet(sfCollapsed(group, next));
      return;
    }
    // Out of a group off as a whole: its other channels stay off.
    if (next.includes(group.wild)) next = next.filter((id) => id !== group.wild).concat(group.subs.filter((s) => s !== sub).map((s) => s.wild));
    sfSet(next);
  }

  function sfToggleKind(group, sub, kind) {
    sfSet(sfHides(kind) ? sfShown([...sfHidden], group, sub, kind) : sfCollapsed(group, [...sfHidden, kind.id]));
  }

  /** What is hidden, [next], with the kind out of it: a channel or group off as a whole becomes its other kinds or channels. */
  function sfShown(next, group, sub, kind) {
    next = next.filter((id) => id !== kind.id);
    if (next.includes(group.wild)) next = next.filter((id) => id !== group.wild).concat(group.subs.filter((s) => s !== sub).map((s) => s.wild), [sub.wild]);
    if (next.includes(sub.wild)) next = next.filter((id) => id !== sub.wild).concat(sub.kinds.filter((k) => k.id !== kind.id).map((k) => k.id));
    return next;
  }

  // ── The search of the kinds (the app's KindSearch): found by the starts of words in their group, channel and name ──
  // Names a group's kinds are found by besides its title.
  const SF_WORDS = { LTE_RRC: 'lte', IMS: 'sip', POSITIONING: 'lpp ulp supl', PC5: 'pc5 v2x sidelink' };
  let sfQuery = [];

  /** The kinds found, in the tree's order, each with its channel and group. */
  function sfFound() {
    const out = [];
    for (const group of sfTree) {
      for (const sub of group.subs) {
        const where = [group.title, SF_WORDS[group.name] || '', sub.title, ''].join(' ');
        for (const kind of sub.kinds) {
          const text = (where + kind.name + ' ' + kind.others).toLowerCase();
          const runs = SEARCH.runs(kind.name, kind.others);
          if (sfQuery.every((w) => SEARCH.holds(text, w, true) || SEARCH.together(runs, w))) out.push({ group, sub, kind });
        }
      }
    }
    return out;
  }

  function sfShowFound(found, from) {
    sfSet(found.reduce((next, { group, sub, kind }) => sfShown(next, group, sub, kind), from));
  }

  function sfHideFound(found) {
    let next = [...new Set([...sfHidden, ...found.filter((f) => !sfHides(f.kind)).map((f) => f.kind.id)])];
    for (const group of new Set(found.map((f) => f.group))) next = sfCollapsed(group, next);
    sfSet(next);
  }

  /** Whether the kinds shown are exactly the [found]. */
  function sfOnly(found) {
    const ids = new Set(found.map((f) => f.kind.id));
    return sfTree.every((group) => group.kinds.every((k) => ids.has(k.id) !== sfHides(k)));
  }

  function sfCollapsed(group, list) {
    let next = new Set(list);
    const hides = (k) => next.has(k.id) || next.has(k.group + '|' + k.sub + '|*') || next.has(k.group + '|*');
    for (const sub of group.subs) {
      if (sub.kinds.length && sub.kinds.every(hides) && !next.has(sub.wild) && !next.has(group.wild)) {
        next = new Set([...next].filter((id) => !id.startsWith(group.name + '|' + sub.title + '|')));
        next.add(sub.wild);
      }
    }
    if (!next.has(group.wild) && group.subs.every((s) => next.has(s.wild))) {
      next = new Set([...next].filter((id) => !id.startsWith(group.name + '|')));
      next.add(group.wild);
    }
    return [...next];
  }

  // ── The filter's templates (the app's SignallingTemplates.kt): a filter kept under a name, a chip each ──
  // Kept as the app keeps them (its «modemSignallingTemplates»: [{id, name, hidden}], hidden as the filter's own ids):
  // the same for both SIMs, in the order saved. A chip puts its filter on; on the one the filter is on now (washed, with a
  // pencil) it opens its name to change or to delete it. A filter no template holds gets «Save as template»: named as the
  // template it was changed from (saving then updates that one, «Update»), or as typed; nothing typed — what it shows.
  const SF_NAME_MAX = 40;
  let sfTemplates = readTemplates(stored('efira.mlog.sigtemplates').list);
  // The template the filter was on last (changed, it is the one «Save as template» offers to update); Reset forgets it.
  let sfFrom = null;
  // The name's panel: null, 'new' (a template to save) or the id of the one the filter is on (renamed or deleted there).
  let sfNaming = null;
  let sfName = '';
  const SF_PENCIL = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M15.2 5.2l3.6 3.6M4 20l1-4.4L16.4 4.2a1.7 1.7 0 0 1 2.4 0l1 1a1.7 1.7 0 0 1 0 2.4L8.4 19 4 20z"/></svg>';
  const SF_PLUS = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" aria-hidden="true"><path d="M12 5v14M5 12h14"/></svg>';

  /** Templates as kept (the app's L3FilterTemplate.read): those with an id and a list of what they hide. */
  function readTemplates(list) {
    return (Array.isArray(list) ? list : [])
      .filter((t) => t && typeof t.id === 'string' && t.id && Array.isArray(t.hidden))
      .map((t) => ({ id: t.id, name: String(t.name || '').slice(0, SF_NAME_MAX), hidden: [...new Set(t.hidden.filter((h) => typeof h === 'string' && h))].sort() }));
  }

  function sfTemplatesSet(list) {
    sfTemplates = list;
    store('efira.mlog.sigtemplates', { list });
  }

  /** The template holding exactly the filter on now, if one does. */
  function sfCurrent() {
    return sfTemplates.find((t) => t.hidden.length === sfHidden.size && t.hidden.every((id) => sfHidden.has(id))) || null;
  }

  /** What the filter leaves on the page, in a line (L3FilterTemplate.summary): a template saved without a name is called so. */
  function sfSummary() {
    const ticks = sfTree.map((g) => [g.title, sfTick(g.kinds)]);
    const on = ticks.filter(([, t]) => t === 'on').map(([n]) => n);
    const some = ticks.filter(([, t]) => t === 'some').map(([n]) => n + ' (part)');
    const off = ticks.filter(([, t]) => t === 'off').map(([n]) => n);
    if (!on.length && !some.length) return 'Nothing shown';
    if (off.length + some.length >= 1 && off.length + some.length < on.length) return 'All but ' + off.concat(some).join(', ');
    return on.concat(some).join(', ');
  }

  /** What saving would do now: the name it takes, a template of that name, the one renamed, whether it may. */
  function sfNameState() {
    const chosen = (sfName.trim() || sfSummary()).slice(0, SF_NAME_MAX);
    const same = sfTemplates.find((t) => t.name.toLowerCase() === chosen.toLowerCase()) || null;
    const renamed = sfNaming && sfNaming !== 'new' ? sfTemplates.find((t) => t.id === sfNaming) || null : null;
    const canStore = renamed ? chosen !== renamed.name && (!same || same.id === renamed.id) : sfHidden.size > 0 && !sfCurrent();
    return { chosen, same, renamed, canStore };
  }

  function sfNewId() {
    if (window.crypto && crypto.randomUUID) return crypto.randomUUID();
    return 'xxxxxxxx-xxxx-4xxx-yxxx-xxxxxxxxxxxx'.replace(/[xy]/g, (c) => ((c === 'x' ? 0 : 8) + Math.floor(Math.random() * (c === 'x' ? 16 : 4))).toString(16));
  }

  function sfStore() {
    const { chosen, same, renamed, canStore } = sfNameState();
    if (!canStore) return;
    const hidden = [...sfHidden].sort();
    sfTemplatesSet(renamed ? sfTemplates.map((t) => (t.id === renamed.id ? { ...t, name: chosen } : t))
      // A name already given: the change goes into that template, in its place.
      : same ? sfTemplates.map((t) => (t.id === same.id ? { ...t, name: chosen, hidden } : t))
        : sfTemplates.concat([{ id: sfNewId(), name: chosen, hidden }]));
    sfNaming = null;
    sfTplDraw();
  }

  function sfAsk(next) {
    sfNaming = next;
    const editing = next && next !== 'new' ? sfTemplates.find((t) => t.id === next) : null;
    sfName = editing ? editing.name : next === 'new' ? (sfTemplates.find((t) => t.id === sfFrom) || {}).name || '' : '';
    sfTplDraw();
    // A new one is named at once.
    if (next === 'new') requestAnimationFrame(() => $('sf-in').focus());
  }

  function sfChip(id) {
    const template = sfTemplates.find((t) => t.id === id);
    if (!template) return;
    const current = sfCurrent();
    if (current && current.id === id) {
      sfAsk(sfNaming === id ? null : id);
      return;
    }
    sfNaming = null;
    sfSet(template.hidden);
  }

  /** A template deleted: its chip folds out of its place, then the rest close up. */
  function sfDelete(id) {
    sfTemplatesSet(sfTemplates.filter((t) => t.id !== id));
    sfNaming = null;
    const chip = $('sf-chips').querySelector('.tpl[data-id="' + CSS.escape(id) + '"]');
    if (chip) {
      chip.classList.add('gone');
      setTimeout(sfTplDraw, 200);
    }
    sfTplDraw(chip ? id : null);
  }

  /** The chips and the name's panel as the filter and the templates are now; [keep] — a chip folding out, left in place. */
  function sfTplDraw(keep = null) {
    const area = $('sf-tpl');
    const chips = $('sf-chips');
    const current = sfCurrent();
    if (current) sfFrom = current.id;
    else if (!sfHidden.size) sfFrom = null;
    const canSave = sfHidden.size > 0 && !current;
    // A panel goes when what it is for does: the filter saved or cleared while a new one is named, changed while one is renamed.
    if (sfNaming === 'new' ? !canSave : sfNaming != null && (!current || current.id !== sfNaming)) sfNaming = null;
    area.classList.toggle('shown', sfTemplates.length > 0 || canSave);
    const had = new Map([...chips.querySelectorAll('.tpl')].map((n) => [n.dataset.id, n]));
    // The chips there as the sheet opens stand there; one saved later comes in.
    const settled = chips.dataset.settled === '1';
    const nodes = sfTemplates.map((t) => {
      let chip = had.get(t.id);
      if (!chip) {
        chip = el('button', 'tpl');
        chip.type = 'button';
        chip.dataset.id = t.id;
        const pen = el('span', 'pen');
        pen.innerHTML = SF_PENCIL;
        chip.append(el('span', 'tn'), pen);
        if (settled) chip.classList.add('new');
        chip.addEventListener('animationend', () => chip.classList.remove('new'));
        chip.addEventListener('click', () => sfChip(chip.dataset.id));
      }
      const on = !!current && current.id === t.id;
      chip.querySelector('.tn').textContent = t.name;
      chip.title = on ? 'Edit template' : t.name;
      chip.classList.toggle('on', on);
      chip.classList.toggle('naming', sfNaming === t.id);
      chip.setAttribute('aria-pressed', String(on));
      return chip;
    });
    if (keep && had.has(keep)) {
      const at = [...chips.children].indexOf(had.get(keep));
      nodes.splice(Math.min(at, nodes.length), 0, had.get(keep));
    }
    const save = $('sf-save');
    save.classList.toggle('hide', !canSave);
    save.classList.toggle('naming', sfNaming === 'new');
    save.tabIndex = canSave ? 0 : -1;
    // Moved only where the order changed: a chip taken out and put back would start its coming-in again.
    const want = nodes.concat([save]);
    want.forEach((node, i) => {
      if (chips.children[i] !== node) chips.insertBefore(node, chips.children[i] || null);
    });
    while (chips.children.length > want.length) chips.lastChild.remove();
    chips.dataset.settled = '1';
    const panel = $('sf-name');
    panel.classList.toggle('open', sfNaming != null);
    panel.inert = sfNaming == null;
    if (sfNaming == null) return;
    const input = $('sf-in');
    if (input.value !== sfName) input.value = sfName;
    sfNameButtons();
  }

  /** The panel's buttons and placeholder as the name typed asks: «Update» for a name already given, off while it may not. */
  function sfNameButtons() {
    const { same, renamed, canStore } = sfNameState();
    $('sf-in').placeholder = sfSummary();
    $('sf-clear').classList.toggle('shown', sfName.length > 0);
    $('sf-back').textContent = renamed ? 'Delete' : 'Cancel';
    const go = $('sf-go');
    go.textContent = !renamed && same ? 'Update' : 'Save';
    go.disabled = !canStore;
  }

  $('sf-save').querySelector('.pl').innerHTML = SF_PLUS;
  $('sf-save').addEventListener('click', () => sfAsk(sfNaming === 'new' ? null : 'new'));
  $('sf-in').addEventListener('input', (e) => {
    sfName = e.target.value.slice(0, SF_NAME_MAX);
    sfNameButtons();
  });
  $('sf-in').addEventListener('keydown', (e) => {
    if (e.key === 'Enter') {
      e.preventDefault();
      sfStore();
    }
  });
  $('sf-clear').addEventListener('click', () => {
    sfName = '';
    $('sf-in').value = '';
    sfNameButtons();
    $('sf-in').focus();
  });
  $('sf-back').addEventListener('click', () => {
    const renamed = sfNaming && sfNaming !== 'new' ? sfNaming : null;
    if (renamed) sfDelete(renamed);
    else sfAsk(null);
  });
  $('sf-go').addEventListener('click', sfStore);

  const SF_CHEVRON = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M18 15s-4.42-6-6-6-6 6-6 6"/></svg>';
  const SF_CHECK = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.6" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="m5 12.5 4.5 4.5L19 7.5"/></svg>';
  const SF_MINUS = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.6" stroke-linecap="round" aria-hidden="true"><path d="M6 12h12"/></svg>';

  /**
   * The filter's lines as the app's sheet: the groups, a group open its channels, a channel open its kinds; counted in the list.
   * While searching, the kinds found instead; [glide]: rows that stay move to their new places, those gone fade.
   */
  function sfDraw(glide = false) {
    const list = $('sf-list');
    const was = glide && !matchMedia('(prefers-reduced-motion: reduce)').matches ? { rows: sfPlaces(list), height: list.offsetHeight } : null;
    const before = new Set([...list.children].map((n) => n.dataset.key));
    const counts = new Map();
    for (const r of rows) {
      if (r.k < 0 || (sigSim && r.sim !== sigSim)) continue;
      const id = sfKinds[r.k].id;
      counts.set(id, (counts.get(id) || 0) + 1);
    }
    const sum = (kinds) => kinds.reduce((n, k) => n + (counts.get(k.id) || 0), 0);
    const lines = [];
    const line = (key, level, title, count, tick, opens, onRow, onTick) => {
      const row = el('div', 'sf-row l' + level + (tick === 'off' ? ' off' : '') + (opens != null ? ' opens' + (opens ? '' : ' shut') : '') + (before.size && !before.has(key) ? ' new' : ''));
      row.dataset.key = key;
      row.style.paddingLeft = (16 + 24 * level) + 'px';
      row.style.setProperty('--hair', (16 + 24 * Math.min(level, 1)) + 'px');
      if (opens != null) {
        const cv = el('span', 'cv');
        cv.innerHTML = SF_CHEVRON;
        row.append(cv);
      }
      row.append(el('span', 'nm', title));
      if (count > 0) row.append(el('span', 'sf-c', count.toLocaleString('en')));
      const box = el('button', 'tb');
      box.type = 'button';
      box.setAttribute('role', 'checkbox');
      box.setAttribute('aria-checked', tick === 'on' ? 'true' : tick === 'off' ? 'false' : 'mixed');
      box.setAttribute('aria-label', title);
      const t = el('span', 'tick ' + tick);
      t.innerHTML = tick === 'on' ? SF_CHECK : tick === 'some' ? SF_MINUS : '';
      box.append(t);
      box.addEventListener('click', (e) => {
        e.stopPropagation();
        onTick();
      });
      row.append(box);
      row.addEventListener('click', onRow);
      lines.push(row);
    };
    const flip = (id) => {
      sfOpen.has(id) ? sfOpen.delete(id) : sfOpen.add(id);
      sfDraw();
    };
    if (sfQuery.length) {
      const found = sfFound();
      sfCount(found.length);
      if (found.length) {
        const kinds = found.map((f) => f.kind);
        const tick = sfTick(kinds);
        const all = () => (tick === 'on' ? sfHideFound(found) : sfShowFound(found, [...sfHidden]));
        line('found', 0, 'All found', 0, tick, null, all, all);
        const only = el('button', 'sf-only', 'Only these');
        only.type = 'button';
        only.disabled = sfOnly(found);
        only.addEventListener('click', (e) => {
          e.stopPropagation();
          sfShowFound(found, sfTree.map((g) => g.wild));
        });
        lines[0].querySelector('.nm').after(only);
      } else {
        const none = el('div', 'sf-none', 'No matching message types');
        none.dataset.key = 'none';
        lines.push(none);
      }
      for (const { group, sub, kind } of found) {
        const toggle = () => sfToggleKind(group, sub, kind);
        line('found|' + kind.id, 0, kind.name, counts.get(kind.id) || 0, sfHides(kind) ? 'off' : 'on', null, toggle, toggle);
        const row = lines[lines.length - 1];
        row.classList.replace('l0', 'l2');
        row.classList.add('two');
        row.querySelector('.nm').append(el('small', null, [group.title, sub.title].filter(Boolean).join(' · ')));
      }
      list.replaceChildren(...lines);
      if (was) sfGlide(list, was);
      return;
    }
    sfCount(null);
    for (const group of sfTree) {
      const groupOpen = sfOpen.has(group.name);
      line(group.name, 0, group.title, sum(group.kinds), sfTick(group.kinds), groupOpen, () => flip(group.name), () => sfToggleGroup(group));
      if (!groupOpen) continue;
      for (const sub of group.subs) {
        // IMS has no channels: its methods stand under the group.
        const level = sub.title ? 2 : 1;
        const subOpen = !sub.title || sfOpen.has(sub.wild);
        if (sub.title) line(sub.wild, 1, sub.title, sum(sub.kinds), sfTick(sub.kinds), subOpen, () => flip(sub.wild), () => sfToggleSub(group, sub));
        if (!subOpen) continue;
        for (const kind of sub.kinds) {
          const toggle = () => sfToggleKind(group, sub, kind);
          line(kind.id, level, kind.name, counts.get(kind.id) || 0, sfHides(kind) ? 'off' : 'on', null, toggle, toggle);
        }
      }
    }
    list.replaceChildren(...lines);
    list.style.removeProperty('--rest');
    if (was) sfGlide(list, was);
  }

  /** The rows in sight and where they are in the list. */
  function sfPlaces(list) {
    const from = list.scrollTop;
    const to = from + list.clientHeight;
    return new Map([...list.children].filter((n) => !n.classList.contains('leaving') && n.offsetTop + n.offsetHeight > from && n.offsetTop < to).map((n) => [n.dataset.key, { node: n, top: n.offsetTop - from }]));
  }

  function sfGlide(list, was) {
    const motion = { duration: 180, easing: 'cubic-bezier(.2, 0, 0, 1)' };
    list.scrollTop = 0;
    if (list.offsetHeight !== was.height) list.animate([{ height: was.height + 'px' }, { height: list.offsetHeight + 'px' }], motion);
    const rows = new Map([...list.children].map((n) => [n.dataset.key, n]));
    for (const [key, { node, top }] of was.rows) {
      const now = rows.get(key);
      if (now) {
        const by = top - now.offsetTop;
        if (by) now.animate([{ transform: 'translateY(' + by + 'px)' }, { transform: 'none' }], motion);
      } else {
        node.classList.remove('new');
        node.classList.add('leaving');
        node.style.top = top + 'px';
        node.setAttribute('aria-hidden', 'true');
        node.inert = true;
        list.append(node);
        // By the clock: a page in the background runs no animation to its end.
        setTimeout(() => node.remove(), 150);
      }
    }
  }

  /** How many kinds the search finds; null without one. */
  function sfCount(n) {
    const count = $('sf-n');
    count.classList.toggle('shown', n != null);
    // The last number stays while it fades.
    if (n == null) return;
    count.textContent = String(n);
    count.classList.toggle('none', n === 0);
  }

  /** The search as typed. While it is on, the list keeps the height it had, so that the panel does not jump. */
  function sfSearch() {
    const next = SEARCH.words($('sf-q').value);
    $('sf-qx').classList.toggle('shown', $('sf-q').value.length > 0);
    $('sf-qx').tabIndex = $('sf-q').value ? 0 : -1;
    if (next.join('\n') === sfQuery.join('\n')) return;
    const list = $('sf-list');
    if (!sfQuery.length) {
      for (const motion of list.getAnimations()) motion.cancel();
      list.style.setProperty('--rest', Math.max(0, list.offsetHeight - 6) + 'px');
    }
    sfQuery = next;
    sfDraw(true);
  }
  $('sf-q').addEventListener('input', sfSearch);
  $('sf-qx').addEventListener('click', () => {
    $('sf-q').value = '';
    sfSearch();
    $('sf-q').focus();
  });

  let sfTimer = 0;
  function sfPanel(open) {
    const panel = $('sigfilter');
    const button = $('sig-filter');
    const show = open == null ? panel.hidden || !panel.classList.contains('open') : open;
    clearTimeout(sfTimer);
    if (show) {
      $('sf-list').replaceChildren();
      $('sf-q').value = '';
      sfSearch();
      sfDraw();
      $('sf-chips').dataset.settled = '0';
      sfNaming = null;
      sfTplDraw();
      const r = button.getBoundingClientRect();
      panel.hidden = false;
      const w = panel.offsetWidth;
      panel.style.left = Math.max(12, Math.min(innerWidth - w - 12, r.left)) + 'px';
      panel.style.top = (r.bottom + 8) + 'px';
      panel.style.maxHeight = Math.max(200, Math.min(600, innerHeight - r.bottom - 24)) + 'px';
      void panel.offsetWidth;
      panel.classList.add('open');
    } else {
      panel.classList.remove('open');
      sfTimer = setTimeout(() => { panel.hidden = true; }, 170);
    }
    button.setAttribute('aria-expanded', String(show));
  }
  $('sig-filter').addEventListener('click', () => sfPanel());

  // ── Newest on top or at the bottom (the app's «Newest», in Customization too): signalling and events alike ──
  const ORDER_ICONS = {
    top: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M7 19V5M3.5 8.5 7 5l3.5 3.5M13 6h8M13 11h6M13 16h4"/></svg>',
    bottom: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M7 5v14M3.5 15.5 7 19l3.5-3.5M13 8h4M13 13h6M13 18h8"/></svg>',
  };
  function markOrder() {
    const button = $('sig-order');
    const top = looks.order === 'top';
    button.innerHTML = ORDER_ICONS[top ? 'top' : 'bottom'];
    button.title = top ? 'Newest on top: click for newest at the bottom' : 'Newest at the bottom: click for newest on top';
    button.setAttribute('aria-label', top ? 'Newest on top' : 'Newest at the bottom');
  }
  // (Marked once the log is in: the choices are read further down.)
  $('sig-order').addEventListener('click', () => {
    looks.order = looks.order === 'top' ? 'bottom' : 'top';
    looksChanged('order');
  });
  $('sf-reset').addEventListener('click', () => sfSet([]));
  document.addEventListener('pointerdown', (e) => {
    if (!$('sigfilter').hidden && !e.target.closest('#sigfilter, #sig-filter')) sfPanel(false);
  });
  document.addEventListener('keydown', (e) => {
    if (e.key === 'Escape' && !$('sigfilter').hidden) {
      e.stopImmediatePropagation();
      // In the search: what is typed goes first.
      if (e.target === $('sf-q') && $('sf-q').value) {
        $('sf-q').value = '';
        sfSearch();
        return;
      }
      sfPanel(false);
      $('sig-filter').focus();
    }
  }, true);

  // ── Signalling ──────────────────────────────────────────────────────
  let sigSim = 0;
  const picked = new Set();
  let query = [];
  let shown = [];
  /**
   * The signalling rows' heights, as the app's list lays a row out: the hints right after the name on its line, a hint
   * that does not fit going whole to the next line (FlowRow), the name in two lines at most. The widths of the texts
   * in the page's own fonts (measured once each); the name's column (what each row's channel leaves of it) and the
   * lines' heights off a row laid out by the page itself.
   */
  const sigSizer = (() => {
    const widths = new Map();
    let pen = null;
    const L = {};
    // Each row keeps its texts' widths (as [generation] measured them): another width of the list is arithmetic alone.
    let generation = 0;
    const fontOf = (style) => style.fontStyle + ' ' + style.fontWeight + ' ' + style.fontSize + ' ' + style.fontFamily;
    const widthOf = (font, text) => {
      const key = font + '|' + text;
      let w = widths.get(key);
      if (w == null) {
        if (!pen) pen = document.createElement('canvas').getContext('2d');
        pen.font = font;
        w = pen.measureText(text).width;
        widths.set(key, w);
      }
      return w;
    };
    return {
      measure(inner) {
        const sample = rows[0];
        if (!sample) return false;
        // A row of one short line and no channel (however narrow the list, it stays one line): the row's height with one
        // line, the name's column with the channel's empty (each row's channel is taken off it, height()).
        const probe = messageRow(Object.assign({}, sample, { line: 'X', facts: [], ch: null, pci: null, arfcn: null }));
        probe.style.visibility = 'hidden';
        probe.style.top = '0';
        probe.style.height = 'auto';
        inner.append(probe);
        const n = probe.querySelector('.n');
        const b = n.querySelector('b');
        const c = probe.querySelector('.c');
        const ns = getComputedStyle(n);
        const cs = getComputedStyle(c);
        L.channels = cs.display !== 'none';
        L.channelFont = fontOf(cs);
        L.channelWidth = c.getBoundingClientRect().width;
        L.width = n.clientWidth;
        L.base = probe.offsetHeight;
        // A hint's font, padding and height, measured beside it once the row is measured.
        const f = fact(['A', 'p']);
        n.append(f);
        const bs = getComputedStyle(b);
        const fs = getComputedStyle(f);
        L.nameLine = parseFloat(bs.lineHeight) || 22;
        L.nameEnd = parseFloat(bs.marginRight) || 0;
        L.nameFont = fontOf(bs);
        L.factFont = fontOf(fs);
        L.factPad = (parseFloat(fs.paddingLeft) || 0) + (parseFloat(fs.paddingRight) || 0);
        L.factLine = f.offsetHeight || 20;
        L.colGap = parseFloat(ns.columnGap) || 0;
        L.rowGap = parseFloat(ns.rowGap) || 0;
        // The rows' kept widths hold while the fonts are these and loaded as they were.
        const fonts = [L.nameFont, L.factFont, L.channelFont, L.factPad, L.channels, generation].join('|');
        if (fonts !== L.fonts) {
          L.fonts = fonts;
          L.generation = (L.generation || 0) + 1;
        }
        probe.remove();
        return L.width > 0;
      },
      height(r) {
        let m = r.sized;
        if (!m || m.generation !== L.generation) {
          m = r.sized = {
            generation: L.generation,
            name: widthOf(L.nameFont, r.line),
            channel: L.channels ? widthOf(L.channelFont, place(r) || '') : 0,
            facts: looks.hints ? r.facts.map((f) => widthOf(L.factFont, f[0]) + L.factPad) : [],
          };
        }
        const width = L.channels ? L.width + L.channelWidth - m.channel : L.width;
        // A hair kept back for the page's own rounding; a row it lays out taller after all is grown when drawn (makeList).
        const room = width - 0.25;
        let x = m.name + L.nameEnd;
        // A name too long for the line takes two (and the line's width): the hints start under it.
        let lines = L.nameLine;
        if (x > room) {
          lines = 2 * L.nameLine;
          x = width;
        }
        for (const factWidth of m.facts) {
          const w = Math.min(width, factWidth);
          if (x + L.colGap + w > room) {
            lines += L.rowGap + L.factLine;
            x = w;
          } else {
            x += L.colGap + w;
          }
        }
        return L.base + lines - L.nameLine;
      },
      reset() {
        widths.clear();
        generation++;
      },
    };
  })();
  const sigList = makeList($('sig-scroll'), $('sig-list'), '--row', messageRow, $('sig-back'), sigSizer, () => looks.order === 'top');

  function buildSignalling() {
    markOrder();
    const sims = [...new Set(rows.map((r) => r.sim))].filter((s) => s > 0).sort();
    $('sig-list').classList.toggle('two', sims.length > 1);
    $('ev-list').classList.toggle('two', sims.length > 1);
    if (sims.length > 1) {
      const seg = $('sigsim');
      seg.hidden = false;
      seg.classList.add('sims');
      seg.append(simIcon());
      for (const [value, label] of [[0, 'Both'], ...sims.map((s) => [s, String(s)])]) {
        const button = el('button', null, label);
        button.type = 'button';
        if (value) button.setAttribute('aria-label', 'SIM ' + value);
        button.setAttribute('aria-pressed', String(value === sigSim));
        button.addEventListener('click', () => {
          sigSim = value;
          for (const b of seg.querySelectorAll('button')) b.setAttribute('aria-pressed', String(b === button));
          filter();
          if (!$('sigfilter').hidden) sfDraw();
        });
        seg.append(button);
      }
    }
    const chips = $('chips');
    for (const [label, members] of GROUPS) {
      const count = rows.filter((r) => members.includes(r.layer)).length;
      if (!count) continue;
      const chip = el('button', 'chip', label + ' ');
      chip.type = 'button';
      chip.setAttribute('aria-pressed', 'false');
      chip.append(el('span', 'x', count.toLocaleString('en')));
      chip.addEventListener('click', () => {
        const on = chip.getAttribute('aria-pressed') !== 'true';
        chip.setAttribute('aria-pressed', String(on));
        for (const m of members) on ? picked.add(m) : picked.delete(m);
        filter();
      });
      chips.append(chip);
    }
    let typing;
    $('q').addEventListener('input', () => {
      clearTimeout(typing);
      typing = setTimeout(() => {
        query = SEARCH.words($('q').value);
        filter();
      }, 120);
    });
    sigList.emptyText = rows.length ? 'No messages match.' : 'No signalling in this log: it is written with root, from the modem’s own logs.';
    filter();
  }

  function filter() {
    shown = rows.filter((r) => (!sigSim || r.sim === sigSim) && (!picked.size || picked.has(r.layer)) && !(r.k >= 0 && sfOff[r.k]) && query.every((term) => SEARCH.holds(r.hay, term) || SEARCH.together(r.runs, term)));
    $('count').textContent = shown.length === rows.length ? rows.length.toLocaleString('en') + ' messages' : shown.length.toLocaleString('en') + ' of ' + rows.length.toLocaleString('en') + ' messages';
    sigList.set(shown);
  }

  function place(r) {
    const cell = [];
    if (r.ch) cell.push(r.ch);
    if (r.pci != null) cell.push('PCI ' + r.pci);
    if (r.arfcn != null) cell.push(String(r.arfcn));
    return cell.join(' · ');
  }

  function fact(f) {
    return el('span', 'fact f-' + (f[1] || 'p'), f[0]);
  }

  function messageRow(r) {
    const row = el('div', 'msg');
    row.tabIndex = 0;
    row.setAttribute('role', 'button');
    const t = el('span', 't', clock(r.at));
    const where = place(r);
    if (where) t.append(el('span', 'cm', ' · ' + where));
    const tg = el('span', 'tg tag ' + (KIND[r.layer] || 'l-2g'), r.layer);
    // The way in a column of its own: the name beside it may take two lines, the hints flow after it (sigSizer).
    const d = el('span', 'd' + (r.dir === 1 ? ' up' : ''), r.dir === 1 ? '↑' : r.dir === 0 ? '↓' : '');
    d.title = r.dir === 1 ? 'Uplink' : r.dir === 0 ? 'Downlink' : '';
    const n = el('span', 'n');
    n.append(el('b', null, r.line));
    if (looks.hints) for (const f of r.facts) n.append(fact(f));
    const c = el('span', 'c', where);
    if ($('sig-list').classList.contains('two')) {
      const s = el('span', 's', String(r.sim));
      s.title = 'SIM ' + r.sim;
      row.append(t, s, tg, d, n, c);
    } else {
      row.append(t, tg, d, n, c);
    }
    return row;
  }

  $('sig-list').addEventListener('click', (e) => {
    const row = e.target.closest('.msg');
    if (row) openMessage(sigList.index(Number(row.dataset.k)));
  });
  $('sig-list').addEventListener('keydown', (e) => {
    const row = e.target.closest('.msg');
    if (row && (e.key === 'Enter' || e.key === ' ')) {
      e.preventDefault();
      e.stopPropagation();
      openMessage(sigList.index(Number(row.dataset.k)));
    }
  });

  // ── Events ──────────────────────────────────────────────────────────
  const evList = makeList($('ev-scroll'), $('ev-list'), '--evrow', eventRow, $('ev-back'), null, () => looks.order === 'top');

  function buildEvents() {
    evList.emptyText = 'No events in this log.';
    $('ev-count').textContent = events.length.toLocaleString('en') + ' events';
    evList.set(events);
  }

  function eventRow(e) {
    const row = el('div', 'ev');
    row.tabIndex = 0;
    row.setAttribute('role', 'button');
    const what = el('div');
    what.append(el('b', null, e.title));
    if (e.detail) what.append(el('span', 'd', e.detail));
    row.append(el('span', 't', clock(e.at)), el('span', 's', $('ev-list').classList.contains('two') && e.sim > 0 ? String(e.sim) : ''), what);
    return row;
  }

  $('ev-list').addEventListener('click', (e) => {
    const row = e.target.closest('.ev');
    if (!row) return;
    pause();
    evList.following = true;
    $('ev-back').hidden = true;
    setMoment(events[evList.index(Number(row.dataset.k))].at);
  });

  // ── «Modem»: the page at the moment, as the app's player holds it there (GET /api/mlog/at/<ms>) ──
  let asking = false;
  let askedReading = '';
  let askedAt = null;

  /**
   * What the moment's answer depends on: the reading it stands on; with a page open, the signalling before it too
   * (a page changes with the messages: an access, a session) and the SIM it is of.
   */
  function momentKey() {
    const reading = upTo(stepTimes, moment) - 1;
    return pageShown() ? reading + ':' + upTo(rowTimes, moment) + ':' + dataSim : String(reading);
  }

  /**
   * The reading the moment stands on changed (or [force]): «Modem» asks for it — one question at a time, the newest,
   * not more than eight a second however fast the player runs or the timeline is dragged; when efira.app says «too
   * many», the same again a second later, the cards as they were meanwhile.
   */
  async function askMoment(force) {
    const reading = momentKey();
    if (!force && reading === askedReading) return;
    askedReading = reading;
    if (force) askedAt = null;
    if (asking) return;
    asking = true;
    let last = 0;
    while (askedAt !== askedReading) {
      const wait = 120 - (performance.now() - last);
      if (wait > 0) await sleep(wait);
      askedAt = askedReading;
      last = performance.now();
      try {
        const pagesFor = pageShown() ? dataSim : 0;
        const answer = await ask('/api/mlog/at/' + Math.round(moment) + (pagesFor ? '?pages=' + pagesFor : ''));
        answer.pagesFor = pagesFor;
        renderMoment(answer);
      } catch (failed) {
        if (failed.status === 429 || failed.status === 503) {
          await sleep(1000);
          askedAt = null;
          continue;
        }
        if (failed.status !== 401 && failed.status !== 410) {
          $('n-note').textContent = reason(failed.status || 0, parse(failed.body || ''));
          $('n-note').classList.add('err');
        }
        break;
      }
    }
    asking = false;
  }

  /** A level in «Modem»: its value over a bar in its legend's colour — the legend of the cell's [rat], for its [sim]. */
  function lvl(v, kind, unit, rat, sim) {
    if (v == null) return null;
    const key = legendKey(kind.toUpperCase(), rat);
    const bar2 = el('span', 'lvl', number(v, Number.isInteger(v) ? 0 : 1) + (unit || ''));
    bar2.style.setProperty('--c', legendColor(key, v, sim));
    bar2.style.setProperty('--w', (legendRatio(key, v, sim) * 100).toFixed(1) + '%');
    return bar2;
  }

  function mhz(khz) {
    return khz == null ? null : (khz % 1000 ? (khz / 1000).toFixed(1) : String(khz / 1000)) + ' MHz';
  }

  /** A log made of an iPhone's sysdiagnose: written by no Android, its firmware iOS. */
  function isIphoneLog() {
    return !!log && !log.android && /^iOS /.test(log.firmware || '');
  }

  /** A log made of a modem's raw packets (a .trp here, a raw log in the desktop viewers): no Android, no app and no iPhone wrote it. */
  function isRawLog() {
    return !!log && log.app === '' && !log.android && !isIphoneLog() && !/^Apple /.test(log.device || '');
  }

  function renderMoment(d) {
    lastMoment = d;
    markCarrying(d.dataSlot);
    servingPanel(d);
    if (pageShown() && d.pagesFor === dataSim) drawPage(d);
    const parts = [];
    if (d.readingAt != null) parts.push('Reading of ' + clock(d.readingAt));
    else parts.push('No reading yet at this moment');
    if (d.stopped) parts.push({ PERMISSION: 'the app could not read cells (permissions)', LOCATION_OFF: 'location was off: Android hides the cells', NO_SIM: 'no SIM or no modem' }[d.stopped] || d.stopped);
    // An iPhone's sysdiagnose made into a log (Iphone.java): no root — the modem's own trace where the reading has its
    // figures, else the QMI of the system log.
    if (d.source && isIphoneLog()) parts.push((d.sims || []).some((s) => s.diag) ? 'iPhone, the modem’s trace' : 'iPhone, the system log');
    else if (d.source === 'RECORDED') parts.push('Values decoded by the recorder');
    else if (d.source && isRawLog()) parts.push((log.chip || 'Modem') + ', the modem’s own packets');
    else if (d.source) parts.push({ QUALCOMM: 'Qualcomm (root)', SHANNON: 'Shannon (root)', MEDIATEK: 'MediaTek (root)', ANDROID: 'Android, no root', SHIZUKU: 'Android with Shizuku', SCRIPT: 'a script' }[d.source] || d.source);
    $('n-note').textContent = parts.join(' · ');
    $('n-note').classList.remove('err');
    const sims = (d.sims || []).slice().sort((a, b) => a.slot - b.slot);
    const box = $('n-sims');
    if (!sims.length) {
      box.replaceChildren(empty(d.readingAt == null ? 'Play on, or move the timeline to where the log has readings.' : 'No SIM in this reading.'));
      return;
    }
    // A phone, as the app's Cell Table: the SIM picked in the head alone, what its panel above shows not again.
    const own = layout === 'narrow' ? sims.filter((s) => s.slot + 1 === dataSim) : [];
    box.replaceChildren(...(own.length ? own.map(cellsPage) : sims.map((s) => simCard(s, d.source))));
    // The table's values and names, too wide for a phone's columns, smaller (the app's FitText).
    if (own.length) fitText([...box.querySelectorAll('.ctr > b, .ct-b > b, .ctr .bar, .ct-hd > span, .cpage > .fr .fc > b:not(.over), .cpage > .fr .bar')], 0.6);
  }

  // ── A phone's Cell Table, as the app's page (CellsPage): under the panel the serving cell's head, then a table a
  // technology — its title in the middle, its columns' names, its rows on a card ──
  /** A level as the app's bar in a table or a head: its value (and [unit]) over the legend's colour for [rat]. */
  function tableBar(kind, v, rat, unit) {
    return levelBar(kind, v, v == null ? null : number(v, Number.isInteger(v) ? 0 : 1) + (unit || ''), rat);
  }

  /** The app's head lines (HeadLines, «centred»): a name before each value, a block in the middle of a card. */
  function headLines(lines) {
    const box = el('div', 'hl');
    for (const [name, ...cells] of lines) {
      const row = el('div', 'hl-r');
      const values = el('div', 'hl-v');
      values.style.setProperty('--n', String(cells.length));
      for (const c of cells) values.append(c instanceof Node ? c : value(c));
      row.append(el('span', 'hl-n', name), values);
      box.append(row);
    }
    return card(box);
  }

  /** A line of facts in the app's weights: each cell [weights][k] of the line, as a Row's weighted cells share it. */
  function weighed(line, weights) {
    [...line.children].forEach((cell, k) => { cell.style.flexGrow = String(weights[k] ?? 1); });
    return line;
  }

  /**
   * The app's NrLegHead: band, the SSB's frequency, the carrier's width, GSCN and (the modem's) the bandwidth part; under
   * them the transmit powers and BLER as bars, TA and the CSI-RS ports — five in the very columns of the five above. The
   * frequency is wider than its column: it runs over into the gaps beside it at its size rather than shrinking.
   */
  function nrHead(s, leg, anchor) {
    const legs = (s.diag && s.diag.nr) || [];
    const carrier = legs.find((x) => x.pcell !== false) || legs[0] || null;
    const shown = shownRows(s);
    const modem = !!s.diag && shown.all;
    const frequency = leg.arfcn != null ? nrArfcnMhz(leg.arfcn).toFixed(2).replace('.', ',') + ' MHz' : null;
    const width = carrier && carrier.bandwidthMhz != null ? carrier.bandwidthMhz + ' MHz' : leg.bandwidthKhz != null ? leg.bandwidthKhz / 1000 + ' MHz' : null;
    const band = leg.band ? bandFrequency(leg.band) || bandLabel(leg.band) : null;
    const gscn = leg.arfcn != null ? nrGscn(leg.arfcn) : null;
    const top = modem
      ? weighed(facts('Band', band, 'Freq.', frequency, 'CBW', width, 'GSCN', gscn, 'BWP-ID', carrier && carrier.bwp != null ? String(carrier.bwp) : null), [1, 1, 1, 0.5, 0.6])
      : weighed(facts('Band', band, 'Freq.', frequency, 'CBW', width, 'GSCN', gscn), [0.8, 1.3, 0.9, 0.8]);
    if (modem && frequency) top.children[1].lastChild.classList.add('over');
    const out = [top];
    const steps = (s.diag && s.diag.nrTimingAdvance) ?? (anchor.rat === 'NR' ? anchor.ta : null);
    const ta = steps != null ? String(steps) : leg.taUs != null ? leg.taUs + ' µs' : null;
    // Of a source with only some of the figures, the bars its log has.
    const bars = !s.diag || modem ? [] : [
      shown.nr('ulPucch') && ['PUCCH Tx', tableBar('TX_POWER', carrier && carrier.ulPucch, 'NR', ' dBm')],
      shown.nr('ulPower') && ['PUSCH Tx', tableBar('TX_POWER', carrier && carrier.ulPower, 'NR', ' dBm')],
      shown.totals('nrTxPower') && ['TxPower', tableBar('TX_POWER', totalsOf(s.diag).nrTxPower, 'NR', ' dBm')],
      shown.nr('bler') && ['BLER', tableBar('BLER', carrier && carrier.bler, 'NR', ' %')],
    ].filter(Boolean);
    if (bars.length) {
      out.push(weighed(facts(...bars.flat(), 'TA', ta), [...bars.map(() => 1), 0.5]));
      return out;
    }
    if (!modem && ta == null) return out;
    out.push(modem
      ? weighed(facts('PUCCH Tx', tableBar('TX_POWER', carrier && carrier.ulPucch, 'NR', ' dBm'), 'PUSCH Tx', tableBar('TX_POWER', carrier && carrier.ulPower, 'NR', ' dBm'),
        'BLER', tableBar('BLER', carrier && carrier.bler, 'NR', ' %'), 'TA', ta, 'Ports', carrier && carrier.csiPorts != null ? String(carrier.csiPorts) : null), [1, 1, 1, 0.5, 0.6])
      : facts('TA', ta));
    return out;
  }

  /** LTE's downlink channels: [first, last, the first's MHz], 100 kHz apart (TS 36.101 table 5.7.3-1; the app's ChannelBands.kt). */
  const LTE_CHANNELS = [[0, 599, 2110.0], [600, 1199, 1930.0], [1200, 1949, 1805.0], [1950, 2399, 2110.0], [2400, 2649, 869.0], [2650, 2749, 875.0], [2750, 3449, 2620.0], [3450, 3799, 925.0], [3800, 4149, 1844.9], [4150, 4749, 2110.0], [4750, 4949, 1475.9], [5010, 5179, 729.0], [5180, 5279, 746.0], [5280, 5379, 758.0], [5730, 5849, 734.0], [5850, 5999, 860.0], [6000, 6149, 875.0], [6150, 6449, 791.0], [6450, 6599, 1495.9], [6600, 7399, 3510.0], [7500, 7699, 2180.0], [7700, 8039, 1525.0], [8040, 8689, 1930.0], [8690, 9039, 859.0], [9040, 9209, 852.0], [9210, 9659, 758.0], [9660, 9769, 717.0], [9770, 9869, 2350.0], [9870, 9919, 462.5], [9920, 10359, 1452.0], [36000, 36199, 1900.0], [36200, 36349, 2010.0], [36350, 36949, 1850.0], [36950, 37549, 1930.0], [37550, 37749, 1910.0], [37750, 38249, 2570.0], [38250, 38649, 1880.0], [38650, 39649, 2300.0], [39650, 41589, 2496.0], [41590, 43589, 3400.0], [43590, 45589, 3600.0], [45590, 46589, 703.0], [46590, 46789, 1447.0], [46790, 54539, 5150.0], [54540, 55239, 5855.0], [55240, 56739, 3550.0], [56740, 58239, 3550.0], [58240, 59089, 1432.0], [59090, 59139, 1427.0], [59140, 60139, 3300.0], [60140, 60254, 2483.5], [65536, 66435, 2110.0], [66436, 67335, 2110.0], [67336, 67535, 738.0], [67536, 67835, 753.0], [67836, 68335, 2570.0], [68336, 68585, 1995.0], [68586, 68935, 617.0], [68936, 68985, 461.0], [68986, 69035, 460.0], [69036, 69465, 1475.0], [69466, 70315, 1432.0], [70316, 70365, 1427.0], [70366, 70545, 728.0], [70546, 70595, 420.0], [70596, 70645, 422.0], [70646, 70655, 757.0], [70656, 70705, 935.0]];

  /** lteDownlinkMhz: a downlink EARFCN's centre frequency. */
  function lteDownlinkMhz(earfcn) {
    const band = LTE_CHANNELS.find(([first, last]) => earfcn >= first && earfcn <= last);
    return band ? band[2] + (earfcn - band[0]) / 10 : null;
  }

  /** The app's LteHead, «centred»: the serving carrier's band, antennas, channel and frequency, width, RSSI, RSRQ, powers, BLER, TA. */
  function lteHead(s, c) {
    const carriers = (s.diag && s.diag.carriers) || [];
    const first = carriers.find((x) => x.pcell) || carriers[0] || null;
    const band = el('b');
    if (c.band) {
      band.append(bandLabel(c.band));
      const mhz2 = bandFrequency(c.band);
      if (mhz2) band.append(el('small', null, ' ' + mhz2));
    } else band.append(DASH);
    const lines = [['LTE Band', band]];
    const shown = shownRows(s);
    if (s.diag && shown.lte('txAntennas', 'rxAntennas')) lines.push(['eNB Tx/Dev. Rx', first ? antennaPair(first) || '– x –' : '– x –']);
    const dl = c.arfcn != null ? lteDownlinkMhz(c.arfcn) : null;
    lines.push(['EARFCN/Freq DL', c.arfcn != null ? [String(c.arfcn), dl != null ? dl.toFixed(1).replace('.', ',') + ' MHz' : null].filter(Boolean).join(' / ') : null]);
    lines.push(['Bandwidth', mhz(c.bandwidthKhz)]);
    lines.push(['Carrier RSSI', tableBar('RSSI', c.rssi, 'LTE', ' dBm')]);
    lines.push(['RSRQ', tableBar('RSRQ', c.rsrq, 'LTE', ' dB')]);
    if (s.diag && !shown.all) {
      if (shown.totals('lteTxPower')) lines.push(['TxPower', tableBar('TX_POWER', totalsOf(s.diag).lteTxPower, 'LTE', ' dBm')]);
    } else if (s.diag) {
      lines.push(['PUSCH / PUCCH', tableBar('TX_POWER', first && first.ulPower, 'LTE', ' dBm'), tableBar('TX_POWER', first && first.ulPucch, 'LTE', ' dBm')]);
      lines.push(['PDSCH BLER', tableBar('BLER', first && first.bler, 'LTE', ' %')]);
    }
    const ta = el('b');
    if (c.ta != null) {
      ta.append(String(c.ta));
      if (c.taMetres != null) ta.append(el('small', null, '  ≈ ' + Math.round(c.taMetres) + ' m'));
    } else if (c.taMetres != null) ta.append('≈ ' + Math.round(c.taMetres) + ' m');
    else ta.append(DASH);
    lines.push(['Timing Advance', ta]);
    return [headLines(lines)];
  }

  /**
   * The app's CellTable for [rat]: P (beside an LTE anchor the NR leg in the NR table), S1… / PS for the carriers in use,
   * N for the neighbours; band (NR's channel small under it), width, channel, PCI, beam, the levels as bars. The cells in
   * use bright, the neighbours dimmer; dense rows and the cells in use shaded as Customization says.
   */
  function cellRows(rat, rows, s) {
    const nr = rat === 'NR';
    const sim = s.slot + 1;
    const withRsrq = rat === 'LTE' || ((nr || rat === 'UMTS') && rows.some((x) => x.rsrq != null));
    const withSinr = (rat === 'LTE' || nr) && rows.some((x) => x.sinr != null);
    const bars = 1 + (withRsrq ? 1 : 0) + (withSinr ? 1 : 0);
    const withBeam = nr && rows.some((x) => x.beam != null);
    const withWidth = (rat === 'LTE' || nr) && rows.some((x) => x.bandwidthKhz != null);
    const tight = nr && withWidth;
    const levelW = bars === 3 ? (tight ? 1.04 : 1.12) : (tight ? 1.12 : 1.25);
    const sinrW = bars === 3 ? (tight ? 0.9 : 0.95) : levelW;
    const pair = (ids.pci === 'pci' || ids.pci === 'group') && (rat === 'LTE' || nr);
    const idW = pair ? (nr ? 1.3 : 1.15) : 0.8;
    const bandW = nr ? 1.15 : withWidth ? 0.6 : 0.9;
    const widthW = nr ? 0.75 : 0.6;
    const dense = looks.dense;
    const channel = { NR: 'NR-ARFCN', LTE: 'EARFCN', UMTS: 'UARFCN' }[rat] || 'ARFCN';
    const cols = [['', null], [nr && dense ? channel : 'Band', bandW]];
    if (withWidth) cols.push(['BW', widthW]);
    if (!nr) cols.push([channel, 1.1]);
    cols.push([{ UMTS: 'PSC', GSM: 'BSIC' }[rat] || 'PCI', idW]);
    if (withBeam) cols.push(['Beam', 0.68]);
    cols.push([rat === 'UMTS' ? 'RSCP' : rat === 'GSM' ? 'RxLev' : 'RSRP', levelW]);
    if (withRsrq) cols.push([rat === 'UMTS' ? 'Ec/No' : 'RSRQ', levelW]);
    if (withSinr) cols.push(['SINR', sinrW]);
    const grid = '16px ' + cols.slice(1).map(([, w]) => 'minmax(0, ' + w + 'fr)').join(' ');
    const head = el('div', 'ctr ct-hd');
    head.style.gridTemplateColumns = grid;
    for (const [name] of cols) head.append(el('span', null, name));
    const box = el('div', 'ct' + (dense ? ' dense' : ''));
    const pscell = nr ? ((s.diag && s.diag.nr) || []).find((x) => x.pscell) || null : null;
    let primaryShown = rows.some((x) => x.role === 'PRIMARY');
    let carrier = 0;
    for (const x of rows) {
      const neighbour = x.role === 'NEIGHBOUR';
      let role = 'N';
      if (x.role === 'PRIMARY') role = 'P';
      else if (x.role === 'SECONDARY') {
        if (!primaryShown) {
          role = 'P';
          primaryShown = true;
        } else if (pscell && x.arfcn === pscell.arfcn && x.pci === pscell.pci) role = 'PS';
        else role = 'S' + (++carrier);
      }
      const row = el('div', 'ctr' + (neighbour ? ' nb' : looks.shade ? ' sv' : ''));
      row.style.gridTemplateColumns = grid;
      row.append(el('span', 'ct-r', role));
      const cellValue = (v) => value(v == null || v === '' ? null : v);
      if (nr && !dense) {
        const b = el('div', 'ct-b');
        b.append(cellValue(x.band ? bandLabel(x.band) : null), el('small', null, x.arfcn != null ? String(x.arfcn) : DASH));
        row.append(b);
      } else if (nr) row.append(cellValue(x.arfcn));
      else if (rat === 'LTE') row.append(cellValue(x.band ? String(bandNumber(x.band)).padStart(2, '0') : null));
      else row.append(cellValue(x.band || null));
      if (withWidth) row.append(cellValue(x.bandwidthKhz != null ? trim(x.bandwidthKhz / 1000) : null));
      if (!nr) row.append(cellValue(x.arfcn));
      row.append(cellValue(pciText(rat, x.pci)));
      if (withBeam) row.append(cellValue(x.beam));
      const power = rat === 'GSM' ? x.rssi ?? x.rsrp : x.rsrp ?? x.rssi;
      row.append(tableBar(rat === 'UMTS' ? 'RSCP' : rat === 'GSM' ? 'RXLEV' : 'RSRP', power, rat));
      if (withRsrq) row.append(tableBar(rat === 'UMTS' ? 'ECN0' : 'RSRQ', x.rsrq, rat));
      if (withSinr) row.append(levelBar('SINR', x.sinr, x.sinr == null ? null : number(x.sinr, Number.isInteger(x.sinr) ? 0 : 1) + (x.sinrReported ? '*' : ''), rat));
      box.append(row);
    }
    return [el('h3', 'ct-t', (rat === 'UMTS' ? 'WCDMA' : rat) + ' Cell Table'), head, box];
  }

  /** The app's Cell Table page of [s] (the SIM picked in the head), what its panel above shows not again. */
  function cellsPage(s) {
    const page = el('section', 'cpage' + (s.staleAt ? ' stale' : ''));
    if (s.staleAt) page.append(el('p', 'cp-note', 'No serving cell at this moment; its last reading with one, ' + clock(s.staleAt) + ':'));
    const primary = primaryOf(s);
    if (!primary) {
      page.append(el('p', 'cp-note', s.limited ? 'Limited service: emergency calls only.' : 'Not registered on any cell.'));
      return page;
    }
    const leg = primary.rat === 'LTE' ? secondaryOf(s).find((x) => x.rat === 'NR') || null : null;
    if (looks.head !== 'off') {
      if (leg || primary.rat === 'NR') page.append(...nrHead(s, leg || primary, primary));
      else if (primary.rat === 'LTE') page.append(...lteHead(s, primary));
    }
    const serving = s.cells.filter((x) => x.role !== 'NEIGHBOUR');
    const neighbours = s.cells.filter((x) => x.role === 'NEIGHBOUR');
    const kept = fewest(serving, neighbours, primary.rat === 'NR', null).map(([, x]) => x);
    for (const rat of ['NR', 'LTE', 'UMTS', 'GSM']) {
      const rows = kept.filter((x) => x.rat === rat);
      if (rows.length) page.append(...cellRows(rat, rows, s));
    }
    if (!neighbours.length) page.append(el('p', 'cp-note', 'No neighbour cells reported.'));
    if (s.cells.some((x) => x.sinrReported && x.sinr != null)) page.append(el('p', 'cp-note', '* SINR from Android’s signal report: it updates only when the signal level changes, so it can be a few dB off.'));
    return page;
  }

  /** carrierCount: the carriers of [rat] in use — the cells naming them or the modem's, whichever names more. */
  function carrierCount(s, rat) {
    const p = primaryOf(s);
    const cells = (p && p.rat === rat ? 1 : 0) + secondaryOf(s).filter((c) => c.rat === rat).length;
    const modem = rat === 'LTE' ? lteCarriers(s).length : rat === 'NR' ? nrCarriers(s).length : 0;
    return Math.max(cells, modem);
  }

  /**
   * ModemScreen.modeTitle: the title as the app's — the mode and the carriers aggregated now, «LTE 3xCA»,
   * «NR-SA 2xCA»; beside an LTE anchor the two sides apart, NR first, «NR-NSA 1+3CA»; NR-DC's two cell groups apart too, the
   * master's first, "NR-DC 1+7CA", plain "NR-DC" at one each (the carriers of the secondary group: "scg"). Without root Android's count of the
   * carriers in a connection ([carriersTold]) where nothing names them better. Null before the SIM is on a network.
   */
  function modeTitleOf(s, source) {
    if (!s.mode || s.mode === '—') return null;
    const told = s.diag ? 0 : s.carriersTold || 0;
    const ca = (n) => (n >= 2 ? n + 'xCA' : null);
    const p = primaryOf(s);
    if (isSa(s)) {
      const nr = Math.max(carrierCount(s, 'NR'), told);
      const scg = ((s.diag && s.diag.nr) || []).filter((c) => c.scg).length;
      // As NSA, no count while neither group aggregates: 1+1 is dual connectivity alone.
      const mcg = Math.max(1, nr - scg);
      return scg ? ['NR-DC', mcg >= 2 || scg >= 2 ? mcg + '+' + scg + 'CA' : null] : ['NR-SA', ca(nr)];
    }
    if (isNsa(s)) {
      const lte = Math.max(1, carrierCount(s, 'LTE'));
      // Android's count split between the sides where the LTE one is known: the phone lists its LTE SCells, or the count
      // leaves a single NR carrier beside the anchor's.
      const listsLte = secondaryOf(s).some((c) => c.rat === 'LTE');
      const split = told > lte && (listsLte || told - lte === 1) ? told - lte : null;
      // The NR leg is there in NSA even when its cell is not read.
      const nr = Math.max(1, carrierCount(s, 'NR'), split || 0);
      // Android alone shows one NR cell beside the anchor at most, whatever the modem aggregates: «?», not a count it cannot know.
      const nrText = source === 'ANDROID' && nr < 2 && split == null ? '?' : String(nr);
      return ['NR-NSA', lte >= 2 || nr >= 2 ? nrText + '+' + lte + 'CA' : null];
    }
    if (p && p.rat === 'LTE') return ['LTE', ca(Math.max(carrierCount(s, 'LTE'), told))];
    if (s.mode === '2G') return [gsmTitle(s), null];
    return [{ '3G': 'WCDMA', LTE: 'LTE', 'LTE-A': 'LTE', '5G NSA': 'NR-NSA', '5G SA': 'NR-SA' }[s.mode] || s.mode, null];
  }

  /** gsmTitle: a SIM on GSM by its packet side — «EDGE» or «GPRS» while registered for packet data, else «GSM». */
  function gsmTitle(s) {
    if (s.packet !== true) return 'GSM';
    const gprs = s.diag && s.diag.gprs;
    const tbfs = gprs ? [gprs.dlTbf, gprs.ulTbf].filter((t) => t != null) : [];
    const broadcast = s.pages && s.pages.gsm && s.pages.gsm.gprs ? s.pages.gsm.gprs.egprs : null;
    const egprs = s.egprs ?? broadcast ?? (tbfs.length ? tbfs.some((t) => t.egprs) : null);
    return egprs === false ? 'GPRS' : 'EDGE';
  }

  function simCard(s, source, panelled) {
    const card = el('section', 'simcard' + (s.staleAt ? ' stale' : '') + (panelled ? ' panelled' : ''));
    const head = el('div', 'sh');
    const primary = s.cells.find((c) => c.role === 'PRIMARY');
    // As the app titles its page: the mode and the carriers aggregated («LTE 3xCA», «NR-NSA 1+3CA»), the network under it.
    const title = modeTitleOf(s, source);
    const titled = el('b', null, title ? title[0] : primary ? primary.rat : 'No service');
    // The aggregation after the mode in the app's type, smaller and quieter, as its title bar has it: «LTE 3xCA».
    if (title && title[1]) titled.append(el('span', 'agg', ' ' + title[1]));
    head.append(titled);
    head.append(el('span', 'sim', s.slot >= 0 ? 'SIM ' + (s.slot + 1) : 'SIM'));
    const plmn = primary && primary.mcc ? primary.mcc + ' / ' + primary.mnc : '';
    head.append(el('span', 'op', [s.carrier, plmn].filter(Boolean).join(' · ')));
    if (s.staleAt) head.append(el('span', 'old', 'No serving cell at this moment; its last reading with one, ' + clock(s.staleAt) + ':'));
    // Under the panel (a phone) the title bar says the mode and the network: only the stale reading's line is left.
    if (panelled) head.replaceChildren(...head.querySelectorAll('.old'));
    if (head.childElementCount) card.append(head);
    if (!primary) {
      card.append(el('p', 'none', s.limited ? 'Limited service: emergency calls only.' : 'Not registered on any cell.'));
      return card;
    }
    const facts = el('div', 'facts2');
    // The facts the panel shows (servingPanel), by their place: the serving cell's first eight (seven of 3G and 2G); beside
    // an NR leg, which the panel puts on top, the anchor's network, TAC and identity alone.
    const leg = primary.rat === 'LTE' ? secondaryOf(s).find((x) => x.rat === 'NR') : null;
    const inPanel = !panelled ? new Set() : leg ? new Set([5, 7, 8]) : new Set([1, 2, 3, 4, 5, 6, 7, 8]);
    let factAt = 0;
    const factOf = (label, value) => {
      if (inPanel.has(++factAt)) return;
      if (value == null || value === '') return;
      const f = el('div', 'f');
      const b = el('b');
      if (value instanceof Node) b.append(value);
      else b.textContent = value;
      f.append(el('span', null, label), b);
      facts.append(f);
    };
    const c = primary;
    // The signal report's SINR (no root), not measured now: marked, as the note under the cell table says.
    const sinrUnit = (x) => (x.sinrReported ? '* dB' : ' dB');
    if (c.rat === 'NR') {
      factOf('SSB-ARFCN', c.arfcn);
      factOf('PCI', pciText('NR', c.pci));
      factOf('SS-RSRP', lvl(c.rsrp, 'rsrp', ' dBm', 'NR', s.slot + 1));
      factOf('SS-SINR', lvl(c.sinr, 'sinr', sinrUnit(c), 'NR', s.slot + 1));
      factOf('PLMN', plmn);
      factOf('Band', c.band);
      factOf('TAC', areaText('NR', c.tac));
      factOf(cellLabel('NR'), cellText('NR', c.cellId, s.slot + 1));
      factOf('SS-RSRQ', lvl(c.rsrq, 'rsrq', ' dB', 'NR', s.slot + 1));
      factOf('Freq.', c.mhz != null ? c.mhz.toFixed(2) + ' MHz' : null);
      factOf('CBW', mhz(c.bandwidthKhz));
      factOf('GSCN', c.gscn);
      // As the app's NR head: the modem's TA of the last random access in steps; without root Android's, in microseconds.
      const steps = (s.diag && s.diag.nrTimingAdvance) ?? c.ta;
      factOf('TA', steps != null ? String(steps) : c.taUs != null ? c.taUs + ' µs' : null);
    } else if (c.rat === 'LTE') {
      factOf('EARFCN', c.arfcn);
      factOf('PCI', pciText('LTE', c.pci));
      factOf('RSRP', lvl(c.rsrp, 'rsrp', ' dBm', 'LTE', s.slot + 1));
      factOf('SINR', lvl(c.sinr, 'sinr', sinrUnit(c), 'LTE', s.slot + 1));
      factOf('PLMN', plmn);
      factOf('Band', c.band);
      factOf('TAC', areaText('LTE', c.tac));
      factOf(cellLabel('LTE'), cellText('LTE', c.cellId));
      factOf('RSRQ', lvl(c.rsrq, 'rsrq', ' dB', 'LTE', s.slot + 1));
      factOf('RSSI', lvl(c.rssi, 'rssi', ' dBm', 'LTE', s.slot + 1));
      factOf('BW', mhz(c.bandwidthKhz));
      factOf('TA', c.taMetres != null ? '≈ ' + Math.round(c.taMetres) + ' m' : null);
    } else if (c.rat === 'UMTS') {
      factOf('UARFCN', c.arfcn);
      factOf('PSC', c.pci);
      factOf('RSCP', lvl(c.rsrp, 'rscp', ' dBm', 'UMTS', s.slot + 1));
      factOf('Ec/N0', lvl(c.rsrq, 'ecn0', ' dB', 'UMTS', s.slot + 1));
      factOf('PLMN', plmn);
      factOf('LAC', areaText('UMTS', c.tac));
      factOf(cellLabel('UMTS'), cellText('UMTS', c.cellId));
      factOf('RSSI', c.rssi != null ? number(c.rssi, 0) + ' dBm' : null);
    } else {
      factOf('ARFCN', c.arfcn);
      factOf('BSIC', pciText('GSM', c.pci));
      factOf('RxLev', lvl(c.rssi != null ? c.rssi : c.rsrp, 'rxlev', ' dBm', 'GSM', s.slot + 1));
      factOf('C/I', c.sinr != null ? number(c.sinr, 1) + ' dB' : null);
      factOf('PLMN', plmn);
      factOf('LAC', areaText('GSM', c.tac));
      factOf('CID', cellText('GSM', c.cellId));
    }
    // «Table header» off (Customization): no head over the cell table, as the app's «Off».
    if (looks.head !== 'off' && facts.childElementCount) card.append(facts);
    const serving = s.cells.filter((x) => x.role !== 'NEIGHBOUR');
    const neighbours = s.cells.filter((x) => x.role === 'NEIGHBOUR');
    card.append(el('h4', null, c.rat + ' Cell Table'));
    const shownCells = fewest(serving, neighbours, c.rat === 'NR', ((s.diag && s.diag.nr) || []).find((x) => x.pscell) || null);
    card.append(cellTable(s.slot + 1, shownCells, serving.length));
    // A SINR the signal report gave (no root): what its asterisk means (the app's modem_sinr_reported_note).
    if (shownCells.some(([, x]) => x.sinrReported && x.sinr != null)) {
      card.append(el('p', 'cnote', '* SINR from the signal report: Android passes it on only when the signal level changes, so it can lag by a few dB.'));
    }
    const diag = s.diag;
    const carriers = diag ? [...(diag.carriers || []).map((x) => ['LTE', x]), ...(diag.nr || []).map((x) => ['NR', x])] : [];
    if (carriers.length) {
      card.append(el('h4', null, 'Carriers · from the modem'));
      const shown = shownRows(s);
      card.append(carrierTable(carriers, shown));
      const [goesDown, goesUp] = waysOf(shown);
      const sum = el('p', 'dsum');
      const total = (v) => el('b', null, (v == null ? '—' : shown.all ? v.toFixed(2) : trim(v)) + ' Mbps');
      if (goesDown) sum.append('Down ', total(diag.totalMbps));
      if (goesUp) sum.append(goesDown ? ' · Up ' : 'Up ', total(diag.totalUlMbps));
      if (goesDown || goesUp) card.append(sum);
    }
    return card;
  }

  function table(heads, bodyRows) {
    const wrap = el('div', 'tw');
    const t = el('table', 'cells');
    const thead = el('thead');
    const hr = el('tr');
    for (const h of heads) hr.append(el('th', null, h));
    thead.append(hr);
    const tbody = el('tbody');
    for (const r of bodyRows) tbody.append(r);
    t.append(thead, tbody);
    wrap.append(t);
    return wrap;
  }

  function td(value, className) {
    const cell = el('td', className);
    if (value instanceof Node) cell.append(value);
    else if (value != null) cell.textContent = value;
    return cell;
  }

  /** The app's cell table: serving cells first (P, S1…), the neighbours under them, faint. */
  /**
   * The cell table's rows as the app cuts them («Rows in the table»): every serving cell, then as many neighbours of each
   * technology as its table has room for — the strongest (RSRP, RSCP, else RSSI) — in the order they came; NR's by
   * whether NR serves ([standalone]) or is beside LTE. The cells in use take half the rows at most: NR-DC's eight carriers
   * left none to a neighbour. NR-DC's PSCell ([pscell], the carrier marked so) is «PS», the others «S1», «S2»…
   */
  function fewest(serving, neighbours, standalone, pscell) {
    const most = (rat) => (rat === 'NR' ? (standalone ? looks.rowsSa : looks.rowsNsa) : rat === 'LTE' ? looks.rowsLte : looks.rowsOlder);
    const kept = new Set();
    for (const rat of new Set(neighbours.map((x) => x.rat))) {
      const limit = most(rat);
      const theirs = neighbours.filter((x) => x.rat === rat);
      if (!limit) {
        theirs.forEach((x) => kept.add(x));
        continue;
      }
      const room = Math.max(limit - serving.filter((x) => x.rat === rat).length, Math.floor(limit / 2));
      theirs.slice().sort((a, b) => (b.rsrp ?? b.rssi ?? -Infinity) - (a.rsrp ?? a.rssi ?? -Infinity)).slice(0, room).forEach((x) => kept.add(x));
    }
    let second = 0;
    const primaryRat = (serving.find((x) => x.role === 'PRIMARY') || serving[0] || {}).rat;
    const isPscell = (x) => pscell && x.rat === 'NR' && x.arfcn === pscell.arfcn && x.pci === pscell.pci;
    return serving.map((x) => [x.role === 'PRIMARY' ? 'P' : isPscell(x) ? 'PS' : 'S' + (++second), x])
      .concat(neighbours.filter((x) => kept.has(x)).map((x) => [x.rat === primaryRat ? 'N' : x.rat, x]));
  }

  /**
   * The cell table. Customization: dense rows (no lines between them, little room over and under each, lower bars — the
   * app's «Dense rows»), the cells in use (P, S1…) on a grey band apart from the neighbours (its «Shade the cells in use»).
   */
  function cellTable(sim, list, servingCount) {
    const wrap = table(['', 'Band', 'Channel', 'PCI', 'RSRP', 'RSRQ', 'SINR', 'BW'], list.map(([label, x], k) => {
      const tr = el('tr', k >= servingCount ? 'nb' : looks.shade ? 'sv' : null);
      const umts = x.rat === 'UMTS';
      const gsm = x.rat === 'GSM';
      tr.append(
        td(label, 'r'),
        td(x.band || (umts || gsm ? x.rat : null)),
        td(x.arfcn),
        td(pciText(x.rat, x.pci)),
        td(gsm ? lvl(x.rssi != null ? x.rssi : x.rsrp, 'rxlev', '', 'GSM', sim) : lvl(x.rsrp, umts ? 'rscp' : 'rsrp', '', x.rat, sim)),
        td(lvl(x.rsrq, umts ? 'ecn0' : 'rsrq', '', x.rat, sim)),
        // The signal report's SINR (no root) marked, as the note under the table says.
        td(umts || gsm ? null : lvl(x.sinr, 'sinr', x.sinrReported ? '*' : '', x.rat, sim)),
        td(mhz(x.bandwidthKhz)),
      );
      return tr;
    }));
    if (looks.dense) wrap.firstChild.classList.add('dense');
    return wrap;
  }

  /** An amount as the cell table's small bar: from 0 to [top], blue (the app's AmountBar). */
  function amt(v, top, digits) {
    if (v == null) return null;
    const bar2 = el('span', 'lvl', number(v, digits));
    bar2.style.setProperty('--c', AMOUNT_BLUE);
    bar2.style.setProperty('--w', (Math.max(0.06, Math.min(1, v / top)) * 100).toFixed(1) + '%');
    return bar2;
  }

  function carrierTable(list, shown) {
    const fixed = (v, digits) => (v == null ? null : number(v, digits));
    // The columns the log has (all of them from a modem that counts), each by its place in the row below.
    const either = (...names) => shown.lte(...names) || shown.nr(...names);
    const heads = [
      ['', true], ['Band', true], ['Channel', true], ['PCI', true], ['BW', either('bandwidthMhz')], ['DL Mbps', either('downMbps')], ['UL Mbps', either('upMbps')],
      ['MCS', either('mcs')], ['BLER %', either('bler')], ['Mod', either('modulation')], ['Layers', either('layers')], ['RB', either('rbs')],
    ];
    const kept = (cells) => cells.filter((_, k) => heads[k][1]);
    return table(kept(heads).map(([head]) => head), list.map(([rat, x]) => {
      const tr = el('tr');
      tr.append(...kept([
        td(rat + (x.pcell ? ' P' : ''), 'r'),
        td(x.band != null ? (rat === 'NR' ? 'n' : 'B') + x.band : null),
        td(x.earfcn != null ? x.earfcn : x.arfcn),
        td(x.pci),
        td(x.bandwidthMhz != null ? x.bandwidthMhz + ' MHz' : null),
        td(shown.all ? fixed(x.mbps, 2) : trim(x.downMbps)),
        td(shown.all ? fixed(x.ulMbps, 2) : trim(x.upMbps)),
        // As the app's CA tables: MCS and RB blue bars (31; 100 RB on LTE, 273 on NR), BLER the legend's.
        td(amt(x.mcs, 31, 1)),
        td(x.bler != null ? lvl(Math.round(x.bler * 10) / 10, 'bler', '', rat === 'NR' ? 'NR' : 'LTE', dataSim) : null),
        td(x.modulation),
        td(fixed(x.layers, 1)),
        td(amt(x.rbs, rat === 'NR' ? 273 : 100, 0)),
      ]));
      return tr;
    }));
  }

  // ── The app's other pages: what "Modem" swipes to beside the cells (DiagPages.kt, RachPage.kt), in the middle ──
  // For the SIM picked at the top, each the app's own for the mode that SIM is in at the moment (its heading says
  // which: «EUTRA Sessions», «SA Access Channel»…): the moment's answer carries what they read for that SIM alone
  // (/api/mlog/at/<ms>?pages=<SIM>). Laid out as the app lays them out: a heading, cards of facts — up to four a
  // line, the name over the value —, a dash where the app has none.
  // [signalled]: read off the modem's own diagnostics (root); [modes]: the app has the page only in these modes of the SIM
  // (a tab of the log's SIM in none of them is left out; at a moment in another mode the page says so); [charts]: the
  // charts under it, the Charts tab's, over the same minutes.
  // ── The pages' order, as the app's (PageOrder.kt): each mode its own pages in the default order, a saved
  // order kept per mode (the app's «Page order»); a log's tabs in the order of the mode its SIM spent most readings in,
  // the pages of its other modes put in after the page they follow there; a page the app would not show in the mode the
  // SIM is in at the moment dimmed, still there to open ──
  /** PageOrder.defaultPages with root (and [plain]: without, Android's connections), the hidden pages (GNSS, Site Carriers) out. */
  const SET_PAGES = {
    'nr-nsa': ['graph', 'rach', 'sessions', 'dedicated', 'ca-dl', 'lte-ul', 'ca-ul', 'dual', 'cells', 'data', 'config', 'signalling', 'events'],
    'nr-sa': ['graph', 'rach', 'sessions', 'dedicated', 'ca-ul', 'ca-dl', 'cells', 'data', 'config', 'signalling', 'events'],
    lte: ['graph', 'rach', 'sessions', 'mimo', 'ca-ul', 'spatial', 'ca-dl', 'cells', 'data', 'config', 'dedicated', 'signalling', 'events'],
    wcdma: ['graph', 'sessions', 'rach', 'data', 'cells', 'dedicated', 'config', 'signalling', 'events'],
    gsm: ['graph', 'sessions', 'data', 'rach', 'cells', 'config', 'dedicated', 'signalling', 'events'],
    // Sessions before the graph, Data Metrics after Cell Configurations (the app's order without root).
    plain: ['sessions', 'graph', 'cells', 'config', 'data', 'events'],
  };
  /** The sets' pills, as the app's «Page order» has them (PageSet.MODES). */
  const SET_NAMES = { 'nr-nsa': 'NR-NSA', 'nr-sa': 'NR-SA', lte: 'LTE', wcdma: 'WCDMA', gsm: 'GSM', plain: 'Without root' };
  const MODE_SETS = { NSA: 'nr-nsa', SA: 'nr-sa', LTE: 'lte', WCDMA: 'wcdma', GSM: 'gsm' };
  /** The app's pages (their keys as its saved orders keep them) and this page's tabs. */
  const APP_TABS = {
    graph: 'ch', rach: 'p-rach', sessions: 'p-sess', mimo: 'p-mimo', 'ca-ul': 'p-caul', spatial: 'p-spat', 'ca-dl': 'p-cadl',
    'lte-ul': 'p-lteul', dual: 'p-dual', cells: 'mod', data: 'p-data', config: 'p-conf', dedicated: 'p-ded', signalling: 'sig', events: 'ev',
  };
  const TAB_APPS = Object.fromEntries(Object.entries(APP_TABS).map(([app, key]) => [key, app]));
  /** The person's orders, a mode's pages each; a mode without one keeps the default. Kept in this browser. */
  const pageOrders = stored('efira.mlog.order');

  /** PageOrder.pageTitle: a page's heading in that mode. */
  function pageTitle(page, set) {
    const plain = set === 'plain';
    const mode = { 'nr-nsa': 'NSA', 'nr-sa': 'SA', gsm: 'GSM', wcdma: 'WCDMA' }[set] || 'LTE';
    switch (page) {
      case 'graph': return plain ? 'Cell Graphing' : mode + ' Cell Graphing';
      // Without the signalling it holds the call alone.
      case 'rach': return l1() ? (set === 'nr-sa' ? 'VoNR Analysis' : 'VxLTE Analysis') : { 'nr-sa': 'SA Access Channel', 'nr-nsa': 'NSA Access Channel', gsm: 'GSM RACH Analysis', wcdma: 'WCDMA RACH Analysis' }[set] || 'LTE RACH Analysis';
      case 'sessions': return plain ? 'Sessions' : { 'nr-sa': 'SA Sessions', gsm: 'GPRS Data PDP Context', wcdma: 'WCDMA UTRA Sessions' }[set] || 'EUTRA Sessions';
      case 'mimo': return 'LTE MIMO';
      case 'ca-ul': return mode + ' CA Matrix UL';
      case 'spatial': return 'LTE MIMO Spatial';
      case 'ca-dl': return { 'nr-nsa': 'EUTRA CA Matrix', 'nr-sa': 'SA CA Matrix DL' }[set] || 'LTE CA Matrix DL';
      case 'lte-ul': return 'LTE CA Matrix UL';
      case 'dual': return 'NSA CA Matrix DL';
      case 'cells': return 'Cell Table';
      case 'config': return set === 'gsm' ? 'GSM Cell Config' : plain ? 'Cell Configurations' : mode + ' Cell Configurations';
      case 'data': return plain ? 'Data Metrics' : set === 'gsm' ? 'GPRS Data Metrics' : mode + ' Data Metrics';
      case 'dedicated': return mode + ' Dedicated Mode';
      case 'signalling': return 'Signaling';
      default: return 'Events';
    }
  }

  /** PageOrder.ordered: the [defaults] in a [saved] order, the ones it lacks after the page they follow by default. */
  function orderedPages(defaults, saved) {
    if (!saved || !saved.length) return defaults.slice();
    const result = [...new Set(saved.filter((p) => defaults.includes(p)))];
    defaults.forEach((page, index) => {
      if (result.includes(page)) return;
      const before = defaults.slice(0, index).reverse().find((p) => result.includes(p));
      result.splice(before == null ? 0 : result.indexOf(before) + 1, 0, page);
    });
    return result;
  }

  function setOrder(set) {
    return orderedPages(setPages(set), pageOrders[set]);
  }

  /**
   * A set's pages for this log: PageOrder.defaultPages — figures read without root (a MediaTek modem's L1 through the RIL, the
   * *#0011# menu) have the pages of their mode as with root, but never the signalling, the random access or Dedicated Mode;
   * the random access's page is the call's there, in a log with one, on LTE and NR.
   */
  function setPages(set) {
    if (!l1() || set === 'plain') return SET_PAGES[set];
    return SET_PAGES[set].filter((page) => !L1_LESS.includes(page) || (page === 'rach' && set !== 'wcdma' && set !== 'gsm' && hadCall()));
  }

  const L1_LESS = ['rach', 'signalling', 'dedicated'];

  /** Some SIM of the log had a call its source told of by the codec alone. */
  function hadCall() {
    if (called == null) called = !!(series && series.sims) && Object.values(series.sims).some((c) => partialOf(c) & PARTIAL.call);
    return called;
  }

  /** The SIM was in such a call at [at]. */
  function callAt(sim, at) {
    const c = columns(sim);
    return !!(c && c.partial && c.t.length) && !!(c.partial[Math.max(0, upTo(c.t, at) - 1)] & PARTIAL.call);
  }

  /** The page [app] is the call's and the SIM has none at [at]: the app takes the page away then. */
  function callOver(app, sim, at) {
    return app === 'rach' && l1() && !callAt(sim, at);
  }

  /**
   * With root, the log has its signalling and the modem's own figures; a MediaTek modem's L1 read without root (Shizuku,
   * the RIL) has the figures alone — the app gives it its mode's pages then (ModemScreen: `l1`). Without either, the
   * pages are Android's, one set whatever the mode.
   */
  function rooted() {
    return rows.length > 0 || modemFigures();
  }

  /** The modem's figures without its signalling: a MediaTek modem's L1 read without root. */
  function l1() {
    return rows.length === 0 && modemFigures();
  }

  /**
   * The charts' columns the app fills from the modem's own figures alone (sampleOf: RBs, modulations, ranks, power, rates), and
   * "partial": a reading of a source with only some of them, bits for what it had.
   */
  const FIGURE_COLUMNS = ['rbs', 'pusch', 'nrpusch', 'down', 'up', 'nrdown', 'nrup', 'dl64', 'dl256', 'dl1024', 'ul64', 'ul256', 'rank1', 'rank2', 'rank3', 'rank4', 'rxd1', 'partial'];
  /** Known.java's bits: levels per receive antenna, a rank or a transmission mode, a transmit power with no channel named, a call. */
  const PARTIAL = { antennas: 1, rank: 2, power: 4, call: 8 };
  let figured = null;
  let called = null;

  /** Some reading of the log had the modem's own figures (DiagStats): a column of them in any SIM's charts. */
  function modemFigures() {
    if (figured == null) figured = !!(series && series.sims) && Object.values(series.sims).some((c) => FIGURE_COLUMNS.some((key) => c[key]));
    return figured;
  }

  /** The bits of "partial" the readings of [c] had together; null for a SIM without such readings. */
  function partialOf(c) {
    return c && c.partial ? c.partial.reduce((all, bits) => all | (bits || 0), 0) : null;
  }

  /**
   * The app's pages the SIM's source never had a figure for (ShownRows.missing): MIMO without levels per antenna, Spatial without
   * a rank or a transmission mode. None where a source that counts gave some of the readings (a rate without "partial").
   */
  function missingPages(sim) {
    const c = columns(sim);
    const had = partialOf(c);
    if (had == null || c.t.some((_, i) => c.partial[i] == null && c.down && c.down[i] != null)) return [];
    return [had & PARTIAL.antennas ? null : 'mimo', had & PARTIAL.rank ? null : 'spatial'].filter(Boolean);
  }

  /** The mode of the SIM's reading [i]: NR alone, LTE with an NR leg beside it, LTE, 3G, 2G; null without one. */
  function modeAtIndex(c, i) {
    const rat = c.rat ? c.rat[i] : null;
    if (rat === 'N') return 'SA';
    if (rat === 'L') return (c.nrrsrp && c.nrrsrp[i] != null) || (c.nrdown && c.nrdown[i] != null) ? 'NSA' : 'LTE';
    if (rat === 'W') return 'WCDMA';
    if (rat === 'G') return 'GSM';
    return null;
  }

  /** The sets of pages the SIM's modes take through the log, the one of most readings first. */
  function logSets(sim) {
    if (!rooted()) return ['plain'];
    const c = columns(sim);
    const counts = new Map();
    if (c) {
      for (let i = 0; i < c.t.length; i++) {
        const mode = modeAtIndex(c, i);
        if (mode) counts.set(MODE_SETS[mode], (counts.get(MODE_SETS[mode]) || 0) + 1);
      }
    }
    return [...counts].sort((a, b) => b[1] - a[1]).map(([set]) => set);
  }

  /** The set of pages of the SIM's mode at [at] (its last reading by then); null before its first. */
  function setAt(sim, at) {
    if (!rooted()) return 'plain';
    const c = columns(sim);
    if (!c || !c.t.length) return null;
    const i = upTo(c.t, at) - 1;
    const mode = modeAtIndex(c, Math.max(0, i));
    return mode ? MODE_SETS[mode] : null;
  }

  /** The log's pages in one order: its main mode's, the others' put in after the page they follow in theirs. */
  function tabOrder(sim) {
    const sets = logSets(sim);
    const order = setOrder(sets[0] || 'lte');
    for (const set of sets.slice(1)) {
      const theirs = setOrder(set);
      theirs.forEach((page, index) => {
        if (order.includes(page)) return;
        const before = theirs.slice(0, index).reverse().find((p) => order.includes(p));
        order.splice(before == null ? 0 : order.indexOf(before) + 1, 0, page);
      });
    }
    return order;
  }

  // The tabs of the pages the app would not show at the moment, dimmed (the set they were marked for).
  let tabsSet;

  function markTabModes() {
    if (!hasReadings) return;
    const set = setAt(dataSim, moment);
    const over = !!set && callOver('rach', dataSim, moment);
    const state = over ? set + ' no call' : set;
    if (state === tabsSet) return;
    tabsSet = state;
    const there = new Set(set ? setPages(set) : []);
    const away = (app) => !!set && !!app && (!there.has(app) || (over && app === 'rach'));
    for (const b of $('tabs').children) {
      const app = TAB_APPS[b.dataset.tab];
      const off = away(app);
      b.classList.toggle('off', off);
      if (!off) b.removeAttribute('title');
      else if (there.has(app)) b.title = 'No call at this moment: the SIM is in one at other moments';
      else b.title = 'Not a page of ' + SET_NAMES[set] + ', the mode at this moment: the SIM is in its mode at other moments';
    }
    for (const dot of $('dcap').children) dot.classList.toggle('off', away(TAB_APPS[dot.dataset.tab]));
    if (layout === 'narrow') pageHeading(0);
  }

  const PAGES = [
    { key: 'p-sess', label: 'Sessions', draw: sessionsPage },
    { key: 'p-rach', label: 'RACH', draw: rachPage, signalled: true },
    { key: 'p-ded', label: 'Dedicated', draw: dedicatedPage, signalled: true, charts: ['Modulation'] },
    { key: 'p-cadl', label: 'CA DL', draw: caDownPage, figures: true, modes: ['LTE', 'NSA', 'SA'] },
    { key: 'p-caul', label: 'CA UL', draw: caUpPage, figures: true, modes: ['LTE', 'NSA', 'SA'] },
    { key: 'p-lteul', label: 'LTE UL', draw: lteUpPage, figures: true, modes: ['NSA'] },
    { key: 'p-dual', label: 'NR DL', draw: nrLegDownPage, figures: true, modes: ['NSA'] },
    { key: 'p-mimo', label: 'MIMO', draw: mimoPage, figures: true, modes: ['LTE'], charts: ['eNB TX antenna differences'] },
    { key: 'p-spat', label: 'Spatial', draw: spatialPage, figures: true, modes: ['LTE'], charts: ['Rank'] },
    { key: 'p-data', label: 'Data', draw: dataPage, charts: ['Throughput'] },
    { key: 'p-conf', label: 'Cell Config', draw: configPage },
  ];
  let rowTimes = [];
  let lastMoment = null;

  function pageOf(key) {
    return PAGES.find((p) => p.key === key) || null;
  }

  function pageShown() {
    return hasReadings && !!pageOf(tab);
  }

  /**
   * The pages this log has for the SIM picked: with readings; those of the signalling (the random access, Dedicated
   * Mode) only where it was read (root) — without it the random access's is the call's, where the SIM had one —, those of the
   * modem's own figures where they were (root, or a MediaTek modem's L1 read without it) and not those its source never had
   * one for; those of some modes only where the SIM was in one of them.
   */
  function pageTabs() {
    if (!hasReadings) return [];
    const modes = simModes(dataSim);
    const missing = missingPages(dataSim);
    const call = l1() && !!(partialOf(columns(dataSim)) & PARTIAL.call);
    return PAGES.map((p) => (call && p.key === 'p-rach' ? { ...p, label: 'Call', signalled: false } : p)).filter((p) => (!p.signalled || rows.length > 0) && (!p.figures || rooted()) && (!p.modes || p.modes.some((m) => modes.has(m))) && !missing.includes(TAB_APPS[p.key]));
  }

  /** The modes the SIM was in through the log, by its readings: NR alone, LTE with an NR leg beside it, LTE, 3G, 2G. */
  function simModes(sim) {
    const c = columns(sim);
    const modes = new Set();
    if (!c) return modes;
    for (let i = 0; i < c.t.length; i++) {
      const mode = modeAtIndex(c, i);
      if (mode) modes.add(mode);
    }
    return modes;
  }

  function drawPage(d) {
    const page = pageOf(tab);
    const box = $('pg');
    if (!page || !box) return;
    const keep = $('v-pg').scrollTop;
    const sim = ((d && d.sims) || []).find((s) => s.slot === dataSim - 1);
    const note = $('pg-note');
    const parts = ['SIM ' + dataSim];
    if (sim && sim.carrier) parts.push(sim.carrier);
    if (d && d.readingAt != null) parts.push('reading of ' + clock(d.readingAt));
    if (sim && sim.staleAt) parts.push('no serving cell now');
    note.textContent = parts.join(' · ');
    if (!d) {
      box.replaceChildren(hint('Reading the moment…'));
    } else if (!sim) {
      box.replaceChildren(hint(d.readingAt == null ? 'Play on, or move the timeline to where the log has readings.' : 'SIM ' + dataSim + ' is not in this reading.'));
    } else {
      box.replaceChildren(...page.draw(sim, d).flat(Infinity).filter(Boolean));
      sameHeading(box);
      fitValues(box);
    }
    buildPageCharts(page);
    $('v-pg').scrollTop = keep;
  }

  // The pieces the app's pages are made of.
  const DASH = '–';

  // ── «Customization» → «Cell identities»: the app's formats (Settings: pciFormat, nrCellIdFormat, gnbLength, tacFormat,
  // lteCellIdFormat, wcdmaLacFormat, wcdmaCellIdFormat, gsmLacFormat, gsmCellIdFormat) and its defaults, for both SIMs;
  // kept in this browser ──
  const ID_DEFAULTS = { pci: 'pci', nr: 'gnb', gnbLength: 0, tac: 'dec', lte: 'split', wcdmaLac: 'dec', wcdma: 'split', gsmLac: 'dec', gsm: 'dec' };
  const ids = Object.assign({}, ID_DEFAULTS, stored('efira.mlog.ids'));
  // «Signaling and events», «Throughput chart», «Cell table» (Settings: modemListOrder, modemSignallingHints,
  // modemSignallingHeaders; modemChartLine, modemChartFill; modemRowsNrNsa, …NrSa, …Lte, …Older), the app's defaults —
  // but the signalling's hints, on here: a log is looked at to be read.
  const LOOK_DEFAULTS = {
    order: 'top', hints: true, headers: false, line: 'straight', fill: false, rowsNsa: 6, rowsSa: 8, rowsLte: 8, rowsOlder: 8, ca: 'block',
    head: 'shown', dense: false, shade: false,
  };
  // A kept set without "v" holds the defaults whole: its "hints off" is that set's default, not a choice, and is
  // dropped once.
  const lookKept = stored('efira.mlog.look');
  if (!lookKept.v) delete lookKept.hints;
  const looks = Object.assign({}, LOOK_DEFAULTS, lookKept, { v: 2 });
  /** TABLE_ROW_CHOICES: «All» (0), then counts. */
  const ROW_CHOICES = [0, 4, 5, 6, 7, 8, 10, 12, 16];

  /** CellIdFormat and NrCellIdFormat: whole or split, decimal or hex. */
  const CELL_FORMATS = {
    dec: { split: false, hex: false }, hex: { split: false, hex: true }, split: { split: true, hex: false }, 'split-hex': { split: true, hex: true },
    gnb: { split: true, hex: false }, 'gnb-hex': { split: true, hex: true },
  };
  /** The cell's own bits: the last 8 of an ECI, the last 16 of a UC-Id; an NCI's 36, split by the gNB ID length. */
  const LTE_CELL_BITS = 8;
  const WCDMA_CELL_BITS = 16;
  const NCI_BITS = 36;
  const GNB_DEFAULT = 24;
  /** The series' letter of a technology, as the moment's cells name it. */
  const RAT_NAMES = { L: 'LTE', N: 'NR', W: 'UMTS', G: 'GSM' };

  function inBase(value, hex) {
    return hex ? value.toString(16).toUpperCase() : String(value);
  }

  /** [id] whole, or split above its last [cellBits] bits (NCIs need more than 32 bits: no bitwise operators). */
  function writeId(id, cellBits, format) {
    if (!format.split) return inBase(id, format.hex);
    const cell = id % 2 ** cellBits;
    return inBase((id - cell) / 2 ** cellBits, format.hex) + ' / ' + inBase(cell, format.hex);
  }

  /** PciFormat; a GSM BSIC as its NCC and BCC, a digit each; a UMTS scrambling code as it is. */
  function pciText(rat, pci, format) {
    if (pci == null) return null;
    if (rat === 'GSM') return String((pci >> 3) & 7) + String(pci & 7);
    if (rat !== 'LTE' && rat !== 'NR') return String(pci);
    switch (format || ids.pci) {
      case 'hex': return pci.toString(16).toUpperCase();
      case 'group': return Math.floor(pci / 3) + ' / ' + (pci % 3);
      case 'pci': return String(pci).padStart(3, '0') + ' / ' + (pci % 3);
      default: return String(pci);
    }
  }

  function areaLabel(rat) {
    return rat === 'LTE' || rat === 'NR' ? 'TAC' : 'LAC';
  }

  /** A TAC (LTE's and NR's, one format) or a LAC, as its technology's format writes it. */
  function areaText(rat, value) {
    if (value == null) return null;
    const key = rat === 'LTE' || rat === 'NR' ? ids.tac : rat === 'UMTS' ? ids.wcdmaLac : ids.gsmLac;
    return inBase(Number(value), key === 'hex');
  }

  /** What a cell's identity is headed with: split, its station and itself; whole, «Cell ID» (GSM's «CID»). */
  function cellLabel(rat) {
    if (rat === 'NR') return CELL_FORMATS[ids.nr].split ? 'gNB / Cell' : 'Cell ID';
    if (rat === 'LTE') return CELL_FORMATS[ids.lte].split ? 'eNB / Cell' : 'Cell ID';
    if (rat === 'UMTS') return CELL_FORMATS[ids.wcdma].split ? 'RNC / Cell' : 'CID';
    return 'CID';
  }

  /** The cell's identity as its technology's format writes it; an NCI split at the gNB ID length of [sim]'s log. */
  function cellText(rat, id, sim) {
    if (id == null) return null;
    id = Number(id);
    if (rat === 'NR') return writeId(id, NCI_BITS - gnbBits(sim), CELL_FORMATS[ids.nr]);
    if (rat === 'LTE') return writeId(id, LTE_CELL_BITS, CELL_FORMATS[ids.lte]);
    if (rat === 'UMTS') return writeId(id, WCDMA_CELL_BITS, CELL_FORMATS[ids.wcdma]);
    return inBase(id, ids.gsm === 'hex');
  }

  /** The identity whole, in its format's base: «Cell ID» beside «eNB/Cell» or «gNB/Cell» (the pages). */
  function cellWhole(rat, id) {
    if (id == null) return null;
    const key = rat === 'NR' ? ids.nr : rat === 'LTE' ? ids.lte : rat === 'UMTS' ? ids.wcdma : ids.gsm;
    return inBase(Number(id), CELL_FORMATS[key] ? CELL_FORMATS[key].hex : key === 'hex');
  }

  /** The identity split, in its format's base: «eNB/Cell», «gNB/Cell» beside «Cell ID» (the pages). */
  function cellSplit(rat, id, sim) {
    if (id == null) return null;
    const hex = CELL_FORMATS[rat === 'NR' ? ids.nr : ids.lte].hex;
    return writeId(Number(id), rat === 'NR' ? NCI_BITS - gnbBits(sim) : LTE_CELL_BITS, { split: true, hex });
  }

  // The gNB ID length «Auto» splits at, a SIM's: what its log's NCIs show where they show it surely, else 24 bits (the
  // app's NciSplit.guess and GnbLengths; the page reads no SIB1).
  const gnbGuesses = new Map();

  function gnbGuess(sim) {
    const c = columns(sim);
    if (!c) return null;
    if (gnbGuesses.has(c)) return gnbGuesses.get(c);
    const ncis = new Set();
    (c.cell || []).forEach((id, i) => {
      if (id != null && (c.rat || [])[i] === 'N' && id >= 1 && id < 2 ** NCI_BITS) ncis.add(Number(id));
    });
    let guess = ncis.size ? { bits: null, gnbs: 0, ncis: ncis.size } : null;
    if (ncis.size >= 2) {
      // A cell's number sits in the lowest bits; between it and the gNB's the bits are zero in every NCI, while the
      // gNB's lowest bit is set in about half of them: the highest of the 14 lowest bits no NCI has tops the cell's.
      let seen = 0;
      for (const nci of ncis) seen |= nci % 2 ** 14;
      let top = -1;
      for (let bit = 13; bit >= 0; bit--) {
        if (!(seen & (1 << bit))) {
          top = bit;
          break;
        }
      }
      const cellBits = top + 1;
      // Taken only when the bit under it is clear too (one clear bit may be a hole among the cells' numbers).
      if (top >= 1 && cellBits >= NCI_BITS - 32 && !(seen & (1 << (top - 1)))) {
        guess.bits = NCI_BITS - cellBits;
        guess.gnbs = new Set([...ncis].map((nci) => Math.floor(nci / 2 ** cellBits))).size;
      }
    }
    gnbGuesses.set(c, guess);
    return guess;
  }

  /** Four gNBs or more: a wrong guess would be one chance in 16 or less (GnbGuess.sure). */
  function gnbBits(sim) {
    if (ids.gnbLength) return ids.gnbLength;
    const guess = gnbGuess(sim || dataSim);
    return guess && guess.bits && guess.gnbs >= 4 ? guess.bits : GNB_DEFAULT;
  }

  /** The smallest a value is set to fit, a share of its size (the app's FIT_LEAST). */
  const FIT_LEAST = 0.7;
  let fitWidth = 0;

  /**
   * Values too wide for their room set smaller, as the app's FitText: a group's together (a NamedLines', the pair's
   * first), down to FIT_LEAST of their size; still too wide at that, they go on to the next line. Again when the page
   * gets another width.
   */
  function fitValues(root) {
    if (!fitWidth) {
      fitWidth = -1;
      new ResizeObserver(() => {
        const box = $('pg');
        if (box.clientWidth && box.clientWidth !== fitWidth) {
          fitWidth = box.clientWidth;
          fitValues(box);
        }
      }).observe($('pg'));
    }
    fitRanks(root);
    const bars = [...root.querySelectorAll('.pc:is(.cols-3, .cols-4, .cols-5) .bar')];
    for (const b of bars) b.style.fontSize = '';
    if (bars.length) fitText(bars, FIT_LEAST);
    const groups = [...root.querySelectorAll('.fit')];
    // A value marked itself (fitPlain) is a group of its own, as the app's FitPlain fits each value alone.
    const all = groups.map((group) => (group.tagName === 'B' ? [group] : [...group.querySelectorAll('b')]));
    for (const values of all) for (const b of values) {
      b.style.fontSize = '';
      b.classList.remove('wrap');
    }
    // Read all first, then write: one layout for the page.
    const shares = all.map((values) => {
      let share = 1;
      for (const b of values) if (b.clientWidth && b.scrollWidth > b.clientWidth + 0.5) share = Math.min(share, b.clientWidth / b.scrollWidth * 0.98);
      return share;
    });
    const sizes = all.map((values) => (values.length ? parseFloat(getComputedStyle(values[0]).fontSize) : 0));
    all.forEach((values, k) => {
      if (shares[k] >= 1) return;
      for (const b of values) b.style.fontSize = (sizes[k] * Math.max(FIT_LEAST, shares[k])).toFixed(2) + 'px';
    });
    all.forEach((values, k) => {
      if (shares[k] >= FIT_LEAST) return;
      for (const b of values) if (b.scrollWidth > b.clientWidth + 0.5) b.classList.add('wrap');
    });
  }

  /**
   * Two facts as one pair in the middle of the line, «DNN» and «Slice (SD/SST)» (MiddlePair): a short first value
   * brings the second in, a long one takes it to the edge, and gets smaller once the line is full.
   */
  function middlePair(first, firstValue, second, secondValue) {
    const line = el('div', 'mp');
    const a = el('div', 'fc fit');
    a.append(el('span', null, first), value(firstValue));
    const b = el('div', 'fc');
    b.append(el('span', null, second), value(secondValue));
    line.append(a, b);
    return line;
  }

  /**
   * A session's rates and addresses side by side, so that a session takes less height (AmbrBesideAddresses): AMBR at
   * the left, the addresses at the right, the wider, so that a whole IPv6 interface identifier keeps its size.
   */
  function ambrBesideAddresses(down, up, ipv4, ipv6) {
    const line = el('div', 'ab');
    line.append(namedLines('AMBR', [['DL', down], ['UL', up]], true), addressLines(ipv4, ipv6, true));
    return line;
  }

  function heading(text) {
    return el('h2', 'pg-h', text);
  }

  function card(...parts) {
    const box = el('section', 'pc');
    box.append(...parts.flat(Infinity).filter(Boolean));
    return box;
  }

  /** A card's title as the app's status chips are, centred: [tone] 'second' (the app's purple) or the accent. */
  function titleChip(text, tone) {
    const line = el('div', 'pc-t');
    line.append(el('span', 'chip2' + (tone ? ' ' + tone : ''), text));
    return line;
  }

  /** A small heading at the left of a card («IMS»). */
  function cardSection(text) {
    return el('h4', 'pc-s', text);
  }

  function value(v) {
    const b = el('b', v == null ? 'none' : null);
    if (v instanceof Node) b.append(v);
    else b.textContent = v == null ? DASH : String(v);
    return b;
  }

  /**
   * A line of up to four facts, [name, value, name, value…], as Facts: a null name leaves its place out, a null value
   * is a dash, an empty name an empty place (that keeps the columns of the lines above).
   */
  function facts(...pairs) {
    const line = el('div', 'fr');
    for (let i = 0; i < pairs.length; i += 2) {
      const label = pairs[i];
      if (label == null) continue;
      const cell = el('div', 'fc');
      if (label === '' && (pairs[i + 1] == null || pairs[i + 1] === '')) {
        line.append(cell);
        continue;
      }
      cell.append(el('span', null, label), value(pairs[i + 1]));
      line.append(cell);
    }
    return line;
  }

  /**
   * A small group under its name, a line each: «AMBR» over «DL 50 Mbps» and «UL 32 Mbps» (NamedLines). Its values too
   * wide for the room get smaller together (fitValues): IPv4 no larger than its IPv6. [narrow]: one of two groups side
   * by side, less room round it and before its values.
   */
  function namedLines(title, lines, narrow) {
    const box = el('div', 'nl fit' + (narrow ? ' narrow' : ''));
    box.append(el('span', 'nl-t', title));
    const list = el('div', 'nl-l');
    for (const [label, v] of lines) {
      const line = el('div', 'nl-r');
      line.append(el('span', null, label), value(v));
      list.append(line);
    }
    box.append(list);
    return box;
  }

  /** Names set against their values down the card, a long value going on under itself (NamedValues). */
  function namedValues(lines) {
    const box = el('div', 'nv');
    for (const [label, v] of lines) {
      const line = el('div', 'nv-r');
      line.append(el('span', null, label), value(v));
      box.append(line);
    }
    return box;
  }

  function hint(text, error) {
    return el('p', 'pg-hint' + (error ? ' bad' : ''), text);
  }

  function partLine() {
    return el('hr', 'pl');
  }

  /** The columns' names over a matrix ([titles]), a name's place at the left where [named]. */
  function matrixTitles(titles, named) {
    const line = el('div', 'mx mx-h');
    line.style.setProperty('--n', String(titles.length));
    if (named !== false) line.append(el('span', 'mx-n'));
    for (const title of titles) line.append(el('span', null, title));
    return line;
  }

  /** A name and a value a column. */
  function matrixLine(label, values) {
    const line = el('div', 'mx');
    line.style.setProperty('--n', String(values.length));
    line.append(el('span', 'mx-n', label));
    for (const v of values) line.append(value(v));
    return line;
  }

  // The app's ways of writing numbers.
  function trim(v) {
    return v == null ? null : minus(Number.isInteger(v) ? String(v) : v.toFixed(1));
  }

  /** A window's mean of a whole quantity (resource blocks, MCS, CQI) as the app writes it: the nearest whole number. */
  function whole(v) {
    return v == null ? null : minus(String(Math.round(v)));
  }

  function dbm(v) {
    return v == null ? null : minus(v + ' dBm');
  }

  function signed(v) {
    return minus(v > 0 ? '+' + v : String(v));
  }

  function hex(v, digits) {
    return v.toString(16).toUpperCase().padStart(digits || 0, '0');
  }

  function leftText(seconds) {
    if (seconds == null) return null;
    if (seconds < 60) return seconds + ' s';
    if (seconds < 3600) return Math.floor(seconds / 60) + ' min';
    return Math.floor(seconds / 3600) + ' h ' + Math.floor((seconds % 3600) / 60) + ' min';
  }

  function bandNumber(name) {
    const digits = name == null ? '' : String(name).replace(/\D/g, '');
    return digits ? Number(digits) : null;
  }

  /** «B3», «n78», as the map names bands (bandLabel). */
  function bandLabel(name) {
    const key = String(name).trim().replace('+', '').toUpperCase();
    return key.startsWith('N') ? 'n' + key.slice(1) : key;
  }

  // A band's frequency as people call it: the map's names first, then the usual one of the band's number (bandFrequency).
  const BAND_NAMED = { B28: '700', B8: '900', B3: '1800', B1: '2100', B7: '2600', B38: '2600 TDD', B40: '2300 TDD', N78: '3500', N38: '2600', N41: '2500', N1: '2100' };
  const BAND_MHZ = {
    1: '2100', 2: '1900', 3: '1800', 4: '1700', 5: '850', 6: '800', 7: '2600', 8: '900', 9: '1800', 10: '1700', 11: '1500', 12: '700', 13: '700',
    14: '700', 17: '700', 18: '800', 19: '800', 20: '800', 21: '1500', 22: '3500', 23: '2000', 24: '1600', 25: '1900', 26: '850', 27: '800',
    28: '700', 29: '700', 30: '2300', 31: '450', 32: '1500', 33: '1900', 34: '2000', 35: '1900', 36: '1900', 37: '1900', 38: '2600', 39: '1900',
    40: '2300', 41: '2500', 42: '3500', 43: '3700', 44: '700', 45: '1500', 46: '5200', 47: '5900', 48: '3600', 49: '3600', 50: '1500',
    51: '1500', 52: '3300', 53: '2500', 65: '2100', 66: '1700', 67: '700', 68: '700', 69: '2600', 70: '2000', 71: '600', 72: '450', 73: '450',
    74: '1500', 75: '1500', 76: '1500', 77: '3700', 78: '3500', 79: '4700', 85: '700', 87: '410', 88: '410',
  };

  function bandFrequency(name) {
    const key = String(name).trim().replace('+', '').toUpperCase();
    return BAND_NAMED[key] || BAND_MHZ[bandNumber(name)] || null;
  }

  function bandWords(name) {
    return name ? [bandLabel(name), bandFrequency(name)].filter(Boolean).join(' | ') : null;
  }

  /** How an NR band is used (TS 38.101-1 table 5.2-1). */
  function nrDuplex(band) {
    if ([34, 38, 39, 40, 41, 46, 47, 48, 50, 51, 53, 54, 77, 78, 79, 90, 96, 101, 102, 104].includes(band)) return 'TDD';
    if ([75, 76, 109].includes(band)) return 'SDL';
    if ([80, 81, 82, 83, 84, 86, 89, 95, 97, 98, 99].includes(band)) return 'SUL';
    return 'FDD';
  }

  /** An NR-ARFCN's frequency, MHz (TS 38.104's global raster). */
  function nrArfcnMhz(arfcn) {
    if (arfcn < 600000) return arfcn * 0.005;
    if (arfcn < 2016667) return 3000 + (arfcn - 600000) * 0.015;
    return 24250.08 + (arfcn - 2016667) * 0.06;
  }

  /** The SSB's GSCN on its NR-ARFCN; null off the synchronisation raster. */
  function nrGscn(arfcn) {
    const khz = Math.round(nrArfcnMhz(arfcn) * 1000);
    if (khz < 3000000) {
      const n = Math.floor(khz / 1200);
      return { 50: 3 * n - 1, 150: 3 * n, 250: 3 * n + 1 }[khz - n * 1200] ?? null;
    }
    if (khz < 24250000) return (khz - 3000000) % 1440 === 0 ? 7499 + (khz - 3000000) / 1440 : null;
    return (khz - 24250080) % 17280 === 0 ? 22256 + (khz - 24250080) / 17280 : null;
  }

  // The SIM's mode, as the app tells its pages' sets apart (sa, nsa in DiagPages.kt).
  function primaryOf(s) {
    return (s.cells || []).find((c) => c.role === 'PRIMARY') || null;
  }

  function secondaryOf(s) {
    return (s.cells || []).filter((c) => c.role === 'SECONDARY');
  }

  function isSa(s) {
    const p = primaryOf(s);
    return s.mode === '5G SA' || (p != null && p.rat === 'NR');
  }

  function isNsa(s) {
    if (isSa(s)) return false;
    const p = primaryOf(s);
    return s.mode === '5G NSA' || ((s.diag && s.diag.nr) || []).length > 0 || (p != null && p.rat === 'LTE' && secondaryOf(s).some((c) => c.rat === 'NR'));
  }

  function modeOf(s) {
    const p = primaryOf(s);
    if (isSa(s)) return 'SA';
    if (isNsa(s)) return 'NSA';
    if (!p || p.rat === 'LTE') return 'LTE';
    return p.rat === 'GSM' ? 'GSM' : 'WCDMA';
  }

  /** «NSA», «SA», or the serving cell's technology: how the app heads a page. */
  function prefixOf(s) {
    const mode = modeOf(s);
    if (mode === 'SA' || mode === 'NSA') return mode;
    const p = primaryOf(s);
    return p ? p.rat : 'LTE';
  }

  /**
   * The NR carriers the modem names, the primary cell first. Where the modem names no carrier the primary one (a Qualcomm
   * helper's before B823 that QMI's serving cell matched none of), the first one not named an SCell is, as the other pages take
   * it — not every carrier an «SCell» in an SCell's colour (the app's nrCarriers).
   */
  function nrCarriers(s) {
    const nr = (s.diag && s.diag.nr) || [];
    const first = (c) => (c.pcell === true ? 0 : 1);
    if (nr.some((c) => c.pcell === true)) return nr.slice().sort((a, b) => first(a) - first(b));
    const primary = nr.findIndex((c) => c.pcell !== false);
    // The primary cell has an uplink always (DiagNrCarrier.goesUp).
    return nr.map((c, index) => ({ ...c, pcell: index === primary, goesUp: index === primary || c.goesUp })).sort((a, b) => first(a) - first(b));
  }

  /** LTE's carriers of the aggregation the modem names: the primary one, then the secondary ones in use. */
  function lteCarriers(s) {
    const diag = s.diag;
    if (!diag) return [];
    return (diag.caCarriers || []).length ? diag.caCarriers : (diag.carriers || []).filter((c) => c.slot === 0);
  }

  /**
   * The lines, columns and parts of a page there are for [s] (the app's ShownRows): all of them from a modem that counts its
   * carriers' blocks, a dash for what a second lacks. A source with only some of the figures (a text screen, a few AT answers) says
   * which its log has at some moment ("known": the names of the fields of its LTE carriers, NR carriers and totals), and only those
   * are there: [lte], [nr] and [totals] take the names of the fields a line is made of.
   */
  function shownRows(s) {
    const known = (s.diag && s.diag.known) || null;
    const has = (part) => (...names) => !known || names.some((name) => known[part].includes(name));
    return { all: !known, lte: has('lte'), nr: has('nr'), totals: has('totals') };
  }

  /** What such a source gives for LTE and NR as a whole: rates, Mbit/s, and the transmit power of no named channel, dBm. */
  function totalsOf(diag) {
    return diag.totals || {};
  }

  /** Each technology's rates and both together: the carriers' added up where the modem counts them, else the source's; null for not given. */
  function ratesOf(diag) {
    if (diag.known) {
      const { lteDown = null, lteUp = null, nrDown = null, nrUp = null } = totalsOf(diag);
      return { lteDown, lteUp, nrDown, nrUp, down: diag.totalMbps ?? null, up: diag.totalUlMbps ?? null };
    }
    const sum = (list, key) => (list || []).reduce((a, c) => a + (c[key] || 0), 0);
    const lteDown = sum(diag.carriers, 'mbps');
    const lteUp = sum(diag.carriers, 'ulMbps');
    const nrDown = sum(diag.nr, 'mbps');
    const nrUp = sum(diag.nr, 'ulMbps');
    return { lteDown, lteUp, nrDown, nrUp, down: lteDown + nrDown, up: lteUp + nrUp };
  }

  /** Whether the log has a rate of all together, down and up. */
  function waysOf(shown) {
    return [shown.totals('lteDown', 'nrDown'), shown.totals('lteUp', 'nrUp')];
  }

  /** A rate of [diag]'s: two decimals where the modem counted it, as given where the source has whole Mbit/s. */
  function rateOf(diag, v) {
    return diag.known ? trim(v) : rate(v);
  }

  function rateLine(diag, label, down, up) {
    const text = (v) => (v == null ? null : rateOf(diag, v) + ' Mbps');
    return cellsLine(label, [text(down), text(up)]);
  }

  /** The transmit power a source names no channel for, under «Uplink». */
  function powerLine(dbm2, rat) {
    return cellsLine('TxPower', [null, levelBar('TX_POWER', dbm2, dbm2 != null ? trim(dbm2) + ' dBm' : null, rat)]);
  }

  function signalledBy(d) {
    return d.source === 'QUALCOMM' || d.source === 'SHANNON' || d.source === 'RECORDED';
  }

  // ── Sessions ──
  function sessionsPage(s, d) {
    const p = s.pages || {};
    if (d.source === 'ANDROID' || d.source === 'SHIZUKU') return dataLinksPage(p.sessions, p.network && p.network.data && p.network.data.registered ? p.network.data.rat : null);
    const mode = modeOf(s);
    if (mode === 'GSM') return gprsPdpPage(p.sessions);
    if (mode === 'WCDMA') return wcdmaSessionsPage(p.sessions);
    const ims = s.diag && s.diag.debug ? s.diag.debug.ims : null;
    return mode === 'SA' ? nrSessionsPage(p.sessions, ims) : eutraSessionsPage(p.sessions, ims);
  }

  const NO_SESSIONS = 'No sessions at this moment: the network had set none up yet.';

  function eutraSessionsPage(sessions, ims) {
    const out = [heading('EUTRA Sessions')];
    if (ims) out.push(imsCard(ims));
    const guti = sessions && sessions.guti;
    if (guti) out.push(card(facts('GUTI', guti.plmn.replace('-', ' ') + ' ' + guti.mmeGroup + ' ' + guti.mmeCode + ' H:' + guti.tmsi.toUpperCase())));
    const bearers = (sessions && sessions.bearers) || [];
    return out.concat(sessionCards('eutra', bearers, (bearer) => bearer.identity, (bearer, index) => card(
      titleChip('Session #' + (index + 1), 'second'),
      // A bearer the app knows of is one the network set up and has not taken down: active. One known only from a
      // modification (default null) leaves its kind, APN and addresses as dashes.
      facts('Context', bearer.default == null ? null : bearer.default ? 'Default' : 'Dedicated', 'QCI', bearer.qci, 'BearerID', String(bearer.identity), 'State', 'Active'),
      bearer.default !== false ? [facts('APN', bearer.apn), ambrBesideAddresses(bearer.ambrDown, bearer.ambrUp, bearer.ipv4, bearer.ipv6)] : facts('Linked bearer', bearer.linked != null ? String(bearer.linked) : null),
    )));
  }

  function nrSessionsPage(sessions, ims) {
    const out = [heading('SA Sessions')];
    if (ims) out.push(imsCard(ims));
    const guti = sessions && sessions.nrGuti;
    if (guti) out.push(card(facts('5G-GUTI', guti.mcc + ' ' + guti.mnc + ' ' + guti.amf + ' ' + guti.tmsiHex)));
    const list = (sessions && sessions.pduSessions) || [];
    return out.concat(sessionCards('sa', list, (session) => session.identity, (session, index) => card(
      titleChip('Session #' + (index + 1), 'second'),
      // Every session has its default QoS flow, the one these numbers are of; one the app knows of is up.
      facts('Context', 'Default', '5QI', session.fiveQi != null ? String(session.fiveQi) : null, 'Sess. ID', String(session.identity), 'Sess. State', 'Active'),
      // Less height than one under the other: the DNN and the slice a pair in the middle, the rates beside the addresses.
      middlePair('DNN', session.dnn, 'Slice (SD/SST)', session.sst != null ? (session.sd || DASH) + ' / ' + session.sst : null),
      ambrBesideAddresses(session.ambrDown, session.ambrUp, session.ipv4, session.ipv6),
    )));
  }

  // Session cards, and Dedicated Mode's blocks some modems say, coming and going (the app's SessionsShape: in 200 ms after
  // 70, out in 120, the height following); values of the same parts change in place, and the hint of no sessions comes and
  // goes as a card would. The page is drawn anew on every reading, so a part still moving is drawn on from where it was (a
  // negative delay). Kept by page and SIM; the first drawing of a page moves nothing.
  const PART_IN_MS = 200;
  const PART_IN_DELAY_MS = 70;
  const PART_OUT_MS = 120;
  const partsDrawn = new Map();

  /** [items]' cards by [draw] (item, index), keyed by [idOf], or the hint of none. */
  function sessionCards(page, items, idOf, draw) {
    // The hint stands for an item of its own: null, under the id ''.
    return movingParts(page, items.length ? items : [null], (item) => (item == null ? '' : idOf(item)),
      (item, index) => (item == null ? hint(NO_SESSIONS) : draw(item, index)), 'pc-list');
  }

  /**
   * [items]' parts by [draw] (item, index), keyed by [idOf] — new ones growing in, gone ones still going in their place —
   * in a box of their own: cards in a 'pc-list', as the page's grid gap could not shrink with a card, a margin can.
   */
  function movingParts(page, items, idOf, draw, className) {
    const now = performance.now();
    const key = page + dataSim;
    // Only over what the page shows now: one opened at another moment, or without these parts until now, moves nothing.
    const drawn = partsDrawn.get(key);
    const last = drawn && drawn.box.isConnected ? drawn : null;
    const ids = items.map(idOf);
    const list = el('div', className);
    const state = { box: list, ids, items: new Map(items.map((item, index) => [ids[index], item])), came: new Map(), went: [] };
    const out = items.map((item, index) => {
      const id = ids[index];
      const since = !last ? null : last.came.has(id) ? last.came.get(id) : last.items.has(id) ? null : now;
      const box = draw(item, index);
      if (since == null || now - since >= PART_IN_DELAY_MS + PART_IN_MS) return box;
      state.came.set(id, since);
      return movingCard('pc-come', box, now - since);
    });
    if (last) {
      const going = last.went.filter((gone) => now - gone.since < PART_OUT_MS && !state.items.has(gone.id));
      last.ids.forEach((id, index) => {
        if (!state.items.has(id)) going.push({ id, index, item: last.items.get(id), since: now });
      });
      for (const gone of going) {
        state.went.push(gone);
        out.splice(Math.min(gone.index, out.length), 0, movingCard('pc-go', draw(gone.item, gone.index), now - gone.since));
      }
    }
    partsDrawn.set(key, state);
    list.append(...out);
    return list;
  }

  function movingCard(kind, card, elapsed) {
    const box = el('div', kind);
    box.style.animationDelay = -elapsed + 'ms';
    // The card's fade waits; its padding goes with the height.
    card.style.animationDelay = kind === 'pc-come' ? PART_IN_DELAY_MS - elapsed + 'ms, ' + -elapsed + 'ms' : -elapsed + 'ms';
    if (kind === 'pc-go') {
      box.setAttribute('aria-hidden', 'true');
      // Gone once it has gone: a paused page keeps no hidden copy.
      box.addEventListener('animationend', (event) => {
        if (event.target === box) box.remove();
      });
    }
    box.append(card);
    return box;
  }

  const MAIN_USES = ['default', 'ims', 'emergency', 'mms', 'supl', 'dun', 'xcap', 'fota', 'cbs', 'ia'];

  /** Android's network types by the names it gives them (TelephonyManager.getNetworkTypeName), as AndroidExtras.typeName. */
  const NETWORK_TYPE_NAMES = { 1: 'GPRS', 2: 'EDGE', 3: 'UMTS', 8: 'HSDPA', 9: 'HSUPA', 10: 'HSPA', 13: 'LTE', 15: 'HSPAP', 16: 'GSM', 17: 'TD_SCDMA', 18: 'IWLAN', 19: 'LTE_CA', 20: 'NR' };

  /**
   * DataLink.ratNow: the technology a connection runs over now — over the cellular radio the SIM's data registration's
   * ([dataRat], while it is registered; Android's registry keeps the one the connection was made on), over Wi-Fi (IWLAN)
   * or where the registration says nothing, the connection's own.
   */
  function ratNow(link, dataRat) {
    return link.network === 'IWLAN' || dataRat == null ? link.network : NETWORK_TYPE_NAMES[dataRat] || link.network;
  }

  /** «Sessions» without root: the data connections as Android's telephony holds them. */
  function dataLinksPage(sessions, dataRat) {
    const out = [heading('Sessions')];
    const links = (sessions && sessions.links) || [];
    if (!links.length) return out.concat(hint('Android held no data connection at this moment.'));
    links.forEach((link, index) => {
      // A connection moving between LTE and Wi-Fi: Android's own name does not fit the column.
      const state = link.state === 'CONNECTED' ? 'Active' : link.state === 'DISCONNECTED' ? 'Failed' : /^HANDOVER_?IN_?PROGRESS$/.test(link.state) ? 'Handover' : link.state.charAt(0) + link.state.slice(1).toLowerCase();
      const types = link.types || [];
      const use = MAIN_USES.find((u) => types.includes(u)) || types[0] || null;
      const rate = (guaranteed, most) => (guaranteed ?? most) != null ? (guaranteed ?? most) + ' kbps' : null;
      // NrQos carries a 5QI, EpsQos a QCI; where the log doesn't say (older logs), the connection's RAT decides.
      const nr = link.nrQos ?? link.network === 'NR';
      const qosClass = (nrQos) => nrQos ? '5QI' : 'QCI';
      // Older logs keep the 0 a radio gives for no class.
      const parts = [titleChip('Session #' + (index + 1), 'second'), facts('Type', use, qosClass(nr), link.qci === '0' ? null : link.qci, 'RAT', ratNow(link, dataRat) ? ratNow(link, dataRat).replace('_', ' ') : null, 'State', state)];
      if (link.apn != null) parts.push(facts('APN', link.apn));
      for (const flow of link.flows || []) parts.push(facts('Dedicated', '#' + flow.id, qosClass(flow.nrQos ?? nr), flow.qci, 'DL', rate(flow.guaranteedDownKbps, flow.maxDownKbps), 'UL', rate(flow.guaranteedUpKbps, flow.maxUpKbps)));
      if (link.ipv4 != null || link.ipv6 != null) parts.push(namedLines('IP Addresses', [['IPv4', link.ipv4], ['IPv6', link.ipv6]]));
      if ((link.dns || []).length) parts.push(namedLines('DNS', link.dns.slice(0, 2).map((a, n) => ['#' + (n + 1), a])));
      parts.push(proxyFacts(link.pcscf || []));
      if (link.iface != null || link.mtu != null) parts.push(facts('Interface', link.iface, 'MTU', link.mtu != null ? String(link.mtu) : null));
      if (link.failCause) {
        const cause = link.failCause.replace(/_/g, ' ').toLowerCase();
        parts.push(facts('Fail cause', cause.charAt(0).toUpperCase() + cause.slice(1)));
      }
      out.push(card(parts));
    });
    return out;
  }

  function imsCard(ims) {
    return card(cardSection('IMS'), facts('Registration', ims.state, 'Time Left', leftText(ims.leftSeconds)), facts('P-CSCF', ims.proxy));
  }

  function ambrLines(down, up) {
    return namedLines('AMBR', [['DL', down], ['UL', up]]);
  }

  /**
   * IPv4, then the IPv6 interface identifier as the network gives it («::270e:e4b1:14c9:43de»): both lines always, a
   * dash for an address not given, so that the group is as tall as AMBR beside it.
   */
  function addressLines(ipv4, ipv6, narrow) {
    return namedLines('IP Addresses', [['IPv4', ipv4], ['IPv6', ipv6 != null ? interfaceId(ipv6) : null]], narrow);
  }

  function interfaceId(raw) {
    const groups = raw.includes(':') ? raw.split(':') : (raw.replace(/[^0-9a-zA-Z]/g, '').match(/.{1,4}/g) || []);
    return '::' + groups.map((g) => g.replace(/^0+/, '') || '0').join(':');
  }

  /** The IMS proxies the network named with the sessions: «P-CSCF #1», «#2». */
  function proxyFacts(addresses) {
    return addresses.slice(0, 2).map((address, index) => facts('P-CSCF #' + (index + 1), address));
  }

  // ── RACH: the last random access (and the call over it), as RachPage.kt ──
  const NO_RACH = 'No random access at this moment of the log yet.';
  const NO_CALL = 'No call at this moment of the log.';
  const TA_STEP_M = 78.12;

  function rachPage(s, d) {
    const p = s.pages || {};
    const mode = modeOf(s);
    // A source without root tells of a call by its codec alone, and of no random access: the page is the call's there.
    const speech = d.source === 'SHIZUKU' && !s.staleAt && s.diag ? s.diag.speech : null;
    if (speech) {
      const link = s.diag.callLink || null;
      return callPage({ speech, link, technology: callTechnology(link && link.access, null, p.ims, mode === 'SA') }, mode);
    }
    if (l1()) return callPage(null, mode);
    if (mode === 'GSM') return gsmRachPage(s);
    if (mode === 'WCDMA') return wcdmaRachPage(s);
    const diag = s.diag || {};
    const call = p.call || null;
    // The call's RTP is the SIM's whose call is on.
    const ours = !!(call && call.live);
    const down = ours ? diag.rtpDown : null;
    const up = ours ? diag.rtpUp : null;
    const spoken = ours ? diag.speech : null;
    // Its RTCP's round trip, the headers' compression and the RAT of its RTP (Qualcomm, helper efira-71 / 81 on): the
    // app's CallLink.
    const link = ours ? diag.callLink || null : null;
    // Android's IMS registration (ImsVoice name), where the log has it.
    const registered = p.ims || null;
    const mine = p.rach || [];
    if (mode === 'SA' || mode === 'NSA') {
      // NR alone: «SA Access Channel», the NR accesses only; beside an LTE anchor «NSA Access Channel», the NR leg's.
      const standalone = mode === 'SA';
      const pcell = (diag.nr || []).find((c) => c.pcell !== false);
      const primary = primaryOf(s);
      const leg = secondaryOf(s).find((c) => c.rat === 'NR');
      const band = standalone ? bandNumber(primary && primary.band) : bandNumber(leg && leg.band);
      const accessed = mine.filter((a) => a.nr != null);
      const lastOne = accessed[accessed.length - 1];
      // The answer's timing advance is in the accessed cell's steps, its PRACH by its band.
      const to = lastOne && lastOne.last ? lastOne.last.pci : null;
      const other = to != null && pcell != null && to !== pcell.pci;
      const cell = other ? (diag.nr || []).find((c) => c.pci === to) : pcell;
      const cellBand = cell && cell.band != null ? cell.band : (!other ? band : null);
      return saAccessPage(accessed, diag.nrRrcState, cellBand, cell ? cell.scsKhz : null, call, down, up, standalone, spoken, diag.nrPrachPower ?? null, link, registered);
    }
    return lteRachPage(mine.filter((a) => a.nr == null), call, down, up, spoken, link, registered);
  }

  function radioTick(t) {
    return t ? t.frame + '.' + t.subframe : null;
  }

  function since(t, earlier) {
    return (((t.frame * 10 + t.subframe) - (earlier.frame * 10 + earlier.subframe)) % 10240 + 10240) % 10240;
  }

  /** One of the four messages: its name, when on the cell's clock, how long after the one before, what it carried. */
  function rachMessage(name, at, after, said) {
    const line = el('div', 'rm' + (at ? '' : ' faint'));
    line.append(el('b', null, name), el('span', 'rm-t', radioTick(at) || DASH), el('span', 'rm-d', at && after ? '+' + since(at, after) + ' ms' : ''));
    line.append(el('span', 'rm-f' + (said.length ? '' : ' none'), said.join(' · ') || DASH));
    return line;
  }

  function resultNode(access) {
    if (!access.result) return null;
    return el('span', access.result === 'SUCCESS' ? 'good' : 'bad', access.resultLabel || access.result);
  }

  function earlierLines(access, power) {
    const out = [];
    if (access.attemptsBefore) out.push(el('p', 'rm-x', access.attemptsBefore + ' more'));
    for (const attempt of (access.attempts || []).slice(0, -1)) {
      out.push(el('p', 'rm-x', ['Try ' + (attempt.counter ?? '?'), attempt.preamble != null ? 'preamble ' + attempt.preamble : null, power(attempt), attempt.resultLabel].filter(Boolean).join(' · ')));
    }
    return out;
  }

  function historyCard(before, tail) {
    if (!before.length) return null;
    const parts = [titleChip('History')];
    before.slice().reverse().forEach((earlier, index) => {
      if (index > 0) parts.push(partLine());
      const line = el('div', 'rh');
      line.append(el('span', 'rh-t', clockFormat.format(earlier.at)), el('span', 'rh-r', earlier.reasonLabel || DASH), el('span', 'rh-x', tail(earlier)));
      const result = earlier.result;
      line.append(el('b', result ? (result === 'SUCCESS' ? 'good' : 'bad') : 'none', result === 'SUCCESS' ? 'OK' : earlier.resultLabel || DASH));
      parts.push(line);
    });
    return card(parts);
  }

  function rrcStateOf(reason) {
    return reason == null ? null : reason === 'CONNECTION_REQUEST' ? 'Idle Camped' : 'Connected';
  }

  /** «LTE RACH Analysis»: the SIM's last random access, its four messages, the cell's settings, the accesses before. */
  function lteRachPage(accesses, call, down, up, speech, link, registered) {
    const out = [];
    if (call || down || up) out.push(...volteSection(call, down, up, speech, link, false, registered));
    out.push(heading('LTE RACH Analysis'));
    const access = accesses[accesses.length - 1];
    if (!access) return out.concat(hint(NO_RACH));
    const last = access.last || null;
    const config = access.config || null;
    const attempts = access.attempts || [];
    out.push(card(
      facts('RRC State', rrcStateOf(access.reason)),
      facts('Reason', access.reasonLabel),
      // The C-RNTI the access left the phone with (the temporary one, kept on success).
      facts('C-RNTI', last && last.temporaryRnti != null ? 'H:' + hex(last.temporaryRnti, 4) : null, 'RA-RNTI', last && last.raRnti != null ? 'H:' + hex(last.raRnti) : null),
      facts('Initial Tx Power', access.firstTxPower != null ? dbm(access.firstTxPower) : null, 'Current Tx Power', last ? dbm(last.actualTxPower) : null),
      facts('Max Preambles', config ? String(config.maxPreambles) : null, 'Preamble Step', config ? config.rampingStep + ' dB' : null),
      facts('Retry Counter', access.tries != null ? String(access.tries) : null, 'Access Delay', last && last.accessDelayMs != null ? last.accessDelayMs + ' ms' : null),
      facts('Type', access.contention != null ? (access.contention ? 'Contention Based' : 'Contention Free') : null),
      facts('Result', resultNode(access)),
      facts('Contention Resolution Timer', config ? config.contentionTimerMs + ' ms' : null),
    ));
    if (last) {
      const msg3 = [
        last.rbCount != null ? last.rbCount + ' RB' + (last.rbStart != null ? ' @ ' + last.rbStart : '') : null, last.mcs != null ? 'MCS ' + last.mcs : null,
        last.grantBytes != null ? last.grantBytes + ' B' : null, last.grant ? 'TPC ' + signed(last.grant.tpcDb) : null,
      ].filter(Boolean);
      const msg4 = last.contentionPassed != null ? [last.contentionPassed ? 'Contention resolved' : 'Contention lost'] : [];
      const parts = [titleChip('Messages'), ...earlierLines(access, (a) => (a.actualTxPower != null ? dbm(a.actualTxPower) : null))];
      parts.push(rachMessage('Msg1', last.sent, null, [last.preamble != null ? 'Preamble ' + last.preamble : null, dbm(last.actualTxPower), last.raRnti != null ? 'RA-RNTI ' + last.raRnti : null].filter(Boolean)));
      parts.push(rachMessage('Msg2', last.answered, last.sent, [
        last.timingAdvance != null ? 'TA ' + last.timingAdvance + ' (' + Math.round(last.timingAdvance * TA_STEP_M) + ' m)' : null,
        last.temporaryRnti != null ? 'T-CRNTI ' + hex(last.temporaryRnti, 4) : null, last.backoffMs > 0 ? 'backoff ' + last.backoffMs + ' ms' : null,
      ].filter(Boolean)));
      // A modem that logs the try as a whole (Shannon) says nothing of Msg3 and Msg4: their lines are left out.
      if (last.scheduled || msg3.length) parts.push(rachMessage('Msg3', last.scheduled, last.answered, msg3));
      if (last.resolved || msg4.length) parts.push(rachMessage('Msg4', last.resolved, last.scheduled, msg4));
      if (access.totalMs != null) parts.push(partLine(), el('p', 'rm-sum', 'Msg1 → Msg4: ' + access.totalMs + ' ms'));
      out.push(card(parts));
    }
    if (config) {
      const rows = [titleChip('PRACH Configuration')];
      rows.push(facts('Target Power', dbm(config.targetPower), 'Path Loss', access.pathLoss != null ? access.pathLoss + ' dB' : null, 'P-Max', config.maxPower != null ? dbm(config.maxPower) : null));
      rows.push(facts('Preambles', config.preambles + ' (A ' + config.groupASize + ')', 'Config Index', config.prachConfigIndex != null ? String(config.prachConfigIndex) : null, 'Freq Offset', config.frequencyOffset != null ? String(config.frequencyOffset) : null));
      // What the modem does not log (Shannon logs the MAC's settings only) is left out.
      if (config.rootSequence != null || config.zeroCorrelationZone != null || config.highSpeed != null) {
        rows.push(facts('Root Sequence', config.rootSequence != null ? String(config.rootSequence) : null, 'Zero Corr. Zone', config.zeroCorrelationZone != null ? String(config.zeroCorrelationZone) : null, 'High Speed', config.highSpeed != null ? (config.highSpeed ? 'Yes' : 'No') : null));
      }
      rows.push(facts('Response Window', config.responseWindow + ' ms', 'Msg3 HARQ Tx', String(config.maxMsg3Transmissions), 'Msg3 Offset', config.msg3Offset != null ? signed(config.msg3Offset) + ' dB' : null));
      out.push(card(rows));
    }
    out.push(historyCard(accesses.slice(0, -1), (a) => [a.tries > 1 ? '×' + a.tries : null, a.totalMs != null ? a.totalMs + ' ms' : null].filter(Boolean).join(' ')));
    return out;
  }

  // The preamble format of a PRACH configuration index (TS 38.211 tables 6.3.3.2-2 and -3, FR1), the last index of each run.
  const PRACH_PAIRED = [[27, '0'], [52, '1'], [59, '2'], [86, '3'], [107, 'A1'], [116, 'A1/B1'], [136, 'A2'], [146, 'A2/B2'], [166, 'A3'], [176, 'A3/B3'], [197, 'B1'], [218, 'B4'], [235, 'C0'], [255, 'C2']];
  const PRACH_UNPAIRED = [[27, '0'], [33, '1'], [39, '2'], [66, '3'], [86, 'A1'], [109, 'A2'], [132, 'A3'], [144, 'B1'], [168, 'B4'], [188, 'C0'], [210, 'C2'], [225, 'A1/B1'], [240, 'A2/B2'], [255, 'A3/B3']];
  const NR_UNPAIRED = [34, 38, 39, 40, 41, 46, 47, 48, 50, 51, 53, 54, 77, 78, 79, 90, 96, 101, 102, 104];

  function prachFormat(index, band) {
    if (band == null || band >= 257 || index < 0 || index > 255) return null;
    const table = NR_UNPAIRED.includes(band) ? PRACH_UNPAIRED : PRACH_PAIRED;
    return 'FORMAT_' + table.find(([lastIndex]) => index <= lastIndex)[1];
  }

  /** The distance an NR timing advance stands for: LTE's step at 15 kHz, halved with each doubling of the spacing. */
  function nrTaMetres(ta, scsKhz) {
    const scale = { 15: 1, 30: 2, 60: 4, 120: 8 }[scsKhz];
    return scale ? Math.round(ta * TA_STEP_M / scale) : null;
  }

  function dbmTenths(tenths) {
    return tenths == null ? null : minus((tenths / 10).toFixed(1) + ' dBm');
  }

  /**
   * An NR access's contention kind as its trigger names it (Qualcomm), in plain words: contention free, or how
   * the contention is resolved — by a downlink MAC CE, an uplink grant, a PDCCH to the C-RNTI. «Mixed» (4) leaves it to the try.
   */
  function nrContention(kind) {
    return kind == null ? null : ['Contention Free', 'DL MCE', 'UL Grant', 'PDCCH C-RNTI'][kind] ?? null;
  }

  /** «SA Access Channel» (beside an LTE anchor «NSA Access Channel»): the SIM's last NR random access. */
  function saAccessPage(accesses, rrcState, band, scsKhz, call, down, up, standalone, speech, prachPower, link, registered) {
    const out = [];
    // Beside an LTE anchor the call is LTE's.
    if (call || down || up) out.push(...volteSection(call, down, up, speech, link, standalone, registered));
    out.push(heading(standalone ? 'SA Access Channel' : 'NSA Access Channel'));
    const access = accesses[accesses.length - 1];
    if (!access) {
      if (rrcState != null) out.push(card(facts('RRC State', rrcState)));
      return out.concat(hint(NO_RACH));
    }
    const last = access.last || null;
    const nr = access.nr || {};
    out.push(card(
      facts('RRC State', rrcState),
      facts('Reason', access.reasonLabel),
      facts('C-RNTI', nr.cRnti != null ? 'H:' + hex(nr.cRnti, 4) : null, 'RA-RNTI', last && last.raRnti != null ? 'H:' + hex(last.raRnti) : null),
      // Where the modem logs no try (the X105's is enciphered), the preamble's power from the uplink power control.
      facts('RACH SSB ID', last && last.ssb != null ? String(last.ssb) : null, 'PRACH Tx Power', (last ? dbm(last.actualTxPower) : null) ?? (prachPower != null ? dbm(Math.round(prachPower)) : null)),
      facts('PRACH Config', nr.prachConfig != null ? String(nr.prachConfig) : null, 'Preamble Format', nr.prachConfig != null ? prachFormat(nr.prachConfig, band) : null),
      facts('Retry Counter', access.tries != null ? String(access.tries) : null, 'Access Delay', last && last.accessDelayMs != null ? last.accessDelayMs + ' ms' : null),
      // The kind its trigger names; «mixed», or no trigger, as the try says.
      facts('Type', nrContention(nr.contentionKind) ?? (access.contention != null ? (access.contention ? 'Contention Based' : 'Contention Free') : null)),
      facts('Result', resultNode(access)),
    ));
    if (last) {
      // A failed access sends dozens of tries: the last few, how many before them.
      const parts = [titleChip('Messages'), ...earlierLines(access, (a) => dbmTenths(a.powerTenths))];
      parts.push(rachMessage('Msg1', last.sent, null, [
        last.preamble != null ? 'Preamble ' + last.preamble : null,
        last.ssb != null ? 'SSB ' + last.ssb + (last.ssbRsrp != null ? ' (' + dbm(last.ssbRsrp) + ')' : '') : null,
        dbmTenths(last.powerTenths), last.raRnti != null ? 'RA-RNTI ' + last.raRnti : null,
      ].filter(Boolean)));
      let answer = [];
      if (last.timingAdvance != null) {
        const metres = nrTaMetres(last.timingAdvance, scsKhz);
        answer = ['TA ' + last.timingAdvance + (metres != null ? ' (' + metres + ' m)' : '')];
      } else if (last.result === 'NO_RESPONSE') answer = ['No response'];
      parts.push(rachMessage('Msg2', last.answered, last.sent, answer));
      // The modem logs Msg3 by itself not at all, Msg4 only as the contention resolved.
      if (last.contentionPassed === true) parts.push(rachMessage('Msg4', null, null, ['Contention resolved']));
      out.push(card(parts));
    }
    out.push(historyCard(accesses.slice(0, -1), (a) => [a.tries > 1 ? '×' + a.tries : null, a.last && a.last.actualTxPower != null ? dbm(a.last.actualTxPower) : null].filter(Boolean).join(' ')));
    return out;
  }

  /** The app's names of what IMS voice runs over (ImsVoice). */
  const VOICE_OVER = { LTE: 'VoLTE', WIFI: 'VoWiFi', CROSS_SIM: 'Cross-SIM', NR: 'VoNR' };

  /**
   * What a call runs over, as callTechnology (Volte.kt): the modem's tag on its RTP ([rtp]: Qualcomm), the access its
   * SIP last named ([sip]), Android's IMS registration where that is over Wi-Fi or the other SIM ([registered]); else
   * the serving cell, NR alone ([nr]) for VoNR. ImsVoice names.
   */
  function callTechnology(rtp, sip, registered, nr) {
    return rtp || sip || (registered === 'WIFI' || registered === 'CROSS_SIM' ? registered : null) || (nr ? 'NR' : 'LTE');
  }

  /** «EVS 24.4» with its audio bandwidth, given as the sampling rate, Hz: «EVS-SWB 24.4» (Volte.kt withEvsBand). */
  function withEvsBand(codec, hz) {
    const band = { 8000: 'NB', 16000: 'WB', 32000: 'SWB', 48000: 'FB' }[hz];
    return band ? codec.replace(/^EVS(?=$| (?!IO))/, 'EVS-' + band) : codec;
  }

  function callHeading(technology) {
    return heading(technology === 'NR' ? 'VoNR Analysis' : 'VxLTE Analysis');
  }

  /**
   * An IMS call as a source without its SIP and RTP tells of it (no root): the app's CallPage. [call]: its speech, link and
   * technology, or null, when the page says there is none. The card comes and goes as a session's does.
   */
  function callPage(call, mode) {
    const drawCall = ({ speech, link, technology }) => {
      const codecLine = matrixLine('Codec', [speech.down, speech.up].map((name) => (name ? kbpsNamed(name) : null)));
      codecLine.classList.add('fit');
      const way = link && link.outgoing != null ? (link.outgoing ? 'Outgoing' : 'Incoming') : null;
      return card(facts('Technology', VOICE_OVER[technology], way && 'Direction', way), partLine(), matrixTitles(['Downlink', 'Uplink']), codecLine);
    };
    return [
      callHeading(call ? call.technology : mode === 'SA' ? 'NR' : 'LTE'),
      movingParts('call', [call], (item) => (item ? 'call' : ''), (item) => (item ? drawCall(item) : hint(NO_CALL)), 'pc-list'),
    ];
  }

  /** «VxLTE Analysis» («VoNR Analysis» for VoNR): the call's SIP dialog and its RTP each way over the last second. */
  function volteSection(call, down, up, speech, link, nr, registered) {
    const technology = callTechnology(link && link.access, call && call.access, registered, nr);
    const codec = (stream) => {
      if (!stream || stream.payloadType < 0) return null;
      const named = call && call.codecs ? call.codecs[String(stream.payloadType)] : null;
      if (!named) return 'PT ' + stream.payloadType;
      const full = (call.headerFull || []).includes(stream.payloadType);
      const sized = stream.speechBytes != null ? speechBySize(named, stream.speechBytes, full) : null;
      return kbpsNamed(withEvsBand(sized || named.split('/')[0], stream.bandwidthHz));
    };
    const id = call && call.callId ? el('span', 'callid', call.callId) : null;
    const packets = (stream) => (stream && stream.total != null ? stream.total + (stream.totalLost > 0 ? ' (−' + stream.totalLost + ')' : '') : null);
    const rohc = (rate) => (rate != null ? rate.toFixed(1) + ' %' : null);
    // The modem's name with its rate («EVS-SWB/13.2 kbps»), else the SDP's for the packets' payload type («EVS»), with
    // the rate the speech packets' size gives («AMR-WB/12.65 kbps»); set smaller where it is too wide, as the app's
    // FitPlain.
    const spoken = (name, stream) => (name ? kbpsNamed(name) : codec(stream));
    const codecLine = matrixLine('Codec', [spoken(speech && speech.down, down), spoken(speech && speech.up, up)]);
    codecLine.classList.add('fit');
    const parts = [
      facts('SIP Call ID', id),
      facts('SIP Request', call ? call.request : null, 'SIP Response', call ? call.response : null),
      // Technology, Call Type, Latency (half the round trip RTCP told); then the call's state, the app's own.
      facts('Technology', VOICE_OVER[technology], 'Call Type', call ? (call.video ? 'Video' : 'Voice') : null,
        'Latency', link && link.latencyMs != null ? link.latencyMs + ' ms' : null, 'State', call ? call.stateLabel : null),
      facts('Jitter', down && down.jitterMs != null ? trim(down.jitterMs) + ' ms' : null, 'Payload', down && down.payloadBytes > 0 ? String(down.payloadBytes) : null, 'Loss Rate', down && down.lossPercent != null ? trim(down.lossPercent) + ' %' : null),
      partLine(),
      matrixTitles(['Downlink', 'Uplink']),
      matrixLine('SSRC', [down ? down.ssrcText : null, up ? up.ssrcText : null]),
      codecLine,
      matrixLine('Throughput', [down && down.kbps != null ? trim(down.kbps) + ' kbps' : null, up && up.kbps != null ? trim(up.kbps) + ' kbps' : null]),
      // The compressed headers against the original ones over the last second ("RoHC Rate").
      matrixLine('RoHC Rate', [rohc(link && link.rohcDown), rohc(link && link.rohcUp)]),
      matrixLine('Packets', [packets(down), packets(up)]),
    ];
    // The modem's own count of what it received (Shannon): dropped and late.
    if (down && down.modemDropped != null) parts.push(matrixLine('Dropped / Late', [down.modemDropped + ' / ' + (down.modemLate ?? 0), null]));
    return [callHeading(technology), card(parts)];
  }

  /**
   * The codec and rate of an RTP payload of [bytes] that holds one speech frame of [encoding] (the SDP's,
   * «AMR-WB/16000»), as the modems name them («AMR-WB 12.65», «EVS 13.2», «EVS IO 12.65»); null for a silence
   * descriptor, several frames, a size no single frame has, or any EVS payload under [headerFull] (hf-only=1). The
   * app's speechBySize (Volte.kt).
   *
   * AMR and AMR-WB (RFC 4867): bandwidth-efficient, 4 bits CMR + 6 bits ToC + the frame, in whole bytes;
   * octet-aligned, a byte each for CMR and ToC + the frame in whole bytes. Frame bits: TS 26.101 and TS 26.201. EVS:
   * only the compact format's sizes (TS 26.445 Table A.1); 7 bytes is either 2.8 kbit/s or an AMR-WB IO silence
   * descriptor, and the header-full format's sizes depend on its optional bytes.
   */
  function speechBySize(encoding, bytes, headerFull) {
    const name = encoding.split('/')[0].trim().toUpperCase();
    const amr = (bits, rates) => {
      const mode = bits.findIndex((b) => Math.floor((10 + b + 7) / 8) === bytes || 2 + Math.floor((b + 7) / 8) === bytes);
      return mode < 0 ? null : name + ' ' + rates[mode];
    };
    if (name === 'AMR') return amr(AMR_NB_BITS, AMR_NB_KBPS);
    if (name === 'AMR-WB') return amr(AMR_WB_BITS, AMR_WB_KBPS);
    if (name !== 'EVS' || headerFull) return null;
    if (EVS_PRIMARY_BYTES[bytes]) return 'EVS ' + EVS_PRIMARY_BYTES[bytes];
    return EVS_IO_BYTES[bytes] ? 'EVS IO ' + EVS_IO_BYTES[bytes] : null;
  }

  // Speech frame bits of each AMR and AMR-WB mode (TS 26.101, TS 26.201).
  const AMR_NB_BITS = [95, 103, 118, 134, 148, 159, 204, 244];
  const AMR_WB_BITS = [132, 177, 253, 285, 317, 365, 397, 461, 477];
  // EVS compact format: payload bytes of one primary frame, by rate (6 bytes, the SID, left out).
  const EVS_PRIMARY_BYTES = { 18: '7.2', 20: '8.0', 24: '9.6', 33: '13.2', 41: '16.4', 61: '24.4', 80: '32.0', 120: '48.0', 160: '64.0', 240: '96.0', 320: '128.0' };
  // EVS compact format: payload bytes of one AMR-WB IO frame with its 3-bit CMR, by rate.
  const EVS_IO_BYTES = { 17: '6.60', 23: '8.85', 32: '12.65', 36: '14.25', 40: '15.85', 46: '18.25', 50: '19.85', 58: '23.05', 60: '23.85' };

  // ── Cell Configurations: what the serving cell is, in the identities and numbers the app lists (ConfigPage) ──
  function configPage(s, d) {
    const p = s.pages || {};
    const mode = modeOf(s);
    if (mode === 'GSM') return gsmConfigPage(s);
    const out = [heading(prefixOf(s) + ' Cell Configurations')];
    const cell = primaryOf(s);
    if (!cell) return out;
    const sessions = p.sessions || null;
    const capability = p.bands || null;
    const signalled = signalledBy(d);
    const network = p.network || null;
    const vendor = madeBy(p.vendor);
    const lte = cell.rat === 'LTE';
    if (cell.rat === 'NR') {
      out.push(nrConfigCard(s, cell, sessions, p.frame || null, { vendor, signalled, bands: () => bandLines(capability, true, signalled) }));
      return out.concat(networkFacts(network, s));
    }
    // The NR leg as the serving panel shows it: the first NR secondary cell, else the carrier the modem names first.
    let leg = null;
    if (lte && mode === 'NSA') {
      leg = secondaryOf(s).find((c) => c.rat === 'NR') || legOf(nrCarriers(s)[0]);
      if (leg && leg.pci == null && leg.arfcn == null) leg = null;
    }
    if (leg) {
      // Whether NR may be added: the anchor's SIB2 as the signalling had it, else as Android tells it.
      const frame = p.frame || null;
      const upper = frame && frame.upperLayer != null ? frame.upperLayer : network ? network.endc : null;
      out.push(nrConfigCard(s, leg, sessions, frame ? frame.secondary || null : null, { anchor: cell, vendor, signalled, upperLayer: upper, bands: () => bandLines(capability, false, signalled) }));
      return out.concat(networkFacts(network, s));
    }
    const number = bandNumber(cell.band);
    const parts = [
      facts('Duplex Mode', number != null && lte ? (number >= 33 && number <= 53 ? 'TDD' : 'FDD') : null, '3GPP Band Number', bandWords(cell.band)),
      mmeFacts(sessions),
    ];
    if (lte) parts.push(facts('Phy Cell ID', cell.pci != null ? String(cell.pci) : null, 'PhyCellID Group', cell.pci != null ? String(Math.floor(cell.pci / 3)) : null, 'PhyID', cell.pci != null ? String(cell.pci % 3) : null));
    const frequency = lte ? cell.dlMhz : null;
    parts.push(facts(
      lte ? 'EARFCN / Frequency DL' : 'ARFCN', cell.arfcn != null ? (frequency != null ? cell.arfcn + ' / ' + trim(frequency) + ' MHz' : String(cell.arfcn)) : null,
      'BandWidth DL', cell.bandwidthKhz != null ? trim(cell.bandwidthKhz / 1000) + ' MHz' : null,
    ));
    parts.push(cellIdFacts(cell, vendor, signalled));
    // Where the modem gives it (Qualcomm): the frame timing RX 1 and 2 find the PCell's frames at, and the first SCell's.
    const timing = lteCarriers(s);
    for (const [slot, prefix] of [[0, ''], [1, 'S1 ']]) {
      const ts = (timing.find((c) => c.slot === slot) || {}).frameTiming;
      if (ts) parts.push(facts(prefix + 'Frame Timing Rx1', ts[0] + ' Ts', prefix + 'Frame Timing Rx2', ts[1] + ' Ts'));
    }
    parts.push(areaSessionFacts(cell, sessions, null, false));
    parts.push(bandLines(capability, false, signalled));
    out.push(card(parts));
    return out.concat(networkFacts(network, s));
  }

  /** An NR carrier of the modem's as a cell of the NR leg, where no cell is listed for it. */
  function legOf(carrier) {
    if (!carrier) return null;
    return {
      rat: 'NR', role: 'SECONDARY', pci: carrier.pci, arfcn: carrier.arfcn, band: carrier.band != null ? 'n' + carrier.band : null,
      bandwidthKhz: carrier.bandwidthMhz != null ? carrier.bandwidthMhz * 1000 : null, beam: carrier.ssb,
    };
  }

  /**
   * The eNB's (NR: the cell's) likely maker, an estimate with a tilde, as the app's madeBy: a dash until a SIB2 or SIB3 of
   * the eNB passed (NR: a SIB1 of the cell or of a neighbour of the same gNB), Unknown when they point to none.
   */
  function madeBy(vendor) {
    if (!vendor) return null;
    if (vendor.vendor) return '~' + (vendor.vendorLabel || vendor.vendor);
    const seen = (vendor.clues && vendor.clues.broadcastSeen) || (vendor.nr && vendor.nr.broadcastSeen);
    return seen ? 'Unknown' : null;
  }

  /** What LTE's registration gave: the MME and the temporary identity, from the GUTI. */
  function mmeFacts(sessions) {
    const guti = sessions && sessions.guti;
    return guti ? facts('MME Group', guti.mmeGroup, 'MME Code', guti.mmeCode, 'TMSI', 'H:' + guti.tmsi.toUpperCase()) : null;
  }

  /** The cell's identity; an LTE cell's eNB beside it, and the eNB's likely maker where the signalling is read. */
  function cellIdFacts(cell, made, vendorRow) {
    const lte = cell.rat === 'LTE';
    const id = cell.cellId;
    return facts(
      'Cell ID', cellWhole(cell.rat, id),
      lte ? 'eNB/Cell' : null, lte ? cellSplit('LTE', id) : null,
      lte && vendorRow ? 'Vendor' : null, made,
    );
  }

  /** The cell's network and area, then the data session over it; beside NR the anchor's «UpperLayer Ind.». */
  function areaSessionFacts(cell, sessions, upperLayer, upperRow) {
    const parts = [facts(
      'PLMN', cell.mcc != null ? cell.mcc + ' / ' + cell.mnc : null, areaLabel(cell.rat), areaText(cell.rat, cell.tac),
      upperRow ? 'UpperLayer Ind.' : null, upperLayer != null ? (upperLayer ? 'True' : 'False') : null,
    )];
    const bearers = (sessions && sessions.bearers) || [];
    // A default bearer, else one known only from a modification that gave its connection's APN-AMBR.
    const main = bearers.find((b) => b.default === true) || bearers.find((b) => b.default == null && (b.ambrDown != null || b.ambrUp != null));
    if (main) parts.push(facts('APN', main.apn), ambrLines(main.ambrDown, main.ambrUp));
    parts.push(proxyFacts([...new Set(bearers.flatMap((b) => b.pcscf || []))]));
    return parts;
  }

  /**
   * «SA Cell Configurations» ([opts.anchor] absent) or, beside LTE, the NR leg's («NSA Cell Configurations»): the
   * NR cell's numbers; beside LTE the registration, identity and session the anchor's.
   */
  function nrConfigCard(s, cell, sessions, frame, opts) {
    const anchor = opts.anchor || null;
    const carriers = nrCarriers(s);
    const carrier = carriers.find((c) => c.pci === cell.pci && c.arfcn === cell.arfcn) || carriers[0] || null;
    const channel = (arfcn) => arfcn + ' / ' + nrArfcnMhz(arfcn).toFixed(2) + ' MHz';
    const number = bandNumber(cell.band);
    const parts = [facts('NR Duplex Mode', number != null ? nrDuplex(number) : null, '3GPP NR Band', bandWords(cell.band))];
    if (anchor) parts.push(mmeFacts(sessions));
    const width = carrier && carrier.bandwidthMhz != null ? carrier.bandwidthMhz : cell.bandwidthKhz != null ? Math.floor(cell.bandwidthKhz / 1000) : null;
    parts.push(facts('Phy Cell ID', cell.pci != null ? String(cell.pci) : null, 'SCS', carrier && carrier.scsKhz != null ? carrier.scsKhz + ' kHz' : null, 'BandWidth', width != null ? width + ' MHz' : null));
    const gscn = cell.arfcn != null ? nrGscn(cell.arfcn) : null;
    parts.push(facts('SSB-ARFCN / Freq.', cell.arfcn != null ? channel(cell.arfcn) : null, 'GSCN', gscn != null ? String(gscn) : null));
    // The beam the modem measures the cell on; the SSB's subcarrier offset from the cell's MIB, while the MIB is of this cell.
    const own = frame && (frame.pci == null || cell.pci == null || frame.pci === cell.pci) ? frame : null;
    const beam = cell.beam != null ? cell.beam : carrier ? carrier.ssb : null;
    if (!anchor) {
      if (beam != null || (own && own.ssbOffset != null)) parts.push(facts('SSB Index', beam != null ? String(beam) : null, 'SC Offset', own && own.ssbOffset != null ? String(own.ssbOffset) : null));
    } else if (beam != null || opts.signalled) {
      const group = own && own.group != null && own.servCellIndex != null ? 'SCG' + own.group + '-' + own.servCellIndex : null;
      parts.push(facts('SSB Index', beam != null ? String(beam) : null, 'Serving Group', group, 'ServCell Index', own && own.servCellIndex != null ? String(own.servCellIndex) : null));
    }
    parts.push(facts('NR-ARFCN / Freq.', carrier && carrier.dlArfcn != null ? channel(carrier.dlArfcn) : null, 'UL NR-ARFCN', carrier && carrier.uplinkArfcn != null ? String(carrier.uplinkArfcn) : null));
    parts.push(tddFacts(cell, own, frame));
    if (anchor) {
      parts.push(cellIdFacts(anchor, opts.vendor, opts.signalled));
      parts.push(areaSessionFacts(anchor, sessions, opts.upperLayer, opts.signalled));
    } else {
      const nci = cell.cellId;
      // The cell's likely maker beside it, as the app's NR SA Cell Configurations (RanVendor's NR clues from SIB1).
      parts.push(facts('Cell ID', cellWhole('NR', nci), 'gNB/Cell', cellSplit('NR', nci, s.slot + 1), opts.signalled ? 'Vendor' : null, opts.vendor));
      parts.push(facts('PLMN', cell.mcc != null ? cell.mcc + ' / ' + cell.mnc : null, 'TAC', areaText('NR', cell.tac)));
      // What registration gave: the AMF and the temporary identity; the data session's name and rates.
      const guti = sessions && sessions.nrGuti;
      if (guti) parts.push(facts('AMF (R/S/Pt)', guti.amf, '5G TMSI', guti.tmsiHex + ' / ' + guti.tmsi));
      const list = (sessions && sessions.pduSessions) || [];
      const data = list.find((x) => !(x.dnn || '').startsWith('ims')) || list[0];
      if (data) parts.push(facts('DNN', data.dnn), ambrLines(data.ambrDown, data.ambrUp));
      parts.push(proxyFacts([...new Set(list.flatMap((x) => x.pcscf || []))]));
    }
    parts.push(opts.bands());
    return card(parts);
  }

  /** A TDD pattern's period, its downlink / uplink slots and symbols, a line a pattern: the PCell's, else the first TDD SCell's. */
  function tddFacts(cell, own, frame) {
    const band = bandNumber(cell.band);
    const pcell = own && own.pcell && (own.pcell.band == null || band == null || own.pcell.band === band) && (own.pcell.patterns || []).length ? own.pcell : null;
    let scell = null;
    if (!pcell && frame && frame.scells) {
      const keys = Object.keys(frame.scells).map(Number).sort((a, b) => a - b);
      for (const key of keys) {
        const part = frame.scells[String(key)];
        if ((part.patterns || []).length) {
          scell = part;
          break;
        }
      }
    }
    const patterns = ((pcell || scell) || {}).patterns || [];
    if (!patterns.length && (band == null || nrDuplex(band) !== 'TDD')) return null;
    const whose = scell ? ' (' + (scell.band != null ? 'n' + scell.band : 'SCell') + ')' : '';
    const out = [];
    for (let index = 0; index < Math.max(1, patterns.length); index++) {
      const pattern = patterns[index];
      const n = index === 0 ? '' : ' ' + (index + 1);
      out.push(facts(
        'TD Config' + n + (index === 0 ? whose : ''), pattern ? trim(pattern.periodMs) + ' ms' : null,
        'TD Slots Cfg' + n, pattern ? pattern.downSlots + ' / ' + pattern.upSlots : null,
        'TD Sym. Cfg' + n, pattern ? pattern.downSymbols + ' / ' + pattern.upSymbols : null,
      ));
    }
    return out;
  }

  /** «1, 3, 7, 20 · n3, n28, n78»: both technologies' bands, the page's first; «No filter» where none were named. */
  function bandGroups(nr, lteBands, nrBands) {
    const both = [['LTE', lteBands ? lteBands.map(String) : null], ['NR', nrBands ? nrBands.map((b) => 'n' + b) : null]];
    const groups = (nr ? both.reverse() : both).filter(([, bands]) => bands);
    if (!groups.length) return null;
    if (groups.every(([, bands]) => !bands.length)) return 'No filter';
    return groups.map(([rat, bands]) => (bands.length ? bands.join(', ') : rat + ' no filter')).join(' · ');
  }

  /** The bands the network's last UE Capability Enquiry asked about and the bands the phone reported, a line each. */
  function bandLines(capability, nr, signalled) {
    if (!signalled && !capability) return null;
    const c = capability || {};
    const empty = (list) => (list && list.length ? list : null);
    const box = el('div', 'bl');
    for (const [label, v] of [['NW requested', capability ? bandGroups(nr, c.requestedLte, c.requestedNr) : null], ['UE reported', capability ? bandGroups(nr, empty(c.reportedLte), empty(c.reportedNr)) : null]]) {
      box.append(el('span', null, label), value(v));
    }
    return [partLine(), box];
  }

  /**
   * What Android tells any app of the SIM's network beside the cells: each domain's registration, NR as the network
   * allows it, voice over the packet network, the IMS; then what the operator's configuration lets the SIM do.
   */
  function networkFacts(network, s) {
    if (!network || network.empty) return [];
    const yes = (v) => (v == null ? null : v ? 'Yes' : 'No');
    const voice = network.voice || null;
    const data = network.data || null;
    const parts = [titleChip('Network', 'second'), facts('CS (voice)', voice ? voice.state : null, 'PS (data)', data ? data.state : null, 'Selection', network.manual != null ? (network.manual ? 'Manual' : 'Auto') : null)];
    for (const [domain, registration] of [['CS', voice], ['PS', data]]) {
      if (registration && registration.reject != null) parts.push(facts(domain + ' reject', String(registration.text || '').split(', ').slice(1).join(', ') || registration.text));
    }
    parts.push(facts('NR State', network.nrState, 'NR Range', network.nrRange, 'EN-DC', network.endc != null ? (network.endc ? 'Available' : 'No') : null, 'DCNR', network.dcnrRestricted != null ? (network.dcnrRestricted ? 'Restricted' : 'Allowed') : null));
    parts.push(facts('VoPS', yes(network.vops), 'Emergency Bearer', yes(network.emergencyBearer), 'IMS', network.ims != null ? (network.ims ? 'Registered' : 'No') : null, 'IMS Voice', yes(network.imsVoice)));
    // How many carriers the modem reported last (told only while it aggregates); the anchor's bands only where the cells name no SCell.
    const secondary = secondaryOf(s);
    const widths = network.bandwidthsKhz || [];
    const carriers = widths.length > 1 && secondary.length ? String(widths.length) : null;
    const caBands = network.caBands || [];
    const bands = caBands.length && !secondary.some((c) => c.rat === 'LTE') ? caBands.map((b) => 'B' + b).join(' + ') : null;
    parts.push(facts('LTE CA Bands', bands, 'Carriers', carriers, 'Status Bar', network.icon));
    if (network.emergencyOnly === true) parts.push(facts('Service', 'Emergency calls only'));
    const out = [card(parts)];
    const config = network.config;
    if (config) {
      out.push(card(
        titleChip('Operator Config', 'second'),
        facts('5G NSA', yes(config.nsa), '5G SA', yes(config.sa), 'VoWiFi', yes(config.vowifi)),
        facts('VoLTE', yes(config.volte), 'VoNR', yes(config.vonr)),
      ));
    }
    return out;
  }

  // ── The modem's diagnostics pages: Dedicated Mode, the CA matrices, MIMO, Data Metrics ──
  // As DiagPages.kt draws them: the levels as bars in the app's five steps (Level, LevelBar), amounts as blue bars
  // (AmountBar), shares of a hundred, each SCell in its own step of the app's gradient (carrierInk), the matrices'
  // names at the left and a column a carrier — two a column from three carriers on (MatrixPairs).
  const DIAG_NONE = 'The modem’s diagnostics are not in this reading.';
  const LEVEL_BARS = {
    RSRP: { limits: [-85, -95, -105, -115], low: -130, high: -60 },
    RSRQ: { limits: [-6, -10, -15, -20], low: -22, high: -2 },
    RSSI: { limits: [-75, -85, -95, -105], low: -110, high: -60 },
    SINR: { limits: [22, 15, 10, 3], low: -5, high: 30 },
    BLER: { limits: [3, 10, 30, 50], low: 0, high: 70, worseUp: true, root: true },
    TX_POWER: { limits: [0, 5, 10, 20], low: -20, high: 25, worseUp: true },
    HEADROOM: { limits: [20, 10, 5, 0], low: -10, high: 40 },
    RSCP: { limits: [-60, -80, -100, -120], low: -130, high: -50 },
    ECN0: { limits: [-5, -10, -15, -20], low: -24, high: 0 },
    RXLEV: { limits: [-70, -80, -90, -100], low: -110, high: -50 },
    C2I: { limits: [25, 15, 9, 0], low: -8, high: 33 },
    RXQUAL: { limits: [0, 2, 4, 5], low: 0, high: 7, worseUp: true },
    GSM_TX_POWER: { limits: [5, 10, 20, 25], low: -3, high: 37, worseUp: true },
  };
  const AMOUNT_BLUE = '#107EDC';
  const CQI_AMBER = '#E0A030';

  // ── The legends (the app's Legends.kt): each level's colour ranges on a technology — [b] the bounds from the top of
  // the scale down, one more than [c] the colours — the defaults unless changed in "Customization" → "Levels" or
  // taken from the app's settings; for all SIMs, and a SIM's own over them. Kept in this browser as the app keeps them ──
  /** LegendKey: its technology, its level (LEVEL_BARS), its title and unit as the app's «Customize Ranges» names it. */
  const LEGEND_KEYS = {
    LTE_RSRP: ['LTE', 'RSRP', 'RSRP', 'dBm'], LTE_RSRQ: ['LTE', 'RSRQ', 'RSRQ', 'dB'], LTE_RSSI: ['LTE', 'RSSI', 'RSSI', 'dBm'],
    LTE_SINR: ['LTE', 'SINR', 'SINR', 'dB'], LTE_BLER: ['LTE', 'BLER', 'BLER', '%'], LTE_TXPOWER: ['LTE', 'TX_POWER', 'TxPower', 'dBm'],
    NR_RSRP: ['NR', 'RSRP', 'SS-RSRP', 'dBm'], NR_RSRQ: ['NR', 'RSRQ', 'SS-RSRQ', 'dB'], NR_RSSI: ['NR', 'RSSI', 'RSSI', 'dBm'],
    NR_SINR: ['NR', 'SINR', 'SS-SINR', 'dB'], NR_BLER: ['NR', 'BLER', 'BLER', '%'], NR_TXPOWER: ['NR', 'TX_POWER', 'TxPower', 'dBm'],
    NR_HEADROOM: ['NR', 'HEADROOM', 'Pwr Headroom', 'dB'],
    WCDMA_RSCP: ['UMTS', 'RSCP', 'RSCP', 'dBm'], WCDMA_ECN0: ['UMTS', 'ECN0', 'Ec/N0', 'dB'],
    GSM_RXLEV: ['GSM', 'RXLEV', 'RxLev', 'dBm'], GSM_C2I: ['GSM', 'C2I', 'C/I', 'dB'], GSM_RXQUAL: ['GSM', 'RXQUAL', 'RxQual', ''],
    GSM_TXPOWER: ['GSM', 'GSM_TX_POWER', 'MS TxPower', 'dBm'],
  };
  const OWN_LEGENDS = { RSCP: 'WCDMA_RSCP', ECN0: 'WCDMA_ECN0', RXLEV: 'GSM_RXLEV', C2I: 'GSM_C2I', RXQUAL: 'GSM_RXQUAL', GSM_TX_POWER: 'GSM_TXPOWER' };
  const legendSets = readLegendSets(stored('efira.mlog.legends'));

  /** LegendKey.of: the 3G and 2G levels have their own; LTE's serve whatever is not NR; headroom is NR's only. */
  function legendKey(level, rat) {
    if (level === 'HEADROOM') return 'NR_HEADROOM';
    return OWN_LEGENDS[level] || (rat === 'NR' ? 'NR_' : 'LTE_') + (level === 'TX_POWER' ? 'TXPOWER' : level);
  }

  /** Level.defaultLegend: the bar's ends outside, its four limits inside, its five colours (the other way for worse-up). */
  function defaultLegend(key) {
    const level = LEVEL_BARS[LEGEND_KEYS[key][1]];
    return level.worseUp
      ? { b: [level.high, ...level.limits.slice().reverse(), level.low], c: STEP_COLORS.slice().reverse() }
      : { b: [level.high, ...level.limits, level.low], c: STEP_COLORS.slice() };
  }

  /** Legends.parse of one set: a legend that does not read back whole is left out (the default stays). */
  function readLegends(json) {
    const out = {};
    if (!json || typeof json !== 'object') return out;
    for (const key of Object.keys(LEGEND_KEYS)) {
      const item = json[key];
      if (!item || !Array.isArray(item.b) || !Array.isArray(item.c)) continue;
      const b = item.b.map(Number);
      const c = item.c.map((x) => (/^#?[0-9a-fA-F]{6}$/.test(String(x)) ? '#' + String(x).replace('#', '').toUpperCase() : null));
      if (!c.length || b.length !== c.length + 1 || b.some((x) => !Number.isFinite(x)) || c.some((x) => x == null)) continue;
      if (b.some((x, i) => i > 0 && b[i - 1] <= x)) continue;
      out[key] = { b, c };
    }
    return out;
  }

  function readLegendSets(json) {
    return { all: readLegends(json.all), sim1: readLegends(json.sim1), sim2: readLegends(json.sim2) };
  }

  /** Legends.toJson: the colours without their #, as the app writes them. */
  function legendsJson(set) {
    const out = {};
    for (const [key, legend] of Object.entries(set)) out[key] = { b: legend.b, c: legend.c.map((x) => x.slice(1)) };
    return out;
  }

  function storeLegends() {
    store('efira.mlog.legends', { all: legendsJson(legendSets.all), sim1: legendsJson(legendSets.sim1), sim2: legendsJson(legendSets.sim2) });
  }

  /** The legend [sim] takes: its own, else the one for all, else the default. */
  function legendOf(key, sim) {
    const own = sim ? legendSets['sim' + sim] : null;
    return (own && own[key]) || legendSets.all[key] || defaultLegend(key);
  }

  function betterUp(key) {
    return !LEVEL_BARS[LEGEND_KEYS[key][1]].worseUp;
  }

  /** Legend.color as the index of the range: beyond the scale, the end's; on an inner bound, the better side's. */
  function rangeOf(legend, v, up) {
    const { b, c } = legend;
    if (v >= b[0]) return 0;
    if (v <= b[b.length - 1]) return c.length - 1;
    for (let k = 0; k < c.length; k++) {
      if (v === b[k + 1]) return up ? k : Math.min(k + 1, c.length - 1);
      if (v > b[k + 1] && v <= b[k]) return k;
    }
    return c.length - 1;
  }

  /** A value's colour by the legend of [key] for [sim]. */
  function legendColor(key, v, sim) {
    const legend = legendOf(key, sim);
    return legend.c[rangeOf(legend, v, betterUp(key))];
  }

  /** Legend.ratio: how much of a bar the value fills, from the legend's bottom to its top; errors as a square root. */
  function legendRatio(key, v, sim) {
    const { b } = legendOf(key, sim);
    const span = b[0] - b[b.length - 1];
    if (span <= 0) return 1;
    const linear = Math.max(0, Math.min(1, (v - b[b.length - 1]) / span));
    return Math.max(0.04, Math.min(1, LEGEND_KEYS[key][1] === 'BLER' ? Math.sqrt(linear) : linear));
  }

  /** A legend's ranges in words, the best first: «≥ −85», «−95…−85», «< −115» (TxPower: «≤ 0» … «> 20»). */
  function rangeWords(key, sim) {
    const { b, c } = legendOf(key, sim);
    const up = betterUp(key);
    const last = c.length - 1;
    const words = c.map((color, k) => {
      const text = k === 0 ? (up ? '≥ ' : '> ') + minus(trim(b[1])) : k === last ? (up ? '< ' : '≤ ') + minus(trim(b[last])) : minus(trim(b[k + 1])) + '…' + minus(trim(b[k]));
      return [color, last === 0 ? 'all' : text];
    });
    return up ? words : words.reverse();
  }

  /** A bar: the faint track, [color] over [ratio] of it, [text] across; a dash where there is no text. */
  function meter(text, color, ratio) {
    if (text == null) return el('span', 'bar none', DASH);
    const box = el('span', 'bar');
    if (color) {
      box.style.setProperty('--c', color);
      box.style.setProperty('--w', (ratio * 100).toFixed(1) + '%');
    }
    box.append(text instanceof Node ? text : el('span', null, text));
    return box;
  }

  /** LevelBar: the colour of the value's range in the legend for [rat] (LTE's unless NR), filled from its bottom to its top. */
  function levelBar(kind, v, text, rat) {
    if (v == null) return meter(text, null, 0);
    const key = legendKey(kind, rat);
    return meter(text, legendColor(key, v, dataSim), legendRatio(key, v, dataSim));
  }

  /** An amount's bar from 0 to [top]: blue, or [color]; without a [text], the value as a whole number. */
  function amountBar(v, top, text, color) {
    if (v == null) return meter(null);
    return meter(text !== undefined ? text : whole(v), color || AMOUNT_BLUE, Math.max(0.06, Math.min(1, v / top)));
  }

  /** The power headroom as the app's HeadroomBar: by the NR_HEADROOM legend. */
  function headroomBar(v) {
    return v == null ? meter(null) : levelBar('HEADROOM', v, trim(v) + ' dB', 'NR');
  }

  /** A share of a hundred as a bar. */
  function shareBar(percent) {
    return amountBar(percent, 100, percent != null ? trim(percent) + ' %' : null);
  }

  /** The share of [index] among [counts], percent; null while nothing was counted. */
  function share(counts, ...index) {
    if (!counts) return null;
    const total = counts.reduce((a, b) => a + (b || 0), 0);
    if (total <= 0) return null;
    return 100 * index.reduce((a, i) => a + (counts[i] || 0), 0) / total;
  }

  /** −95, or −10.5 where the half matters. */
  function level(v) {
    return v == null ? null : trim(Math.round(v * 10) / 10);
  }

  /** A rate in Mbps, two decimals whatever its size. */
  function rate(mbps) {
    return mbps == null ? null : mbps.toFixed(2);
  }

  /** A value in a column, in [ink] ('scc1'…, 'second', 'nr'…) or the page's. */
  function plain(text, ink) {
    const b = value(text);
    if (ink && text != null) b.dataset.ink = ink;
    return b;
  }

  /** [plain] set smaller on its own where it is too wide for its column (the app's FitPlain; fitValues). */
  function fitPlain(text, ink) {
    const b = plain(text, ink);
    b.classList.add('fit');
    return b;
  }

  /**
   * An LTE transmission mode with how it sends, as the app writes it (transmissionModeName): «TM3-OL SM». The same words
   * for every carrier in that mode — they name the mode, not what the cell does this second (the rank has its own line).
   */
  function transmissionModeName(mode) {
    if (mode == null) return null;
    const names = ['', 'SISO P0', 'TD', 'OL SM', 'CL SM', 'MU MIMO', 'CL Rank1', '1L P5', '2L (P7,8)', '8L', '8L CoMP'];
    return 'TM' + mode + (names[mode] ? '-' + names[mode] : '');
  }

  /** An SCell's ink, the primary's none: each SCell its own step of the colours picked (sccColors). */
  function sccInk(slot) {
    return slot ? 'scc' + Math.min(7, Math.max(1, slot)) : null;
  }

  // ── «CA Matrix DL» → «SCell colours» (the app's SccColors): a template's seven steps — lighter for the dark theme,
  // deeper for the light one — and the person's own over single SCells of each template; kept as the app keeps them
  // («sunset;aurora=1:FF0000») ──
  const SCC_TEMPLATES = {
    aurora: ['Aurora', ['C57EDA', 'B090F4', '98A4FE', '83B7FD', '67C7FE', '4AD7F6', '55E3E3'], ['883E9D', '734EB2', '585EBD', '326EBE', '037CAE', '12849A', '158B8C']],
    ocean: ['Ocean', ['71F3CA', '46E6DD', '2FD6EB', '23C5F9', '49B1FF', '709DFF', '8F8AFF'], ['008D6A', '008687', '007B9A', '006EAC', '185FBB', '344AC0', '4830C0']],
    ice: ['Ice', ['B9F4FB', '94E6FC', '73D5FF', '5EC2FF', '52ADFF', '4B98FD', '4C81FA'], ['008CA7', '007CA9', '006CAE', '005BAD', '0049B4', '1238A6', '182991']],
    meadow: ['Meadow', ['F5E648', 'C5E643', '8FE156', '4CD76C', '00D098', '04C4B7', '26B7D3'], ['877400', '6A7F00', '3D8426', '00834D', '007E6A', '007175', '00627A']],
    ember: ['Ember', ['F7EA9B', 'FED354', 'FFB536', 'FF9628', 'FF7428', 'FA584A', 'F14E7B'], ['987500', 'A76200', 'B64C00', 'BD3215', 'AE1B2C', '9A0F3A', '821041']],
    sunset: ['Sunset', ['FDD343', 'FFB04E', 'FF8B56', 'FF666C', 'F4589D', 'D666CE', 'AD7BEE'], ['926A00', 'B25200', 'C33330', 'BC1B5B', 'A8157E', '8D219E', '6C2CB4']],
    rainbow: ['Rainbow', ['FA686A', 'FFA344', 'E2D72D', '55E481', '1CD7E2', '58A8FF', 'B77FF2'], ['BE222A', 'A55E00', '697C00', '00835C', '007398', '3655C1', '7C33B8']],
    one: ['One colour', Array(7).fill('AA66CC'), Array(7).fill('8A3FB0')],
  };
  let sccColors = parseScc((stored('efira.mlog.scc') || {}).key) || { template: 'aurora', own: {} };
  applyScc();

  /** SccColors.parse: the template, then each template's own colours; anything else — the app's own (Aurora). */
  function parseScc(text) {
    if (typeof text !== 'string' || !text) return null;
    const parts = text.split(';');
    if (!SCC_TEMPLATES[parts[0]]) return null;
    const own = {};
    for (const part of parts.slice(1)) {
      const of = part.split('=')[0];
      if (!SCC_TEMPLATES[of]) continue;
      const edits = {};
      for (const edit of (part.split('=')[1] || '').split(',')) {
        const [slot, rgb] = edit.split(':');
        if (Number(slot) >= 1 && Number(slot) <= 7 && /^[0-9a-fA-F]{6}$/.test(rgb || '')) edits[Number(slot)] = rgb.toUpperCase();
      }
      if (Object.keys(edits).length) own[of] = edits;
    }
    return { template: parts[0], own };
  }

  function sccKey(colors) {
    let key = colors.template;
    for (const of of Object.keys(SCC_TEMPLATES)) {
      const edits = colors.own[of];
      if (!edits || !Object.keys(edits).length) continue;
      key += ';' + of + '=' + Object.keys(edits).map(Number).sort((a, b) => a - b).map((slot) => slot + ':' + edits[slot]).join(',');
    }
    return key;
  }

  /** The SCell's colour, [slot] from 1, for the theme: the person's where given, else the template's. */
  function sccRgb(slot, dark, colors) {
    const c = colors || sccColors;
    const own = (c.own[c.template] || {})[slot];
    return '#' + (own || SCC_TEMPLATES[c.template][dark ? 1 : 2][slot - 1]);
  }

  /** The colours picked as the page's --scc1…7, the light theme's and the dark one's. */
  function applyScc() {
    let style = document.getElementById('scc-ink');
    if (!style) {
      style = document.createElement('style');
      style.id = 'scc-ink';
      document.head.append(style);
    }
    const vars = (dark) => [1, 2, 3, 4, 5, 6, 7].map((k) => '--scc' + k + ': ' + sccRgb(k, dark) + ';').join(' ');
    style.textContent = ':root { ' + vars(false) + ' } @media (prefers-color-scheme: dark) { :root { ' + vars(true) + ' } }';
  }

  /** Oklch.between: a colour [t] of the way from [from] to [to], even to the eye (lightness, chroma, the shorter way round the hue). */
  function oklchBetween(from, to, t) {
    const lin = (v) => (v <= 0.04045 ? v / 12.92 : ((v + 0.055) / 1.055) ** 2.4);
    const gam = (v) => (v <= 0.0031308 ? 12.92 * v : 1.055 * v ** (1 / 2.4) - 0.055);
    const lch = (hex) => {
      const [r, g, b] = [0, 2, 4].map((i) => lin(parseInt(hex.slice(i + 1, i + 3), 16) / 255));
      const l = Math.cbrt(0.4122214708 * r + 0.5363325363 * g + 0.0514459929 * b);
      const m = Math.cbrt(0.2119034982 * r + 0.6806995451 * g + 0.1073969566 * b);
      const s = Math.cbrt(0.0883024619 * r + 0.2817188376 * g + 0.6299787005 * b);
      const L = 0.2104542553 * l + 0.7936177850 * m - 0.0040720468 * s;
      const A = 1.9779984951 * l - 2.4285922050 * m + 0.4505937099 * s;
      const B = 0.0259040371 * l + 0.7827717662 * m - 0.8086757660 * s;
      const hue = Math.atan2(B, A) * 180 / Math.PI;
      return [L, Math.hypot(A, B), hue < 0 ? hue + 360 : hue];
    };
    const a = lch(from);
    const b = lch(to);
    const hueA = a[1] < 0.02 && b[1] >= 0.02 ? b[2] : a[2];
    const hueB = b[1] < 0.02 && a[1] >= 0.02 ? a[2] : b[2];
    let turn = hueB - hueA;
    if (turn > 180) turn -= 360;
    if (turn < -180) turn += 360;
    const L = a[0] + (b[0] - a[0]) * t;
    const C = a[1] + (b[1] - a[1]) * t;
    const H = (hueA + turn * t) * Math.PI / 180;
    const A = C * Math.cos(H);
    const B = C * Math.sin(H);
    const l = (L + 0.3963377774 * A + 0.2158037573 * B) ** 3;
    const m = (L - 0.1055613458 * A - 0.0638541728 * B) ** 3;
    const s = (L - 0.0894841775 * A - 1.2914855480 * B) ** 3;
    const rgb = [4.0767416621 * l - 3.3077115913 * m + 0.2309699292 * s, -1.2684380046 * l + 2.6097574011 * m - 0.3413193965 * s, -0.0041960863 * l - 0.7034186147 * m + 1.7076147010 * s];
    return rgb.map((v) => Math.round(Math.max(0, Math.min(1, gam(v))) * 255).toString(16).padStart(2, '0')).join('').toUpperCase();
  }

  // ── The carriers' layouts as the app's «Carrier layout»: tables a kind of value and a carrier a row, or a card a carrier ──
  /**
   * A table: its name, its heads with their weights, a carrier a row named «P», «S1»… in its ink. A head's third, false: the log has
   * no such column ([shownRows]); null for a table without any.
   */
  function caTable(title, heads, items, nameOf, inkOf, cells) {
    const kept = (list) => list.filter((_, k) => heads[k][2] !== false);
    if (!kept(heads).length) return null;
    const box = card(cardSection(title));
    const columns = '24px ' + kept(heads).map(([, weight]) => 'minmax(0, ' + weight + 'fr)').join(' ');
    const head = el('div', 'ct ct-h');
    head.style.gridTemplateColumns = columns;
    head.append(el('span'), ...kept(heads).map(([text]) => el('span', null, text)));
    box.append(head);
    items.forEach((item, index) => {
      const row = el('div', 'ct' + (index ? ' ct-r' : ''));
      row.style.gridTemplateColumns = columns;
      const name = el('b', 'ct-n', nameOf(item));
      if (inkOf(item)) name.dataset.ink = inkOf(item);
      row.append(name, ...kept(cells(item)).map((cell) => (cell instanceof Node ? cell : plain(cell, inkOf(item)))));
      box.append(row);
    });
    return box;
  }

  /** Two bars side by side in one place. */
  function twoBarsOf(a, b) {
    const box = el('span', 'bars2');
    box.append(a, b);
    return box;
  }

  /** A carrier's card: its name, what it is, its rate (undefined: the log has none); rows of bars; a muted line of the rest. */
  function carrierCard(name, ink, what, speed, barRows, rest) {
    const box = card();
    box.classList.add('cc');
    const top = el('div', 'cc-t');
    const named = el('b', 'cc-n', name);
    if (ink) named.dataset.ink = ink;
    top.append(named, plain(what, ink), ...(speed === undefined ? [] : [plain(speed, ink)]));
    box.append(top);
    for (const bars of barRows.map((row) => row.filter(Boolean)).filter((row) => row.length)) {
      const line = el('div', 'cc-b');
      line.append(...bars);
      box.append(line);
    }
    box.append(el('p', 'cc-m', rest.filter(Boolean).join('  ·  ') || DASH));
    return box;
  }

  /** The LTE carriers as the layout picked lays them out; [shares]: with their blocks' 256QAM and 64QAM. */
  function lteCaLayout(list, shown, shares) {
    const ink = (c) => sccInk(c.slot);
    const name = (c) => (c.slot === 0 ? 'P' : 'S' + c.slot);
    const thput = (c) => (c.transportBlocks > 0 || c.mbps > 0 ? rate(c.mbps) : null);
    if (looks.ca === 'columns2') {
      // As the one block groups them (the primary alone first when odd, then two a column), two groups a block.
      const groups = list.length % 2 === 1 ? [list.slice(0, 1)] : [];
      const rest = list.length % 2 === 1 ? list.slice(1) : list;
      for (let i = 0; i < rest.length; i += 2) groups.push(rest.slice(i, i + 2));
      const blocks = [];
      for (let i = 0; i < groups.length; i += 2) blocks.push(caMatrix(groups.slice(i, i + 2).flat(), shown, shares));
      return blocks;
    }
    if (looks.ca === 'tables') {
      return [
        caTable('Radio', [['Band', 0.6], ['BW', 0.55, shown.lte('bandwidthMhz')], ['EARFCN', 1], ['PCI', 0.7], ['RSRP', 1.1], ['SINR', 1, shown.lte('sinr')]], list, name, ink, (c) => [
          c.band != null ? String(c.band).padStart(2, '0') : null, c.bandwidthMhz != null ? trim(c.bandwidthMhz) : null, c.earfcn != null ? String(c.earfcn) : null,
          c.pci != null ? String(c.pci) : null, levelBar('RSRP', c.rsrp, level(c.rsrp)), levelBar('SINR', c.sinr, level(c.sinr)),
        ]),
        caTable('Scheduling', [
          ['MIMO', 0.75, shown.lte('txAntennas', 'rxAntennas')], ['TM', 0.45, shown.lte('transmissionMode')], ['Rank', 0.5, shown.lte('rank')],
          ['Mod', 1, shown.lte('cwModulation', 'modulation')], ['RB', 0.95, shown.lte('rbs')], ['MCS', 0.9, shown.lte('mcs')],
        ], list, name, ink, (c) => [
          (antennaPair(c) || '– x –').replace(/ /g, ''), c.transmissionMode != null ? String(c.transmissionMode) : null, c.rank != null ? String(c.rank) : null,
          codewordModulation(c, '/', true), amountBar(c.rbs, 100), amountBar(c.mcs, 31),
        ]),
        caTable('Codewords', [
          ['BLER', 1, shown.lte('bler')], ['CQI 0/1', 1.15, shown.lte('cqi0', 'cqi1')], ['MCS 0/1', 1.15, shown.lte('cwMcs')], ['Thput', 1, shown.all],
        ], list, name, ink, (c) => [
          levelBar('BLER', c.bler, c.bler != null ? trim(c.bler) + ' %' : null),
          twoBarsOf(amountBar(c.cqi0, 31, undefined, CQI_AMBER), amountBar(c.cqi1, 31, undefined, CQI_AMBER)),
          twoBarsOf(amountBar(c.cwMcs ? c.cwMcs[0] : null, 31), amountBar(c.cwMcs ? c.cwMcs[1] : null, 31)), thput(c),
        ]),
        // A source with the rank alone says it under Scheduling.
        shown.all && caTable('Ranks', [['Layers', 0.8], ['Rank3', 1], ['Rank4', 1], ['Cwd0', 0.9], ['Cwd1', 0.9]], list, name, ink, (c) => [
          c.layers != null ? trim(c.layers) : null, shareBar(share(c.ranks, 2)), shareBar(share(c.ranks, 3)),
          c.cwMbps ? rate(c.cwMbps[0]) : null, c.cwMbps ? rate(c.cwMbps[1]) : null,
        ]),
        shares && shown.lte('mods') ? caTable('Modulation', [['256Q', 1], ['64Q', 1]], list, name, ink, (c) => [3, 2].map((k) => shareBar(share(c.mods, k)))) : null,
      ].filter(Boolean);
    }
    if (looks.ca === 'cards') {
      return list.map((c) => {
        const mcs = c.cwMcs && c.cwMcs.some((v) => v != null) ? c.cwMcs.filter((v) => v != null).map(whole).join(' / ') : c.mcs != null ? whole(c.mcs) : null;
        const cqi = [c.cqi0, c.cqi1].filter((v) => v != null).map(whole).join(' / ') || DASH;
        return carrierCard(c.slot === 0 ? 'PCC' : 'SCC ' + c.slot, ink(c),
          [c.band != null ? 'B' + c.band : null, c.earfcn != null ? c.earfcn + ' / ' + (c.pci ?? DASH) : null, c.bandwidthMhz != null ? trim(c.bandwidthMhz) + ' MHz' : null].filter(Boolean).join('  ·  '),
          !shown.all ? undefined : thput(c) != null ? thput(c) + ' Mbps' : null,
          [
            [levelBar('RSRP', c.rsrp, 'RSRP ' + (level(c.rsrp) ?? DASH)), shown.lte('sinr') && levelBar('SINR', c.sinr, 'SINR ' + (level(c.sinr) ?? DASH)), shown.lte('bler') && levelBar('BLER', c.bler, 'BLER ' + (c.bler != null ? trim(c.bler) + ' %' : DASH))],
            [shown.lte('rbs') && amountBar(c.rbs, 100, 'RB ' + (c.rbs != null ? whole(c.rbs) : DASH)), shown.lte('mcs') && amountBar(c.mcs, 31, 'MCS ' + (mcs ?? DASH)), shown.lte('cqi0') && amountBar(c.cqi0, 31, 'CQI ' + cqi, CQI_AMBER)],
          ],
          [antennaPair(c) || (shown.all ? '– x –' : null), c.transmissionMode != null ? 'TM' + c.transmissionMode : null, c.rank != null ? 'Rank ' + c.rank : null, codewordModulation(c, ' / ')]);
      });
    }
    // «One block»: up to three carriers a column each («PCell», «SCell 1», «SCell 2»), as the SA matrix.
    const blocks = carrierBlocks(list);
    return blocks.map((block) => caMatrix(block, shown, shares, true, Math.max(2, blocks[0].length)));
  }

  /** «Rank 2 [1.9 L]»: the rank, and the layers the carrier was sent on in a chip of its ink; short where columns are many. */
  /**
   * A carrier's rank and layers as the app's RankLayers writes them, in the longest of its forms the line's cells all
   * hold — «Rank 2» with «2 L», else «Rank 2» with «2», else «2» with «2» ([fitRanks] picks it once the page is laid
   * out, and again as its width changes); the app measures it so too, the same form in every column of a line.
   */
  function rankLayers(rank, layers, ink) {
    if (rank == null && layers == null) return plain(null);
    const box = el('span', 'rl');
    if (ink) box.dataset.ink = ink;
    box.dataset.rank = rank == null ? '' : String(rank);
    box.dataset.layers = layers != null ? trim(layers) : DASH;
    box.append(el('b', rank == null ? 'none' : null), el('i'));
    rankForm(box, RANK_FORMS[0]);
    return box;
  }

  /** The app's RankLayers forms, longest first: the word «Rank», the «L» in the chip, the gap between them. */
  const RANK_FORMS = [{ word: true, unit: true, gap: 6 }, { word: true, unit: false, gap: 4 }, { word: false, unit: false, gap: 4 }];

  function rankForm(box, form) {
    const rank = box.dataset.rank;
    box.firstChild.textContent = rank === '' ? DASH : form.word ? 'Rank ' + rank : rank;
    box.lastChild.textContent = box.dataset.layers + (form.unit ? ' L' : '');
    box.style.gap = form.gap + 'px';
  }

  /** Each line's «Rank/Layers» in the longest form all its cells hold. */
  function fitRanks(root) {
    const lines = new Map();
    for (const box of root.querySelectorAll('.rl')) {
      const line = box.closest('.mx') || box.parentElement;
      if (!lines.has(line)) lines.set(line, []);
      lines.get(line).push(box);
    }
    for (const boxes of lines.values()) {
      for (const form of RANK_FORMS) {
        for (const box of boxes) rankForm(box, form);
        const fits = boxes.every((box) => {
          const room = box.parentElement ? box.parentElement.clientWidth : 0;
          return !room || box.scrollWidth <= room - 2;
        });
        if (fits) break;
      }
    }
  }

  function chipLine(text, tone) {
    return el('span', 'chip2' + (tone ? ' ' + tone : ''), text);
  }

  /** A matrix's line of carriers two a column: one or two items stacked in each, the first alone where the count is odd. */
  function matrixPairs(label, count, columns, firstAlone, cell) {
    const line = el('div', 'mx mxp');
    line.style.setProperty('--n', String(columns));
    line.append(lineName(label));
    for (let column = 0; column < columns; column++) {
      const stack = el('div', 'mx-s');
      const items = !firstAlone ? [column * 2, column * 2 + 1] : column === 0 ? [0] : [column * 2 - 1, column * 2];
      for (const item of items) if (item < count) stack.append(cell(item));
      line.append(stack);
    }
    return line;
  }

  /** A matrix line's name: a text, or unitName's two. */
  function lineName(label) {
    const name = el('span', 'mx-n');
    name.append(label || '');
    return name;
  }

  /** A column left empty on a matrix's line (not a dash: the app draws nothing there). */
  const EMPTY = Object.freeze({});

  /** A line of cells, a node each (bars, values); a text is a value, null a dash, [EMPTY] nothing. */
  function cellsLine(label, cells, named) {
    const line = el('div', 'mx');
    line.style.setProperty('--n', String(cells.length));
    if (named !== false) line.append(lineName(label));
    for (const cell of cells) {
      const box = el('div', 'mx-c');
      if (cell !== EMPTY) box.append(cell instanceof Node ? cell : plain(cell));
      line.append(box);
    }
    return line;
  }

  /** The columns' names over a matrix, and in the names' place [lead] (a chip). */
  function titlesWith(titles, lead) {
    const line = matrixTitles(titles);
    if (lead) line.firstChild.append(lead);
    return line;
  }

  function carriersWord(n) {
    return n + (n === 1 ? ' carrier' : ' carriers');
  }

  // A carrier's band and width as the pages write them.
  function lteBand(c, bare) {
    return [c.band != null ? String(c.band) : null, c.bandwidthMhz != null ? trim(c.bandwidthMhz) + (bare ? '' : ' MHz') : null].filter(Boolean).join(' / ') || null;
  }

  function nrBandText(c, bare) {
    return [c.band != null ? 'n' + c.band : null, c.bandwidthMhz != null ? c.bandwidthMhz + (bare ? '' : ' MHz') : null].filter(Boolean).join(' / ') || null;
  }

  /** The uplink channel: the modem's where it names it, else a paired band's 18000 above; a TDD band the same one. */
  function uplinkEarfcn(c) {
    if (c.ulEarfcn != null) return c.ulEarfcn;
    if (c.earfcn == null) return null;
    return c.band >= 33 && c.band <= 53 ? c.earfcn : c.earfcn + 18000;
  }

  /** «2 x 4»: the antennas an LTE carrier is sent on by those the phone receives it on. */
  function antennaPair(c) {
    return c.txAntennas == null && c.rxAntennas == null ? null : (c.txAntennas ?? DASH) + ' x ' + (c.rxAntennas ?? DASH);
  }

  /** «4 x 6»: CSI-RS ports × receive antennas for an NR carrier, "-" for an unknown count. */
  function nrPortsMimo(c) {
    return c.csiPorts == null && c.rxAntennas == null ? null : (c.csiPorts ?? '-') + ' x ' + (c.rxAntennas ?? '-');
  }

  /** An NR carrier's CSI-RSRP: Android's of the serving cell for the PCell, else the modem's. */
  function nrCsiRsrp(s, c) {
    const serving = primaryOf(s);
    const own = serving && serving.rat === 'NR' && c.pcell === true && (serving.pci == null || serving.pci === c.pci) ? serving.csiRsrp : null;
    return own ?? c.csiRsrp ?? null;
  }

  /** [leg]: the carriers are an NR leg beside LTE, whose first one is the PSCell. */
  function nrTitle(c, index, leg) {
    return c.pcell !== true ? 'SCell ' + index : leg ? 'PSCell' : 'PCell';
  }

  /**
   * nrTitles: the NR carriers' titles in their order — «PCell», NR-DC's «PSCell» (the secondary group's carrier the RRC made its
   * SpCell: "pscell", marked by the server as the app's screen marks it), «SCell 1», «SCell 2»… for the others.
   */
  function nrTitles(list, leg) {
    let scell = 0;
    return list.map((c) => (c.pcell === true ? nrTitle(c, 0, leg) : c.pscell ? 'PSCell' : 'SCell ' + ++scell));
  }

  /** Most carriers on one line of a matrix with a column each. */
  const CARRIERS_PER_LINE = 5;

  /** carrierBlocks: the carriers by block — five on a line, the rest below (6: 5 + 1, 8: 5 + 3). */
  function carrierBlocks(list) {
    const blocks = [];
    for (let from = 0; from < list.length; from += CARRIERS_PER_LINE) blocks.push(list.slice(from, from + CARRIERS_PER_LINE));
    return blocks;
  }

  /** [text] with its [unit], left out where three to five columns are too narrow for it (page.html .u): then unitName has it. */
  function withUnit(text, unit) {
    if (text == null) return null;
    const box = el('span', null, text);
    box.append(el('span', 'u', unit));
    return box;
  }

  /** A line's name, and [narrow], with the unit in it, where the values go without theirs. */
  function unitName(name, narrow) {
    const box = el('span');
    box.append(el('span', 'mx-w', name), el('span', 'mx-t', narrow));
    return box;
  }

  function rateCell(v, ink) {
    return fitPlain(withUnit(rate(v), ' Mbps'), ink);
  }

  function carrierTitle(c) {
    return c.slot === 0 ? 'PCell' : 'SCell ' + c.slot;
  }

  function grants(perSecond) {
    return perSecond == null ? null : String(Math.round(perSecond));
  }

  function mbpsText(v) {
    return v == null ? null : rate(v) + ' Mbps';
  }

  /** A page of the modem's that the SIM's mode at the moment does not have. */
  function notHere(title, s, modes) {
    const words = { LTE: 'LTE', NSA: '5G NSA', SA: '5G SA', WCDMA: '3G', GSM: '2G' };
    return [heading(title), hint('The app has this page on ' + modes.map((m) => words[m]).join(', ') + ': SIM ' + dataSim + ' is on ' + words[modeOf(s)] + ' at this moment.')];
  }

  // ── Dedicated Mode ──
  const DL_MODS = ['QPSK', '16QAM', '64QAM', '256QAM', '1024QAM'];

  function dedicatedPage(s) {
    const mode = modeOf(s);
    if (mode === 'GSM') return gsmDedicatedPage(s);
    if (mode === 'WCDMA') return wcdmaDedicatedPage(s);
    const legs = (s.diag && s.diag.nr) || [];
    const nr = legs.find((c) => c.pcell !== false) || legs[0] || null;
    const out = [heading(nr ? (isSa(s) ? 'SA' : 'NSA') + ' Dedicated Mode' : prefixOf(s) + ' Dedicated Mode')];
    if (!s.diag) return out.concat(hint(DIAG_NONE));
    const first = lteCarriers(s)[0] || null;
    const debug = s.diag.debug || null;
    const parts = [];
    if (nr) {
      parts.push(matrixTitles(['DL', 'UL']));
      if (nr.dlGrants != null || nr.ulGrants != null) parts.push(cellsLine('Grants', [grants(nr.dlGrants), grants(nr.ulGrants)]));
      parts.push(cellsLine('RBs', [amountBar(nr.rbs, 273), amountBar(nr.ulRbs, 273)]));
      // Each value under its direction: the CSI levels are downlink measurements, the transmit powers uplink.
      const csiRsrp = nrCsiRsrp(s, nr);
      parts.push(cellsLine('CSI RSRP / PUSCH', [levelBar('RSRP', csiRsrp, csiRsrp != null ? level(csiRsrp) + ' dBm' : null, 'NR'), levelBar('TX_POWER', nr.ulPower, nr.ulPower != null ? trim(nr.ulPower) + ' dBm' : null, 'NR')]));
      parts.push(cellsLine('CSI SINR / PUCCH', [levelBar('SINR', nr.csiSinr, nr.csiSinr != null ? level(nr.csiSinr) + ' dB' : null, 'NR'), levelBar('TX_POWER', nr.ulPucch, nr.ulPucch != null ? trim(nr.ulPucch) + ' dBm' : null, 'NR')]));
      parts.push(partLine(), ...modulationLines(nr.mods, nr.ulMods, false));
      // The bandwidth parts are on the SA page only.
      if (isSa(s)) parts.push(partLine(), ...bwpLines(nr.bwps || [], nr.arfcn >= 2016667 || (nr.band || 0) >= 257 ? 2 : 1));
      if (debug) {
        const told = (debug.carriers || []).find((c) => c.cc === nr.cc);
        parts.push(...pdcchLines(told && told.levels, told && told.formats));
      } else {
        parts.push(movingParts('dci', nr.dciLevels ? [nr] : [], () => 'dci', (c) => {
          const box = el('div');
          box.append(...pdcchLines(c.dciLevels, c.dciFormats));
          return box;
        }));
      }
    } else {
      // How the modem's searches found the cell's downlink prefix; the uplink's as the modem set it up, else as the cell said.
      const extended = first && first.ulExtendedPrefix != null ? first.ulExtendedPrefix : (s.pages || {}).ulExtended ?? null;
      parts.push(cellsLine('Norm/Ext DL CP', [shareBar(share(first && first.prefixes, 0)), shareBar(share(first && first.prefixes, 1))]));
      parts.push(cellsLine('Current UL CP', [plain(extended != null ? (extended ? 'Extended CP' : 'Normal CP') : null)]));
      parts.push(partLine());
      parts.push(cellsLine('RS SINR', [levelBar('SINR', first && first.sinr, first && first.sinr != null ? level(first.sinr) + ' dB' : null)]));
      parts.push(cellsLine('PUSCH / PUCCH', [levelBar('TX_POWER', first && first.ulPower, first && first.ulPower != null ? trim(first.ulPower) + ' dBm' : null), levelBar('TX_POWER', first && first.ulPucch, first && first.ulPucch != null ? trim(first.ulPucch) + ' dBm' : null)]));
      // The modulations of the moment's reading (the app's chart sample: every LTE carrier's counts together).
      const mods = sumCounts((s.diag.carriers || []).map((c) => c.mods));
      const ulMods = sumCounts((s.diag.carriers || []).map((c) => c.ulMods));
      parts.push(partLine(), ...modulationLines(mods, ulMods, true));
    }
    if (nr && !debug) {
      // Qualcomm: with its DCI log, which tells such a modem from the others with an SINR per antenna.
      const list = nrCarriers(s);
      const cards = [['page', () => card(parts)]];
      if (nr.dciLevels && list.some((c) => antennasOf(c) > 0)) cards.push(['antennas', () => antennaSinrCard(list, !isSa(s))]);
      if (s.diag.drx) cards.push(['drx', () => drxCard(s.diag.drx)]);
      out.push(movingParts('dedicated', cards, ([id]) => id, ([, draw]) => draw(), 'pc-list'));
      return out;
    }
    out.push(card(parts));
    if (debug && nr) {
      out.push(antennasCard(s, debug));
      if (debug.drx) out.push(drxCard(debug.drx));
    }
    return out;
  }

  function sumCounts(lists) {
    const present = lists.filter(Boolean);
    if (!present.length) return null;
    const size = Math.max(...present.map((l) => l.length));
    return Array.from({ length: size }, (_, k) => present.reduce((a, l) => a + (l[k] || 0), 0));
  }

  /** How much of the traffic each modulation carried, down and up; 256 and 1024QAM share the last line. */
  function modulationLines(down, up, uplink1024) {
    // The uplink's counts begin with BPSK.
    const counted = (column, index) => (column === 0 ? share(down, index) : share(up, index + 1));
    const out = [matrixTitles(['Downlink', 'Uplink'])];
    for (let index = 0; index <= 2; index++) out.push(cellsLine(DL_MODS[index], [shareBar(counted(0, index)), shareBar(counted(1, index))]));
    const pair = (column) => {
      const box = el('span', 'bars2');
      box.append(shareBar(counted(column, 3)), shareBar(counted(column, 4)));
      return box;
    };
    out.push(cellsLine('256/1024QAM', [pair(0), uplink1024 ? pair(1) : shareBar(counted(1, 3))]));
    return out;
  }

  // The RBs of an NR carrier of each width (TS 38.101-1/-2 5.3.2): the narrowest with room gives a part's width.
  const NR_BLOCKS = {
    1: { 15: [[5, 25], [10, 52], [15, 79], [20, 106], [25, 133], [30, 160], [35, 188], [40, 216], [45, 242], [50, 270]],
      30: [[5, 11], [10, 24], [15, 38], [20, 51], [25, 65], [30, 78], [35, 92], [40, 106], [45, 119], [50, 133], [60, 162], [70, 189], [80, 217], [90, 245], [100, 273]],
      60: [[10, 11], [15, 18], [20, 24], [25, 31], [30, 38], [35, 44], [40, 51], [45, 58], [50, 65], [60, 79], [70, 93], [80, 107], [90, 121], [100, 135]] },
    2: { 60: [[50, 66], [100, 132], [200, 264]], 120: [[50, 32], [100, 66], [200, 132], [400, 264]] },
  };

  function nrWidthMhz(fr, scsKhz, blocks) {
    const row = (NR_BLOCKS[fr] || {})[scsKhz];
    const found = row ? row.find(([, rbs]) => rbs >= blocks) : null;
    return found ? found[0] : null;
  }

  /** The primary cell's bandwidth parts: id, spacing, location and width, and the resource blocks with the widths down and up. */
  function bwpLines(parts, fr) {
    const out = [];
    const head = el('div', 'mx mx-h mxw');
    for (const t of ['BWP-ID', 'SCS', 'Location', 'PRBs/DL/UL MHz']) head.append(el('span', null, t));
    out.push(head);
    for (const part of parts.length ? parts : [null]) {
      const line = el('div', 'mx mxw');
      let widths = null;
      if (part) {
        const downMhz = part.blocks != null && part.scsKhz != null ? nrWidthMhz(fr, part.scsKhz, part.blocks) : null;
        const upScs = part.upScsKhz ?? part.scsKhz;
        const upMhz = part.upBlocks != null && upScs != null ? nrWidthMhz(fr, upScs, part.upBlocks) : null;
        if (part.blocks != null || upMhz != null) widths = [part.blocks, downMhz, upMhz].map((x) => (x == null ? DASH : String(x))).join(' / ');
      }
      line.append(plain(part && part.id != null ? String(part.id) : null), plain(part && part.scsKhz != null ? part.scsKhz + ' kHz' : null), plain(part && part.location != null ? String(part.location) : null), plain(widths));
      out.push(line);
    }
    return out;
  }

  function portion(counts, kind) {
    if (!counts) return null;
    const all = counts.reduce((a, b) => a + b, 0);
    return all > 0 ? Math.round((counts[kind] || 0) * 1000 / all) / 10 : null;
  }

  /**
   * The PDCCHs of a carrier (a modem that says them): the shares of their aggregation levels ([levels], counts of 1, 2, 4,
   * 8, 16) and of their DCIs' formats ([formats], counts of 0_0, 0_1, 1_0, 1_1).
   */
  function pdcchLines(levels, formats) {
    return [
      partLine(),
      matrixTitles(['AL 1', 'AL 2', 'AL 4']), cellsLine('PDCCH', [0, 1, 2].map((k) => shareBar(portion(levels, k)))),
      matrixTitles(['AL 8', 'AL 16']), cellsLine('PDCCH', [3, 4].map((k) => shareBar(portion(levels, k)))),
      matrixTitles(['DCI x_0', 'DCI x_1']),
      cellsLine('Downlink', [2, 3].map((k) => shareBar(portion(formats, k)))),
      cellsLine('Uplink', [0, 1].map((k) => shareBar(portion(formats, k)))),
    ];
  }

  /** «RX0», «RX1»… over the columns of an NR carrier's antennas, its title in the names' place. */
  function antennaTitles(c, index, antennas, leg) {
    const name = el('span', null, nrTitle(c, index, leg));
    const ink = sccInk(index);
    if (ink) name.dataset.ink = ink;
    return titlesWith(Array.from({ length: antennas }, (_, k) => 'RX' + k), name);
  }

  /** How many antennas an NR carrier has an SINR for, up to the last one with a value. */
  function antennasOf(c) {
    const last = (values) => (values || []).findLastIndex((v) => v != null);
    return Math.max(last(c.sinrRx), last(c.csiSinrRx)) + 1;
  }

  /**
   * Each NR carrier's SINR per receive antenna, measured on the SSB and on the tracking signal. Six antennas leave no room
   * for the unit.
   */
  function antennaSinrCard(list, leg) {
    const antennas = list.some((c) => antennasOf(c) > 4) ? 6 : 4;
    const line = (label, values) => cellsLine(label, Array.from({ length: antennas }, (_, k) => {
      const v = values ? values[k] : null;
      return levelBar('SINR', v, v == null ? null : antennas > 4 ? whole(v) : level(v) + ' dB', 'NR');
    }));
    return card(list.map((c, index) => [
      index > 0 ? partLine() : null, antennaTitles(c, index, antennas, leg), line('SS SINR', c.sinrRx), line('CSI SINR', c.csiSinrRx),
    ]));
  }

  /** Each NR carrier's four receive antennas, a column each (a modem that says them). */
  function antennasCard(s, debug) {
    const list = nrCarriers(s);
    if (!list.length) return null;
    const parts = [];
    list.forEach((c, index) => {
      if (index > 0) parts.push(partLine());
      const ink = sccInk(index);
      const told = (debug.carriers || []).find((x) => x.cc === c.cc) || null;
      parts.push(antennaTitles(c, index, 4, !isSa(s)));
      const at = (list2, k) => (list2 ? list2[k] : null);
      parts.push(cellsLine('DMRS SNR', [0, 1, 2, 3].map((k) => { const v = at(told && told.snr, k); return levelBar('SINR', v, v != null ? trim(v) + ' dB' : null, 'NR'); })));
      parts.push(cellsLine('Timing Error', [0, 1, 2, 3].map((k) => plain(at(told && told.timingError, k) != null ? trim(told.timingError[k]) : null, ink))));
      parts.push(cellsLine('Timing Offset', [0, 1, 2, 3].map((k) => plain(at(told && told.timingOffset, k) != null ? trim(told.timingOffset[k]) : null, ink))));
      parts.push(cellsLine('Freq. Error', [plain(told && told.frequencyError != null ? trim(told.frequencyError) : null, ink)]));
    });
    return [card(parts), hint('Frequency and timing are in the modem’s own units.')];
  }

  function drxCard(drx) {
    const ms = (v) => (v == null ? null : v + ' ms');
    const slots = (v) => (v == null ? null : v === 1 ? '1 slot' : v + ' slots');
    return card(
      cardSection('DRX'),
      facts('State', drx.active != null ? (drx.active ? 'Active' : 'Inactive') : null, 'Active Time', drx.awake != null ? Math.round(drx.awake) + ' %' : null, 'Long Cycle', ms(drx.longCycleMs)),
      facts('On Duration', drx.onDurationMs != null ? trim(drx.onDurationMs) + ' ms' : null, 'Inactivity', ms(drx.inactivityMs), 'Short Cycle', drx.shortCycleMs != null ? (drx.shortCycles > 0 ? drx.shortCycleMs + ' ms × ' + drx.shortCycles : drx.shortCycleMs + ' ms') : null),
      facts('Retx DL', slots(drx.retransmissionDown), 'Retx UL', slots(drx.retransmissionUp), '', ''),
    );
  }

  // ── CA Matrix DL / UL ──
  /** LTE's downlink over all its carriers: RB and MCS weighed by the carriers' transport blocks, the most used modulation. */
  function lteDownOf(list) {
    const mean = (pick) => {
      const known = list.map((c) => [pick(c), c.transportBlocks || 0]).filter(([v]) => v != null);
      if (!known.length) return null;
      const blocks = known.reduce((a, [, b]) => a + b, 0);
      return blocks > 0 ? known.reduce((a, [v, b]) => a + v * b, 0) / blocks : known.reduce((a, [v]) => a + v, 0) / known.length;
    };
    const counts = sumCounts(list.map((c) => c.mods));
    let modulation = null;
    if (counts && counts.reduce((a, b) => a + b, 0) > 0) modulation = DL_MODS[counts.indexOf(Math.max(...counts))];
    else {
      const named = list.find((c) => c.modulation);
      modulation = named ? named.modulation.split(' / ')[0] : null;
    }
    return { rbs: mean((c) => c.rbs), mcs: mean((c) => c.mcs), modulation, bler: mean((c) => c.bler) };
  }

  /** The head over both LTE matrices: the traffic each way, LTE's alone. */
  function caHead(s, list, lead, shown) {
    const diag = s.diag;
    const first = list[0] || null;
    // A mean over the carriers takes figures of each: a source with only some has the primary cell's.
    const all = lteCarriers(s);
    const down = shown.all ? lteDownOf(all) : all.find((c) => c.slot === 0) || {};
    const rates = ratesOf(diag);
    return card(
      titlesWith(['Downlink', 'Uplink'], lead),
      shown.totals('lteDown', 'lteUp') && rateLine(diag, 'Throughput', rates.lteDown, rates.lteUp),
      shown.lte('rbs', 'ulRbs') && cellsLine('RB', [amountBar(down.rbs, 100), amountBar(first && first.ulRbs, 100)]),
      shown.lte('mcs', 'ulMcs') && cellsLine('MCS', [amountBar(down.mcs, 31), amountBar(first && first.ulMcs, 31)]),
      shown.lte('modulation', 'ulModulation') && cellsLine('Modulation', [down.modulation, first && first.ulModulation]),
      shown.lte('bler', 'ulBler') && cellsLine('Rx/Tx Error', [levelBar('BLER', down.bler, down.bler != null ? trim(down.bler) + ' %' : null), levelBar('BLER', first && first.ulBler, first && first.ulBler != null ? trim(first.ulBler) + ' %' : null)]),
      !shown.all && shown.totals('lteTxPower') && powerLine(totalsOf(diag).lteTxPower, 'LTE'),
    );
  }

  /** «PCC/SCC1», «SCC 2/3»…: the carriers' columns two a column; an odd count gives the primary carrier one of its own. */
  function pairTitles(list) {
    const groups = list.length % 2 === 1 ? [list.slice(0, 1)] : [];
    const rest = list.length % 2 === 1 ? list.slice(1) : list;
    for (let i = 0; i < rest.length; i += 2) groups.push(rest.slice(i, i + 2));
    return groups.map(([a, b]) => (a.slot === 0 ? 'PCC' + (b ? '/SCC' + b.slot : '') : 'SCC ' + a.slot + (b ? '/' + b.slot : '')));
  }

  function codewordModulation(c, slash, short) {
    const words = c.cwModulation && c.cwModulation.some((w) => w != null) ? c.cwModulation : null;
    if (!words) return c.modulation || null;
    return words.map((w) => (w ? (short ? w.replace('QAM', 'Q') : w) : DASH)).join(slash);
  }

  function caDownPage(s) {
    const mode = modeOf(s);
    if (mode === 'GSM' || mode === 'WCDMA') return notHere('CA Matrix DL', s, ['LTE', 'NSA', 'SA']);
    if (mode === 'SA') return nrCaDownPage(s);
    const out = [heading(mode === 'NSA' ? 'EUTRA CA Matrix' : prefixOf(s) + ' CA Matrix DL')];
    const list = lteCarriers(s);
    if (!s.diag || !list.length) return out.concat(hint(DIAG_NONE));
    const shown = shownRows(s);
    out.push(caHead(s, list, chipLine(carriersWord(list.length), 'green'), shown));
    // On LTE alone Dedicated Mode has the shares; beside NR it has NR's.
    out.push(...lteCaLayout(list, shown, mode === 'NSA'));
    return out;
  }

  /** One value over another, each set smaller on its own where too wide: a channel over its PCI. */
  function twoOver(top, bottom, ink) {
    const two = el('span', 'mx-two');
    two.append(fitPlain(top, ink), fitPlain(bottom, ink));
    return two;
  }

  /**
   * The LTE carriers' matrix: with [columnEach] a carrier a column ([columns] more than the carriers stay empty), else two a
   * column. As the SA matrix: from four columns the width goes without «MHz» and the PCI stands under the channel.
   */
  function caMatrix(list, shown, shares, columnEach = list.length <= 2, columns = 2) {
    const slash = columns >= 3 ? '/' : ' / ';
    const narrow = columns >= 4;
    const single = list.length === 1 && list[0].slot === 0;
    const lines = columnEach;
    const firstAlone = list.length % 2 === 1;
    const ink = (i) => sccInk(list[i].slot);
    const value2 = (i, text) => plain(text, ink(i));
    const line = (label, empty, cell) => {
      if (single) return cellsLine(label, [cell(0), plain(empty, 'second')]);
      if (lines) return cellsLine(label, list.map((_, i) => cell(i)).concat(Array(columns - list.length).fill(EMPTY)));
      return matrixPairs(label, list.length, columns, firstAlone, cell);
    };
    const twoBars = (a, b) => {
      const box = el('span', 'bars2');
      box.append(a, b);
      return box;
    };
    const speed = (i, v) => rateCell(v, ink(i));
    const mode = (c) => {
      const name = transmissionModeName(c.transmissionMode);
      const end = name ? name.indexOf(' ') : -1;
      return end < 0 ? name : withUnit(name.slice(0, end), name.slice(end));
    };
    // Too long for a narrow column, it breaks after the slash.
    const modulation = (i) => {
      const text = codewordModulation(list[i], slash, columns >= 3);
      return value2(i, text ? text.replace('/', '/\u200b') : null);
    };
    const box = card(
      matrixTitles(single ? ['PCell', 'SCell'] : lines ? list.map(carrierTitle).concat(Array(columns - list.length).fill('')) : pairTitles(list)),
      line('EARFCN/PCI', '– / –', (i) => {
        const c = list[i];
        if (c.earfcn == null) return value2(i, null);
        return narrow ? twoOver(String(c.earfcn), c.pci != null ? String(c.pci) : null, ink(i)) : fitPlain(c.earfcn + slash + c.pci, ink(i));
      }),
      line('Band/Width', '– / –', (i) => fitPlain(lteBand(list[i], narrow) ? lteBand(list[i], narrow).replace(' / ', slash) : null, ink(i))),
      line(unitName('RSRP', 'RSRP dBm'), DASH, (i) => levelBar('RSRP', list[i].rsrp, withUnit(level(list[i].rsrp), ' dBm'))),
      shown.lte('sinr') && line('SINR', DASH, (i) => levelBar('SINR', list[i].sinr, list[i].sinr != null ? level(list[i].sinr) + ' dB' : null)),
      shown.lte('txAntennas', 'rxAntennas') && line('Ant. eNB Tx/Dev. Rx', '– x –', (i) => plain(antennaPair(list[i]) || '– x –', antennaPair(list[i]) ? ink(i) : 'muted')),
      shown.lte('transmissionMode') && line('Trans. Mode', DASH, (i) => fitPlain(mode(list[i]), ink(i))),
      shown.lte('bler') && line('BLER', DASH, (i) => levelBar('BLER', list[i].bler, list[i].bler != null ? trim(list[i].bler) + ' %' : null)),
      // Without layers beside it a rank stands alone, and says what its usage lines would.
      shown.lte('layers') ? line('Rank/Layers', DASH, (i) => rankLayers(list[i].rank, list[i].layers, ink(i)))
        : shown.lte('rank') && line('Rank', DASH, (i) => value2(i, list[i].rank != null ? 'Rank ' + list[i].rank : null)),
      shown.all && line('Rank3 Usage', DASH, (i) => shareBar(share(list[i].ranks, 2))),
      shown.all && line('Rank4 Usage', DASH, (i) => shareBar(share(list[i].ranks, 3))),
      shown.lte('cwMbps') && line(unitName('Thput Cwd0', 'Cwd0 Mbps'), DASH, (i) => speed(i, list[i].cwMbps ? list[i].cwMbps[0] : null)),
      shown.lte('cwMbps') && line(unitName('Thput Cwd1', 'Cwd1 Mbps'), DASH, (i) => speed(i, list[i].cwMbps ? list[i].cwMbps[1] : null)),
      shown.lte('rbs') && line('RB', DASH, (i) => amountBar(list[i].rbs, 100)),
      shown.lte('cqi0', 'cqi1') && line('CQI Cwd0/1', DASH, (i) => twoBars(amountBar(list[i].cqi0, 31, undefined, CQI_AMBER), amountBar(list[i].cqi1, 31, undefined, CQI_AMBER))),
      shown.lte('cwMcs') && line('MCS Cwd0/1', DASH, (i) => twoBars(amountBar(list[i].cwMcs ? list[i].cwMcs[0] : null, 31), amountBar(list[i].cwMcs ? list[i].cwMcs[1] : null, 31))),
      shown.lte('cwModulation', 'modulation') && line('Mod. 0/1', DASH, modulation),
      shares && shown.lte('mods') && line('256Q Util.', DASH, (i) => shareBar(share(list[i].mods, 3))),
      shares && shown.lte('mods') && line('64Q Util.', DASH, (i) => shareBar(share(list[i].mods, 2))),
      shown.all && line(unitName('Thput', 'Thput Mbps'), DASH, (i) => speed(i, list[i].transportBlocks > 0 || list[i].mbps > 0 ? list[i].mbps : null)),
    );
    box.classList.add('cols-' + columns);
    return box;
  }

  /** The SA head: the cell group's throughput layer by layer, down and up. */
  function layerRates(diag) {
    const layers = diag.nrLayers || null;
    // The cell group's PHY rate as the app's DiagStats works it out (nrPhyDown / nrPhyUp): every carrier's where the modem counts
    // each (Qualcomm; Shannon up from helper v31), else the group's figure on the primary cell.
    const down = diag.nrPhyDown ?? null;
    const up = diag.nrPhyUp ?? null;
    const pick = (key) => (layers ? layers[key] : null);
    return card(
      matrixTitles(['Downlink', 'Uplink']),
      cellsLine('PDCP Thput', [mbpsText(pick('pdcpDown')), mbpsText(pick('pdcpUp'))]),
      cellsLine('RLC Thput', [mbpsText(pick('rlcDown')), mbpsText(pick('rlcUp'))]),
      cellsLine('MAC Thput', [mbpsText(pick('macDown')), mbpsText(pick('macUp'))]),
      cellsLine('Phy. Thput', [mbpsText(down), mbpsText(up)]),
    );
  }

  /** NR's rate and transmit power as a whole, from a source that has them by no layer and no carrier; null where the log has neither. */
  function nrTotals(diag, shown) {
    const lines = [
      shown.totals('nrDown', 'nrUp') && rateLine(diag, 'Throughput', totalsOf(diag).nrDown, totalsOf(diag).nrUp),
      shown.totals('nrTxPower') && powerLine(totalsOf(diag).nrTxPower, 'NR'),
    ];
    return lines.some(Boolean) ? card(matrixTitles(['Downlink', 'Uplink']), lines) : null;
  }

  /** [legRates] of a source with one rate and one power for each technology ([nrTotals]). */
  function legTotals(diag, shown) {
    const rates = ratesOf(diag);
    const { lteTxPower, nrTxPower } = totalsOf(diag);
    const lines = [
      shown.totals('lteDown', 'nrDown') && rateLine(diag, 'Thput DL', rates.lteDown, rates.nrDown),
      shown.totals('lteUp', 'nrUp') && rateLine(diag, 'Thput UL', rates.lteUp, rates.nrUp),
      shown.totals('lteTxPower', 'nrTxPower') && cellsLine('TxPower', [[lteTxPower, 'LTE'], [nrTxPower, 'NR']].map(([v, rat]) => levelBar('TX_POWER', v, v != null ? trim(v) + ' dBm' : null, rat))),
    ];
    return lines.some(Boolean) ? card(matrixTitles(['LTE', 'NR']), lines) : null;
  }

  /**
   * In NSA, each technology's downlink by layer. LTE's PHY rate is every LTE carrier's; its PDCP is LTE-only traffic: the split
   * bearer's, carrying both legs, counts as NR's.
   */
  function legRates(diag) {
    const lte = diag.lteLayers || {};
    const nr = diag.nrLayers || {};
    const phy = (diag.carriers || []).reduce((a, c) => a + (c.mbps || 0), 0);
    return card(
      matrixTitles(['LTE', 'NR']),
      cellsLine('PDCP Thput', [mbpsText(lte.pdcpDown), mbpsText(nr.pdcpDown)]),
      cellsLine('RLC Thput', [mbpsText(lte.rlcDown), mbpsText(nr.rlcDown)]),
      cellsLine('MAC Thput', [mbpsText(lte.macDown), mbpsText(nr.macDown)]),
      cellsLine('Phy. Thput', [mbpsText(phy), mbpsText(diag.nrPhyDown ?? null)]),
    );
  }

  /** The NR leg's downlink beside LTE. In SA the same matrix, so a log that moves there keeps it. */
  function nrLegDownPage(s) {
    const mode = modeOf(s);
    return mode === 'NSA' || mode === 'SA' ? nrCaDownPage(s) : notHere('NSA CA Matrix DL', s, ['NSA']);
  }

  /**
   * «SA CA Matrix DL», «NSA CA Matrix DL» beside LTE: the throughput by layer, then the NR carriers a column each (the app's
   * default layout), five on a line and the rest (NR-DC: an n77 PCell and seven n261) in a block below, which keeps the first's
   * columns. From four columns a line on the width goes without «MHz» and the ARFCN stands over its PCI and beam: FR2's seven
   * digits with them would run into the next column.
   */
  function nrCaDownPage(s) {
    const leg = !isSa(s);
    const out = [heading(leg ? 'NSA CA Matrix DL' : 'SA CA Matrix DL')];
    const list = nrCarriers(s);
    if (!s.diag || (!list.length && !leg)) return out.concat(hint(DIAG_NONE));
    if (!list.length) return out.concat(hint('No NR leg: LTE only.'));
    const groupNote = 'Throughput and grants are per cell group, shown on the ' + (leg ? 'PSCell' : 'PCell') + '.';
    const byCarrier = !!(s.diag.nrRatesByCarrier || s.diag.nrDownByCarrier);
    const known = shownRows(s);
    if (known.all) out.push(leg ? legRates(s.diag) : layerRates(s.diag));
    else out.push(leg ? legTotals(s.diag, known) : nrTotals(s.diag, known));
    const titles = nrTitles(list, leg);
    const shown = list.map((c, index) => ({ c, index, title: titles[index], csiRsrp: nrCsiRsrp(s, c), primary: c.pcell === true }));
    const single = shown.length === 1;
    const pairs = looks.ca === 'columns2' && shown.length > 2;
    const columns = pairs || single ? 2 : Math.min(CARRIERS_PER_LINE, shown.length);
    const slash = columns >= 3 ? '/' : ' / ';
    const narrow = columns >= 4;
    const ink = (x) => (x.primary ? null : sccInk(Math.max(1, x.index)));
    const own = (x) => (byCarrier || x.primary ? x.c : null);
    const tpPrb = (x) => {
      const c = byCarrier || single ? x.c : null;
      if (!c || c.dlPhyMbps == null || !(c.dlGrants > 0) || !(c.rbs > 0)) return null;
      return (c.dlPhyMbps * 1e6 / c.dlGrants / c.rbs).toFixed(1) + ' bits';
    };
    const v = (x, text) => fitPlain(text, ink(x));
    const ports = (c) => (c.csiPorts == null && c.rxAntennas == null ? null : (c.csiPorts ?? '-') + ' x ' + (c.rxAntennas ?? '-'));
    const phy = (x) => (own(x) && own(x).dlPhyMbps != null ? rate(own(x).dlPhyMbps) : null);
    const mac = (x) => (own(x) ? rate(own(x).dlMacMbps ?? own(x).mbps) : null);
    const name = (x) => (x.title === 'PSCell' ? 'PS' : x.primary ? 'P' : 'S' + x.title.replace('SCell ', ''));
    const chip = () => chipLine(carriersWord(shown.length), 'green');
    if (looks.ca === 'tables') {
      out.push(
        caTable('Radio', [
          ['Band', 0.6, known.nr('band')], ['BW', 0.55, known.nr('bandwidthMhz')], ['ARFCN', 1.15], ['PCI', 0.65], ['Beam', 0.55, known.nr('ssb')], ['SCS', 0.55, known.nr('scsKhz')],
        ], shown, name, ink, (x) => [
          x.c.band != null ? 'n' + x.c.band : null, x.c.bandwidthMhz != null ? String(x.c.bandwidthMhz) : null, String(x.c.arfcn),
          x.c.pci != null ? String(x.c.pci) : null, x.c.ssb != null ? String(x.c.ssb) : null, x.c.scsKhz != null ? String(x.c.scsKhz) : null,
        ]),
        caTable('Levels', [['SS-RSRP', 1], ['CSI-RSRP', 1, known.nr('csiRsrp')], ['SS-SINR', 1, known.nr('sinr')], ['CSI-SINR', 1, known.nr('csiSinr')]], shown, name, ink, (x) => [
          levelBar('RSRP', x.c.rsrp, level(x.c.rsrp), 'NR'), levelBar('RSRP', x.csiRsrp, level(x.csiRsrp), 'NR'),
          levelBar('SINR', x.c.sinr, level(x.c.sinr), 'NR'), levelBar('SINR', x.c.csiSinr, level(x.c.csiSinr), 'NR'),
        ]),
        caTable('Scheduling', [
          ['MIMO', 0.8, known.nr('csiPorts', 'rxAntennas')], ['Rank', 0.5, known.nr('ri')], ['Layers', 0.6, known.nr('layers')], ['Mod', 0.9, known.nr('modulation')],
          ['RBs', 1, known.nr('rbs')], ['MCS', 0.9, known.nr('mcs')],
        ], shown, name, ink, (x) => [
          ports(x.c) ? ports(x.c).replace(/ /g, '') : null, x.c.ri != null ? String(x.c.ri) : null, x.c.layers != null ? trim(x.c.layers) : null,
          x.c.modulation ? x.c.modulation.replace('QAM', 'Q') : null, amountBar(x.c.rbs, 273), amountBar(x.c.mcs, 31),
        ]),
        caTable('Quality', [
          ['BLER', 1, known.nr('bler')], ['CQI', 0.9, known.nr('cqi')], ['Grants', 0.7, known.nr('dlGrants')], ['TP/PRB', 0.9, known.nr('dlTpPrb')],
        ], shown, name, ink, (x) => [
          levelBar('BLER', x.c.bler, x.c.bler != null ? trim(x.c.bler) + ' %' : null, 'NR'), amountBar(x.c.cqi, 31, undefined, CQI_AMBER),
          own(x) ? grants(own(x).dlGrants) : null, tpPrb(x) ? tpPrb(x).replace(' bits', '') : null,
        ]),
        caTable('Throughput', [['Phy. Thput', 1, known.nr('dlPhyMbps')], ['MAC Thput', 1, known.nr('dlMacMbps')]], shown, name, ink, (x) => [phy(x), mac(x)]),
        known.nr('mods') && caTable('Modulation', [['1024Q', 1], ['256Q', 1], ['64Q', 1], ['16Q', 1], ['QPSK', 1]], shown, name, ink, (x) => [4, 3, 2, 1, 0].map((k) => shareBar(share(x.c.mods, k)))),
      );
      if (!byCarrier && known.all) out.push(hint(groupNote));
      return out;
    }
    if (looks.ca === 'cards') {
      for (const x of shown) {
        out.push(carrierCard(x.title, ink(x),
          [x.c.band != null ? 'n' + x.c.band : null, x.c.arfcn + ' / ' + (x.c.pci ?? DASH) + ' / ' + (x.c.ssb ?? DASH), x.c.bandwidthMhz != null ? x.c.bandwidthMhz + ' MHz' : null].filter(Boolean).join('  ·  '),
          !known.nr('dlMacMbps') ? undefined : mac(x) != null ? mac(x) + ' Mbps' : null,
          [
            [levelBar('RSRP', x.c.rsrp, 'RSRP ' + (level(x.c.rsrp) ?? DASH), 'NR'), known.nr('sinr') && levelBar('SINR', x.c.sinr, 'SINR ' + (level(x.c.sinr) ?? DASH), 'NR'), known.nr('bler') && levelBar('BLER', x.c.bler, 'BLER ' + (x.c.bler != null ? trim(x.c.bler) + ' %' : DASH), 'NR')],
            [known.nr('rbs') && amountBar(x.c.rbs, 273, 'RB ' + (x.c.rbs != null ? whole(x.c.rbs) : DASH)), known.nr('mcs') && amountBar(x.c.mcs, 31, 'MCS ' + (x.c.mcs != null ? whole(x.c.mcs) : DASH)), known.nr('cqi') && amountBar(x.c.cqi, 31, 'CQI ' + (x.c.cqi ?? DASH), CQI_AMBER)],
            [known.nr('csiRsrp') && levelBar('RSRP', x.csiRsrp, 'CSI-RSRP ' + (level(x.csiRsrp) ?? DASH), 'NR'), known.nr('csiSinr') && levelBar('SINR', x.c.csiSinr, 'CSI-SINR ' + (level(x.c.csiSinr) ?? DASH), 'NR')],
          ],
          [x.c.scsKhz != null ? x.c.scsKhz + ' kHz' : null, ports(x.c) ? 'MIMO ' + ports(x.c) : null, x.c.ri != null ? 'Rank ' + x.c.ri : null, x.c.layers != null ? trim(x.c.layers) + ' L' : null, x.c.modulation,
            own(x) && own(x).dlGrants != null ? grants(own(x).dlGrants) + ' grants/s' : null, tpPrb(x) ? 'TP/PRB ' + tpPrb(x) : null, phy(x) != null ? 'Phy ' + phy(x) + ' Mbps' : null]));
      }
      if (!byCarrier && known.all) out.push(hint(groupNote));
      return out;
    }
    // «Pairs, two columns»: from three carriers on, the primary alone first when odd, then two a column, two groups a block.
    const groups = [];
    if (pairs) {
      const firstAlone = shown.length % 2 === 1;
      if (firstAlone) groups.push(shown.slice(0, 1));
      for (let i = firstAlone ? 1 : 0; i < shown.length; i += 2) groups.push(shown.slice(i, i + 2));
    }
    const blocks = pairs ? [] : carrierBlocks(shown);
    for (let i = 0; i < groups.length; i += 2) blocks.push(groups.slice(i, i + 2));
    blocks.forEach((block, blockIndex) => {
      const items = pairs ? block.flat() : block;
      const alone = pairs && block[0].length === 1;
      // A shorter last block: its columns empty past its carriers, so the carriers stand under the first block's.
      const pad = pairs || single ? [] : Array(columns - block.length).fill(EMPTY);
      const line = pairs
        ? (label, empty, cell) => matrixPairs(label, items.length, block.length < 2 ? 2 : block.length, alone, (i) => cell(items[i]))
        : (label, empty, cell) => cellsLine(label, block.map((x) => cell(x)).concat(single ? [plain(empty, 'second')] : pad));
      const titles = pairs ? block.map((g) => g.map((x) => x.title).join('/')).concat(block.length < 2 ? [''] : []) : single ? [shown[0].title, 'SCell'] : block.map((x) => x.title).concat(pad.map(() => ''));
      const box = nrMatrixCard(titlesWith(titles, blockIndex === 0 ? chip() : null), line);
      box.classList.add('cols-' + columns);
      out.push(box);
    });
    if (!byCarrier && known.all) out.push(hint(groupNote));
    return out;

    /** The SA matrix's lines, a carrier a column or two a column ([line]). */
    function nrMatrixCard(titles, line) {
    const box = card(
      titles,
      line('Band/Width', '– / –', (x) => fitPlain(nrBandText(x.c, narrow) ? nrBandText(x.c, narrow).replace(' / ', slash) : null, ink(x))),
      // Too long for a narrow names' column: it breaks after «PCI/», not inside a word (the column breaks anywhere).
      line('ARFCN/PCI/\u200bBeam', '– / – / –', (x) => {
        if (!narrow) return fitPlain(x.c.arfcn + slash + '\u200b' + (x.c.pci ?? DASH) + slash + (x.c.ssb ?? DASH), ink(x));
        return twoOver(String(x.c.arfcn), (x.c.pci ?? DASH) + slash + (x.c.ssb ?? DASH), ink(x));
      }),
      line(unitName('SS-RSRP', 'SS-RSRP dBm'), DASH, (x) => levelBar('RSRP', x.c.rsrp, withUnit(level(x.c.rsrp), ' dBm'), 'NR')),
      known.nr('csiRsrp') && line(unitName('CSI-RSRP', 'CSI-RSRP dBm'), DASH, (x) => levelBar('RSRP', x.csiRsrp, withUnit(level(x.csiRsrp), ' dBm'), 'NR')),
      known.nr('scsKhz') && line('SCS', DASH, (x) => v(x, x.c.scsKhz != null ? x.c.scsKhz + ' kHz' : null)),
      known.nr('csiPorts', 'rxAntennas') && line('MIMO', DASH, (x) => v(x, ports(x.c))),
      known.nr('ri', 'layers') && line('Rank/Layers', DASH, (x) => rankLayers(x.c.ri, x.c.layers, ink(x))),
      known.nr('bler') && line('BLER', DASH, (x) => levelBar('BLER', x.c.bler, x.c.bler != null ? trim(x.c.bler) + ' %' : null, 'NR')),
      known.nr('sinr') && line('SS-SINR', DASH, (x) => levelBar('SINR', x.c.sinr, x.c.sinr != null ? level(x.c.sinr) + ' dB' : null, 'NR')),
      known.nr('csiSinr') && line('CSI-SINR', DASH, (x) => levelBar('SINR', x.c.csiSinr, x.c.csiSinr != null ? level(x.c.csiSinr) + ' dB' : null, 'NR')),
      known.nr('rbs') && line('RBs', DASH, (x) => amountBar(x.c.rbs, 273)),
      known.nr('dlTpPrb') && line(unitName('TP/PRB', 'TP/PRB bits'), DASH, (x) => v(x, tpPrb(x) ? withUnit(tpPrb(x).replace(' bits', ''), ' bits') : null)),
      known.nr('cqi') && line('CQI', DASH, (x) => amountBar(x.c.cqi, 31, undefined, CQI_AMBER)),
      known.nr('mcs') && line('MCS', DASH, (x) => amountBar(x.c.mcs, 31)),
      known.nr('modulation') && line('Modulation', DASH, (x) => v(x, x.c.modulation)),
      known.nr('dlGrants') && line('Grants', DASH, (x) => v(x, own(x) ? grants(own(x).dlGrants) : null)),
      known.nr('mods') && [
        line('1024Q Util.', DASH, (x) => shareBar(share(x.c.mods, 4))),
        line('256Q Util.', DASH, (x) => shareBar(share(x.c.mods, 3))),
        line('64Q Util.', DASH, (x) => shareBar(share(x.c.mods, 2))),
        line('16Q Util.', DASH, (x) => shareBar(share(x.c.mods, 1))),
        line('QPSK Util.', DASH, (x) => shareBar(share(x.c.mods, 0))),
      ],
      known.nr('dlPhyMbps') && line(unitName('Phy. Thput', 'Phy. Mbps'), DASH, (x) => rateCell(own(x) ? own(x).dlPhyMbps : null, ink(x))),
      known.nr('dlMacMbps') && line(unitName('MAC Thput', 'MAC Mbps'), DASH, (x) => rateCell(own(x) ? own(x).dlMacMbps ?? own(x).mbps : null, ink(x))),
    );
    return box;
    }
  }

  function caUpPage(s) {
    const mode = modeOf(s);
    if (mode === 'GSM' || mode === 'WCDMA') return notHere('CA Matrix UL', s, ['LTE', 'NSA', 'SA']);
    return mode === 'SA' || mode === 'NSA' ? nrCaUpPage(s) : lteCaUpPage(s);
  }

  function lteUpPage(s) {
    return modeOf(s) === 'NSA' ? lteCaUpPage(s) : notHere('LTE CA Matrix UL', s, ['NSA']);
  }

  /** «LTE CA Matrix UL»: the carriers that go up; a PCell and an SCell column always. */
  function lteCaUpPage(s) {
    const out = [heading('LTE CA Matrix UL')];
    const list = lteCarriers(s).filter((c) => c.goesUp);
    if (!s.diag || !list.length) return out.concat(hint(DIAG_NONE));
    const ulCa = s.diag.ulCa;
    const shown = shownRows(s);
    out.push(caHead(s, list, chipLine('UL CA: ' + (ulCa === true ? 'On' : ulCa === false ? 'Off' : DASH), ulCa === true ? 'green' : 'muted'), shown));
    const columns = Math.max(2, list.length);
    const up = (label, empty, cell) => cellsLine(label, Array.from({ length: columns }, (_, i) => (i < list.length ? cell(i) : plain(empty ?? null, empty != null ? 'second' : null))));
    const v = (i, text) => plain(text, sccInk(list[i].slot));
    const parts = [
      matrixTitles(list.length <= 2 ? ['PCell', 'SCell'] : list.map(carrierTitle)),
      up('EARFCN', DASH, (i) => v(i, uplinkEarfcn(list[i]) != null ? String(uplinkEarfcn(list[i])) : null)),
      up('Band/Width', '– / –', (i) => v(i, lteBand(list[i]))),
      shown.lte('ulPower') && up('TxPower', null, (i) => levelBar('TX_POWER', list[i].ulPower, list[i].ulPower != null ? trim(list[i].ulPower) + ' dBm' : null)),
      shown.lte('ulPucch') && up('PUCCH TxPower', null, (i) => levelBar('TX_POWER', list[i].ulPucch, list[i].ulPucch != null ? trim(list[i].ulPucch) + ' dBm' : null)),
      shown.lte('ulBler') && up('ReTx Rate', null, (i) => levelBar('BLER', list[i].ulBler, list[i].ulBler != null ? trim(list[i].ulBler) + ' %' : null)),
    ];
    // What the uplink's power is set from, where the modem says it.
    if (list.some((c) => c.pathloss != null)) parts.push(up('Pathloss', DASH, (i) => v(i, list[i].pathloss != null ? trim(list[i].pathloss) + ' dB' : null)));
    if (shown.lte('ulRbs')) parts.push(up('RB', null, (i) => amountBar(list[i].ulRbs, 100)));
    if (list.some((c) => c.ulAntennas != null)) parts.push(up('Antennas', DASH, (i) => v(i, list[i].ulAntennas != null ? String(list[i].ulAntennas) : null)));
    if (list.some((c) => c.ulHopping != null)) parts.push(up('Hopping', DASH, (i) => v(i, list[i].ulHopping != null ? (list[i].ulHopping === 0 ? 'Off' : 'On') : null)));
    parts.push(
      shown.lte('ulModulation') && up('Modulation', DASH, (i) => v(i, list[i].ulModulation)),
      shown.lte('ulMcs') && up('MCS', null, (i) => amountBar(list[i].ulMcs, 31)),
      shown.lte('cqi0') && up('CQI', null, (i) => amountBar(list[i].cqi0, 31, undefined, CQI_AMBER)),
      // The lowest first, as the app has it.
      shown.lte('ulMods') && [
        up('QPSK Usage', null, (i) => shareBar(share(list[i].ulMods, 1))),
        up('16Q Usage', null, (i) => shareBar(share(list[i].ulMods, 2))),
        up('64Q Usage', null, (i) => shareBar(share(list[i].ulMods, 3))),
        up('256Q Usage', null, (i) => shareBar(share(list[i].ulMods, 4))),
      ],
      shown.lte('ulMbps') && up('Throughput', DASH, (i) => v(i, list[i].ulMbps != null ? rate(list[i].ulMbps) + ' Mbps' : null)),
    );
    out.push(card(parts));
    return out;
  }

  /** The mean RBs of a grant over the NR carriers, each weighed by its grants (nrGrantRbs). */
  function nrGrantRbs(list, uplink) {
    const withRbs = list.map((c) => [uplink ? c.ulRbs : c.rbs, uplink ? c.ulGrants : c.dlGrants]).filter(([rbs]) => rbs != null);
    if (!withRbs.length) return null;
    const weighed = withRbs.filter(([, g]) => g != null && g > 0);
    if (!weighed.length) return withRbs.reduce((a, [r]) => a + r, 0) / withRbs.length;
    return weighed.reduce((a, [r, g]) => a + r * g, 0) / weighed.reduce((a, [, g]) => a + g, 0);
  }

  /** «SA / NSA CA Matrix UL»: the NR way up, the PCell's and each SCell's that goes up. */
  function nrCaUpPage(s) {
    const standalone = isSa(s);
    const out = [heading(standalone ? 'SA CA Matrix UL' : 'NSA CA Matrix UL')];
    const list = nrCarriers(s);
    const pcell = list[0] || null;
    const diag = s.diag;
    if (!diag || (!pcell && standalone)) return out.concat(hint(DIAG_NONE));
    if (!pcell) return out.concat(hint('No NR leg: LTE only.'));
    const debug = diag.debug || null;
    const shown = shownRows(s);
    // Every carrier's where each has its own figures (Qualcomm, MediaTek; Shannon down from helper v26, up from v31); else the
    // primary cell's, which then stand for the group.
    const carriers = (uplink) => ((uplink ? diag.nrUpByCarrier : diag.nrDownByCarrier) ? list : [pcell]);
    if (shown.all) {
      const head = [matrixTitles(['Downlink', 'Uplink'])];
      // The cell group's PHY rate, as «Phy. Thput» at the head of the SA pages; 0 while nothing goes, as the app.
      if (standalone) head.push(cellsLine('Throughput', [rate(diag.nrPhyDown ?? 0) + ' Mbps', rate(diag.nrPhyUp ?? 0) + ' Mbps']));
      else head.push(cellsLine('DC Thput', [rate(diag.totalMbps) + ' Mbps', rate(diag.totalUlMbps) + ' Mbps']));
      head.push(cellsLine('RB', [amountBar(nrGrantRbs(carriers(false), false), 273), amountBar(nrGrantRbs(carriers(true), true), 273)]));
      if (debug) head.push(cellsLine('UL Buffer', [plain(null), plain(debug.upBuffer != null ? bytesText(debug.upBuffer) : null)]));
      out.push(card(head));
    } else out.push(nrTotals(diag, shown));
    const all = list.filter((c) => c.goesUp);
    // In NR-DC the SCells keep the downlink's numbers: two groups' SCells, some without an uplink, would otherwise trade names.
    const named = list.some((c) => c.pscell) ? nrTitles(list) : null;
    const titleOf = (c) => (named ? named[list.indexOf(c)] : nrTitle(c, all.indexOf(c), !standalone));
    // TP/PRB/TTI only where the rate, grants and RBs are all the carrier's own (Shannon before helper v31: the group's on the PCell).
    const ownRates = diag.nrRatesByCarrier || diag.nrUpByCarrier || all.length === 1;
    const blocks = carrierBlocks(all);
    // Laid out as the SA matrix down: five on a line, the rest below; the same room for the values.
    const columns = Math.max(2, blocks[0] ? blocks[0].length : 0);
    for (const up of blocks) out.push(upCard(up));
    return out;

    function upCard(up) {
    const slash = columns >= 3 ? '/' : ' / ';
    const narrow = columns >= 4;
    const ink = (i) => (up[i].pcell !== true ? 'second' : null);
    const line = (label, empty, cell) => cellsLine(label, Array.from({ length: columns }, (_, i) => (i < up.length ? cell(i) : columns > 2 ? EMPTY : plain(empty ?? null, empty != null ? 'second' : null))));
    const v = (i, text) => fitPlain(text, ink(i));
    const power = (label, pick) => line(unitName(label, label + ' dBm'), null, (i) => levelBar('TX_POWER', pick(up[i]), withUnit(trim(pick(up[i])), ' dBm'), 'NR'));
    const parts = [
      matrixTitles(up.map(titleOf).concat(Array(columns - up.length).fill(columns > 2 ? '' : 'SCell'))),
      shown.nr('uplinkArfcn') && line('ARFCN', DASH, (i) => v(i, up[i].uplinkArfcn != null ? String(up[i].uplinkArfcn) : null)),
      line('Band/Width', '– / –', (i) => v(i, nrBandText(up[i], narrow) ? nrBandText(up[i], narrow).replace(' / ', slash) : null)),
      // The phone's own report where the modem says it, else an estimate from the carrier's PUSCH power — an
      // SCell's as the primary cell's.
      shown.nr('ulPowerHeadroom') && line('Pwr Headr.', DASH, (i) => headroomBar(up[i].ulPowerHeadroom)),
      shown.nr('ulSrs') && power('SRS TX', (c) => c.ulSrs),
      shown.nr('ulPucch') && power('PUCCH TX', (c) => c.ulPucch),
      shown.nr('ulPower') && power('PUSCH TX', (c) => c.ulPower),
    ];
    if (debug) {
      parts.push(line('PA Mode', DASH, (i) => v(i, up[i].pcell === true && debug.paMode != null ? ['High', 'Mid', 'Low'][debug.paMode] || null : null)));
      parts.push(line('TX Antenna', DASH, (i) => {
        const told = (debug.carriers || []).find((x) => x.cc === up[i].cc);
        return v(i, told && told.antennas && told.antennas.length ? told.antennas.join(' + ') : null);
      }));
    }
    parts.push(
      shown.nr('ulBler') && line('BLER', null, (i) => levelBar('BLER', up[i].ulBler, up[i].ulBler != null ? trim(up[i].ulBler) + ' %' : null, 'NR')),
      shown.nr('ulRbs') && line('RB', null, (i) => amountBar(up[i].ulRbs, 273)),
      shown.nr('ulTpPrb') && line(unitName('TP/PRB/TTI', 'TP/PRB/\u200bTTI bits'), DASH, (i) => v(i, ownRates && up[i].ulTpPrb != null ? withUnit(up[i].ulTpPrb.toFixed(1), ' bits') : null)),
      shown.nr('ulTxMode') && line('Tx Mode', DASH, (i) => v(i, up[i].ulTxMode)),
      shown.nr('ulLayers') && line('Rank', DASH, (i) => v(i, up[i].ulLayers != null ? 'Rank ' + Math.round(up[i].ulLayers) : null)),
      shown.nr('ulGrants') && line('Grants', DASH, (i) => v(i, grants(up[i].ulGrants))),
      shown.nr('ulModulation') && line('Modulation', DASH, (i) => v(i, up[i].ulModulation)),
      shown.nr('ulMcs') && line('MCS', null, (i) => amountBar(up[i].ulMcs, 31)),
      // The lowest first, as the app has it.
      shown.nr('ulMods') && [
        line('QPSK Usage', null, (i) => shareBar(share(up[i].ulMods, 1))),
        line('16Q Usage', null, (i) => shareBar(share(up[i].ulMods, 2))),
        line('64Q Usage', null, (i) => shareBar(share(up[i].ulMods, 3))),
        line('256Q Usage', null, (i) => shareBar(share(up[i].ulMods, 4))),
      ],
      shown.nr('ulMacMbps', 'ulMbps') && line(unitName('MAC Thput', 'MAC Mbps'), DASH, (i) => rateCell(up[i].ulMacMbps ?? up[i].ulMbps, ink(i))),
      shown.nr('ulPhyMbps') && line(unitName('Phy. Thput', 'Phy. Mbps'), DASH, (i) => rateCell(up[i].ulPhyMbps, ink(i))),
      shown.all && [
        line('SUL ARFCN', DASH, () => plain(null)),
        line('SUL B/W', '– / –', () => plain(DASH + slash + DASH, 'muted')),
        line('SUL Thput', DASH, () => plain(null)),
      ],
    );
    const box = card(parts);
    box.classList.add('cols-' + columns);
    return box;
    }
  }

  function bytesText(bytes) {
    if (bytes < 1000) return bytes + ' B';
    if (bytes < 1e6) return (bytes / 1e3).toFixed(1) + ' KB';
    return (bytes / 1e6).toFixed(1) + ' MB';
  }

  // ── MIMO and MIMO Spatial (LTE) ──
  function rxDifference(c) {
    const chains = c.rsrpRx;
    return chains && chains[0] != null && chains[1] != null ? chains[1] - chains[0] : null;
  }

  function rssiOf(c, rsrp, rsrq) {
    const blocks = c.bandwidthMhz != null ? c.bandwidthMhz * 5 : 0;
    if (rsrp == null || rsrq == null || blocks <= 0) return null;
    return rsrp - rsrq + 10 * Math.log10(blocks);
  }

  /** A level by receive chain: its name, its legend, a carrier's value and the fields that is made of. */
  const MIMO_LEVELS = [
    ['RSSI', 'RSSI', (c, k) => rssiOf(c, c.rsrpRx ? c.rsrpRx[k] : null, c.rsrqRx ? c.rsrqRx[k] : null), ['rsrpRx', 'rsrqRx']],
    ['SINR', 'SINR', (c, k) => (c.sinrRx ? c.sinrRx[k] : null), ['sinrRx']],
    ['RSRP', 'RSRP', (c, k) => (c.rsrpRx ? c.rsrpRx[k] : null), ['rsrpRx']],
    ['RSRQ', 'RSRQ', (c, k) => (c.rsrqRx ? c.rsrqRx[k] : null), ['rsrqRx']],
  ];

  function mimoPage(s) {
    if (modeOf(s) !== 'LTE') return notHere('LTE MIMO', s, ['LTE']);
    const out = [heading(prefixOf(s) + ' MIMO')];
    const list = lteCarriers(s);
    if (!s.diag || !list.length) return out.concat(hint(DIAG_NONE));
    for (let i = 0; i < list.length; i += 2) out.push(card(mimoCarriers(list.slice(i, i + 2), list.length > 2, list.length === 1, shownRows(s))));
    const differences = list.map(rxDifference);
    if (differences.every((x) => x == null)) return out;
    out.push(heading('eNB TX Antenna Differences'));
    const timed = list.some((c) => c.frameTiming);
    const head = el('div', 'mx mx-h mxw');
    for (const t of timed ? ['EARFCN', 'Timing Rx1/Rx2', 'Difference'] : ['EARFCN', 'Difference']) head.append(el('span', null, t));
    const rows = [head];
    list.forEach((c, index) => {
      const line = el('div', 'mx mxw');
      const values = [c.earfcn != null ? String(c.earfcn) : null];
      if (timed) values.push(c.frameTiming ? c.frameTiming.join(' / ') : null);
      values.push(differences[index] != null ? trim(differences[index]) + ' dB' : null);
      for (const x of values) line.append(plain(x, sccInk(c.slot)));
      rows.push(line);
    });
    // No SCell: the second carrier's line stays, all dashes.
    if (list.length === 1) {
      const line = el('div', 'mx mxw');
      for (let k = 0; k < (timed ? 3 : 2); k++) line.append(timed && k === 1 ? plain('– / –', 'muted') : plain(null));
      rows.push(line);
    }
    const box = card(rows);
    box.classList.toggle('small', timed);
    out.push(box);
    return out;
  }

  /** Up to two carriers, a column each, the chains two bars a carrier; the primary alone keeps an «SCC» column of dashes. */
  function mimoCarriers(pair, numbered, noScell, shown) {
    const parts = [matrixTitles([0, 1].map((k) => (pair[k] ? (pair[k].slot === 0 ? 'PCC' : numbered ? 'SCC ' + pair[k].slot : 'SCC') : noScell ? 'SCC' : '')))];
    if (shown.lte('txAntennas', 'rxAntennas')) parts.push(cellsLine('eNB Tx/Dev. Rx', [0, 1].map((k) => (pair[k] ? plain(antennaPair(pair[k]) || '– x –', antennaPair(pair[k]) ? sccInk(pair[k].slot) : 'muted') : noScell ? plain('– x –', 'muted') : EMPTY))));
    const chains = Math.max(...pair.map((c) => Math.max((c.rsrpRx || []).length, (c.sinrRx || []).length, (c.rsrqRx || []).length)));
    if (!chains) return parts.concat(hint('No per-antenna data yet.'));
    for (const [name, kind, pick] of MIMO_LEVELS.filter(([, , , fields]) => fields.every((field) => shown.lte(field)))) {
      for (let group = 0; group < Math.ceil(chains / 2); group++) {
        parts.push(cellsLine(name + ' #' + group * 2 + '/' + (group * 2 + 1), [0, 1].map((k) => {
          const c = pair[k];
          if (!c && !noScell) return EMPTY;
          const box = el('span', 'bars2');
          for (const chain of [group * 2, group * 2 + 1]) {
            if (!c) {
              box.append(plain(null));
              continue;
            }
            const v = pick(c, chain);
            // Whole numbers: four bars a line leave no room for a unit.
            box.append(levelBar(kind, v, v != null ? level(Math.round(v)) : null));
          }
          return box;
        })));
      }
    }
    return parts;
  }

  /** «LTE MIMO Spatial»: how many layers the network sends at once, now and as shares. */
  function spatialPage(s) {
    if (modeOf(s) !== 'LTE') return notHere('LTE MIMO Spatial', s, ['LTE']);
    const out = [heading(prefixOf(s) + ' MIMO Spatial')];
    const first = lteCarriers(s)[0];
    if (!s.diag || !first) return out.concat(hint(DIAG_NONE));
    const cell = primaryOf(s);
    const shown = shownRows(s);
    const rank = first.reportedRank ?? first.rank;
    // Titles over their values; false for what the log has not.
    const wide = (...pairs) => {
      const there = pairs.filter(Boolean);
      if (!there.length) return null;
      const head = el('div', 'mx mx-h mxw');
      const line = el('div', 'mx mxw');
      for (const [title, value] of there) {
        head.append(el('span', null, title));
        line.append(value instanceof Node ? value : plain(value));
      }
      return [head, line];
    };
    out.push(card(
      wide(
        shown.lte('reportedRank', 'rank') && ['Spatial Rank', rank != null ? 'Rank ' + rank : null],
        ['Band', cell && cell.band ? (cell.band + ' | ' + (bandFrequency(cell.band) || '')).replace(/[ |]+$/, '') : null],
      ),
      wide(
        shown.lte('transmissionMode') && ['TM Mode DL', fitPlain(transmissionModeName(first.transmissionMode))],
        shown.lte('pmi') && ['PMI', first.pmi != null ? String(first.pmi) : null],
        shown.lte('layers') && ['Layers', first.layers != null ? trim(first.layers) : null],
      ),
      shown.lte('ranks') && [
        partLine(),
        matrixTitles(['Rank 1', 'Rank 2', 'Rank 3', 'Rank 4']),
        cellsLine('Usage', [0, 1, 2, 3].map((k) => shareBar(share(first.ranks, k)))),
      ],
    ));
    return out;
  }

  // ── Data Metrics ──
  function dataPage(s, d) {
    // Without root: what telephony tells of the link — after the modem's own figures where the reading has them (the app's `l1`):
    // from a source with only some, where it names a carrier.
    const own = s.diag && (!s.diag.known || (s.diag.carriers || []).length || (s.diag.nr || []).length);
    if (d.source === 'SHIZUKU' && own && modeOf(s) !== 'GSM') return diagDataPage(s).concat(shellDataPage(s, false));
    if (d.source === 'SHIZUKU' || d.source === 'ANDROID') return shellDataPage(s);
    return diagDataPage(s);
  }

  /** DataMetricsPage (GprsDataPage on GSM): the modem's own figures of the link. */
  function diagDataPage(s) {
    const mode = modeOf(s);
    if (mode === 'GSM') return gprsDataPage(s);
    const out = [heading(prefixOf(s) + ' Data Metrics')];
    const diag = s.diag;
    if (!diag) return out.concat(hint(DIAG_NONE));
    const nr = diag.nr || [];
    const shown = shownRows(s);
    if (isSa(s) && shown.all) out.push(layerRates(diag));
    else {
      const [goesDown, goesUp] = waysOf(shown);
      if (isSa(s) || !nr.length) {
        const totals = el('div', 'totals');
        if (goesDown) totals.append(total('Thput DL', rateOf(diag, diag.totalMbps)));
        if (goesUp) totals.append(total('Thput UL', rateOf(diag, diag.totalUlMbps)));
        if (goesDown || goesUp) out.push(totals);
      } else if (goesDown || goesUp) {
        const rates = ratesOf(diag);
        const text = (...list) => list.map((v) => rateOf(diag, v));
        out.push(dcRates(goesDown && text(rates.lteDown, rates.nrDown, rates.down), goesUp && text(rates.lteUp, rates.nrUp, rates.up)));
      }
    }
    // On NR alone there is no LTE carrier: the helper still holds the last one it measured.
    const list = isSa(s) ? [] : lteCarriers(s);
    if (list.length || nr.length) {
      const nrWay = (c) => [c.band != null ? 'n' + c.band : null, c.bandwidthMhz != null ? trim(c.bandwidthMhz) + ' M' : null].filter(Boolean).join('/') || null;
      const lteWay = (c) => [c.band != null ? String(c.band) : null, c.bandwidthMhz != null ? trim(c.bandwidthMhz) + ' M' : null].filter(Boolean).join('/') || null;
      // A source that counts no carrier knows a rate only for one with its technology to itself.
      const down = (c) => (shown.all ? rate(c.mbps) : trim(c.downMbps));
      // 0 while a counted carrier sends nothing, as the app.
      const up = (c) => (shown.all ? rate(c.ulMbps ?? 0) : trim(c.upMbps));
      const has = [shown.all || shown.lte('downMbps', 'upMbps') || shown.nr('downMbps', 'upMbps'), shown.lte('bler', 'ulBler') || shown.nr('bler', 'ulBler')];
      const parts = [wayTitles('Downlink Cell', has)];
      for (const c of nr) parts.push(way('N', c.arfcn + '/' + c.pci, nrWay(c), down(c), c.bler, 'nr', has));
      for (const c of list) parts.push(way('E', c.earfcn != null ? c.earfcn + '/' + c.pci : null, lteWay(c), down(c), c.bler, 'lte', has));
      parts.push(partLine(), wayTitles('Uplink Cell', has));
      // Those with an uplink, sent on or not: a cell group's special cell always (goesUp of DiagCarrier and DiagNrCarrier).
      for (const c of nrCarriers(s).filter((c) => c.goesUp)) parts.push(way('N', c.uplinkArfcn != null ? String(c.uplinkArfcn) : c.arfcn + '/' + c.pci, nrWay(c), up(c), c.ulBler, 'up', has));
      for (const c of list.filter((c) => c.goesUp)) parts.push(way('E', uplinkEarfcn(c) != null ? String(uplinkEarfcn(c)) : null, lteWay(c), up(c), c.ulBler, 'up', has));
      out.push(card(parts));
    }
    return out;
  }

  function total(label, text) {
    const box = el('div', 'total');
    box.append(el('span', null, label));
    const v = el('b', null, text ?? DASH);
    v.append(el('small', null, ' Mbps'));
    box.append(v);
    return box;
  }

  /** NSA's throughput, LTE, NR and both together, down and up (false: none in the log), as texts: a small table in the middle of its card. */
  function dcRates(down, up) {
    const box = el('div', 'dcr');
    box.append(chipLine('Mbps', 'muted'), ...['LTE', 'NR', 'Total'].map((t) => el('span', 'dcr-h', t)));
    for (const [name, values] of [['Downlink', down], ['Uplink', up]].filter(([, values]) => values)) {
      box.append(el('span', 'dcr-n', name), ...values.map((v, k) => plain(v, k === 2 ? 'second' : null)));
    }
    return card(box);
  }

  /** [rates], [errors]: whether the log has the last two columns; without one the others share its room. */
  function wayTitles(first, [rates, errors]) {
    const line = wayLine('way way-h', rates, errors);
    line.append(el('span'), ...[first, 'B/W', rates && 'Thput', errors && 'BLER'].filter(Boolean).map((t) => el('span', null, t)));
    return line;
  }

  /** A carrier's row: its mark (N for NR, E for LTE) and its numbers in the carrier's ink, the errors as a bar. */
  function way(mark, channel, width, mbps, bler, ink, [rates, errors]) {
    const line = wayLine('way', rates, errors);
    line.dataset.ink = ink;
    line.append(el('b', 'way-m', mark), plain(channel, ink), plain(width, ink));
    if (rates) line.append(plain(mbps, ink));
    if (errors) line.append(levelBar('BLER', bler, bler != null ? trim(bler) + ' %' : null));
    return line;
  }

  function wayLine(className, rates, errors) {
    const line = el('div', className);
    if (!rates || !errors) line.style.gridTemplateColumns = ['18px 1.4fr .95fr', rates && '1.05fr', errors && '.9fr'].filter(Boolean).join(' ');
    return line;
  }

  /** «Data Metrics» without root: what Android tells of the link — what moves now, its estimate, the modem's time. */
  /** ShellDataPage; under a MediaTek modem's own figures ([titled] false) without its heading, nor a hint where it says nothing. */
  function shellDataPage(s, titled = true) {
    const p = s.pages || {};
    const rates = p.rates || null;
    const stats = p.shell || null;
    const out = titled ? [heading('Data Metrics')] : [];
    const capacity = (kbps) => (kbps >= 1000 ? rate(kbps / 1000) + ' Mbps' : kbps + ' kbps');
    const moving = rates && (rates.downKbps != null || rates.estimateDownKbps != null || rates.estimateUpKbps != null);
    if (moving) {
      const parts = [titleChip('Throughput', 'second'), facts('Downlink', rates.downKbps != null ? capacity(rates.downKbps) : null, 'Uplink', rates.upKbps != null ? capacity(rates.upKbps) : null)];
      if (rates.estimateDownKbps != null || rates.estimateUpKbps != null) parts.push(facts('Est. Downlink', rates.estimateDownKbps != null ? capacity(rates.estimateDownKbps) : null, 'Est. Uplink', rates.estimateUpKbps != null ? capacity(rates.estimateUpKbps) : null));
      out.push(card(parts));
    }
    const span = stats ? stats.spanMs || 0 : 0;
    if (!stats || (stats.downKbps == null && stats.upKbps == null && !span)) return moving || !titled ? out : out.concat(hint('Android told nothing of the link at this moment.'));
    if (stats.downKbps != null || stats.upKbps != null) {
      out.push(card(titleChip('Link capacity', 'second'), facts('Downlink', stats.downKbps != null ? capacity(stats.downKbps) : null, 'Uplink', stats.upKbps != null ? capacity(stats.upKbps) : null)));
    }
    if (span > 0) {
      // At most the whole: a modem's count may run a little past the clock's span.
      const percent = (ms) => (ms == null ? null : trim(Math.min(100, ms * 100 / span)) + ' %');
      const sending = (stats.txMs || []).reduce((a, b) => a + b, 0);
      // Shares of the clock's time where the modem accounts for its busy time alone (Qualcomm): no idle nor sleep to tell.
      const rest = stats.restAccounted !== false;
      out.push(card(titleChip('Modem activity', 'second'), facts('Sending', percent(sending), 'Receiving', percent(stats.rxMs), 'Idle', rest ? percent(stats.idleMs) : null, 'Asleep', rest ? percent(stats.sleepMs) : null)));
    }
    return out;
  }

  // ── 2G and 3G: the app's GSM and WCDMA pages (GsmPages.kt, WcdmaPages.kt) ──
  // What the serving GSM cell broadcasts (its SI 3 by the serving cell's identity, SI 13, SI 2quater), the 3G RRC's
  // facts, and the modem's own GPRS, dedicated-channel and 3G figures.

  /** The GSM band an ARFCN is in (TS 45.005 §2); 512–810 PCS 1900 in the Americas, DCS 1800 elsewhere. */
  function gsmBand(arfcn, mcc) {
    if (arfcn == null) return null;
    if (arfcn >= 1 && arfcn <= 124) return 'GSM 900';
    if (arfcn === 0 || (arfcn >= 975 && arfcn <= 1023)) return 'E-GSM 900';
    if (arfcn >= 955 && arfcn <= 974) return 'R-GSM 900';
    if (arfcn >= 128 && arfcn <= 251) return 'GSM 850';
    if (arfcn >= 259 && arfcn <= 293) return 'GSM 450';
    if (arfcn >= 306 && arfcn <= 340) return 'GSM 480';
    if (arfcn >= 512 && arfcn <= 810) return mcc && String(mcc).startsWith('3') ? 'PCS 1900' : 'DCS 1800';
    if (arfcn >= 811 && arfcn <= 885) return 'DCS 1800';
    return null;
  }

  /** A power control level in dBm (TS 45.005 §4.1.1) by the band of [arfcn]. */
  function gsmPowerDbm(levelCode, arfcn, mcc) {
    const band = gsmBand(arfcn, mcc);
    if (!band) return null;
    if (band.startsWith('DCS')) return levelCode <= 15 ? 30 - 2 * levelCode : { 29: 36, 30: 34, 31: 32 }[levelCode] ?? 0;
    if (band.startsWith('PCS')) return levelCode <= 15 ? 30 - 2 * levelCode : { 30: 33, 31: 32 }[levelCode] ?? 0;
    if (levelCode <= 2) return 39;
    return levelCode <= 19 ? 39 - 2 * (levelCode - 2) : 5;
  }

  /** The serving cell's SI 3 among the ones the modem read (it reads the neighbours' too). */
  function servingSelection(s, info) {
    const cell = primaryOf(s);
    if (!cell || cell.cellId == null || !info || !info.cells) return null;
    return info.cells[String(cell.cellId)] || null;
  }

  const PAGE_MODES = ['Normal', 'Extended', 'Reorganization'];
  const GSM_WAIT = 'Waiting for the serving cell’s System Information.';

  /** Qsearch_I: search the other systems below the level (0–6), always (7), above it (8–14), never (15). */
  function qsearch(code) {
    if (code <= 6) return '< ' + dbm(-98 + 4 * code);
    if (code === 7) return 'Always';
    if (code <= 14) return '> ' + dbm(-78 + 4 * (code - 8));
    return 'Never';
  }

  function fddQoffset(code) {
    return code === 0 ? '−∞' : minus(-32 + 4 * code + ' dB');
  }

  function ccchConfig(code) {
    return { 0: '1 Non-Combined', 1: '1 Combined', 2: '2 Non-Combined', 4: '3 Non-Combined', 6: '4 Non-Combined' }[code] || String(code);
  }

  /** «GSM Cell Config»: how the serving cell is camped on and left, and the GPRS timers. */
  function gsmConfigPage(s) {
    const out = [heading('GSM Cell Config')];
    const cell = primaryOf(s);
    if (!cell) return out;
    const info = (s.pages || {}).gsm || null;
    const sel = servingSelection(s, info);
    const gprs = info ? info.gprs : null;
    out.push(card(
      facts('Band Class', gsmBand(cell.arfcn, cell.mcc)),
      facts('QSearch_I', info && info.qsearchI != null ? qsearch(info.qsearchI) : null, 'QOffset', info && info.fddQoffset != null ? fddQoffset(info.fddQoffset) : null),
      facts('CRH', sel ? sel.hysteresisDb + ' dB' : null, 'RxLev Access Min', sel ? dbm(-110 + sel.rxLevAccessMin) : null),
      facts('Penalty Time', sel && sel.penaltyTime != null ? (sel.penaltyTime === 31 ? DASH : (sel.penaltyTime + 1) * 20 + ' s') : null, 'CRO', sel && sel.reselectOffsetDb != null ? sel.reselectOffsetDb + ' dB' : null),
      facts('CBA', sel ? (sel.barred ? 'Barred' : 'Allowed') : null, 'NECI', sel ? (sel.neci ? '1' : '0') : null),
      facts('T3212', sel ? (sel.t3212 === 0 ? 'Off' : sel.t3212 * 6 + ' min') : null, 'T3168', gprs ? gprs.t3168Ms + ' ms' : null, 'T3192', gprs ? gprs.t3192Ms + ' ms' : null),
    ));
    if (!sel) out.push(hint(GSM_WAIT));
    return out;
  }

  /** «GSM RACH Analysis»: the cause of the last channel request and the serving cell's access settings. */
  function gsmRachPage(s) {
    const out = [heading('GSM RACH Analysis')];
    const cell = primaryOf(s);
    if (!cell) return out;
    const info = (s.pages || {}).gsm || null;
    const sel = servingSelection(s, info);
    const max = sel ? gsmPowerDbm(sel.txPowerMaxCch, cell.arfcn, cell.mcc) : null;
    out.push(card(
      facts('Establish Cause', info ? info.cause : null),
      facts('Page Mode', info && info.pageMode != null ? PAGE_MODES[info.pageMode] || null : null),
      facts('Max TxPower', max != null ? dbm(max) : null, 'Max Retransm', sel ? String(sel.maxRetransmissions) : null),
      facts('Reestablish', sel ? (sel.reestablishment ? 'Allowed' : 'Not Allowed') : null, 'Tx Integer', sel ? String(sel.txInteger) : null),
      facts('CCCH Config', sel ? ccchConfig(sel.ccchConf) : null),
      facts('CCH_BS_AG_BLKS_RES', sel ? String(sel.agBlocksReserved) : null, 'BS_PA_MFRMS', sel ? String(sel.paMultiframes) : null),
    ));
    if (!sel) out.push(hint(GSM_WAIT));
    return out;
  }

  // The PDP context's QoS classes in the words TS 24.008 gives them (§10.5.6.5, §10.5.7.2).
  const TRAFFIC_CLASSES = ['Subscribed traffic class', 'Conversational', 'Streaming', 'Interactive', 'Background'];
  const PRECEDENCE_CLASSES = ['Subscribed precedence', 'High priority', 'Normal priority', 'Low priority'];
  const DELIVERY_ORDERS = ['Subscribed order', 'With delivery order (yes)', 'Without delivery order (no)'];
  const RELIABILITY_CLASSES = [
    'Subscribed reliability class', 'Ack. GTP, LLC and RLC; Protected data', 'Unack. GTP; Acknowledged LLC and RLC; Protected data',
    'Unack. GTP and LLC; Acknowledged RLC; Protected data', 'Unack. GTP, LLC and RLC; Protected data', 'Unack. GTP, LLC and RLC; Unprotected data',
  ];
  const MEAN_OCTETS_AN_HOUR = [100, 200, 500, 1e3, 2e3, 5e3, 1e4, 2e4, 5e4, 1e5, 2e5, 5e5, 1e6, 2e6, 5e6, 1e7, 2e7, 5e7];

  function delayClass(n) {
    if (n === 0) return 'Subscribed delay class';
    if (n >= 1 && n <= 3) return 'Delay class ' + n;
    return n === 4 ? 'Delay class 4 (best effort)' : null;
  }

  function radioPriority(n) {
    if (n === 1) return 'Highest';
    if (n === 2 || n === 3) return 'Radio Priority ' + n;
    return n === 4 ? 'Lowest' : null;
  }

  function peakThroughput(n) {
    if (n === 0) return 'Subscribed peak throughput';
    return n >= 1 && n <= 9 ? 'Up to ' + (1000 * 2 ** (n - 1)).toLocaleString('en') + ' octet/s' : null;
  }

  function meanThroughput(n) {
    if (n === 0) return 'Subscribed mean throughput';
    if (n === 31) return 'Best effort';
    return n >= 1 && n <= 18 ? MEAN_OCTETS_AN_HOUR[n - 1].toLocaleString('en') + ' octet/h' : null;
  }

  /** «GPRS Data PDP Context»: each PDP context as its SM messages set it up, a line each. */
  function gprsPdpPage(sessions) {
    const out = [heading('GPRS Data PDP Context')];
    const contexts = (sessions && sessions.pdp) || [];
    if (!contexts.length) return out.concat(hint(NO_SESSIONS));
    contexts.forEach((context, index) => {
      const qos = context.qos || null;
      out.push(card(
        contexts.length > 1 ? titleChip('PDP Context #' + (index + 1), 'second') : null,
        namedValues([
          ['APN', context.apn],
          // An IPv6 address too long for its line goes on after a colon, not in the middle of a group.
          ['IP Address', context.address ? context.address.replace(/:/g, ':​') : null],
          ['SAPI', context.nsapi != null ? String(context.nsapi) : null],
          ['LLC SAPI', context.llcSapi != null ? String(context.llcSapi) : null],
          ['Delay Class', qos ? delayClass(qos.delayClass) : null],
          ['Reliability Class', qos ? RELIABILITY_CLASSES[qos.reliabilityClass] || null : null],
          ['Precedence Class', qos ? PRECEDENCE_CLASSES[qos.precedenceClass] || null : null],
          ['Peak Throughput', qos ? peakThroughput(qos.peakThroughput) : null],
          ['Mean Throughput', qos ? meanThroughput(qos.meanThroughput) : null],
          ['Radio Priority', context.radioPriority != null ? radioPriority(context.radioPriority) : null],
          ['Traffic Class', qos && qos.trafficClass != null ? TRAFFIC_CLASSES[qos.trafficClass] || null : null],
          ['Delivery Order', qos && qos.deliveryOrder != null ? DELIVERY_ORDERS[qos.deliveryOrder] || null : null],
          ['Transfer Delay', qos && qos.transferDelayMs != null ? (qos.transferDelayMs === 0 ? 'Subscribed' : qos.transferDelayMs + ' ms') : null],
        ]),
      ));
    });
    return out;
  }

  // GPRS / EDGE: the coding schemes by 0x5234's numbers, what an RLC data block of each carries (TS 44.060).
  const RLC_OCTETS = { 1: 20, 2: 30, 3: 36, 4: 50, 7: 22, 8: 28, 9: 37, 10: 44, 11: 56, 12: 74, 13: 56, 14: 68, 15: 74 };

  function codingName(code) {
    if (code >= 1 && code <= 4) return 'CS-' + code;
    if (code === 5) return 'Access Coding';
    if (code === 6) return 'Ext Access Coding';
    return code >= 7 && code <= 15 ? 'MCS-' + (code - 6) : null;
  }

  function gprsKbps(v) {
    return v == null ? null : (v < 10 ? v.toFixed(2) : v.toFixed(1)) + ' kbps';
  }

  function timeslots(gprs, down) {
    const tbf = gprs ? (down ? gprs.dlTbf : gprs.ulTbf) : null;
    const count = gprs ? (down ? gprs.dlTimeslots : gprs.ulTimeslots) : null;
    const list = tbf && tbf.timeslotList && tbf.timeslotList.length ? tbf.timeslotList : null;
    if (!list) return count != null ? String(count) : null;
    const names = list.length > 2 && list[list.length - 1] - list[0] === list.length - 1 ? list[0] + '–' + list[list.length - 1] : list.join(',');
    return list.length + ' · ' + names;
  }

  /** «GPRS Data Metrics»: the transfer each way as the modem counts it and as the RLC/MAC acknowledgements say it. */
  function gprsDataPage(s) {
    const out = [heading('GPRS Data Metrics')];
    const gprs = s.diag ? s.diag.gprs : null;
    const info = (s.pages || {}).gsm || null;
    const link = info ? info.link : null;
    if (!gprs && !link) return out.concat(hint(s.diag ? 'No data transfer: the metrics come during one.' : DIAG_NONE));
    const ulCoding = gprs && gprs.ulCodingScheme != null ? gprs.ulCodingScheme : link ? link.ulCommand : null;
    const rlcUp = gprs && gprs.ulRlcKbps != null ? gprs.ulRlcKbps : gprs && gprs.ulBlocks != null && RLC_OCTETS[ulCoding] ? gprs.ulBlocks * RLC_OCTETS[ulCoding] * 8 / 1000 : null;
    const pct = (v) => (v == null ? null : v.toFixed(1) + ' %');
    const tfi = (down) => {
      const tbf = gprs ? (down ? gprs.dlTbf : gprs.ulTbf) : null;
      // The modem's own; where it names none, the signalling's — while the modem says the TBF is up.
      const heard = link && (!gprs || tbf) ? (down ? link.dlTfi : link.ulTfi) : null;
      const v = tbf && tbf.tfi != null ? tbf.tfi : heard;
      return v != null ? String(v) : null;
    };
    const tbfOf = (down) => (gprs ? (down ? gprs.dlTbf : gprs.ulTbf) : null);
    out.push(card(
      matrixTitles(['Downlink', 'Uplink']),
      cellsLine('RLC Thpt', [gprsKbps(gprs ? gprs.dlRlcKbps : null), gprsKbps(rlcUp)]),
      cellsLine('RLC Errors', [null, pct(gprs ? gprs.rlcRetx : null)]),
      cellsLine('LLC Thpt', [gprsKbps(gprs ? gprs.dlKbps : null), gprsKbps(gprs ? gprs.ulKbps : null)]),
      cellsLine('LLC Errors', [pct(gprs ? gprs.llcBler : null), pct(gprs ? gprs.llcRetx : null)]),
      cellsLine('CS Used', [gprs && gprs.dlCodingScheme != null ? codingName(gprs.dlCodingScheme) : null, ulCoding != null ? codingName(ulCoding) : null]),
      cellsLine('TS Used', [timeslots(gprs, true), timeslots(gprs, false)]),
      cellsLine('EDGE Wnd', [true, false].map((down) => (tbfOf(down) && tbfOf(down).egprs && tbfOf(down).window != null ? String(tbfOf(down).window) : null))),
      cellsLine('TFI', [tfi(true), tfi(false)]),
    ));
    const bep = (v) => (v != null ? String(v) : null);
    out.push(card(
      matrixTitles(['Mean', 'CV']),
      cellsLine('8PSK_BEP', [bep(link && link.pskMeanBep), bep(link && link.pskCvBep)]),
      cellsLine('GMSK_BEP', [bep(link && link.gmskMeanBep), bep(link && link.gmskCvBep)]),
    ));
    return out;
  }

  const CHANNEL_TYPES = ['Full Rate Traffic', 'Half Rate Traffic', 'SDCCH/4', 'SDCCH/8'];
  const SPEECH_QUALITY = ['Speech Good', 'Speech Degraded', 'Onset', 'Speech Bad', 'SID First', 'SID Update', 'SID Bad', 'No Data'];
  const AMR_NB_KBPS = ['4.75', '5.15', '5.90', '6.70', '7.40', '7.95', '10.20', '12.20'];
  const AMR_WB_KBPS = ['6.60', '8.85', '12.65', '14.25', '15.85', '18.25', '19.85', '23.05', '23.85'];

  function channelMode(mode) {
    return { 0: 'Signalling Only', 1: 'Speech Version1', 0x21: 'Speech Version2', 0x41: 'Speech Version3', 0x81: 'Speech Version4', 0x82: 'Speech Version5', 0x83: 'Speech Version6' }[mode] || 'Data';
  }

  function gsmCodec(mode, type) {
    const half = type === 1;
    return { 1: half ? 'HR' : 'FR', 0x21: 'EFR', 0x41: half ? 'HR AMR' : 'FR AMR', 0x81: half ? 'OHR AMR' : 'OFR AMR-WB', 0x82: 'FR AMR-WB', 0x83: 'OHR AMR-WB' }[mode] || null;
  }

  /** «AMR-WB/12.65 kbps»: down the frames' codec mode; up the mode the uplink frames indicate in the active codec set. */
  function speechRate(speech, down) {
    const amr = (name, rates, wide) => {
      let mode = null;
      if (down) mode = speech.dlMode != null ? (wide ? speech.dlMode - 8 : speech.dlMode) : null;
      else if (speech.ulIndex != null && speech.acsUl != null) {
        const set = [];
        for (let k = 0; k <= 8; k++) if ((speech.acsUl >> k) & 1) set.push(k);
        mode = set[speech.ulIndex] ?? null;
      }
      const r = mode != null ? rates[mode] : null;
      return r ? name + '/' + r + ' kbps' : name;
    };
    if (speech.channel === 27) return amr('AMR-WB', AMR_WB_KBPS, true);
    if (speech.channel === 11 || speech.channel === 12) return amr('AMR', AMR_NB_KBPS, false);
    return speech.channel === 10 ? 'HR/5.6 kbps' : null;
  }

  function kbpsNamed(codec) {
    return codec.replace(/ (\d+(?:\.\d+)?)$/, '/$1 kbps');
  }

  /** «GSM Dedicated Mode»: the channel the phone holds in a call (or on an SDCCH) as the modem has it. */
  function gsmDedicatedPage(s) {
    const out = [heading('GSM Dedicated Mode')];
    const cell = primaryOf(s);
    if (!cell) return out;
    const gsm = s.diag ? s.diag.gsm : null;
    const ch = gsm ? gsm.dedicated : null;
    const known = !!(ch && ch.type != null);
    const sel = servingSelection(s, (s.pages || {}).gsm || null);
    const maximum = sel ? sel.radioLinkTimeout : null;
    const power = ch && ch.txLevel != null ? gsmPowerDbm(ch.txLevel, ch.arfcn ?? cell.arfcn, cell.mcc) : null;
    const hopping = ch && ch.hopping === true;
    const speech = gsm ? gsm.speech : null;
    const named = ch && ch.mode != null ? gsmCodec(ch.mode, ch.type) : null;
    const spoken = s.diag ? s.diag.speech : null;
    const codec = (down) => (speech ? speechRate(speech, down) : null) || (spoken && (down ? spoken.down : spoken.up) ? kbpsNamed(down ? spoken.down : spoken.up) : null) || named;
    out.push(card(
      facts('Channel Mode', ch && ch.mode != null ? channelMode(ch.mode) : null, 'TCH ARFCN', ch && ch.arfcn != null && (ch.type === 0 || ch.type === 1) ? String(ch.arfcn) : null),
      facts('RLT', ch && ch.radioLinkCounter != null ? (maximum != null ? ch.radioLinkCounter + ' / ' + maximum : String(ch.radioLinkCounter)) : null, 'RxQual', ch && ch.rxQualSub != null ? String(ch.rxQualSub) : null),
      facts('Timeslots', ch && ch.timeslot != null ? String(ch.timeslot) : null, 'Timing Advance', ch && ch.timingAdvance != null ? String(ch.timingAdvance) : null, 'MS TxPower', power != null ? dbm(power) : null),
      facts('Channel Type', ch && ch.type != null ? CHANNEL_TYPES[ch.type] || null : null, 'Sub Channel', ch && ch.subchannel != null ? String(ch.subchannel) : null, 'Ciphering', known ? (ch.cipher != null ? 'A5/' + (ch.cipher + 1) : 'Off') : null),
      facts('Hopping', ch && ch.hopping != null ? (ch.hopping ? 'Yes' : 'No') : null, 'HSN', hopping && ch.hsn != null ? String(ch.hsn) : null, 'MAIO', hopping && ch.maio != null ? String(ch.maio) : null),
      facts('RxLev Full/Sub', ch && ch.rxLevFull != null ? minus(-110 + ch.rxLevFull + ' / ' + (ch.rxLevSub != null ? -110 + ch.rxLevSub : DASH)).replace(/-/g, '−') : null, 'RxQual Full/Sub', ch && ch.rxQualFull != null ? ch.rxQualFull + ' / ' + (ch.rxQualSub ?? DASH) : null),
      facts('Speech Codec DL', codec(true), 'Speech Codec UL', codec(false)),
      facts('Speech Quality DL', speech && speech.quality != null ? SPEECH_QUALITY[speech.quality] || null : null, 'Speech Quality UL', null),
    ));
    if (!ch) out.push(hint('No dedicated channel: there is one during a call.'));
    return out;
  }

  // ── WCDMA ──
  /** «originatingConversationalCall» as words: «Originating Conversational Call». */
  function words(v) {
    const spaced = v.replace(/([a-z0-9])([A-Z])/g, '$1 $2').replace(/-/g, ' ');
    return spaced.charAt(0).toUpperCase() + spaced.slice(1);
  }

  function dbmDecimal(v) {
    return v == null ? null : minus((Number.isInteger(v) ? String(v) : v.toFixed(1)) + ' dBm');
  }

  /** «WCDMA RACH Analysis»: the last connection request's cause and what the cell lets the phone send on the RACH. */
  function wcdmaRachPage(s) {
    const out = [heading('WCDMA RACH Analysis')];
    if (!primaryOf(s)) return out;
    const info = (s.pages || {}).umts || null;
    const w = s.diag ? s.diag.wcdma : null;
    const max = info && info.maxTxPower != null ? info.maxTxPower : w ? w.rachMaxTxPower : null;
    out.push(card(
      facts('Establish Cause', info && info.cause ? words(info.cause) : null),
      facts('Preamble Count', null, 'Max Preamble', w && w.rachMaxPreambles != null ? String(w.rachMaxPreambles) : null),
      facts('Preamble Offset', w && w.rachPowerOffset != null ? trim(w.rachPowerOffset) + ' dB' : null, 'TxPower', w ? dbmDecimal(w.rachTxPower) : null),
      facts('Message Length', null, 'Max TxPower', dbmDecimal(max)),
      facts('AICH Status', null),
    ));
    if (!info || info.cause == null) out.push(hint('No RRC connection request yet: one comes with a call or data.'));
    return out;
  }

  /** «WCDMA Dedicated Mode»: the RRC state, the phone's transmit power and how the network controls it; the call's codec. */
  function wcdmaDedicatedPage(s) {
    const out = [heading('WCDMA Dedicated Mode')];
    if (!primaryOf(s)) return out;
    const info = (s.pages || {}).umts || null;
    const w = s.diag ? s.diag.wcdma : null;
    const spoken = s.diag ? s.diag.speech : null;
    out.push(card(
      facts('RRC State', info ? info.rrcState : null),
      facts('SIR', w && w.sir != null ? trim(w.sir) + ' dB' : null, 'UE TxPower', w ? dbmDecimal(w.txPower) : null),
      facts('Power Ctrl Alg.', info && info.powerControlAlgorithm != null ? 'PCA ' + info.powerControlAlgorithm : null, 'TxPower Command UL', null),
      facts('TPC Step Size', info && info.tpcStepDb != null ? info.tpcStepDb + ' dB' : null, 'TxPower Command DL', w && w.tpcDown != null ? trim(w.tpcDown) + ' %' : null),
      facts('Speech Codec DL', spoken && spoken.down ? kbpsNamed(spoken.down) : null, 'Speech Codec UL', spoken && spoken.up ? kbpsNamed(spoken.up) : null),
      facts('Speech Quality DL', null, 'Speech Quality UL', null),
    ));
    if (!info || info.rrcState !== 'CELL_DCH') out.push(hint('No dedicated channel (CELL_DCH): there is one during a call or a download.'));
    return out;
  }

  /** «WCDMA UTRA Sessions»: each PDP context as its SM messages set it up, a card each. */
  function wcdmaSessionsPage(sessions) {
    const out = [heading('WCDMA UTRA Sessions')];
    const contexts = (sessions && sessions.pdp) || [];
    if (!contexts.length) return out.concat(hint(NO_SESSIONS));
    const pair = (down, up) => (down == null && up == null ? null : (down ?? DASH) + ' / ' + (up ?? DASH) + ' kbps');
    contexts.forEach((context, index) => {
      const qos = context.qos || {};
      out.push(card(
        titleChip('Session #' + (index + 1), 'second'),
        facts('Context', 'Primary', 'NSAPI', context.nsapi != null ? String(context.nsapi) : null),
        facts('APN', context.apn, 'State', context.active ? 'Active' : 'Activating'),
        facts('MBR DL/UL', pair(qos.maxDownKbps, qos.maxUpKbps), 'GBR DL/UL', pair(qos.guaranteedDownKbps, qos.guaranteedUpKbps)),
        facts('PDN IP', context.address ? context.address.replace(/:/g, ':​') : null),
      ));
    });
    return out;
  }

  // ── Summary: the whole log at a glance, the SIM picked at the top (time by technology, levels, traffic, cells, events) ──
  // Worked out on the page from the charts' numbers, the events and the signalling: every reading counts for the time to
  // the next one (no more than a gap: a gap is no service, or the app not reading).
  const MODE_NAMES = { SA: '5G SA', NSA: '5G NSA', LTE: 'LTE', WCDMA: '3G', GSM: '2G' };
  let summaryFor = 0;

  function readingModes(c) {
    return c.t.map((_, i) => {
      const rat = c.rat ? c.rat[i] : null;
      if (rat === 'N') return 'SA';
      if (rat === 'L') return (c.nrrsrp && c.nrrsrp[i] != null) || (c.nrdown && c.nrdown[i] != null) ? 'NSA' : 'LTE';
      if (rat === 'W') return 'WCDMA';
      if (rat === 'G') return 'GSM';
      return null;
    });
  }

  /** How long each reading of [c] stands: to the next one, no more than a gap. */
  function readingSpans(c) {
    return c.t.map((t, i) => (i + 1 < c.t.length ? Math.min(c.t[i + 1] - t, GAP_MS) : 1000));
  }

  function minutes(ms) {
    if (ms < 60e3) return Math.round(ms / 1000) + ' s';
    if (ms < 3600e3) return (ms / 60e3).toFixed(ms < 600e3 ? 1 : 0) + ' min';
    return Math.floor(ms / 3600e3) + ' h ' + Math.round((ms % 3600e3) / 60e3) + ' min';
  }

  /** Metres along the places (haversine). */
  function trackMetres(places) {
    let metres = 0;
    for (let i = 1; i < places.length; i++) {
      const [, la1, lo1] = places[i - 1];
      const [, la2, lo2] = places[i];
      const r = Math.PI / 180;
      const a = Math.sin((la2 - la1) * r / 2) ** 2 + Math.cos(la1 * r) * Math.cos(la2 * r) * Math.sin((lo2 - lo1) * r / 2) ** 2;
      metres += 2 * 6371000 * Math.asin(Math.min(1, Math.sqrt(a)));
    }
    return metres;
  }

  /** A share of the whole in the legend's steps: one bar of coloured parts, the parts' shares under it. */
  function stepsBar(title, shares, labels, colors) {
    const box = el('div', 'steps');
    box.append(el('span', 'steps-t', title));
    const strip = el('div', 'steps-bar');
    shares.forEach((share2, k) => {
      if (share2 <= 0) return;
      const part = el('i');
      part.style.width = (share2 * 100).toFixed(2) + '%';
      part.style.background = colors[k] || NO_DATA;
      part.title = labels[k] + ': ' + Math.round(share2 * 100) + ' %';
      strip.append(part);
    });
    box.append(strip);
    const legend = el('div', 'steps-l');
    shares.forEach((share2, k) => {
      const item = el('span');
      item.style.setProperty('--c', colors[k] || NO_DATA);
      item.append(el('i'), labels[k] + ' ', el('b', null, (share2 * 100).toFixed(share2 > 0 && share2 < 0.01 ? 1 : 0) + ' %'));
      legend.append(item);
    });
    box.append(legend);
    return box;
  }

  /** The shares of the time each level step held, by the map's limits for the technology of each reading. */
  /**
   * The shares of the time in each range of the legend — each reading by its technology's (an NR leg's by NR's), the
   * ranges and their words those of [rat]'s (LTE's, or NR's alone) — with the colours and the words to show them.
   */
  function levelShares(c, spans, key, kind, rat) {
    const col = c[key];
    if (!col) return null;
    const base = legendOf(legendKey(kind.toUpperCase(), rat || 'LTE'), dataSim);
    const shares = base.c.map(() => 0);
    let all = 0;
    for (let i = 0; i < col.length; i++) {
      const v = col[i];
      if (v == null) continue;
      const letter = key.startsWith('nr') ? 'N' : (c.rat && c.rat[i]) || 'L';
      const own = legendKey(metricLevel(kind, letter), RAT_NAMES[letter] || 'LTE');
      shares[Math.min(shares.length - 1, rangeOf(legendOf(own, dataSim), v, betterUp(own)))] += spans[i];
      all += spans[i];
    }
    if (!all) return null;
    const words = rangeWords(legendKey(kind.toUpperCase(), rat || 'LTE'), dataSim);
    return { shares: shares.map((x) => x / all), colors: base.c, words: words.map(([, text]) => text) };
  }

  // ── Statistics: each level and rate over the log ──
  // A reading weighs the time it stands (readingSpans), as the shares above do: percentiles are the first value at or
  // past that share of the time, means are weighted; the least and the greatest are any reading's. Levels are averaged
  // in dB. Rates count only while data moved (BUSY_MBPS), as «Mean while moving».
  const BUSY_MBPS = 0.05;
  const STAT_NAMES = ['Min', 'P10', 'Median', 'Mean', 'P90', 'Max'];
  // [part, the technology letter of the readings it takes (null: any), its lines [column, name, unit]]. Unit 'Mbps'
  // marks a rate, 'whole' a count written as a whole number (the pages' RBs).
  const STAT_PARTS = [
    ['LTE', 'L', [['rsrp', 'RSRP', 'dBm'], ['rsrq', 'RSRQ', 'dB'], ['sinr', 'SINR', 'dB'], ['rssi', 'RSSI', 'dBm'], ['pusch', 'PUSCH TX', 'dBm'], ['rbs', 'RBs, PCell', 'whole']]],
    ['5G SA', 'N', [['rsrp', 'SS-RSRP', 'dBm'], ['rsrq', 'SS-RSRQ', 'dB'], ['sinr', 'SS-SINR', 'dB'], ['rssi', 'RSSI', 'dBm'], ['pusch', 'PUSCH TX', 'dBm'], ['rbs', 'RBs, PCell', 'whole']]],
    ['5G NSA leg', null, [['nrrsrp', 'SS-RSRP', 'dBm'], ['nrrsrq', 'SS-RSRQ', 'dB'], ['nrsinr', 'SS-SINR', 'dB'], ['nrrssi', 'RSSI', 'dBm'], ['nrpusch', 'PUSCH TX', 'dBm'], ['nrdown', 'Downlink', 'Mbps'], ['nrup', 'Uplink', 'Mbps']]],
    ['3G', 'W', [['rsrp', 'RSCP', 'dBm'], ['rsrq', 'Ec/No', 'dB'], ['rssi', 'RSSI', 'dBm'], ['pusch', 'TX power', 'dBm']]],
    ['2G', 'G', [['rssi', 'RxLev', 'dBm'], ['sinr', 'C/I', 'dB'], ['rxqual', 'RxQual', ''], ['pusch', 'TX power', 'dBm']]],
    ['Throughput', null, [['down', 'Downlink', 'Mbps'], ['up', 'Uplink', 'Mbps']]],
  ];
  const STAT_NOTE = 'Each reading counts for the time it stands, up to 10 s. Levels are averaged in dB; rates count only while data moved.';

  /** The least, the greatest, the weighted mean and the 10th, 50th and 90th percentiles of [values] by [weights]. */
  function weightedStats(values, weights) {
    const n = values.length;
    if (!n) return null;
    const order = values.map((_, i) => i).sort((a, b) => values[a] - values[b]);
    let total = 0;
    let sum = 0;
    for (let i = 0; i < n; i++) {
      total += weights[i];
      sum += values[i] * weights[i];
    }
    const shares = [0.1, 0.5, 0.9];
    const got = [];
    let passed = 0;
    for (const i of order) {
      passed += weights[i];
      while (got.length < shares.length && passed >= shares[got.length] * total) got.push(values[i]);
    }
    while (got.length < shares.length) got.push(values[order[n - 1]]);
    return { n, ms: total, min: values[order[0]], p10: got[0], median: got[1], mean: sum / total, p90: got[2], max: values[order[n - 1]] };
  }

  /** Column [key]'s figures over the readings [admits] takes (a rate's only while data moved); null where none has it. */
  function statOf(c, spans, key, unit, admits) {
    const col = c[key];
    if (!col) return null;
    const values = [];
    const weights = [];
    for (let i = 0; i < col.length; i++) {
      const v = col[i];
      if (v == null || !admits(i) || (unit === 'Mbps' && !(v > BUSY_MBPS))) continue;
      values.push(v);
      weights.push(Math.max(1, spans[i]));
    }
    return weightedStats(values, weights);
  }

  /** A part's lines with figures: [part, [[name, unit, figures]…]], parts without any left out. */
  function statLines(c, spans, scope) {
    const out = [];
    for (const [part, rat, lines] of STAT_PARTS) {
      const rows = [];
      for (const [key, name, unit] of lines) {
        const got = statOf(c, spans, key, unit, (i) => scope.admits(i) && (!rat || (c.rat != null && c.rat[i] === rat)));
        if (got) rows.push([powerName(c, name), unit, got]);
      }
      if (rows.length) out.push([part, rows]);
    }
    return out;
  }

  /** A band as the pages write it, by the reading's technology: «B3», «n78», «3G B1», «2G 900». */
  function bandWord(rat, band) {
    if (rat === 'N') return 'n' + band;
    if (rat === 'W') return '3G B' + band;
    if (rat === 'G') return '2G ' + band;
    return 'B' + band;
  }

  /**
   * The readings the statistics can be told for: all of them, then those of each serving band, then those of each NR
   * leg's band (NSA), each the longest first. [admits] takes a reading's index; [ms] and [n] are the readings' time and
   * count.
   */
  function statScopes(c, spans) {
    const all = { key: 'all', name: 'All', admits: () => true, ms: 0, n: c.t.length };
    for (const ms of spans) all.ms += ms;
    const found = new Map();
    const add = (key, name, leg, admits, i) => {
      let scope = found.get(key);
      if (!scope) found.set(key, scope = { key, name, leg, admits, ms: 0, n: 0 });
      scope.ms += spans[i];
      scope.n++;
    };
    for (let i = 0; i < c.t.length; i++) {
      const rat = c.rat ? c.rat[i] : null;
      const band = c.band ? c.band[i] : null;
      if (rat != null && band != null) add(rat + band, bandWord(rat, band), false, (k) => c.rat[k] === rat && c.band[k] === band, i);
      const leg = c.nrband ? c.nrband[i] : null;
      if (leg != null) add('leg' + leg, 'n' + leg + ' NSA', true, (k) => c.nrband[k] === leg, i);
    }
    const parts = [...found.values()].sort((a, b) => (a.leg - b.leg) || (b.ms - a.ms));
    return [all, ...parts];
  }

  /** A share as Summary writes it: whole percent, one decimal under one percent. */
  function percent2(share2) {
    return (share2 > 0 && share2 < 0.01 ? (share2 * 100).toFixed(1) : String(Math.round(share2 * 100))) + ' %';
  }

  /** How long the SIM was on each band: the serving cell's, then the NR leg's (NSA) under its own heading. */
  function bandTimeCard(scopes, total) {
    const bands = scopes.filter((x) => x.key !== 'all');
    if (!bands.length || !total) return null;
    const line = (x) => cellsLine(x.name, [amountBar(x.ms / total * 100, 100, percent2(x.ms / total)), minutes(x.ms)]);
    const legs = bands.filter((x) => x.leg);
    return card(
      titleChip('Time by band', 'second'),
      bands.filter((x) => !x.leg).map(line),
      legs.length ? [cardSection('5G NSA leg'), legs.map(line)] : null,
    );
  }

  function statValue(v, unit) {
    if (v == null) return null;
    if (unit === 'Mbps') return rate(v);
    if (unit === 'whole') return whole(v);
    return trim(Math.round(v * 10) / 10);
  }

  /** The figures of [scope]: its time and readings, then a line a value, by parts. */
  function statsBody(c, spans, scope) {
    const note = el('p', 'st-note', minutes(scope.ms) + ' · ' + scope.n.toLocaleString('en') + (scope.n === 1 ? ' reading' : ' readings'));
    const parts = statLines(c, spans, scope);
    if (!parts.length) return [note, hint('None of these readings has a level.')];
    const table = el('div', 'st');
    const head = el('div', 'st-h');
    head.append(el('span'), ...STAT_NAMES.map((x) => el('span', null, x)));
    table.append(head);
    for (const [part, rows] of parts) {
      table.append(el('h4', 'st-s', part));
      for (const [name, unit, got] of rows) {
        const row = el('div', 'st-r');
        const label = el('span', 'st-n', name);
        if (unit && unit !== 'whole') label.append(' ', el('i', null, unit));
        row.title = got.n.toLocaleString('en') + (got.n === 1 ? ' reading, ' : ' readings, ') + minutes(got.ms);
        row.append(label, ...[got.min, got.p10, got.median, got.mean, got.p90, got.max].map((v) => value(statValue(v, unit))));
        table.append(row);
      }
    }
    return [note, table];
  }

  /**
   * [change] made to [part] of [box]: the box's height follows and the part fades in (the app's AnimatedContent with
   * its size).
   */
  function morph(box, part, change) {
    const from = box.offsetHeight;
    for (const running of box.getAnimations()) running.cancel();
    change();
    if (matchMedia('(prefers-reduced-motion: reduce)').matches) return;
    const to = box.offsetHeight;
    if (from !== to) {
      box.style.overflow = 'hidden';
      box.animate([{ height: from + 'px' }, { height: to + 'px' }], { duration: 220, easing: 'cubic-bezier(.2, 0, 0, 1)' })
        .finished.then(() => { box.style.overflow = ''; }, () => {});
    }
    part.animate([{ opacity: 0 }, { opacity: 1 }], { duration: 180, easing: 'ease-out' });
  }

  /** Statistics: the readings to tell them for (where there is a choice), then their figures. */
  function statsCard(c, spans, scopes) {
    let chosen = scopes[0];
    const body = el('div', 'st-body');
    const fill = () => body.replaceChildren(...statsBody(c, spans, chosen));
    const box = card(titleChip('Statistics', 'second'));
    // A choice only where a band's readings are not simply all of them.
    if (scopes.length > 2 || (scopes.length === 2 && scopes[1].n !== scopes[0].n)) {
      const seg = el('div', 'seg st-seg');
      seg.setAttribute('role', 'group');
      seg.setAttribute('aria-label', 'Readings');
      for (const scope of scopes) {
        const b = el('button', null, scope.name);
        b.type = 'button';
        b.setAttribute('aria-pressed', String(scope === chosen));
        b.addEventListener('click', () => {
          if (scope === chosen) return;
          chosen = scope;
          for (const x of seg.children) x.setAttribute('aria-pressed', String(x === b));
          morph(box, body, fill);
        });
        seg.append(b);
      }
      const line = el('div', 'st-scope');
      line.append(seg);
      box.append(line);
    }
    fill();
    box.append(body, hint(STAT_NOTE));
    return box;
  }

  /** A column's traffic: the peak of a reading, the mean while data moved, how much moved (MB). */
  function trafficOf(c, spans, key) {
    const col = c[key];
    if (!col || !col.some((v) => v != null)) return null;
    let peak = 0;
    let moved = 0;
    let busy = 0;
    let busyTime = 0;
    col.forEach((v, i) => {
      if (v == null) return;
      peak = Math.max(peak, v);
      moved += v * spans[i] / 1000 / 8;
      if (v > BUSY_MBPS) {
        busy += v * spans[i];
        busyTime += spans[i];
      }
    });
    return { peak, moved, mean: busyTime ? busy / busyTime : null };
  }

  function buildSummary() {
    const box = $('sum');
    if (summaryFor === dataSim && box.childElementCount) return;
    summaryFor = dataSim;
    const c = columns(dataSim);
    const out = [heading('Summary')];
    const sims = [dataSim];
    $('sum-note').textContent = 'SIM ' + dataSim + ' · the whole log, ' + span(end - start);
    // The log: how long, how far, how much was said.
    const places = (series && series.places) || [];
    const mine = rows.filter((r) => r.sim === dataSim);
    const myEvents = events.filter((e) => e.sim === dataSim || e.sim === 0);
    out.push(card(
      facts('Duration', position(end - start), 'Readings', c ? c.t.length.toLocaleString('en') : null, 'Distance', places.length > 1 ? (trackMetres(places) / 1000).toFixed(1) + ' km' : null),
      facts('Messages', mine.length.toLocaleString('en'), 'Events', myEvents.length.toLocaleString('en'), 'Fixes', places.length ? places.length.toLocaleString('en') : null),
    ));
    if (c && c.t.length) {
      const spans = readingSpans(c);
      const modes = readingModes(c);
      // Time by technology.
      const time = {};
      let total = 0;
      modes.forEach((m, i) => {
        const key = m || 'none';
        time[key] = (time[key] || 0) + spans[i];
        total += spans[i];
      });
      const parts = [titleChip('Time by technology', 'second')];
      for (const key of ['SA', 'NSA', 'LTE', 'WCDMA', 'GSM', 'none']) {
        if (!time[key]) continue;
        const share2 = time[key] / total;
        parts.push(cellsLine(MODE_NAMES[key] || 'No service', [amountBar(share2 * 100, 100, Math.round(share2 * 100) + ' %'), minutes(time[key])]));
      }
      out.push(card(parts));
      const scopes = statScopes(c, spans);
      out.push(bandTimeCard(scopes, total));
      // Levels: how much of the time in each of the map's steps.
      const levels = [];
      const nrOnly = modes.some((m) => m === 'SA') && !modes.some((m) => m === 'LTE' || m === 'NSA');
      const shown = (title, got, unit) => stepsBar(title, got.shares, got.words.map((w) => w + ' ' + unit), got.colors);
      const rsrp = levelShares(c, spans, 'rsrp', 'rsrp', nrOnly ? 'NR' : 'LTE');
      if (rsrp) levels.push(shown(nrOnly ? 'SS-RSRP' : 'RSRP', rsrp, 'dBm'));
      const sinr = levelShares(c, spans, 'sinr', 'sinr', nrOnly ? 'NR' : 'LTE');
      if (sinr) levels.push(shown('SINR', sinr, 'dB'));
      if (c.nrrsrp && c.nrrsrp.some((v) => v != null)) {
        const leg = levelShares(c, spans, 'nrrsrp', 'rsrp', 'NR');
        if (leg) levels.push(shown('NR leg SS-RSRP (NSA)', leg, 'dBm'));
      }
      if (levels.length) out.push(card(titleChip('Levels over the time', 'second'), levels));
      out.push(statsCard(c, spans, scopes));
      // Traffic: the peaks of a reading, the mean while data moved, how much moved.
      const down = trafficOf(c, spans, 'down');
      const up = trafficOf(c, spans, 'up');
      if (down || up) {
        const mb = (v) => (v == null ? null : v >= 1000 ? (v / 1000).toFixed(2) + ' GB' : v.toFixed(v >= 10 ? 0 : 1) + ' MB');
        out.push(card(
          titleChip('Traffic', 'second'),
          matrixTitles(['Downlink', 'Uplink']),
          cellsLine('Peak (a reading)', [down ? rate(down.peak) + ' Mbps' : null, up ? rate(up.peak) + ' Mbps' : null]),
          cellsLine('Mean while moving', [down && down.mean != null ? rate(down.mean) + ' Mbps' : null, up && up.mean != null ? rate(up.mean) + ' Mbps' : null]),
          cellsLine('Data', [down ? mb(down.moved) : null, up ? mb(up.moved) : null]),
        ));
      }
      // Cells: how many served the SIM and how often it changed (handovers and reselections alike).
      if (c.cell) {
        const seen = new Set();
        let changes = 0;
        let longest = 0;
        let run = 0;
        c.cell.forEach((cell, i) => {
          if (cell == null) return;
          seen.add(cell);
          if (i > 0 && c.cell[i - 1] != null && c.cell[i - 1] !== cell) {
            changes++;
            run = 0;
          }
          run += spans[i];
          longest = Math.max(longest, run);
        });
        out.push(card(titleChip('Serving cells', 'second'), facts('Cells', String(seen.size), 'Changes', String(changes), 'Longest on one', longest ? minutes(longest) : null)));
      }
    }
    // Events and signalling, the most frequent first.
    const counted = (list, keyOf) => {
      const counts = new Map();
      for (const x of list) counts.set(keyOf(x), (counts.get(keyOf(x)) || 0) + 1);
      return [...counts.entries()].sort((a, b) => b[1] - a[1]);
    };
    if (myEvents.length) {
      const top = counted(myEvents, (e) => e.title).slice(0, 14);
      out.push(card(titleChip('Events', 'second'), namedValues(top.map(([title, n]) => [title.replace(/_/g, ' '), '× ' + n.toLocaleString('en')]))));
    }
    if (mine.length) {
      const groupOf = (layer) => (GROUPS.find(([, layers]) => layers.includes(layer)) || [layer])[0];
      const byGroup = counted(mine, (r) => groupOf(r.layer));
      const byName = counted(mine, (r) => r.line.split(/\/\/| : /)[0]).slice(0, 10);
      out.push(card(
        titleChip('Signalling', 'second'),
        namedValues(byGroup.map(([g, n]) => [g, n.toLocaleString('en')])),
        partLine(),
        namedValues(byName.map(([line, n]) => [line, '× ' + n.toLocaleString('en')])),
      ));
    }
    out.push(summaryFiles());
    box.replaceChildren(...out.flat(Infinity).filter(Boolean));
  }

  /** Under Summary: its figures as files, as the Download menu has them. */
  function summaryFiles() {
    if (!hasReadings) return null;
    const line = el('div', 'sum-get');
    for (const [label, ext, go] of [['Statistics', '.csv', statsCsv], ['Report', '.pdf', printReport]]) {
      const b = el('button', 'ghost sm', label);
      b.type = 'button';
      b.append(el('span', 'ext', ext));
      b.addEventListener('click', go);
      line.append(b);
    }
    return line;
  }

  // ── The track as files: CSV with the readings at each fix, GPX, KML coloured as the map ──
  /** The SIM's reading nearest [at] (within a gap): its index in the SIM's columns, or −1. */
  function readingAt(c, at) {
    return c ? nearestIndex(c, at) : -1;
  }

  function isoTime(at) {
    return new Date(at).toISOString();
  }

  function saveText(text, filename, type) {
    const url = URL.createObjectURL(new Blob([text], { type }));
    const a = el('a');
    a.href = url;
    a.download = filename;
    document.body.append(a);
    a.click();
    a.remove();
    setTimeout(() => URL.revokeObjectURL(url), 60_000);
  }

  function baseName() {
    return String(name || 'modem log').replace(/\.mlog$/i, '');
  }

  /**
   * The app's columns (its «Stations and cells» export), a row a reading of a SIM: time, place, the serving cell, its
   * levels and rates.
   */
  const CSV_HEAD = ['time_utc', 'time_local', 'sim', 'lat', 'lon', 'speed_kmh', 'rat', 'mcc', 'mnc', 'tac', 'station', 'site_lat', 'site_lon', 'cell_id', 'enb_gnb_cell', 'pci', 'arfcn', 'band', 'rsrp_dbm', 'rsrq_db', 'sinr_db', 'rssi_dbm', 'nr_rsrp_dbm', 'nr_rsrq_db', 'nr_sinr_db', 'dl_mbps', 'ul_mbps', 'tx_dbm'];
  const CSV_LEVELS = ['rsrp', 'rsrq', 'sinr', 'rssi', 'nrrsrp', 'nrrsrq', 'nrsinr', 'down', 'up', 'pusch'];

  /** How many of [places] ([at, lat, lon], in time order) came by [at]. */
  function csvFixesBy(places, at) {
    let low = 0;
    let high = places.length;
    while (low < high) {
      const middle = (low + high) >> 1;
      if (places[middle][0] <= at) low = middle + 1;
      else high = middle;
    }
    return low;
  }

  /** Where the app puts a reading at [at]: the last fix up to 60 s before it, else the next within 5 s; else nowhere. */
  function csvPlace(places, at) {
    const by = csvFixesBy(places, at);
    if (by > 0 && at - places[by - 1][0] <= 60_000) return places[by - 1];
    const next = places[by];
    return next && next[0] - at <= 5_000 ? next : null;
  }

  function csvMetres(a, b) {
    const rad = Math.PI / 180;
    const dLat = (b[1] - a[1]) * rad;
    const dLon = (b[2] - a[2]) * rad;
    const h = Math.sin(dLat / 2) ** 2 + Math.cos(a[1] * rad) * Math.cos(b[1] * rad) * Math.sin(dLon / 2) ** 2;
    return 2 * 6371008.8 * Math.asin(Math.sqrt(h));
  }

  /**
   * The phone's speed at [at], km/h, as the app counts it: the straight line over the last 5 s of fixes; 0 when it
   * stood (no new fix for 5–25 s), null without a fix in the last 25 s, or for a jump.
   */
  function csvSpeed(places, at) {
    const k = csvFixesBy(places, at) - 1;
    if (k < 0 || at - places[k][0] > 25_000) return null;
    const last = places[k];
    if (at - last[0] > 5_000) return 0;
    let first = k;
    while (first > 0 && last[0] - places[first - 1][0] <= 5_000) first--;
    const seconds = (last[0] - places[first][0]) / 1000;
    if (first === k || seconds <= 0) return null;
    const mps = csvMetres(places[first], last) / seconds;
    return mps <= 85 ? mps * 3.6 : null;
  }

  /** The station as the app names one without a cell file: «eNB 201134», «gNB 1234567», a 2G or 3G cell by its ID. */
  function csvStation(rat, id, sim) {
    if (rat === 'LTE') return 'eNB ' + inBase(Math.floor(id / 2 ** LTE_CELL_BITS), CELL_FORMATS[ids.lte].hex);
    if (rat === 'NR') return 'gNB ' + inBase(Math.floor(id / 2 ** (NCI_BITS - gnbBits(sim))), CELL_FORMATS[ids.nr].hex);
    return rat + ' ' + cellText(rat, id, sim);
  }

  /** The cell's ID split into its station and itself in the customization's base (NR at its gNB ID length); GSM has none. */
  function csvSplit(rat, id, sim) {
    if (rat === 'LTE' || rat === 'NR') return cellSplit(rat, id, sim);
    return rat === 'UMTS' ? writeId(id, WCDMA_CELL_BITS, { split: true, hex: CELL_FORMATS[ids.wcdma].hex }) : '';
  }

  /** A row a reading, both SIMs' in one order of time (the app writes the SIM on its map). */
  function trackCsv() {
    const places = series.places || [];
    const text = (v) => {
      const t = v == null ? '' : String(v);
      return /[",\n\r]/.test(t) ? '"' + t.replace(/"/g, '""') + '"' : t;
    };
    // The log's own time, as the page shows it: «2026-11-20 07:40:46.715».
    const options = { year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', second: '2-digit', hourCycle: 'h23' };
    let local;
    try { local = new Intl.DateTimeFormat('sv-SE', Object.assign({ timeZone: log.zone }, options)); } catch (e) { local = new Intl.DateTimeFormat('sv-SE', options); }
    const rows = [];
    for (const s of Object.keys((series && series.sims) || {}).map(Number).sort()) {
      const c = columns(s);
      const cells = (series.cells && series.cells[String(s)]) || {};
      (c.t || []).forEach((at, i) => {
        const id = c.cell && c.cell[i] != null ? c.cell[i] : null;
        const cell = id != null ? cells[String(id)] : null;
        const rat = { L: 'LTE', N: 'NR', W: 'UMTS', G: 'GSM' }[c.rat && c.rat[i]] || (cell && cell[0]) || '';
        const whole = cell && cell[4] != null ? Number(cell[4]) : id != null ? Number(id) : null;
        const place = csvPlace(places, at);
        const speed = place ? csvSpeed(places, at) : null;
        const row = [
          isoTime(at), local.format(at) + '.' + String(at % 1000).padStart(3, '0'), s,
          place ? place[1] : null, place ? place[2] : null, speed == null ? null : Math.round(speed * 10) / 10,
          rat, cell && cell[1], cell && cell[2], cell && cell[3],
          whole != null && rat ? csvStation(rat, whole, s) : null, null, null,
          whole, whole != null && rat ? csvSplit(rat, whole, s) : null,
          cell && cell[5], cell && cell[6], cell && cell[7],
        ];
        for (const key of CSV_LEVELS) row.push(c[key] ? c[key][i] : null);
        rows.push([at, row.map(text).join(',')]);
      });
    }
    rows.sort((a, b) => a[0] - b[0]);
    // The byte order mark: spreadsheets read a UTF-8 file without it in the system's code page.
    saveText('\uFEFF' + [CSV_HEAD.join(','), ...rows.map((r) => r[1])].join('\n') + '\n', baseName() + '-track.csv', 'text/csv');
  }

  function xmlText(v) {
    return String(v).replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;');
  }

  function trackGpx() {
    const title = xmlText((log.device || 'Modem log') + ' · ' + baseName());
    const points = series.places.map(([at, lat, lon]) => '      <trkpt lat="' + lat + '" lon="' + lon + '"><time>' + isoTime(at) + '</time></trkpt>').join('\n');
    const gpx = '<?xml version="1.0" encoding="UTF-8"?>\n<gpx version="1.1" creator="Efira Viewer ' + VIEWER + '" xmlns="http://www.topografix.com/GPX/1/1">\n'
      + '  <metadata><name>' + title + '</name></metadata>\n  <trk><name>' + title + '</name><trkseg>\n' + points + '\n  </trkseg></trk>\n</gpx>\n';
    saveText(gpx, baseName() + '-track.gpx', 'application/gpx+xml');
  }

  /** The track in the map's colours (its metric and SIM picked now): a line a run of one colour (a KML line has one). */
  function trackKml() {
    const c = columns(dataSim);
    const kmlColor = (hex) => 'ff' + hex.slice(5, 7) + hex.slice(3, 5) + hex.slice(1, 3);
    // The colours as the map gives them (the legend's steps, or a colour a cell), a style each.
    const colors = [];
    const runs = [];
    let run = null;
    for (const [at, lat, lon] of series.places) {
      const i = readingAt(c, at);
      const color = (i >= 0 && placeColor(c, at)) || NO_DATA;
      if (!colors.includes(color)) colors.push(color);
      const k = colors.indexOf(color);
      const point = lon + ',' + lat;
      if (!run || run.k !== k) {
        if (run) run.points.push(point);
        run = { k, points: run ? [run.points[run.points.length - 1], point] : [point] };
        runs.push(run);
      } else run.points.push(point);
    }
    const styles = colors.map((hex, k) => '  <Style id="s' + k + '"><LineStyle><color>' + kmlColor(hex) + '</color><width>4</width></LineStyle></Style>').join('\n');
    const marks = runs.filter((r) => r.points.length > 1).map((r) => '  <Placemark><styleUrl>#s' + r.k + '</styleUrl><LineString><tessellate>1</tessellate><coordinates>' + r.points.join(' ') + '</coordinates></LineString></Placemark>').join('\n');
    const title = xmlText((log.device || 'Modem log') + ' · SIM ' + dataSim + ' · ' + metric.toUpperCase());
    const kml = '<?xml version="1.0" encoding="UTF-8"?>\n<kml xmlns="http://www.opengis.net/kml/2.2"><Document>\n  <name>' + title + '</name>\n' + styles + '\n' + marks + '\n</Document></kml>\n';
    saveText(kml, baseName() + '-track-' + metric + '.kml', 'application/vnd.google-earth.kml+xml');
  }

  // ── Summary's figures as files: the statistics as CSV, the whole as a report to print or keep as PDF ──
  const STATS_HEAD = ['sim', 'readings_of', 'part', 'value', 'unit', 'readings', 'seconds', 'min', 'p10', 'median', 'mean', 'p90', 'max'];

  /** The SIMs with readings, in order. */
  function readingSims() {
    return Object.keys((series && series.sims) || {}).map(Number).sort().filter((x) => columns(x) && columns(x).t.length);
  }

  function csvCell(v) {
    const t = v == null ? '' : String(v);
    return /[",\n\r]/.test(t) ? '"' + t.replace(/"/g, '""') + '"' : t;
  }

  /** Every SIM's statistics, for all its readings and for each band's, a line a value. */
  function statsCsv() {
    const lines = [STATS_HEAD.join(',')];
    const round = (v) => (v == null ? null : Math.round(v * 100) / 100);
    for (const sim of readingSims()) {
      const c = columns(sim);
      const spans = readingSpans(c);
      for (const scope of statScopes(c, spans)) {
        for (const [part, rows] of statLines(c, spans, scope)) {
          for (const [name, unit, got] of rows) {
            lines.push([sim, scope.key === 'all' ? 'all' : scope.name, part, name, unit === 'whole' ? '' : unit, got.n, Math.round(got.ms / 100) / 10,
              ...[got.min, got.p10, got.median, got.mean, got.p90, got.max].map(round)].map(csvCell).join(','));
          }
        }
      }
    }
    saveText('\uFEFF' + lines.join('\n') + '\n', baseName() + '-statistics.csv', 'text/csv');
  }

  /** A table for the report: [head]'s names, then rows of cells; a row that is a string is a part's heading. */
  function reportTable(head, rows) {
    const table = el('table');
    const top = el('tr');
    for (const name of head) top.append(el('th', null, name));
    table.append(el('thead'));
    table.firstChild.append(top);
    const body = el('tbody');
    for (const row of rows) {
      const tr = el('tr');
      if (typeof row === 'string') {
        const th = el('th', 'rp-part', row);
        th.colSpan = head.length;
        tr.append(th);
      } else {
        for (const cell of row) tr.append(el('td', null, cell == null ? DASH : String(cell)));
      }
      body.append(tr);
    }
    table.append(body);
    return table;
  }

  /** One SIM in the report: time by technology and by band, the statistics, traffic, cells, the commonest events. */
  function reportSim(sim) {
    const c = columns(sim);
    const spans = readingSpans(c);
    const out = [el('h2', null, 'SIM ' + sim)];
    const modes = readingModes(c);
    const time = {};
    let total = 0;
    modes.forEach((m, i) => {
      time[m || 'none'] = (time[m || 'none'] || 0) + spans[i];
      total += spans[i];
    });
    const share3 = (ms) => (total ? percent2(ms / total) : null);
    out.push(el('h3', null, 'Time by technology'), reportTable(['Technology', 'Time', 'Share'],
      ['SA', 'NSA', 'LTE', 'WCDMA', 'GSM', 'none'].filter((k) => time[k]).map((k) => [MODE_NAMES[k] || 'No service', minutes(time[k]), share3(time[k])])));
    const scopes = statScopes(c, spans);
    const bands = scopes.filter((x) => x.key !== 'all');
    if (bands.length) {
      const legs = bands.filter((x) => x.leg);
      out.push(el('h3', null, 'Time by band'), reportTable(['Band', 'Time', 'Share'], [
        ...bands.filter((x) => !x.leg).map((x) => [x.name, minutes(x.ms), share3(x.ms)]),
        ...(legs.length ? ['5G NSA leg', ...legs.map((x) => [x.name, minutes(x.ms), share3(x.ms)])] : []),
      ]));
    }
    for (const scope of scopes) {
      const parts = statLines(c, spans, scope);
      if (!parts.length) continue;
      const block = el('section', 'rp-block');
      block.append(
        el('h3', null, scope.key === 'all' ? 'Statistics: all readings' : 'Statistics: ' + scope.name),
        el('p', 'rp-n', minutes(scope.ms) + ' · ' + scope.n.toLocaleString('en') + (scope.n === 1 ? ' reading' : ' readings')),
        reportTable(['', 'Unit', 'Readings', ...STAT_NAMES], parts.flatMap(([part, rows]) => [part, ...rows.map(([name, unit, got]) => [
          name, unit === 'whole' ? '' : unit, got.n.toLocaleString('en'), ...[got.min, got.p10, got.median, got.mean, got.p90, got.max].map((v) => statValue(v, unit)),
        ])])),
      );
      out.push(block);
    }
    const down = trafficOf(c, spans, 'down');
    const up = trafficOf(c, spans, 'up');
    if (down || up) {
      const mb = (v) => (v == null ? null : v >= 1000 ? (v / 1000).toFixed(2) + ' GB' : v.toFixed(v >= 10 ? 0 : 1) + ' MB');
      out.push(el('h3', null, 'Traffic'), reportTable(['', 'Downlink', 'Uplink'], [
        ['Peak (a reading), Mbps', down ? rate(down.peak) : null, up ? rate(up.peak) : null],
        ['Mean while moving, Mbps', down && down.mean != null ? rate(down.mean) : null, up && up.mean != null ? rate(up.mean) : null],
        ['Data', down ? mb(down.moved) : null, up ? mb(up.moved) : null],
      ]));
    }
    if (c.cell) {
      const seen = new Set();
      let changes = 0;
      c.cell.forEach((cell, i) => {
        if (cell == null) return;
        seen.add(cell);
        if (i > 0 && c.cell[i - 1] != null && c.cell[i - 1] !== cell) changes++;
      });
      out.push(el('h3', null, 'Serving cells'), reportTable(['Cells', 'Changes'], [[seen.size, changes]]));
    }
    const counts = new Map();
    for (const e of events) if (e.sim === sim || e.sim === 0) counts.set(e.title, (counts.get(e.title) || 0) + 1);
    const top = [...counts.entries()].sort((a, b) => b[1] - a[1]).slice(0, 12);
    if (top.length) out.push(el('h3', null, 'Events'), reportTable(['Event', 'Times'], top.map(([title, n]) => [title.replace(/_/g, ' '), n.toLocaleString('en')])));
    return out;
  }

  /**
   * The report: the log's head, then each SIM's Summary as tables. Printed from the page (the print style shows this
   * alone), so the browser's print dialog keeps it as PDF; its title names the file.
   */
  function printReport() {
    if (!log) return;
    $('report')?.remove();
    const report = el('div', 'report');
    report.id = 'report';
    const places = (series && series.places) || [];
    const facts2 = [
      'File ' + (name || 'modem log'),
      'Duration ' + position(end - start),
      places.length > 1 ? 'Distance ' + (trackMetres(places) / 1000).toFixed(1) + ' km' : null,
    ].filter(Boolean).join(' · ');
    report.append(el('h1', null, (log.device || 'Modem log') + ' — report'), el('p', 'rp-meta', metaLine || ''), el('p', 'rp-meta', facts2));
    for (const sim of readingSims()) report.append(...reportSim(sim));
    report.append(el('p', 'rp-foot', STAT_NOTE), el('p', 'rp-foot', 'Efira Viewer v' + VIEWER + ' · efira.app'));
    document.body.append(report);
    const title = document.title;
    document.title = baseName() + ' report';
    window.addEventListener('afterprint', () => {
      report.remove();
      document.title = title;
    }, { once: true });
    window.print();
  }

  // ── A link to the moment: the link of the log with the player's place, the page and the SIM after # ──
  /** «1:04:07.330»: a place in the log, as the player writes it, to the millisecond. */
  function positionExact(ms) {
    return position(ms) + '.' + String(Math.max(0, Math.round(ms)) % 1000).padStart(3, '0');
  }

  function parsePosition(text) {
    const parts = String(text).split(':').map(Number);
    if (!parts.length || parts.some((x) => !isFinite(x))) return null;
    return parts.reduce((a, x) => a * 60 + x, 0) * 1000;
  }

  /** The link's place: «#t=1:04:07.330&sim=2&tab=p-rach» — what the page opens at. */
  function momentHash() {
    const parts = ['t=' + positionExact(moment - start)];
    if (dataSim !== 1) parts.push('sim=' + dataSim);
    if (tab && tab !== 'mod') parts.push('tab=' + tab);
    return '#' + parts.join('&');
  }

  /** Where a link's hash puts the page once the log is in: the moment, the SIM, the tab. */
  function openAtHash() {
    const hash = new URLSearchParams(location.hash.replace(/^#/, ''));
    const t = hash.get('t');
    const sim = Number(hash.get('sim'));
    if (sim === 1 || sim === 2) {
      if (columns(sim) || sim === 1) dataSim = sim;
    }
    const at = t != null ? parsePosition(t) : null;
    if (at != null) moment = Math.max(start, Math.min(end, start + at));
    return hash.get('tab');
  }

  async function copyMomentLink() {
    const link = location.origin + location.pathname + momentHash();
    const say2 = $('p-copied');
    let copied = true;
    try {
      await navigator.clipboard.writeText(link);
      say2.textContent = 'Link copied';
    } catch (e) {
      // No clipboard for the page: the link itself, long enough to copy by hand.
      copied = false;
      say2.textContent = link;
    }
    say2.hidden = false;
    clearTimeout(copyMomentLink.timer);
    copyMomentLink.timer = setTimeout(() => { say2.hidden = true; }, copied ? 1800 : 12000);
  }

  // ── The Download menu: the log itself, and its track as files ──
  function downloadMenu(open) {
    const menu = $('getmenu');
    const show = open != null ? open : menu.hidden;
    if (show) {
      const r = $('get-more').getBoundingClientRect();
      menu.style.top = Math.round(r.bottom + 6) + 'px';
      menu.style.right = Math.round(window.innerWidth - r.right) + 'px';
    }
    menu.hidden = !show;
    $('get-more').setAttribute('aria-expanded', String(show));
    if (show) menu.querySelector('button').focus();
  }

  // ── Charts: the minutes around the moment, as the app's charts show the last two ──
  const PALETTE = { blue: '#2B8CD6', cyan: '#12B5CB', red: '#E5484D', rose: '#F0578F', amber: '#F59E0B', orange: '#F97316', violet: '#8B5CF6', green: '#22A06B', lime: '#84CC16', purple: '#C084FC', teal: '#14B8A6' };
  // What the app's pages chart (DiagPages: Cell Graphing, Data Metrics, modulation, rank), its colours: [column, name, colour, digits].
  const CHART_DEFS = [
    { title: 'Signal', unit: 'dBm', low: -130, high: -50, lines: [['rsrp', 'RSRP', 'blue', 0], ['s1rsrp', 'RSRP S1', 'cyan', 0], ['nrrsrp', 'NR SS-RSRP', 'violet', 0], ['rssi', 'RSSI', 'red', 0], ['s1rssi', 'RSSI S1', 'rose', 0], ['nrrssi', 'NR RSSI', 'purple', 0]] },
    { title: 'Quality', unit: 'dB', low: -20, high: 30, lines: [['sinr', 'SINR', 'amber', 1], ['s1sinr', 'SINR S1', 'orange', 1], ['nrsinr', 'NR SS-SINR', 'lime', 1], ['rsrq', 'RSRQ', 'green', 1], ['nrrsrq', 'NR SS-RSRQ', 'teal', 1]] },
    { title: 'Throughput', unit: 'Mbps', low: 0, high: null, lines: [['down', 'DL', 'red', 2], ['up', 'UL', 'blue', 2], ['nrdown', 'NR DL', 'rose', 2], ['nrup', 'NR UL', 'cyan', 2]] },
    { title: 'Transmit power', unit: 'dBm', low: -20, high: 25, lines: [['pusch', 'PUSCH', 'violet', 0], ['nrpusch', 'NR PUSCH', 'purple', 0]] },
    { title: 'Modulation', unit: '%', low: 0, high: 100, lines: [['dl64', '64QAM DL', 'blue', 0], ['dl256', '256QAM DL', 'red', 0], ['dl1024', '1024QAM DL', 'rose', 0], ['ul64', '64QAM UL', 'amber', 0], ['ul256', '256QAM UL', 'orange', 0], ['rbs', 'Resource blocks', 'green', 0]] },
    { title: 'Rank', unit: '%', low: 0, high: 100, lines: [['rank1', 'Rank 1', 'blue', 0], ['rank2', 'Rank 2', 'red', 0], ['rank3', 'Rank 3', 'amber', 0], ['rank4', 'Rank 4', 'green', 0]] },
  ];
  // Each span's name, and the short one a narrow row has room for.
  const SPANS = [[30e3, '30 s', '30s'], [60e3, '1 min', '1m'], [120e3, '2 min', '2m'], [300e3, '5 min', '5m'], [600e3, '10 min', '10m'], [1800e3, '30 min', '30m'], [0, 'Whole log', 'All']];
  // A line breaks where readings are further apart than this (the modem went quiet).
  const GAP_MS = 10_000;
  const PAD = { l: 44, r: 10, t: 6, b: 20 };
  const STEPS_MS = [1e3, 2e3, 5e3, 10e3, 15e3, 30e3, 60e3, 120e3, 300e3, 600e3, 900e3, 1800e3, 3600e3, 7200e3, 14400e3];
  let chartSpan = 120e3;
  let charts = [];
  let hoverAt = null;
  let window2 = { from: 0, to: 1 };

  function buildSpans() {
    fillSpans($('spans'));
  }

  /** The spans' buttons in [seg]; a pick marks it in every such row (the Charts tab's and a page's). */
  function fillSpans(seg) {
    seg.classList.add('spans');
    for (const [ms, label, short] of SPANS) {
      const button = el('button');
      button.append(el('span', 'lg', label), el('span', 'sh', short));
      button.type = 'button';
      button.title = label;
      button.dataset.ms = String(ms);
      button.setAttribute('aria-pressed', String(ms === chartSpan));
      button.addEventListener('click', () => {
        for (const b of document.querySelectorAll('.spans button')) b.setAttribute('aria-pressed', String(Number(b.dataset.ms) === ms));
        setSpan(ms);
      });
      seg.append(button);
    }
  }

  // ── A new span: the charts go there smoothly — the stretch in sight grows or shrinks evenly (by its logarithm), the
  // moment keeping its place on its way to four fifths along, the scale up the side easing to the new one; 350 ms ──
  let spanMove = null;

  function setSpan(ms) {
    const before = { from: window2.from, to: window2.to };
    chartSpan = ms;
    const shown = (tab === 'ch' ? charts : []).concat(pageShown() ? pageCharts : []);
    if (!(before.to > before.from) || !shown.length || matchMedia('(prefers-reduced-motion: reduce)').matches) {
      spanMove = null;
      drawCharts();
      drawPageCharts();
      return;
    }
    const after = chartWindow();
    for (const chart of shown) chart.yMove = { a: chart.yShown || yRange(chart, before), b: yRange(chart, after) };
    spanMove = { a: before, begun: performance.now(), k: 0 };
    const step = (now) => {
      if (!spanMove) return;
      const t = Math.min(1, (now - spanMove.begun) / 350);
      spanMove.k = 1 - (1 - t) ** 3;
      drawCharts();
      drawPageCharts();
      if (t < 1) requestAnimationFrame(step);
      else {
        spanMove = null;
        for (const chart of shown) chart.yMove = null;
        drawCharts();
        drawPageCharts();
      }
    };
    requestAnimationFrame(step);
  }

  /** The stretch in sight now: on the way from the last span's to the new one's while it moves, else the span's. */
  function shownWindow() {
    const b = chartWindow();
    if (!spanMove) return b;
    const a = spanMove.a;
    const k = spanMove.k;
    const spanA = a.to - a.from;
    const spanB = b.to - b.from;
    const span = Math.exp(Math.log(spanA) + (Math.log(spanB) - Math.log(spanA)) * k);
    const fa = (moment - a.from) / spanA;
    const fb = (moment - b.from) / spanB;
    const from = moment - (fa + (fb - fa) * k) * span;
    return { from, to: from + span };
  }

  /** The stretch in sight: the moment four fifths along, as the app keeps the newest reading near the right edge. */
  function chartWindow() {
    if (!chartSpan || chartSpan >= end - start) return { from: start, to: end };
    let from = moment - chartSpan * 0.8;
    from = Math.max(start, Math.min(end - chartSpan, from));
    return { from, to: from + chartSpan };
  }

  /** The reading of [c] nearest [at]: its index, or -1 when none is within a gap of it. */
  function nearestIndex(c, at) {
    if (!c || !c.t.length) return -1;
    const i = lowerBound(c.t, at);
    let best = -1;
    for (const j of [i - 1, i]) if (j >= 0 && j < c.t.length && (best < 0 || Math.abs(c.t[j] - at) < Math.abs(c.t[best] - at))) best = j;
    return best >= 0 && Math.abs(c.t[best] - at) <= GAP_MS ? best : -1;
  }

  /** A line's or a figure's name, «PUSCH» only where the readings of [c] name the channel of the transmit power. */
  function powerName(c, label) {
    return partialOf(c) & PARTIAL.power ? label.replace(/PUSCH( TX)?/, 'TX power') : label;
  }

  /**
   * A chart's card for [def] over the SIM's numbers [c]: null where none of its lines has one. With [other] (the other
   * SIM's numbers, [otherSim]) each line twice, the other SIM's dashed, each over its own readings' times.
   */
  function makeChart(def, c, sim, other, otherSim) {
    const linesOf = (cols, prefix, dash) => {
      // On NR alone (SA all through) the numbers are SS-RSRP, SS-SINR, as the app names them.
      const rats = new Set((cols.rat || []).filter(Boolean));
      const sa = rats.size === 1 && rats.has('N');
      return def.lines.filter(([key]) => cols[key] && cols[key].some((v) => v != null)).map(([key, label, color, digits]) => ({
        key, digits, col: cols[key], t: cols.t, cols, dash, color: PALETTE[color],
        label: prefix + (sa && !key.startsWith('nr') && /^(RSRP|SINR|RSRQ)/.test(label) ? 'SS-' + label : powerName(cols, label)),
      }));
    };
    const lines = other ? linesOf(c, 'SIM ' + sim + ' ', false).concat(linesOf(other, 'SIM ' + otherSim + ' ', true)) : linesOf(c, '', false);
    if (!lines.length) return null;
    const card = el('section', 'chart');
    const head = el('div', 'ch');
    const h = el('h3', null, def.title);
    h.append(el('small', null, def.unit));
    const legend = el('div', 'legend');
    for (const line of lines) {
      const item = el('span', line.dash ? 'dash' : null);
      item.style.setProperty('--c', line.color);
      line.value = el('b', null, '—');
      item.append(el('i'), line.label, line.value);
      legend.append(item);
    }
    head.append(h, legend);
    const plot = el('div', 'plot');
    const canvas = el('canvas');
    const cross = el('i', 'cross');
    cross.hidden = true;
    const mark = el('i', 'mark');
    plot.append(canvas, cross, mark);
    card.append(head, plot);
    const chart = { def, lines, canvas, cross, mark, c, sim };
    wireChart(chart);
    return { card, chart };
  }

  /** Both SIMs on each chart (the Charts tab's toggle, with two SIMs): the picked one solid, the other dashed. */
  let bothSims = false;

  function buildCharts() {
    if (charts.length && charts[0].sim === dataSim && charts[0].both === bothSims) return drawCharts();
    charts = [];
    const box = $('chart-list');
    const c = columns(dataSim);
    if (!c) {
      box.replaceChildren(empty('No readings of SIM ' + dataSim + ' in this log.'));
      return;
    }
    const otherSim = dataSim === 1 ? 2 : 1;
    const other = bothSims ? columns(otherSim) : null;
    const frag = document.createDocumentFragment();
    for (const def of CHART_DEFS) {
      const made = makeChart(def, c, dataSim, other, otherSim);
      if (!made) continue;
      frag.append(made.card);
      charts.push(made.chart);
    }
    for (const chart of charts) chart.both = bothSims;
    if (!charts.length) frag.append(empty('No chart numbers for SIM ' + dataSim + ' in this log.'));
    box.replaceChildren(frag);
    drawCharts();
  }

  // The charts under a page (the app's: modulations under Dedicated Mode, ranks under Spatial…), built once for the page
  // and the SIM, drawn with the moment as the Charts tab's are, over the minutes picked there or here.
  const PAGE_CHART_DEFS = [
    { title: 'eNB TX antenna differences', unit: 'dB', low: -20, high: 20, lines: [['rxd1', 'Carrier 1', 'violet', 1], ['rxd2', 'Carrier 2', 'red', 1], ['rxd3', 'Carrier 3', 'blue', 1], ['rxd4', 'Carrier 4', 'amber', 1]] },
  ];
  let pageCharts = [];
  let pageChartsFor = '';

  function buildPageCharts(page) {
    const key = page ? page.key + ':' + dataSim : '';
    if (key === pageChartsFor) return;
    pageChartsFor = key;
    pageCharts = [];
    const box = $('pg-charts');
    const c = page && page.charts ? columns(dataSim) : null;
    const made = [];
    for (const name of (c && page.charts) || []) {
      const def = CHART_DEFS.find((x) => x.title === name) || PAGE_CHART_DEFS.find((x) => x.title === name);
      const one = def ? makeChart(def, c, dataSim) : null;
      if (one) made.push(one);
    }
    pageCharts = made.map((x) => x.chart);
    box.replaceChildren();
    if (made.length) {
      const tools = el('div', 'tools pg-tools');
      const seg = el('div', 'seg');
      fillSpans(seg);
      tools.append(seg, el('span', 'sp'), el('span', 'when'));
      box.append(tools, ...made.map((x) => x.card));
    }
    box.hidden = !made.length;
    drawPageCharts();
  }

  function drawPageCharts() {
    if (!pageShown() || !pageCharts.length) return;
    window2 = shownWindow();
    for (const chart of pageCharts) drawChart(chart);
    const when = $('pg-charts').querySelector('.when');
    if (when) when.textContent = clockFormat.format(window2.from) + ' – ' + clockFormat.format(window2.to);
    updateCursor();
  }

  function drawCharts() {
    if (tab !== 'ch') return;
    window2 = shownWindow();
    for (const chart of charts) drawChart(chart);
    $('ch-when').textContent = clockFormat.format(window2.from) + ' – ' + clockFormat.format(window2.to) + ' · SIM ' + dataSim;
    updateCursor();
  }

  function niceUp(v) {
    const p = 10 ** Math.floor(Math.log10(v));
    for (const m of [1, 2, 2.5, 5, 10]) if (m * p >= v) return m * p;
    return 10 * p;
  }

  function plotX(chart, at) {
    const width = chart.canvas.clientWidth - PAD.l - PAD.r;
    return PAD.l + (at - window2.from) / (window2.to - window2.from) * width;
  }

  function atX(chart, px) {
    const width = chart.canvas.clientWidth - PAD.l - PAD.r;
    const at = window2.from + (px - PAD.l) / width * (window2.to - window2.from);
    return Math.max(window2.from, Math.min(window2.to, at));
  }

  /** The scale up a chart's side for the stretch [win]: its own ends, wider where the numbers in sight go past them. */
  function yRange(chart, win) {
    const { def, lines } = chart;
    let min = Infinity;
    let max = -Infinity;
    for (const line of lines) {
      const lt = line.t || chart.c.t;
      const a0 = Math.max(0, lowerBound(lt, win.from) - 1);
      const a1 = Math.min(lt.length, lowerBound(lt, win.to) + 1);
      for (let i = a0; i < a1; i++) {
        const v = line.col[i];
        if (v == null) continue;
        if (v < min) min = v;
        if (v > max) max = v;
      }
    }
    let lo = def.low;
    let hi = def.high;
    if (hi == null) hi = niceUp(max > 0 ? max * 1.05 : 1);
    else {
      if (isFinite(min) && min < lo) lo = Math.floor(min / 10) * 10;
      if (isFinite(max) && max > hi) hi = Math.ceil(max / 10) * 10;
    }
    return { lo, hi };
  }

  function drawChart(chart) {
    const { canvas, def, lines, c } = chart;
    const w = canvas.clientWidth;
    const h = canvas.clientHeight;
    if (!w || !h) return;
    const dpr = window.devicePixelRatio || 1;
    if (canvas.width !== Math.round(w * dpr) || canvas.height !== Math.round(h * dpr)) {
      canvas.width = Math.round(w * dpr);
      canvas.height = Math.round(h * dpr);
    }
    const ctx = canvas.getContext('2d');
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    ctx.clearRect(0, 0, w, h);
    const look = getComputedStyle(document.documentElement);
    const muted = look.getPropertyValue('--muted').trim();
    const rule = look.getPropertyValue('--line').trim();
    const t = c.t;
    const i0 = Math.max(0, lowerBound(t, window2.from) - 1);
    const i1 = Math.min(t.length, lowerBound(t, window2.to) + 1);
    // A line's readings in sight, by its own times (the other SIM's has others).
    const range = (line) => {
      const lt = line.t || t;
      return [Math.max(0, lowerBound(lt, window2.from) - 1), Math.min(lt.length, lowerBound(lt, window2.to) + 1)];
    };
    let { lo, hi } = yRange(chart, window2);
    if (spanMove && chart.yMove) {
      const k = spanMove.k;
      lo = chart.yMove.a.lo + (chart.yMove.b.lo - chart.yMove.a.lo) * k;
      hi = chart.yMove.a.hi + (chart.yMove.b.hi - chart.yMove.a.hi) * k;
    }
    chart.yShown = { lo, hi };
    const pw = w - PAD.l - PAD.r;
    const ph = h - PAD.t - PAD.b;
    const x = (at) => PAD.l + (at - window2.from) / (window2.to - window2.from) * pw;
    const y = (v) => PAD.t + (1 - (v - lo) / (hi - lo)) * ph;
    ctx.font = '11px "Nunito Sans", system-ui, sans-serif';
    ctx.fillStyle = muted;
    ctx.strokeStyle = rule;
    ctx.lineWidth = 1;
    ctx.textAlign = 'right';
    ctx.textBaseline = 'middle';
    for (let k = 0; k <= 4; k++) {
      const v = lo + (hi - lo) * k / 4;
      const yy = Math.round(y(v)) + 0.5;
      ctx.beginPath();
      ctx.moveTo(PAD.l, yy);
      ctx.lineTo(w - PAD.r, yy);
      ctx.stroke();
      ctx.fillText(number(v, hi - lo < 10 ? 1 : 0), PAD.l - 6, yy);
    }
    const stepMs = STEPS_MS.find((s) => (window2.to - window2.from) / s <= pw / 86) || STEPS_MS[STEPS_MS.length - 1];
    ctx.textAlign = 'center';
    ctx.textBaseline = 'top';
    for (let at = Math.ceil(window2.from / stepMs) * stepMs; at <= window2.to; at += stepMs) {
      const xx = x(at);
      if (xx < PAD.l + 16 || xx > w - PAD.r - 16) continue;
      const label = clockFormat.format(at);
      ctx.fillText(stepMs >= 60e3 ? label.slice(0, 5) : label, xx, h - PAD.b + 5);
    }
    ctx.save();
    ctx.beginPath();
    ctx.rect(PAD.l, PAD.t - 1, pw, ph + 2);
    ctx.clip();
    // Where the serving cell changed (a handover, a reselection): a dashed line across, as the app's charts mark it.
    if (c.cell) {
      ctx.strokeStyle = muted;
      ctx.globalAlpha = 0.35;
      ctx.setLineDash([3, 3]);
      ctx.beginPath();
      for (let i = Math.max(1, i0); i < i1; i++) {
        if (c.cell[i] != null && c.cell[i - 1] != null && c.cell[i] !== c.cell[i - 1]) {
          const xx = Math.round(x(t[i])) + 0.5;
          ctx.moveTo(xx, PAD.t);
          ctx.lineTo(xx, PAD.t + ph);
        }
      }
      ctx.stroke();
      ctx.setLineDash([]);
      ctx.globalAlpha = 1;
    }
    ctx.lineWidth = 1.6;
    ctx.lineJoin = 'round';
    // The app's «Throughput chart»: its line straight or in steps, the area under it filled or not.
    const speed = def.title === 'Throughput';
    const steps = speed && looks.line === 'steps';
    const fill = speed && looks.fill;
    const floor = y(Math.max(lo, 0));
    for (const line of lines) {
      ctx.strokeStyle = line.color;
      ctx.fillStyle = line.color;
      ctx.setLineDash(line.dash ? [5, 4] : []);
      if (fill && !line.dash) {
        // Each run of readings closed down to the axis, faint.
        ctx.save();
        ctx.globalAlpha = 0.14;
        ctx.beginPath();
        let open2 = false;
        let lastX = 0;
        let lastY = 0;
        let previous2 = -Infinity;
        const lt2 = line.t || t;
        const [b0, b1] = range(line);
        const close = () => {
          if (!open2) return;
          ctx.lineTo(lastX, floor);
          ctx.closePath();
          open2 = false;
        };
        for (let i = b0; i < b1; i++) {
          const v = line.col[i];
          if (v == null || lt2[i] - previous2 > GAP_MS) close();
          if (v == null) continue;
          const xx = x(lt2[i]);
          const yy = y(v);
          if (!open2) {
            ctx.moveTo(xx, floor);
            ctx.lineTo(xx, yy);
            open2 = true;
          } else {
            if (steps) ctx.lineTo(xx, lastY);
            ctx.lineTo(xx, yy);
          }
          lastX = xx;
          lastY = yy;
          previous2 = lt2[i];
        }
        close();
        ctx.fill();
        ctx.restore();
      }
      ctx.beginPath();
      // A reading alone between gaps (traffic for a second) is a dot: a line of one point draws nothing.
      const alone = [];
      let run = 0;
      let last = null;
      let previous = -Infinity;
      const lt = line.t || t;
      const [a0, a1] = range(line);
      for (let i = a0; i < a1; i++) {
        const v = line.col[i];
        if (v == null || lt[i] - previous > GAP_MS) {
          if (run === 1) alone.push(last);
          run = 0;
        }
        if (v == null) continue;
        const xx = x(lt[i]);
        const yy = y(v);
        if (run && steps) ctx.lineTo(xx, last[1]);
        if (run) ctx.lineTo(xx, yy);
        else ctx.moveTo(xx, yy);
        run++;
        last = [xx, yy];
        previous = lt[i];
      }
      if (run === 1) alone.push(last);
      ctx.stroke();
      ctx.setLineDash([]);
      for (const [xx, yy] of alone) {
        ctx.beginPath();
        ctx.arc(xx, yy, 1.8, 0, 2 * Math.PI);
        ctx.fill();
      }
    }
    ctx.restore();
  }

  function wireChart(chart) {
    const { canvas } = chart;
    canvas.addEventListener('pointermove', (e) => {
      if (e.pointerType !== 'mouse') return;
      const i = nearestIndex(chart.c, atX(chart, e.offsetX));
      hoverAt = i >= 0 ? chart.c.t[i] : null;
      updateCursor();
    });
    canvas.addEventListener('pointerleave', () => {
      hoverAt = null;
      updateCursor();
    });
    canvas.addEventListener('click', (e) => {
      pause();
      const i = nearestIndex(chart.c, atX(chart, e.offsetX));
      setMoment(i >= 0 ? chart.c.t[i] : atX(chart, e.offsetX));
    });
  }

  /** The line under the pointer and the moment's, and the legend's numbers at the one or the other. */
  function updateCursor() {
    const at = hoverAt != null ? hoverAt : moment;
    for (const chart of tab === 'ch' ? charts : pageShown() ? pageCharts : []) {
      const inView = (v) => v != null && v >= window2.from && v <= window2.to;
      chart.cross.hidden = !inView(hoverAt);
      if (!chart.cross.hidden) chart.cross.style.left = plotX(chart, hoverAt) + 'px';
      chart.mark.hidden = !inView(moment);
      if (!chart.mark.hidden) chart.mark.style.left = plotX(chart, moment) + 'px';
      const i = nearestIndex(chart.c, at);
      for (const line of chart.lines) {
        const j = !line.cols || line.cols === chart.c ? i : nearestIndex(line.cols, at);
        const v = j >= 0 ? line.col[j] : null;
        line.value.textContent = v == null ? '—' : number(v, line.digits);
      }
    }
  }

  // ── The map: the track coloured as the app's map colours it; the place at the moment ──
  const TILE = 256;
  // The app's legend steps (ModemLook.LevelSteps) and its default limits (Level): a value at a limit is on the better side.
  const STEP_COLORS = ['#20A040', '#20E020', '#E0E030', '#F08020', '#C03030'];
  const NO_DATA = '#9A978F';
  const LIMITS = {
    rsrp: { L: [-85, -95, -105, -115], N: [-85, -95, -105, -115], W: [-60, -80, -100, -120], G: [-70, -80, -90, -100] },
    rsrq: { L: [-6, -10, -15, -20], N: [-6, -10, -15, -20], W: [-5, -10, -15, -20] },
    sinr: { L: [22, 15, 10, 3], N: [22, 15, 10, 3], W: [22, 15, 10, 3], G: [25, 15, 9, 0] },
    rssi: { L: [-75, -85, -95, -105], N: [-75, -85, -95, -105], W: [-75, -85, -95, -105], G: [-70, -80, -90, -100] },
    // The transmit power: more is worse (Level.TX_POWER, GSM's GSM_TX_POWER).
    tx: { L: [0, 5, 10, 20], N: [0, 5, 10, 20], W: [0, 5, 10, 20], G: [5, 10, 20, 25] },
  };
  /** The map's numbers as the app's map has them (TrackMetric): [key, button, unit, digits]; more is worse for the power. */
  const TRACK_METRICS = [['rsrp', 'RSRP', 'dBm', 0], ['rsrq', 'RSRQ', 'dB', 1], ['sinr', 'SINR', 'dB', 1], ['rssi', 'RSSI', 'dBm', 0], ['tx', 'TX', 'dBm', 0], ['cell', 'Cell', null, 0]];
  /** Each number's column, and the NR leg's beside an LTE anchor (the map colours NSA by the leg, as the app's). */
  const TRACK_COLUMNS = { rsrq: ['rsrq', 'nrrsrq'], sinr: ['sinr', 'nrsinr'], rssi: ['rssi', 'nrrssi'], tx: ['pusch', 'nrpusch'] };
  const CELL_COLORS = ['#2B8CD6', '#E5484D', '#22A06B', '#F59E0B', '#8B5CF6', '#12B5CB', '#F0578F', '#84CC16', '#F97316', '#14B8A6', '#C084FC', '#A16207'];
  let mapView = null;
  let points = null;
  let pointTimes = [];
  let metric = 'rsrp';
  let cellOrder = null;
  let following = true;
  let trackDirty = true;
  let trackDrawnAt = 0;
  let trackPlayed = -1;
  let trackColors = null;
  const markerCanvas = el('canvas');
  $('map').append(markerCanvas);

  // ── The base maps: the app's (MapStyles, the modem map's «Layers»), the same tiles at the same zooms ──
  const MIN_ZOOM = 2;
  const MAX_ZOOM = 20;
  const KYIV = { x: 4790, y: 2761, z: 13 };
  const OSM_COPYRIGHT = 'https://www.openstreetmap.org/copyright';
  const ESRI = 'https://server.arcgisonline.com/ArcGIS/rest/services/';
  const google = (layer) => [0, 1, 2, 3].map((s) => 'https://mt' + s + '.google.com/vt/lyrs=' + layer + '&x={x}&y={y}&z={z}');
  // A layer: its tile addresses (one picked by the tile), the deepest zoom it has (deeper, its tiles are drawn bigger),
  // and what the tile servers are told of the page (OpenStreetMap's and OpenTopoMap's policies ask for the site).
  const MAP_STYLES = [
    {
      key: 'osm', name: 'OSM', variants: true, referrer: 'origin',
      layers: () => [{ urls: ['https://tile.openstreetmap.org/{z}/{x}/{y}.png'], max: 19 }],
      thumb: 'https://tile.openstreetmap.org/{z}/{x}/{y}.png',
      credit: ['© ', ['OpenStreetMap', OSM_COPYRIGHT], ' contributors'],
    },
    {
      // A vector style: drawn by MapLibre GL JS (the app's MapLibre), loaded only when picked.
      key: 'openfreemap', name: 'OpenFreeMap', variants: true,
      vector: (dark) => 'https://tiles.openfreemap.org/styles/' + (dark ? 'dark' : 'bright'),
      // No picture of its own: OpenStreetMap's tile stands for it, as in the app.
      thumb: 'https://tile.openstreetmap.org/{z}/{x}/{y}.png',
      credit: [['OpenFreeMap', 'https://openfreemap.org'], ' © ', ['OpenMapTiles', 'https://www.openmaptiles.org/'], ' Data from ', ['OpenStreetMap', OSM_COPYRIGHT]],
    },
    {
      key: 'satellite', name: 'Google', satellite: true, referrer: 'no-referrer',
      layers: (labels) => (labels ? [{ urls: google('s'), max: 18 }, { urls: google('h'), max: 18 }] : [{ urls: google('s'), max: 20 }]),
      thumb: 'https://mt0.google.com/vt/lyrs=s&x={x}&y={y}&z={z}',
      credit: ['© Google'],
    },
    {
      key: 'esriSatellite', name: 'Esri', satellite: true, referrer: 'no-referrer',
      layers: (labels) => [
        { urls: [ESRI + 'World_Imagery/MapServer/tile/{z}/{y}/{x}'], max: labels ? 19 : 18 },
        ...(labels ? [
          { urls: [ESRI + 'Reference/World_Transportation/MapServer/tile/{z}/{y}/{x}'], max: 19 },
          { urls: [ESRI + 'Reference/World_Boundaries_and_Places/MapServer/tile/{z}/{y}/{x}'], max: 19 },
        ] : []),
      ],
      thumb: ESRI + 'World_Imagery/MapServer/tile/{z}/{y}/{x}',
      credit: ['© Esri, Maxar, Earthstar Geographics'],
    },
    {
      key: 'opentopomap', name: 'Topo', referrer: 'origin',
      layers: () => [{ urls: ['a', 'b', 'c'].map((s) => 'https://' + s + '.tile.opentopomap.org/{z}/{x}/{y}.png'), max: 17 }],
      thumb: 'https://a.tile.opentopomap.org/{z}/{x}/{y}.png',
      credit: ['© ', ['OpenStreetMap', OSM_COPYRIGHT], ' contributors, SRTM | © ', ['OpenTopoMap', 'https://opentopomap.org'], ' (CC-BY-SA)'],
    },
  ].filter((s) => s.key !== 'satellite' || $('main').dataset.google !== '0');  // Google's tiles: efira.app's own page only
  const MAPLIBRE = '/mlog/maplibre-6.17.0/maplibre-gl.mjs';
  const darkScheme = window.matchMedia('(prefers-color-scheme: dark)');
  // What was picked here before (this browser only), as the app keeps it: the style, its variant, labels on imagery.
  const mapChoice = Object.assign({ style: 'osm', variant: 'auto', labels: false, handovers: true, values: false, down: false, up: false, nsaLeg: true, nrOnly: false }, stored('efira.mlog.map'));
  let base = null;
  let maplibre = null;

  function stored(key) {
    try {
      const value = JSON.parse(localStorage.getItem(key));
      return value && typeof value === 'object' ? value : {};
    } catch (e) {
      return {};
    }
  }

  function store(key, value) {
    try { localStorage.setItem(key, JSON.stringify(value)); } catch (e) { /* a private window: kept for this page only */ }
  }

  function mapStyle() {
    return MAP_STYLES.find((s) => s.key === mapChoice.style) || MAP_STYLES[0];
  }

  /** The version of [style] shown: the page's (the system's) for «Auto», else the one picked. */
  function styleDark(style) {
    if (!style.variants || mapChoice.variant === 'auto') return darkScheme.matches;
    return mapChoice.variant === 'dark';
  }

  function tileUrl(template, z, x, y) {
    return template.replace('{z}', z).replace('{x}', x).replace('{y}', y);
  }

  /** The base map as picked: its layers' tiles, or MapLibre's canvas for a vector style; nothing again if it is so. */
  function applyBase() {
    const style = mapStyle();
    const dark = styleDark(style);
    const labels = Boolean(mapChoice.labels && style.satellite);
    const key = style.key + (dark ? ':dark' : '') + (labels ? ':labels' : '');
    if (base && base.key === key) return;
    if (base && base.vector) base.vector.remove();
    const holder = $('tiles');
    holder.replaceChildren();
    // Dark OpenStreetMap: the light tiles turned dark, as the app turns them (OSM_DARK_PAINT).
    holder.classList.toggle('dark', style.key === 'osm' && dark);
    $('map').classList.toggle('imagery', Boolean(style.satellite));
    base = { key, referrer: style.referrer || 'no-referrer', layers: [], vector: null };
    if (style.vector) {
      startVector(style.vector(dark));
    } else {
      base.layers = style.layers(labels).map((layer) => ({ ...layer, div: holder.appendChild(el('div', 'layer')), tiles: new Map() }));
    }
    const credit = $('attrib');
    credit.replaceChildren();
    for (const part of style.credit) {
      if (typeof part === 'string') {
        credit.append(part);
      } else {
        const a = el('a', null, part[0]);
        a.href = part[1];
        a.target = '_blank';
        a.rel = 'noopener noreferrer';
        credit.append(a);
      }
    }
    renderTiles();
  }

  /** MapLibre under the track for a vector style; OpenStreetMap again if it cannot run here (no WebGL). */
  function startVector(url) {
    const mine = base;
    const div = $('tiles').appendChild(el('div', 'vector'));
    maplibre = maplibre || import(MAPLIBRE);
    maplibre.then((lib) => {
      if (base !== mine) return;
      mine.vector = new lib.Map({
        container: div, style: url, interactive: false, attributionControl: false, center: viewCenter(), zoom: mapView ? mapView.z - 1 : 1,
        maxZoom: MAX_ZOOM, fadeDuration: 0,
      });
      mine.vector.on('error', (e) => console.warn('OpenFreeMap:', e && e.error ? e.error.message : e));
    }).catch((failed) => {
      console.warn('OpenFreeMap cannot be drawn here:', failed);
      if (base !== mine) return;
      mapChoice.style = 'osm';
      store('efira.mlog.map', mapChoice);
      applyBase();
      if (!$('mapstyles').hidden) buildStylePanel();
    });
  }

  /** The middle of the map as MapLibre wants it: longitude, latitude. */
  function viewCenter() {
    if (!mapView) return [0, 0];
    const size = TILE * 2 ** mapView.z;
    const x = mapView.cx / size;
    const y = mapView.cy / size;
    return [x * 360 - 180, Math.atan(Math.sinh(Math.PI * (1 - 2 * y))) * 180 / Math.PI];
  }

  function mercY(lat) {
    const r = Math.max(-85.05, Math.min(85.05, lat)) * Math.PI / 180;
    return (1 - Math.log(Math.tan(r) + 1 / Math.cos(r)) / Math.PI) / 2;
  }

  function ensurePoints() {
    if (points) return;
    points = ((series && series.places) || []).map(([t, lat, lon]) => ({ t, x: (lon + 180) / 360, y: mercY(lat) }));
    pointTimes = points.map((p) => p.t);
  }

  function fitMap() {
    mapView = fitView();
    trackDirty = true;
  }

  /** The view that holds the whole track (the world, without one). */
  function fitView() {
    mapUnder();
    ensurePoints();
    const box = $('map');
    const w = box.clientWidth || 600;
    const h = box.clientHeight || 400;
    if (!points.length) return { z: 2, cx: TILE * 2, cy: TILE * 2 };
    let x0 = 1;
    let x1 = 0;
    let y0 = 1;
    let y1 = 0;
    for (const p of points) {
      x0 = Math.min(x0, p.x);
      x1 = Math.max(x1, p.x);
      y0 = Math.min(y0, p.y);
      y1 = Math.max(y1, p.y);
    }
    const seen = Math.max(160, h - mapOver.top - mapOver.bottom);
    const fit = Math.min((w - 80) / (Math.max(x1 - x0, 1e-9) * TILE), (seen - 120) / (Math.max(y1 - y0, 1e-9) * TILE));
    const z = Math.max(2, Math.min(17, Math.floor(Math.log2(fit))));
    const size = TILE * 2 ** z;
    return { z, cx: (x0 + x1) / 2 * size, cy: (y0 + y1) / 2 * size - overShift() };
  }

  function mapResized() {
    mapUnder();
    trackDirty = true;
    if (base && base.vector) base.vector.resize();
    renderTiles();
    mapLegend();
    mapMoment(true);
  }

  /** The map moved or zoomed: the base map under it, the track drawn again at the next moment. */
  /**
   * The view on the world: round it sideways, never past the poles up and down (no blank there, and MapLibre under the
   * track would stop at them anyway, leaving the track off its streets). A broken number fits the track again.
   */
  function settleView() {
    if (![mapView.z, mapView.cx, mapView.cy].every(Number.isFinite)) {
      fitMap();
      return;
    }
    const size = TILE * 2 ** mapView.z;
    const h = $('map').clientHeight;
    mapView.cx = ((mapView.cx % size) + size) % size;
    mapView.cy = size > h ? Math.max(h / 2, Math.min(size - h / 2, mapView.cy)) : size / 2;
  }

  function renderTiles() {
    if (!mapView || !mapShown()) return;
    settleView();
    if (!base) applyBase();
    if (base.vector) base.vector.jumpTo({ center: viewCenter(), zoom: mapView.z - 1 });
    placeTiles();
    trackDirty = true;
  }

  let tilesFrame = 0;

  /** A tile came in: the ones of another zoom it was waiting for can go (on the next frame, once for many). */
  function tileIn() {
    if (tilesFrame) return;
    tilesFrame = requestAnimationFrame(() => {
      tilesFrame = 0;
      if (mapView && mapShown()) placeTiles();
    });
  }

  /**
   * Each layer's tiles at the zoom nearest the map's (its deepest, past that), drawn as big as the map's zoom makes
   * them; the tiles of the zoom before stay under them until all of these are in, so zooming never shows the paper.
   */
  function placeTiles() {
    const box = $('map');
    const w = box.clientWidth;
    const h = box.clientHeight;
    const left = mapView.cx - w / 2;
    const top = mapView.cy - h / 2;
    for (const layer of base.layers) {
      const tz = Math.max(0, Math.min(layer.max, Math.round(mapView.z)));
      const n = 2 ** tz;
      const size = TILE * 2 ** (mapView.z - tz);
      const wanted = new Set();
      let missing = 0;
      for (let ty = Math.max(0, Math.floor(top / size)); ty <= Math.min(n - 1, Math.floor((top + h) / size)); ty++) {
        for (let tx = Math.floor(left / size); tx <= Math.floor((left + w) / size); tx++) {
          const key = tz + '/' + tx + '/' + ty;
          wanted.add(key);
          let tile = layer.tiles.get(key);
          if (!tile) {
            tile = { z: tz, x: tx, y: ty, img: new Image(), in: false };
            const img = tile.img;
            img.referrerPolicy = base.referrer;
            img.decoding = 'async';
            img.alt = '';
            img.draggable = false;
            const done = () => {
              tile.in = true;
              tileIn();
            };
            img.addEventListener('load', done);
            img.addEventListener('error', done);
            const wrapped = ((tx % n) + n) % n;
            img.src = tileUrl(layer.urls[(wrapped + ty) % layer.urls.length], tz, wrapped, ty);
            layer.tiles.set(key, tile);
            layer.div.append(img);
          }
          if (!tile.in) missing++;
        }
      }
      for (const [key, tile] of layer.tiles) {
        const current = tile.z === tz;
        const drop = current ? !wanted.has(key) : missing === 0 || Math.abs(tile.z - tz) > 3;
        const s = TILE * 2 ** (mapView.z - tile.z);
        const x0 = Math.round(tile.x * s - left);
        const y0 = Math.round(tile.y * s - top);
        const x1 = Math.round((tile.x + 1) * s - left);
        const y1 = Math.round((tile.y + 1) * s - top);
        if (drop || x1 <= 0 || y1 <= 0 || x0 >= w || y0 >= h) {
          tile.img.remove();
          tile.img.src = '';
          layer.tiles.delete(key);
          continue;
        }
        const st = tile.img.style;
        st.left = x0 + 'px';
        st.top = y0 + 'px';
        st.width = (x1 - x0) + 'px';
        st.height = (y1 - y0) + 'px';
        st.zIndex = current ? '1' : '0';
      }
    }
  }

  /** The NR leg's numbers in NSA: on unless turned off, and always with NR only (the anchor's value at a dot shown for its NR would mislead). */
  function nsaLegOn() {
    return mapChoice.nsaLeg !== false || mapChoice.nrOnly === true;
  }

  /** Reading i of [c] has NR: on NR (SA), or on LTE with an NR leg (its SS-RSRP says the leg is there), as ModemTrack.hasNr. */
  function hasNr(c, i) {
    return (c.rat && c.rat[i]) === 'N' || Boolean(c.nrrsrp && c.nrrsrp[i] != null);
  }

  /** The number [kind] picks of reading i and the technology its legend is of; NSA — the NR leg's, as the app's map. */
  function trackValue(c, i, kind) {
    const rat = (c.rat && c.rat[i]) || 'L';
    const leg = nsaLegOn() && rat === 'L' && c.nrrsrp && c.nrrsrp[i] != null;
    const pair = TRACK_COLUMNS[kind];
    if (pair) {
      const [own, nr] = pair;
      if (leg && c[nr] && c[nr][i] != null) return [c[nr][i], 'N'];
      return c[own] && c[own][i] != null ? [c[own][i], rat] : null;
    }
    if (leg) return [c.nrrsrp[i], 'N'];
    if (c.rsrp && c.rsrp[i] != null) return [c.rsrp[i], rat];
    return rat === 'G' && c.rssi && c.rssi[i] != null ? [c.rssi[i], rat] : null;
  }

  /** The level the map's [metric] is on a reading of [letter] (the series' L, N, W, G): 3G and 2G have their own. */
  function metricLevel(metric, letter) {
    if (metric === 'rsrp') return letter === 'W' ? 'RSCP' : letter === 'G' ? 'RXLEV' : 'RSRP';
    if (metric === 'rsrq') return letter === 'W' ? 'ECN0' : 'RSRQ';
    if (metric === 'sinr') return letter === 'G' ? 'C2I' : 'SINR';
    if (metric === 'rssi') return letter === 'G' ? 'RXLEV' : 'RSSI';
    return letter === 'G' ? 'GSM_TX_POWER' : 'TX_POWER';
  }

  /** A track's [value] ([number, letter]) in the colour of its technology's legend for [sim]. */
  function trackColor(metric, value, sim) {
    return legendColor(legendKey(metricLevel(metric, value[1]), RAT_NAMES[value[1]] || 'LTE'), value[0], sim);
  }

  /** A value's step colour by [limits]: at a limit on the better side; [worseUp] when more is worse. */
  function levelColor(v, limits, worseUp) {
    for (let k = 0; k < 4; k++) if (worseUp ? v <= limits[k] : v >= limits[k]) return STEP_COLORS[k];
    return STEP_COLORS[4];
  }

  function placeColor(c, at) {
    const i = nearestIndex(c, at);
    if (i < 0) return NO_DATA;
    if (metric === 'cell') {
      const cell = c.cell ? c.cell[i] : null;
      if (cell == null) return NO_DATA;
      if (!cellOrder) {
        cellOrder = new Map();
        for (const id of c.cell || []) if (id != null && !cellOrder.has(id)) cellOrder.set(id, cellOrder.size);
      }
      return CELL_COLORS[cellOrder.get(cell) % CELL_COLORS.length];
    }
    const value = trackValue(c, i, metric);
    return value ? trackColor(metric, value, dataSim) : NO_DATA;
  }

  /**
   * The track: where the phone has been by the moment in its colours, the way still ahead faint. Drawn again only when
   * the map moved or the moment passed another fix (and not more than eight times a second while playing).
   */
  function drawTrack() {
    if (!mapView || !points) return;
    const box = $('map');
    const canvas = $('track');
    const w = box.clientWidth;
    const h = box.clientHeight;
    const dpr = window.devicePixelRatio || 1;
    if (canvas.width !== Math.round(w * dpr) || canvas.height !== Math.round(h * dpr)) {
      canvas.width = Math.round(w * dpr);
      canvas.height = Math.round(h * dpr);
    }
    const ctx = canvas.getContext('2d');
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    ctx.clearRect(0, 0, w, h);
    const size = TILE * 2 ** mapView.z;
    const left = mapView.cx - w / 2;
    const top = mapView.cy - h / 2;
    const c = columns(dataSim);
    const played = upTo(pointTimes, moment);
    // Each fix's colour once for what the map shows (a zoom draws the track again every frame).
    const colorsKey = metric + '/' + dataSim + '/' + nsaLegOn() + '/' + (mapChoice.nrOnly === true);
    if (!trackColors || trackColors.key !== colorsKey || trackColors.c !== c || trackColors.order !== cellOrder) {
      const list = points.map((p) => placeColor(c, p.t));
      // NR only: a fix keeps its dot while the reading that colours it has NR; one with no reading near has none.
      const shown = mapChoice.nrOnly === true ? points.map((p) => {
        const i = nearestIndex(c, p.t);
        return i >= 0 && hasNr(c, i);
      }) : null;
      trackColors = { key: colorsKey, c, order: cellOrder, list, shown };
    }
    // While the last track fades out it keeps its colours and dots (swapTrack).
    const held = trackHeld || trackColors;
    const colors = held.list;
    const shown = held.shown;
    // At the log's first fix nothing is behind yet: the whole track in colour, as the app shows it before playing.
    const passed = played <= 1 ? points.length : played;
    // Ahead: each fix in its own colour darkened, a size smaller, under the
    // ones passed. Passed: its colour, no rim (as the app's: a rim makes a dense stretch look darker than a sparse one).
    for (let k = passed; k < points.length; k++) {
      if (shown && !shown[k]) continue;
      const x = points[k].x * size - left;
      const y = points[k].y * size - top;
      if (x < -6 || y < -6 || x > w + 6 || y > h + 6) continue;
      ctx.beginPath();
      ctx.arc(x, y, 2.8, 0, 2 * Math.PI);
      ctx.fillStyle = colors[k];
      ctx.fill();
      ctx.fillStyle = AHEAD_SHADE;
      ctx.fill();
    }
    for (let k = 0; k < passed; k++) {
      if (shown && !shown[k]) continue;
      const p = points[k];
      const x = p.x * size - left;
      const y = p.y * size - top;
      if (x < -6 || y < -6 || x > w + 6 || y > h + 6) continue;
      ctx.fillStyle = colors[k];
      ctx.beginPath();
      ctx.arc(x, y, 3.6, 0, 2 * Math.PI);
      ctx.fill();
    }
    ctx.globalAlpha = 1;
    if (mapChoice.handovers) drawHandovers(ctx, c, size, left, top, w, h, played, shown);
    if (mapChoice.values || mapChoice.down || mapChoice.up) drawLabels(ctx, c, size, left, top, w, h, shown);
    trackPlayed = played;
    trackDirty = false;
    trackDrawnAt = performance.now();
  }

  /** What darkens a fix still ahead: black over its colour, by half. */
  const AHEAD_SHADE = 'rgba(0, 0, 0, .5)';

  // ── The track's handovers (the app's «Handovers»): a ring on the fix of the reading a new serving cell first came in;
  // the ones still ahead faint, as their dots ──
  let handoverMarks = null;

  function handoversOf(c) {
    if (handoverMarks && handoverMarks.c === c) return handoverMarks.list;
    const list = [];
    let last = null;
    for (let i = 0; c && c.cell && i < c.cell.length; i++) {
      const cell = c.cell[i];
      if (cell == null) continue;
      if (last != null && cell !== last) {
        const k = Math.min(points.length - 1, Math.max(0, upTo(pointTimes, c.t[i]) - 1));
        if (points.length && (!list.length || list[list.length - 1] !== k)) list.push(k);
      }
      last = cell;
    }
    handoverMarks = { c, list };
    return list;
  }

  /** The rings over the fixes [shown] keeps (null: all); they are counted over every reading, as the app's. */
  function drawHandovers(ctx, c, size, left, top, w, h, played, shown) {
    const dark = matchMedia('(prefers-color-scheme: dark)').matches;
    ctx.save();
    for (const k of handoversOf(c)) {
      if (shown && !shown[k]) continue;
      const p = points[k];
      const x = p.x * size - left;
      const y = p.y * size - top;
      if (x < -10 || y < -10 || x > w + 10 || y > h + 10) continue;
      // As the app's marks (MapEngine: a white ring over a dark edge), a size up so that they are seen at a glance.
      const ahead = played > 1 && k >= played;
      ctx.beginPath();
      ctx.arc(x, y, 7.5, 0, 2 * Math.PI);
      if (ahead) {
        // The ring of one passed, darkened as the fixes ahead are.
        ctx.globalAlpha = 1;
        ctx.lineWidth = 1.6;
        ctx.strokeStyle = 'rgba(11, 15, 18, .55)';
        ctx.stroke();
        ctx.strokeStyle = 'rgba(255, 255, 255, .42)';
        ctx.stroke();
        continue;
      }
      ctx.globalAlpha = 1;
      ctx.lineWidth = 5;
      ctx.strokeStyle = 'rgba(11, 15, 18, .6)';
      ctx.stroke();
      ctx.lineWidth = 2.5;
      ctx.strokeStyle = '#FFFFFF';
      ctx.stroke();
    }
    ctx.restore();
  }

  // ── The labels beside the track (the app's «Labels»: Values, DL, UL): the fixes near each other on the screen
  // gathered into one label, the average of what it covers — the number the track is coloured by over the readings
  // that have it, a way's rate over the readings that moved data (0.1 Mbps or more); on a track coloured by cell, each
  // cell's name in the middle of its stretch ──
  const LABEL_CELL = 96;
  const MOVING_MBPS = 0.1;

  /** Over the fixes [shown] keeps (null: all): one left out ends its cell's stretch, so no name lands on the gap. */
  function drawLabels(ctx, c, size, left, top, w, h, shown) {
    if (!c) return;
    const look = getComputedStyle(document.documentElement);
    const ink = look.getPropertyValue('--ink').trim();
    const paper = look.getPropertyValue('--paper').trim();
    const texts = [];
    if (metric === 'cell') {
      if (!mapChoice.values) return;
      // A stretch of fixes on one cell: its name over the middle fix in sight.
      let from = 0;
      for (let k = 1; k <= points.length; k++) {
        const cellAt = (j) => {
          if (shown && !shown[j]) return null;
          const i = nearestIndex(c, points[j].t);
          return i >= 0 && c.cell ? c.cell[i] : null;
        };
        if (k < points.length && cellAt(k) === cellAt(from)) continue;
        const id = cellAt(from);
        const middle = points[Math.floor((from + k - 1) / 2)];
        const x = middle.x * size - left;
        const y = middle.y * size - top;
        if (id != null && x > 0 && y > 0 && x < w && y < h) {
          const i = nearestIndex(c, middle.t);
          const rat = RAT_NAMES[(c.rat || [])[i]] || 'LTE';
          texts.push([x, y, [{ text: cellText(rat, id, dataSim) }], k - from, points[from].t > moment]);
        }
        from = k;
      }
    } else {
      const [key, , unit, digits] = TRACK_METRICS.find(([k]) => k === metric);
      const bins = new Map();
      for (let k = 0; k < points.length; k++) {
        if (shown && !shown[k]) continue;
        const p = points[k];
        const x = p.x * size - left;
        const y = p.y * size - top;
        if (x < 0 || y < 0 || x > w || y > h) continue;
        const i = nearestIndex(c, p.t);
        if (i < 0) continue;
        const cell = Math.floor(x / LABEL_CELL) + ':' + Math.floor(y / LABEL_CELL);
        let bin = bins.get(cell);
        if (!bin) bins.set(cell, bin = { x: 0, y: 0, n: 0, v: 0, vn: 0, d: 0, dn: 0, u: 0, un: 0, first: Infinity });
        bin.first = Math.min(bin.first, p.t);
        bin.x += x;
        bin.y += y;
        bin.n++;
        const value = trackValue(c, i, key);
        if (value) {
          bin.v += value[0];
          bin.vn++;
        }
        const down = (c.down ? c.down[i] || 0 : 0) + (c.nrdown ? c.nrdown[i] || 0 : 0);
        const up = (c.up ? c.up[i] || 0 : 0) + (c.nrup ? c.nrup[i] || 0 : 0);
        if (down >= MOVING_MBPS) {
          bin.d += down;
          bin.dn++;
        }
        if (up >= MOVING_MBPS) {
          bin.u += up;
          bin.un++;
        }
      }
      for (const bin of bins.values()) {
        const lines = [];
        // The number a tenth with the true minus, its unit muted; the speeds on a line of their own, each with its mark.
        if (mapChoice.values && bin.vn) lines.push({ value: minus(number(Math.round(bin.v / bin.vn * 10) / 10, 1)), unit });
        const speed = { speed: true };
        if (mapChoice.down && bin.dn) speed.down = speedText(bin.d / bin.dn);
        if (mapChoice.up && bin.un) speed.up = speedText(bin.u / bin.un);
        if (speed.down != null || speed.up != null) lines.push(speed);
        if (lines.length) texts.push([bin.x / bin.n, bin.y / bin.n, lines, bin.n, bin.first > moment]);
      }
    }
    platesOf(ctx, texts, w, h);
  }

  /** A label's speed: a tenth under 10 Mbps, whole above, as the app's labels write it. */
  function speedText(mbps) {
    return mbps < 10 ? (Math.round(mbps * 10) / 10).toFixed(1) : String(Math.round(mbps));
  }

  /** A speed's mark (TrackLabels.mark): a ring, an arrow down or up its middle. */
  function speedMark(ctx, x, y, up, color) {
    const r = 4.75;
    ctx.save();
    ctx.strokeStyle = color;
    ctx.lineWidth = 1;
    ctx.lineCap = 'round';
    ctx.beginPath();
    ctx.arc(x, y, r - 0.5, 0, 2 * Math.PI);
    ctx.moveTo(x, y - r * 0.46);
    ctx.lineTo(x, y + r * 0.46);
    const tip = up ? y - r * 0.46 : y + r * 0.46;
    const back = up ? r * 0.34 : -r * 0.34;
    ctx.moveTo(x - r * 0.34, tip + back);
    ctx.lineTo(x, tip);
    ctx.lineTo(x + r * 0.34, tip + back);
    ctx.stroke();
    ctx.restore();
  }

  /**
   * The labels on their plates: each beside its place — above, under, right or left of it, the first that covers no
   * label put already (the ones over more of the track first) — or left out.
   */
  function platesOf(ctx, texts, w, h) {
    const dark = matchMedia('(prefers-color-scheme: dark)').matches;
    const ink = dark ? '#F2F5F8' : '#04080C';
    const muted = dark ? '#81878A' : '#636A6E';
    const plate = dark ? 'rgba(18, 23, 26, .9)' : 'rgba(255, 255, 255, .92)';
    const edge = dark ? 'rgba(255, 255, 255, .2)' : 'rgba(0, 0, 0, .14)';
    const down = dark ? '#5197C6' : '#144E77';
    const up = '#8B5CF6';
    const font = '12px "Nunito Sans", system-ui, sans-serif';
    const bold = '600 12px "Nunito Sans", system-ui, sans-serif';
    ctx.textBaseline = 'middle';
    ctx.textAlign = 'left';
    const taken = [];
    const LINE = 15;
    texts.sort((a, b) => (b[3] || 0) - (a[3] || 0));
    for (const [x, y, lines, , later] of texts) {
      // A line is pieces: [text, font, colour] or a mark [up].
      const width = (pieces) => pieces.reduce((sum, piece) => {
        if (piece.mark != null) return sum + 10.5;
        ctx.font = piece[1];
        return sum + ctx.measureText(piece[0]).width;
      }, 0);
      const shaped = lines.map((line) => {
        if (line.speed) {
          const pieces = [];
          if (line.down != null) pieces.push({ mark: false }, [' ' + line.down, bold, later ? muted : ink]);
          if (line.up != null) pieces.push(...(pieces.length ? [['   ', font, ink]] : []), { mark: true }, [' ' + line.up, bold, later ? muted : ink]);
          return pieces;
        }
        if (line.value != null) return [[line.value, bold, later ? muted : ink], [' ' + line.unit, font, muted]];
        return [[line.text, bold, later ? muted : ink]];
      });
      const bw = Math.ceil(Math.max(...shaped.map(width))) + 13;
      const bh = shaped.length * LINE + 6;
      const gap = 9;
      let box = null;
      for (const [bx, by] of [[x - bw / 2, y - gap - bh], [x - bw / 2, y + gap], [x + gap, y - bh / 2], [x - gap - bw, y - bh / 2]]) {
        if (bx < 2 || by < 2 || bx + bw > w - 2 || by + bh > h - 2) continue;
        if (taken.some((t) => bx < t[0] + t[2] + 3 && bx + bw + 3 > t[0] && by < t[1] + t[3] + 3 && by + bh + 3 > t[1])) continue;
        box = [bx, by, bw, bh];
        break;
      }
      if (!box) continue;
      taken.push(box);
      const [bx, by] = box;
      ctx.beginPath();
      ctx.roundRect(bx + 0.5, by + 0.5, bw - 1, bh - 1, 4);
      ctx.fillStyle = plate;
      ctx.fill();
      ctx.lineWidth = 0.75;
      ctx.strokeStyle = edge;
      ctx.stroke();
      shaped.forEach((pieces, n) => {
        let px = bx + 6.5;
        const py = by + 3 + LINE / 2 + n * LINE + 0.5;
        for (const piece of pieces) {
          if (piece.mark != null) {
            speedMark(ctx, px + 4.75, py, piece.mark, later ? muted : piece.mark ? up : down);
            px += 10.5;
            continue;
          }
          ctx.font = piece[1];
          ctx.fillStyle = piece[2];
          ctx.fillText(piece[0], px, py);
          px += ctx.measureText(piece[0]).width;
        }
      });
    }
  }

  // Another track in place of the one shown, as in the app (ModemMapPage's trackFade, there on a SIM switch, here on a
  // number's too): the shown one fades out in 150 ms, then the next fades in in 250 ms, both easing out. Only the
  // canvas's opacity changes; while it goes out it is drawn in its old colours.
  const TRACK_EASE = 'cubic-bezier(.33, 1, .68, 1)';
  const TRACK_OUT_MS = 150;
  const TRACK_IN_MS = 250;
  let trackHeld = null;
  let trackFadeTimer = 0;

  function swapTrack() {
    if (!mapView || !trackColors || !mapShown() || matchMedia('(prefers-reduced-motion: reduce)').matches) return;
    const canvas = $('track');
    // Switched again while going out: the one still shown keeps going out (the app's fade cut short comes back too).
    if (!trackHeld) trackHeld = trackColors;
    canvas.style.transition = 'opacity ' + TRACK_OUT_MS + 'ms ' + TRACK_EASE;
    canvas.style.opacity = '0';
    clearTimeout(trackFadeTimer);
    trackFadeTimer = setTimeout(() => {
      trackHeld = null;
      trackDirty = true;
      mapMoment(true);
      canvas.style.transition = 'opacity ' + TRACK_IN_MS + 'ms ' + TRACK_EASE;
      canvas.style.opacity = '1';
    }, TRACK_OUT_MS);
  }

  /** Where the phone was at [at]: between two fixes, as far along as the time between them. */
  function placeAt(at) {
    if (!points.length) return null;
    const i = upTo(pointTimes, at);
    if (i <= 0) return points[0];
    if (i >= points.length) return points[points.length - 1];
    const a = points[i - 1];
    const b = points[i];
    // A gap of minutes is not a straight drive: stay at the last fix.
    if (b.t - a.t > 60_000) return a;
    const f = (at - a.t) / Math.max(1, b.t - a.t);
    return { x: a.x + (b.x - a.x) * f, y: a.y + (b.y - a.y) * f, t: at };
  }

  /** The place at the moment (the app's «where I am» circle); following it, the map keeps it inside. */
  function mapMoment(force) {
    if (!mapView || !mapShown()) return;
    ensurePoints();
    const box = $('map');
    const w = box.clientWidth;
    const h = box.clientHeight;
    const here = placeAt(moment);
    if (here && following && !flight) {
      const size = TILE * 2 ** mapView.z;
      const x = here.x * size - (mapView.cx - w / 2);
      const y = here.y * size - (mapView.cy - h / 2);
      const seen = h - mapOver.top - mapOver.bottom;
      if (x < w * 0.2 || x > w * 0.8 || y < mapOver.top + seen * 0.2 || y > mapOver.top + seen * 0.75) {
        mapView = { z: mapView.z, cx: here.x * size, cy: here.y * size - overShift() };
        renderTiles();
      }
    }
    const played = upTo(pointTimes, moment);
    const now = performance.now();
    if (trackDirty || force || (played !== trackPlayed && (!playing || now - trackDrawnAt > 120))) drawTrack();
    const dpr = window.devicePixelRatio || 1;
    if (markerCanvas.width !== Math.round(w * dpr) || markerCanvas.height !== Math.round(h * dpr)) {
      markerCanvas.width = Math.round(w * dpr);
      markerCanvas.height = Math.round(h * dpr);
    }
    const ctx = markerCanvas.getContext('2d');
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    ctx.clearRect(0, 0, w, h);
    if (!here) return;
    const size = TILE * 2 ** mapView.z;
    const x = here.x * size - (mapView.cx - w / 2);
    const y = here.y * size - (mapView.cy - h / 2);
    const placeColor2 = getComputedStyle(document.documentElement).getPropertyValue('--place').trim();
    ctx.fillStyle = placeColor2;
    ctx.globalAlpha = 0.2;
    ctx.beginPath();
    ctx.arc(x, y, 16, 0, 2 * Math.PI);
    ctx.fill();
    ctx.globalAlpha = 1;
    ctx.beginPath();
    ctx.arc(x, y, 8, 0, 2 * Math.PI);
    ctx.fillStyle = '#FFFFFF';
    ctx.fill();
    ctx.beginPath();
    ctx.arc(x, y, 6, 0, 2 * Math.PI);
    ctx.fillStyle = placeColor2;
    ctx.fill();
  }

  /** The map at zoom [z] (any fraction of one), the point at ([mx], [my]) on it staying where it is. */
  function zoomAt(z, mx, my) {
    const box = $('map');
    const w = box.clientWidth;
    const h = box.clientHeight;
    z = Math.max(MIN_ZOOM, Math.min(MAX_ZOOM, z));
    if (Math.abs(z - mapView.z) < 1e-6) return;
    const factor = 2 ** (z - mapView.z);
    const wx = mapView.cx - w / 2 + mx;
    const wy = mapView.cy - h / 2 + my;
    mapView = { z, cx: wx * factor - (mx - w / 2), cy: wy * factor - (my - h / 2) };
    $('tip').hidden = true;
    renderTiles();
    mapMoment(true);
  }

  // ── A flight: the map taken to a view smoothly — «where I am», «the whole track» — the centre and the zoom together,
  // quick and eased out; a hand on the map (a drag, the wheel, a pinch) stops it where it is ──
  let flight = null;

  function flyTo(goal, ms) {
    if (!mapView || !goal) return;
    zoomGoal = null;
    stopFlight();
    const at = (v) => ({ z: v.z, x: v.cx / (TILE * 2 ** v.z), y: v.cy / (TILE * 2 ** v.z) });
    const from = at(mapView);
    const to = at(goal);
    // Round the world the short way.
    if (to.x - from.x > 0.5) to.x -= 1;
    else if (from.x - to.x > 0.5) to.x += 1;
    const put = (v) => {
      const size = TILE * 2 ** v.z;
      mapView = { z: v.z, cx: v.x * size, cy: v.y * size };
      $('tip').hidden = true;
      renderTiles();
      mapMoment(true);
    };
    const box = $('map');
    const world = TILE * 2 ** from.z;
    const u1 = Math.hypot(to.x - from.x, to.y - from.y) * world;
    if (matchMedia('(prefers-reduced-motion: reduce)').matches || (Math.abs(to.z - from.z) < 1e-6 && u1 < 1)) {
      put(to);
      return;
    }
    // GL JS's flyTo: w the width seen (in the first zoom's pixels), u the way gone along the line between the middles.
    const rho = 1.42;
    const rho2 = rho * rho;
    const w0 = Math.max(box.clientWidth, box.clientHeight) || 600;
    const w1 = w0 / 2 ** (to.z - from.z);
    const r = (i) => {
      const b = (w1 * w1 - w0 * w0 + (i ? -1 : 1) * rho2 * rho2 * u1 * u1) / (2 * (i ? w1 : w0) * rho2 * u1);
      return Math.log(Math.sqrt(b * b + 1) - b);
    };
    let wAt;
    let uAt;
    let S;
    if (u1 < 1) {
      // Only the zoom changes.
      const k = w1 < w0 ? -1 : 1;
      S = Math.abs(Math.log(w1 / w0)) / rho;
      wAt = (s) => Math.exp(k * rho * s);
      uAt = () => 0;
    } else {
      const r0 = r(0);
      S = (r(1) - r0) / rho;
      wAt = (s) => Math.cosh(r0) / Math.cosh(r0 + rho * s);
      uAt = (s) => (w0 * ((Math.cosh(r0) * Math.tanh(r0 + rho * s) - Math.sinh(r0)) / rho2)) / u1;
    }
    if (!Number.isFinite(S) || S <= 0) {
      put(to);
      return;
    }
    // GL JS takes S / 1.2 seconds; here quicker, [ms] the most for a short way, 0.9 s for the longest.
    const duration = Math.max(ms * 0.75, Math.min(900, 1000 * S / 2.4, ms * 1.6));
    const begun = performance.now();
    const step = (now) => {
      const t = Math.min(1, (now - begun) / duration);
      // CSS «ease» (GL JS's default for flyTo), as cubic-bezier(.25, .1, .25, 1).
      const e = easeCurve(t);
      const s = e * S;
      flight.frame = t < 1 ? requestAnimationFrame(step) : 0;
      if (t >= 1) {
        flight = null;
        put(to);
        return;
      }
      const u = uAt(s);
      put({ z: from.z + Math.log2(1 / wAt(s)), x: from.x + (to.x - from.x) * u, y: from.y + (to.y - from.y) * u });
    };
    flight = { frame: requestAnimationFrame(step) };
  }

  /** cubic-bezier(.25, .1, .25, 1) at [t]: the time's share found by a few Newton steps, then the progress. */
  function easeCurve(t) {
    const x1 = 0.25, y1 = 0.1, x2 = 0.25, y2 = 1;
    const bez = (a, b, s) => 3 * a * s * (1 - s) ** 2 + 3 * b * s * s * (1 - s) + s ** 3;
    let s = t;
    for (let i = 0; i < 6; i++) {
      const x = bez(x1, x2, s) - t;
      const dx = 3 * x1 * (1 - s) ** 2 + 6 * (x2 - x1) * s * (1 - s) + 3 * (1 - x2) * s * s;
      if (Math.abs(dx) < 1e-6) break;
      s = Math.max(0, Math.min(1, s - x / dx));
    }
    return bez(y1, y2, s);
  }

  function stopFlight() {
    if (!flight) return;
    cancelAnimationFrame(flight.frame);
    flight = null;
  }

  /** The place in the middle of what the map shows, at [z] (the zoom it is at when not given). */
  function viewOnPlace(z) {
    const here = placeAt(moment);
    if (!here || !mapView) return null;
    const zoom = z == null ? mapView.z : z;
    const size = TILE * 2 ** zoom;
    return { z: zoom, cx: here.x * size, cy: here.y * size - overShift() };
  }

  // A zoom asked (a wheel's turn, a button) is eased there over a few frames; asked again meanwhile, it goes on further.
  let zoomGoal = null;
  let zoomFrame = 0;
  let zoomLast = 0;

  /**
   * The map eased to zoom [z] around ([mx], [my]) — the middle when not given. Following the place, around the place:
   * it stays where it is on the map instead of being chased back to the middle.
   */
  function zoomTo(z, mx, my) {
    if (!mapView) return;
    stopFlight();
    const box = $('map');
    const here = following ? placeOnMap() : null;
    if (here) {
      mx = here.x;
      my = here.y;
    } else if (mx == null) {
      mx = box.clientWidth / 2;
      my = box.clientHeight / 2 + overShift();
    }
    zoomGoal = { z: Math.max(MIN_ZOOM, Math.min(MAX_ZOOM, z)), mx, my };
    if (!zoomFrame) {
      zoomLast = performance.now();
      zoomFrame = requestAnimationFrame(zoomStep);
    }
  }

  function zoomStep(now) {
    zoomFrame = 0;
    if (!zoomGoal || !mapView) return;
    const dt = Math.min(50, Math.max(1, now - zoomLast));
    zoomLast = now;
    if (following) {
      const here = placeOnMap();
      if (here) {
        zoomGoal.mx = here.x;
        zoomGoal.my = here.y;
      }
    }
    const left = zoomGoal.z - mapView.z;
    // Most of the way in a tenth of a second, whatever the frame rate.
    const z = Math.abs(left) < 0.004 ? zoomGoal.z : mapView.z + left * (1 - Math.exp(-dt / 55));
    zoomAt(z, zoomGoal.mx, zoomGoal.my);
    if (mapView.z === zoomGoal.z || Math.abs(zoomGoal.z - mapView.z) < 1e-6) {
      zoomGoal = null;
      return;
    }
    zoomFrame = requestAnimationFrame(zoomStep);
  }

  /** Where the zoom goes from: where an easing one is going, else where the map is. */
  function zoomFrom() {
    return zoomGoal ? zoomGoal.z : mapView.z;
  }

  /** The place at the moment on the map, in its pixels; null when there is none. */
  function placeOnMap() {
    if (!mapView || !points) return null;
    const here = placeAt(moment);
    if (!here) return null;
    const box = $('map');
    const size = TILE * 2 ** mapView.z;
    return { x: here.x * size - (mapView.cx - box.clientWidth / 2), y: here.y * size - (mapView.cy - box.clientHeight / 2) };
  }

  function nearestPoint(mx, my) {
    const box = $('map');
    const size = TILE * 2 ** mapView.z;
    const left = mapView.cx - box.clientWidth / 2;
    const top = mapView.cy - box.clientHeight / 2;
    let best = null;
    let bestD = 100;
    const shown = (trackHeld || trackColors || {}).shown;
    for (let k = 0; k < points.length; k++) {
      if (shown && !shown[k]) continue;
      const p = points[k];
      const dx = p.x * size - left - mx;
      const dy = p.y * size - top - my;
      const d = dx * dx + dy * dy;
      if (d < bestD) {
        bestD = d;
        best = { p, x: p.x * size - left, y: p.y * size - top };
      }
    }
    return best;
  }

  function tip(found) {
    const box = $('tip');
    if (!found) {
      box.hidden = true;
      return;
    }
    const c = columns(dataSim);
    box.replaceChildren(...readingLines(c, nearestIndex(c, found.p.t), found.p.t, metric));
    box.style.left = found.x + 'px';
    box.style.top = found.y + 'px';
    box.classList.remove('below');
    box.hidden = false;
    // Under the head (the map runs on under it), it goes below the dot.
    if (found.y - box.offsetHeight - 12 < mapOver.top + 4) box.classList.add('below');
  }

  /**
   * A dot's tip, the map's and Indoor's: when ([at]), then of reading [i] of [c] (−1: none) the number [kind] colours by
   * (RSRP for the cells) and the cell.
   */
  function readingLines(c, i, at, kind) {
    const lines = [el('b', null, clock(at))];
    const line = (name, text) => {
      const span = el('span');
      span.append(el('i', null, name), text);
      lines.push(span);
    };
    if (i >= 0) {
      const [key, label, unit, digits] = TRACK_METRICS.find(([k]) => k === (kind === 'cell' ? 'rsrp' : kind));
      const value = trackValue(c, i, key);
      const rat = RAT_NAMES[(c.rat || [])[i]] || null;
      // NSA: the number of the NR leg beside the LTE anchor, the cell the anchor.
      if (value) line(value[1] === 'N' && rat === 'LTE' ? label + ' · NR leg' : label, number(value[0], digits) + ' ' + unit);
      if (c.cell && c.cell[i] != null) line((rat ? rat + ' ' : '') + cellLabel(rat || 'LTE'), cellText(rat || 'LTE', c.cell[i], dataSim));
    } else {
      lines.push(el('span', null, 'No reading here'));
    }
    return lines;
  }

  function setFollowing(on, fly) {
    following = on;
    $('m-follow').setAttribute('aria-pressed', String(on));
    if (!on) return;
    // From the button: the map flies to the place; else it is kept inside as the player goes.
    if (fly) flyTo(viewOnPlace(Math.max(16, mapView ? mapView.z : 16)), 450);
    else mapMoment(true);
  }

  function wireMap() {
    const box = $('map');
    const pointers = new Map();
    let drag = null;
    let pinch = null;
    let pending = 0;
    const later = () => {
      if (pending) return;
      pending = requestAnimationFrame(() => {
        pending = 0;
        renderTiles();
        mapMoment(true);
      });
    };
    // Where on the map, whatever element under the pointer took the event.
    const at = (e) => {
      const r = box.getBoundingClientRect();
      return { x: e.clientX - r.left, y: e.clientY - r.top };
    };
    const letGo = () => {
      pointers.clear();
      drag = null;
      pinch = null;
    };
    box.addEventListener('pointerdown', (e) => {
      if (e.target.closest('button, a') || !mapView) return;
      // The main button only: a right click's menu takes the release (macOS), and the map would go on being dragged.
      if (e.pointerType === 'mouse' && e.button !== 0) return;
      zoomGoal = null;
      stopFlight();
      try {
        box.setPointerCapture(e.pointerId);
      } catch (_) {
        // A pointer the browser has already let go of.
      }
      pointers.set(e.pointerId, at(e));
      if (pointers.size === 1) drag = { x: e.clientX, y: e.clientY, lx: e.clientX, ly: e.clientY, moved: 0 };
      if (pointers.size === 2) {
        const [a, b] = [...pointers.values()];
        pinch = { d: Math.hypot(a.x - b.x, a.y - b.y), x: (a.x + b.x) / 2, y: (a.y + b.y) / 2 };
        drag = null;
      }
    });
    box.addEventListener('pointermove', (e) => {
      if (!mapView) return;
      // No button held, yet a drag: its release never came here (another window, a menu) — it is over.
      if (e.pointerType === 'mouse' && !e.buttons && pointers.size) letGo();
      if (pointers.has(e.pointerId)) pointers.set(e.pointerId, at(e));
      if (pinch && pointers.size === 2) {
        const [a, b] = [...pointers.values()];
        const d = Math.hypot(a.x - b.x, a.y - b.y);
        if (d > 0 && Math.abs(Math.log2(d / pinch.d)) > 0.002) {
          if (following) setFollowing(false);
          zoomAt(mapView.z + Math.log2(d / pinch.d), (a.x + b.x) / 2, (a.y + b.y) / 2);
          pinch.d = d;
        }
        return;
      }
      if (drag) {
        drag.moved = Math.max(drag.moved, Math.abs(e.clientX - drag.x) + Math.abs(e.clientY - drag.y));
        if (drag.moved > 4) {
          if (following) setFollowing(false);
          // From the last move, not from the press: a zoom in between (the wheel under a held button) keeps its place.
          mapView = { z: mapView.z, cx: mapView.cx - (e.clientX - drag.lx), cy: mapView.cy - (e.clientY - drag.ly) };
          drag.lx = e.clientX;
          drag.ly = e.clientY;
          tip(null);
          later();
        }
        return;
      }
      if (e.pointerType === 'mouse' && points) {
        const p = at(e);
        tip(nearestPoint(p.x, p.y));
      }
    });
    const up = (e) => {
      pointers.delete(e.pointerId);
      if (pointers.size < 2) pinch = null;
      if (drag && drag.moved < 5 && e.type === 'pointerup' && points) {
        const p = at(e);
        const found = nearestPoint(p.x, p.y);
        if (found) {
          pause();
          setMoment(found.p.t);
          tip(found);
        }
      }
      if (!pointers.size) drag = null;
    };
    box.addEventListener('pointerup', up);
    box.addEventListener('pointercancel', up);
    box.addEventListener('lostpointercapture', up);
    box.addEventListener('pointerleave', (e) => { if (e.pointerType === 'mouse' && !drag) tip(null); });
    // A turn of a mouse wheel (100 px) zooms in or out by some 0.4 of a step, eased; a trackpad's two fingers as far as
    // they go, a pinch on it (a wheel with Ctrl) faster. Never more than ¾ of a step for one event.
    box.addEventListener('wheel', (e) => {
      if (!mapView) return;
      e.preventDefault();
      const px = e.deltaY * (e.deltaMode === 1 ? 33 : e.deltaMode === 2 ? 600 : 1);
      const dz = Math.max(-0.75, Math.min(0.75, -px / (e.ctrlKey ? 90 : 250)));
      const r = box.getBoundingClientRect();
      zoomTo(zoomFrom() + dz, e.clientX - r.left, e.clientY - r.top);
    }, { passive: false });
    box.addEventListener('dblclick', (e) => {
      if (!mapView) return;
      const r = box.getBoundingClientRect();
      zoomTo(Math.round(zoomFrom()) + 1, e.clientX - r.left, e.clientY - r.top);
    });
    $('m-in').addEventListener('click', () => { if (mapView) zoomTo(Math.round(zoomFrom()) + 1); });
    $('m-out').addEventListener('click', () => { if (mapView) zoomTo(Math.round(zoomFrom()) - 1); });
    $('m-layers').addEventListener('click', () => toggleStylePanel());
    darkScheme.addEventListener('change', () => {
      applyBase();
      if (!$('mapstyles').hidden) buildStylePanel();
    });
    $('m-follow').addEventListener('click', () => setFollowing(!following, true));
    $('m-fit').addEventListener('click', () => {
      setFollowing(false);
      flyTo(fitView(), 650);
    });
  }

  // ── The map's legend, as the app's TrackLegend: the number picked on its header — a tap lists the numbers, each with
  // its legend's colours in a strip — then what the colours mean (the cells in theirs), the handovers' ring, the speeds'
  // marks; folded (kept), the header alone ──
  let legendPicking = false;
  const LEGEND_CHEVRON = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="m6 15 6-6 6 6"/></svg>';
  const LEGEND_FOLD = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M9 6h11M9 12h11M9 18h11"/><circle cx="4.5" cy="6" r="1"/><circle cx="4.5" cy="12" r="1"/><circle cx="4.5" cy="18" r="1"/></svg>';
  const LEGEND_CHECK = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.4" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="m5 12.5 4.5 4.5L19 7.5"/></svg>';
  const MAX_LEGEND_CELLS = 8;

  /** The technology the SIM is on at the moment (the legends are the serving cell's): its reading's letter. */
  function legendLetter() {
    const c = columns(dataSim);
    const i = c && c.t.length ? Math.max(0, upTo(c.t, moment) - 1) : -1;
    return i >= 0 && c.rat && c.rat[i] ? c.rat[i] : 'L';
  }

  /** A number's name and unit as the modem's pages write them for the technology (NR's «SS-RSRP»); the cells' «Cell». */
  function metricName(key, letter) {
    if (key === 'cell') return ['Cell', null];
    const entry = LEGEND_KEYS[legendKey(metricLevel(key, letter), RAT_NAMES[letter] || 'LTE')];
    return entry ? [entry[2], entry[3] || null] : [key.toUpperCase(), null];
  }

  function pickMetric(key) {
    if (key !== metric) swapTrack();
    metric = key;
    cellOrder = null;
    trackDirty = true;
    legendPicking = false;
    mapMoment(true);
    mapLegend();
  }

  function speedSvg(up, color) {
    const tip = up ? 'M9 7.5 12 4.5 15 7.5' : 'M9 16.5 12 19.5 15 16.5';
    return '<svg viewBox="0 0 24 24" fill="none" stroke="' + color + '" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><circle cx="12" cy="12" r="10"/><path d="M12 6.5v11M' + tip.slice(1) + '"/></svg>';
  }

  function mapLegend() {
    if (!hasMap) return;
    let cells = null;
    if (metric === 'cell') {
      // The newest cells first, in their colours on the track; the rest counted.
      const c = columns(dataSim);
      const order = [];
      const seen = new Set();
      for (let i = (c && c.cell ? c.cell.length : 0) - 1; i >= 0; i--) {
        const id = c.cell[i];
        if (id == null || seen.has(id)) continue;
        seen.add(id);
        order.push([id, RAT_NAMES[(c.rat || [])[i]] || 'LTE']);
      }
      if (!cellOrder && c && c.cell) {
        cellOrder = new Map();
        for (const id of c.cell) if (id != null && !cellOrder.has(id)) cellOrder.set(id, cellOrder.size);
      }
      cells = order.map(([id, rat]) => [CELL_COLORS[cellOrder.get(id) % CELL_COLORS.length], cellText(rat, id, dataSim)]);
    }
    trackLegend($('maplegend'), {
      metric,
      picking: legendPicking,
      folded: mapChoice.legendFolded,
      what: 'What colours the track',
      cells,
      onPicking: () => {
        legendPicking = !legendPicking;
        mapLegend();
      },
      onFold: () => {
        mapChoice.legendFolded = !mapChoice.legendFolded;
        store('efira.mlog.map', mapChoice);
        legendPicking = false;
        mapLegend();
      },
      onPick: pickMetric,
      more: (line, lines) => {
        if (mapChoice.handovers) line(null, 'Handover', 'muted ring');
        if (mapChoice.down || mapChoice.up) {
          const dark = matchMedia('(prefers-color-scheme: dark)').matches;
          const row = el('div', 'tl-line muted');
          const ways = [];
          if (mapChoice.down) ways.push([false, dark ? '#5197C6' : '#144E77', 'DL']);
          if (mapChoice.up) ways.push([true, '#8B5CF6', 'UL']);
          for (const [up, color, name] of ways) {
            row.insertAdjacentHTML('beforeend', speedSvg(up, color));
            row.append(el('span', 'w', name));
          }
          row.append(el('span', null, 'Mbps'));
          lines.append(row);
        }
      },
    });
  }

  /**
   * The app's TrackLegend into [box] (the map's, Indoor's): the number [s.metric] on its header — a tap lists them
   * ([s.picking]) — then what the colours mean ([s.cells]: [colour, name], the newest first, for the cells; [s.more]
   * adds the box's own lines); [s.folded], the header alone.
   */
  function trackLegend(box, s) {
    const wasH = box.offsetHeight;
    const wasW = box.offsetWidth;
    const letter = legendLetter();
    const [title, unit] = metricName(s.metric, letter);
    const head = el('div', 'tl-head');
    const pick = el('button', 'tl-pick');
    pick.type = 'button';
    pick.setAttribute('aria-expanded', String(s.picking));
    pick.title = s.what;
    pick.append(el('b', null, title));
    if (unit) pick.append(el('small', null, unit));
    pick.append(el('span', 'sp'));
    pick.insertAdjacentHTML('beforeend', LEGEND_CHEVRON);
    pick.addEventListener('click', s.onPicking);
    const fold = el('button', 'tl-fold');
    fold.type = 'button';
    fold.setAttribute('aria-pressed', String(!s.folded));
    fold.setAttribute('aria-label', s.folded ? 'Show the legend' : 'Fold the legend');
    fold.title = s.folded ? 'Show what the colours mean' : 'Fold the legend';
    fold.innerHTML = LEGEND_FOLD;
    fold.addEventListener('click', s.onFold);
    head.append(pick, fold);
    const parts = [head];
    if (s.picking) {
      const list = el('div', 'tl-choices');
      for (const [key] of TRACK_METRICS) {
        const choice = el('button', 'tl-choice');
        choice.type = 'button';
        choice.setAttribute('aria-pressed', String(key === s.metric));
        choice.append(el('span', 'nm', metricName(key, letter)[0]));
        const strip = el('span', 'strip');
        const colors = key === 'cell' ? CELL_COLORS.slice(0, 5) : rangeWords(legendKey(metricLevel(key, letter), RAT_NAMES[letter] || 'LTE'), dataSim).map(([color]) => color);
        for (const color of colors) {
          const i = el('i');
          i.style.setProperty('--c', color);
          strip.append(i);
        }
        const ck = el('span', 'ck');
        if (key === s.metric) ck.innerHTML = LEGEND_CHECK;
        choice.append(strip, ck);
        choice.addEventListener('click', () => s.onPick(key));
        list.append(choice);
      }
      parts.push(list);
    } else if (!s.folded) {
      const lines = el('div', 'tl-lines');
      const line = (color, text, cls) => {
        const row = el('div', 'tl-line' + (cls ? ' ' + cls : ''));
        const dot = el('i');
        if (color) dot.style.setProperty('--c', color);
        row.append(dot, el('span', null, text));
        lines.append(row);
      };
      if (s.metric === 'cell') {
        const cells = s.cells || [];
        for (const [color, text] of cells.slice(0, MAX_LEGEND_CELLS)) line(color, text);
        if (cells.length > MAX_LEGEND_CELLS) line(null, (cells.length - MAX_LEGEND_CELLS) + ' more', 'muted');
        if (!cells.length) line(null, 'No cells', 'muted');
      } else {
        for (const [color, text] of rangeWords(legendKey(metricLevel(s.metric, letter), RAT_NAMES[letter] || 'LTE'), dataSim)) line(color, text);
      }
      if (s.more) s.more(line, lines);
      parts.push(lines);
    }
    box.classList.toggle('picking', s.picking);
    box.replaceChildren(...parts);
    // Its size changing as the app's animateContentSize: 160 ms.
    if (wasH && box.animate && !matchMedia('(prefers-reduced-motion: reduce)').matches) {
      const h = box.offsetHeight;
      const w = box.offsetWidth;
      if (Math.abs(h - wasH) > 1 || Math.abs(w - wasW) > 1) {
        for (const running of box.getAnimations()) running.cancel();
        box.animate([{ height: wasH + 'px', width: wasW + 'px' }, { height: h + 'px', width: w + 'px' }], { duration: 160, easing: 'cubic-bezier(.2, 0, 0, 1)' });
      }
    }
  }
  // The list of numbers put away by a click elsewhere, or Escape.
  document.addEventListener('pointerdown', (e) => {
    if (legendPicking && !e.target.closest('#maplegend')) {
      legendPicking = false;
      mapLegend();
    }
  });
  document.addEventListener('keydown', (e) => {
    if (e.key === 'Escape' && legendPicking) {
      e.stopImmediatePropagation();
      legendPicking = false;
      mapLegend();
    }
  }, true);

  // ── «Map style»: the app's «Layers» — the base maps three a row, the light or dark version, names over imagery ──
  let panelTimer = 0;

  /** The layers panel shown or put away, as the app's popovers come and go (fade and grow from 95 %, 160 ms). */
  function toggleStylePanel(open) {
    const panel = $('mapstyles');
    const shown = !panel.hidden && panel.classList.contains('open');
    const show = open == null ? !shown : open;
    clearTimeout(panelTimer);
    if (show) {
      buildStylePanel();
      panel.hidden = false;
      void panel.offsetWidth;
      panel.classList.add('open');
    } else {
      panel.classList.remove('open');
      panelTimer = setTimeout(() => { panel.hidden = true; }, 170);
    }
    $('m-layers').setAttribute('aria-expanded', String(show));
  }

  function pickStyle(change) {
    Object.assign(mapChoice, change);
    store('efira.mlog.map', mapChoice);
    applyBase();
    mapMoment(true);
    buildStylePanel();
  }

  function buildStylePanel() {
    const panel = $('mapstyles');
    // What each switch, chip and choice was: drawn anew, they go from there to what they are now (the switches slide).
    const was = new Map([...panel.querySelectorAll('[data-k]')].map((n) => [n.dataset.k, ['aria-checked', 'aria-pressed', 'aria-disabled'].map((a) => n.getAttribute(a))]));
    const style = mapStyle();
    const grid = el('div', 'styles');
    for (const choice of MAP_STYLES) {
      const button = el('button', 'style');
      button.type = 'button';
      button.dataset.k = 'style-' + choice.key;
      button.setAttribute('aria-pressed', String(choice === style));
      const thumb = el('span', 'thumb');
      const img = el('img');
      img.alt = '';
      img.referrerPolicy = choice.referrer || 'origin';
      img.decoding = 'async';
      img.src = tileUrl(choice.thumb, KYIV.z, KYIV.x, KYIV.y);
      // The dark versions pictured as the map would show them: OSM's tile turned dark (OpenFreeMap's stands in, too).
      if (choice.variants && styleDark(choice)) img.className = 'dark';
      thumb.append(img);
      button.append(thumb, el('span', 'name', choice.name));
      button.addEventListener('click', () => pickStyle({ style: choice.key }));
      grid.append(button);
    }
    const parts = [el('h4', null, 'Map style'), grid];
    if (style.variants) {
      const seg = el('div', 'seg variants');
      for (const [key, label] of [['auto', 'Auto'], ['light', 'Light'], ['dark', 'Dark']]) {
        const button = el('button', null, label);
        button.type = 'button';
        button.dataset.k = 'variant-' + key;
        button.setAttribute('aria-pressed', String(mapChoice.variant === key));
        button.addEventListener('click', () => pickStyle({ variant: key }));
        seg.append(button);
      }
      parts.push(seg);
    }
    if (style.satellite) {
      const toggle = el('button', 'toggle');
      toggle.type = 'button';
      toggle.setAttribute('role', 'switch');
      toggle.setAttribute('aria-checked', String(Boolean(mapChoice.labels)));
      toggle.setAttribute('aria-label', 'City and street labels');
      toggle.dataset.k = 'labels';
      toggle.append(el('span', null, 'City and street labels'), el('i'));
      toggle.addEventListener('click', () => pickStyle({ labels: !mapChoice.labels }));
      parts.push(toggle);
    }
    // The track's own: handovers, the labels beside it, NR only, the NR leg's numbers in NSA. [off]: held at [on] by
    // another choice (aria-disabled is always set, so the fade has a state to start from when the panel is drawn anew).
    const own = (label, key, on = mapChoice[key] !== false, off = false) => {
      const toggle = el('button', 'toggle');
      toggle.type = 'button';
      toggle.setAttribute('role', 'switch');
      toggle.setAttribute('aria-checked', String(on));
      toggle.setAttribute('aria-disabled', String(off));
      toggle.disabled = off;
      toggle.dataset.k = key;
      toggle.append(el('span', null, label), el('i'));
      toggle.addEventListener('click', () => trackChoice({ [key]: mapChoice[key] === false }));
      return toggle;
    };
    const labels = el('div', 'tlabels');
    labels.append(el('span', null, 'Labels'));
    for (const [key, name] of [['values', 'Values'], ['down', 'DL'], ['up', 'UL']]) {
      const chip = el('button', 'chip', name);
      chip.type = 'button';
      chip.dataset.k = key;
      chip.setAttribute('aria-pressed', String(!!mapChoice[key]));
      chip.addEventListener('click', () => trackChoice({ [key]: !mapChoice[key] }));
      labels.append(chip);
    }
    // NR only colours NSA by its leg, so that switch is held on.
    const nrOnly = mapChoice.nrOnly === true;
    parts.push(el('hr', 'ms-line'), own('Handovers', 'handovers'), labels, own('5G only', 'nrOnly', nrOnly),
      own('5G signal in NSA', 'nsaLeg', nsaLegOn(), nrOnly));
    panel.replaceChildren(...parts);
    const moved = [];
    for (const node of panel.querySelectorAll('[data-k]')) {
      const before = was.get(node.dataset.k);
      if (!before) continue;
      ['aria-checked', 'aria-pressed', 'aria-disabled'].forEach((attr, i) => {
        const now = node.getAttribute(attr);
        if (now != null && before[i] != null && before[i] !== now) {
          node.setAttribute(attr, before[i]);
          moved.push([node, attr, now]);
        }
      });
    }
    if (moved.length) {
      void panel.offsetWidth;
      for (const [node, attr, now] of moved) node.setAttribute(attr, now);
    }
  }

  /** A choice of the track's: kept with the base map's, the track drawn again (its colours too for the NR leg). */
  function trackChoice(change) {
    // NR only changes dots along the whole track: swapped in with the SIM switch's fade.
    if ('nrOnly' in change && change.nrOnly !== (mapChoice.nrOnly === true)) swapTrack();
    Object.assign(mapChoice, change);
    store('efira.mlog.map', mapChoice);
    if ('nsaLeg' in change || 'nrOnly' in change) {
      trackColors = null;
      stripCache = null;
      indoorChanged();
      changed();
    }
    trackDirty = true;
    mapMoment(true);
    buildStylePanel();
  }

  // Closed by a click anywhere else, or Escape.
  document.addEventListener('pointerdown', (e) => {
    const panel = $('mapstyles');
    if (!panel.hidden && !e.target.closest('#mapstyles, #m-layers')) toggleStylePanel(false);
  });
  document.addEventListener('keydown', (e) => {
    if (e.key === 'Escape' && !$('mapstyles').hidden) {
      e.stopImmediatePropagation();
      toggleStylePanel(false);
      $('m-layers').focus();
    }
  }, true);

  // ── Indoor: a walk on its floor plan, as the app's IndoorPage holds it at a moment of a log — the plan, the way from
  // pin to pin, the readings on it in the track's colours (placed by the app's IndoorWalk.dots in the worker: between
  // two pins along the straight way, by their time), the pins numbered, the moment on the way; a dot puts the player
  // there. Which walk: the one the moment is in, else the last begun before it, else the first (the app's held page). ──
  const inChoice = Object.assign({ legendFolded: false, pins: true, metric: 'rsrp' }, stored('efira.mlog.indoor'));
  // The number the dots are coloured by: Indoor's own, kept as the app keeps its indoorMetric; RSRP at first.
  let inMetric = TRACK_METRICS.some(([key]) => key === inChoice.metric) ? inChoice.metric : 'rsrp';
  let inPicking = false;
  // Each plan's place on the screen ([scale] px of the page a px of the plan, its corner at [ox], [oy]), kept while the
  // log is open; [fitted] while the hand has not moved it (a resize fits it again).
  const inViews = new Map();
  let inDotsCache = null;
  let inShownWalk = -1;
  let inShownLetter = '';
  let inPassed = -1;
  let inDrawnAt = 0;
  let inDirty = true;
  let inFrame = 0;
  let inFlight = 0;
  let inWired = false;
  let inSize = { w: 0, h: 0 };

  function indoorWalks() {
    return hasIndoor ? series.indoor.walks : [];
  }

  function inWalkIndex() {
    const walks = indoorWalks();
    let before = -1;
    for (let k = 0; k < walks.length; k++) {
      const walk = walks[k];
      if (moment >= walk.from && (walk.to == null || moment < walk.to)) return k;
      if (walk.from <= moment) before = k;
    }
    return before >= 0 ? before : walks.length ? 0 : -1;
  }

  /** Plan [k] with its picture: the log's own bytes turned into a bitmap the first time it is shown. */
  function inPlan(k) {
    const plan = series.indoor.plans[k];
    if (!plan.state) {
      plan.state = 'loading';
      try {
        const raw = atob(plan.image);
        const bytes = new Uint8Array(raw.length);
        for (let i = 0; i < raw.length; i++) bytes[i] = raw.charCodeAt(i);
        plan.image = null;
        createImageBitmap(new Blob([bytes], { type: plan.type })).then((bitmap) => {
          plan.bitmap = bitmap;
          plan.state = 'ready';
          inRedraw();
        }, () => {
          plan.state = 'failed';
          inRedraw();
        });
      } catch (e) {
        plan.state = 'failed';
      }
    }
    return plan;
  }

  /**
   * The readings of walk [k] for the SIM shown: where on the plan, when, their colours — by Indoor's number on the
   * SIM's legend of the technology each was measured on, as the map's track; the cells by the order they first served
   * on this walk (the app's walkCells).
   */
  function inDots(k) {
    const c = columns(dataSim);
    const nrOnly = mapChoice.nrOnly === true;
    const key = k + '/' + dataSim + '/' + inMetric + '/' + nsaLegOn() + '/' + nrOnly;
    if (inDotsCache && inDotsCache.key === key && inDotsCache.c === c) return inDotsCache;
    const walk = indoorWalks()[k];
    const raw = (c && walk && walk.dots[String(dataSim)]) || [];
    const cells = new Map();
    for (const [i] of raw) {
      const id = c.cell ? c.cell[i] : null;
      if (id != null && !cells.has(id)) cells.set(id, { order: cells.size, rat: RAT_NAMES[(c.rat || [])[i]] || 'LTE' });
    }
    const colorOf = (i) => {
      if (inMetric === 'cell') {
        const id = c.cell ? c.cell[i] : null;
        return id == null ? NO_DATA : CELL_COLORS[cells.get(id).order % CELL_COLORS.length];
      }
      const value = trackValue(c, i, inMetric);
      return value ? trackColor(inMetric, value, dataSim) : NO_DATA;
    };
    // Cells are ordered over every reading above, so their colours stay put when NR only hides some dots.
    const list = (nrOnly ? raw.filter(([i]) => hasNr(c, i)) : raw).map(([i, x, y]) => ({ i, x, y, t: c.t[i], color: colorOf(i) }));
    inDotsCache = { key, c, list, times: list.map((d) => d.t), cells };
    return inDotsCache;
  }

  /** Where the phone was at [at] by the walk's pins: on the way between the two around it; null outside them (IndoorWalk.placeAt). */
  function inPlaceAt(walk, at) {
    const pins = walk.pins;
    if (!pins.length || at < pins[0][0] || at > pins[pins.length - 1][0]) return null;
    for (let leg = 0; leg < pins.length - 1; leg++) {
      const from = pins[leg];
      const to = pins[leg + 1];
      if (at > to[0]) continue;
      const span = to[0] - from[0];
      const share = span > 0 ? (at - from[0]) / span : 0;
      return [from[1] + (to[1] - from[1]) * share, from[2] + (to[2] - from[2]) * share];
    }
    const last = pins[pins.length - 1];
    return [last[1], last[2]];
  }

  /** The plan's place on the screen, fitted the first time: the whole plan, a little room round it (the app's PlanView.fit). */
  function inView(k) {
    if (k < 0) return null;
    const planAt = indoorWalks()[k].plan;
    let view = inViews.get(planAt);
    if (!view) {
      view = { scale: 1, ox: 0, oy: 0, fit: 1, fitted: true };
      inViews.set(planAt, view);
      inFitView(view, series.indoor.plans[planAt]);
    }
    return view;
  }

  function inFitView(view, plan) {
    const { w, h } = inSize;
    if (!w || !h || !plan.w || !plan.h) return;
    view.fit = Math.min(w / plan.w, h / plan.h) * 0.92;
    view.scale = view.fit;
    view.ox = (w - plan.w * view.scale) / 2;
    view.oy = (h - plan.h * view.scale) / 2;
    view.fitted = true;
  }

  function inScreen(view, x, y) {
    return [view.ox + x * view.scale, view.oy + y * view.scale];
  }

  /** The Indoor tab shown: its parts wired, the walk of the moment drawn. */
  function showIndoor() {
    wireIndoor();
    inMeasure();
    inShownWalk = -1;
    inMoment(true);
  }

  function inMeasure() {
    const box = $('inbox');
    inSize = { w: box.clientWidth, h: box.clientHeight };
  }

  /** The moment moved (or [force]: anything else changed): the walk of it, its dots passed, the place on the way. */
  function inMoment(force) {
    if (tab !== 'in' || !hasIndoor) return;
    const k = inWalkIndex();
    if (k !== inShownWalk) {
      inShownWalk = k;
      inDirty = true;
      inTip(null);
      inHeader();
      inLegend();
    } else if (legendLetter() !== inShownLetter && inMetric !== 'cell') {
      inLegend();
    }
    const shown = k >= 0 ? inDots(k) : null;
    const passed = shown ? upTo(shown.times, moment) : 0;
    const now = performance.now();
    if (inDirty || force || (passed !== inPassed && (!playing || now - inDrawnAt > 120))) inDraw();
    inMark();
  }

  /** Drawn again at the next frame (a drag, a zoom, a picture come in). */
  function inRedraw() {
    inDirty = true;
    if (inFrame) return;
    inFrame = requestAnimationFrame(() => {
      inFrame = 0;
      inMoment(false);
    });
  }

  function inCanvas(id) {
    const canvas = $(id);
    const dpr = window.devicePixelRatio || 1;
    const { w, h } = inSize;
    if (canvas.width !== Math.round(w * dpr) || canvas.height !== Math.round(h * dpr)) {
      canvas.width = Math.round(w * dpr);
      canvas.height = Math.round(h * dpr);
    }
    const ctx = canvas.getContext('2d');
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    ctx.clearRect(0, 0, w, h);
    return ctx;
  }

  /**
   * The plan and the walk over it (the app's drawWalk), at sizes of the screen whatever the zoom: the way from pin to
   * pin, the readings on it — those still ahead of the moment in their colour darkened and a size smaller, as the map's
   * track; at the walk's start all in colour — and the pins with their numbers on the accent.
   */
  function inDraw() {
    inDirty = false;
    inDrawnAt = performance.now();
    const ctx = inCanvas('in-plan');
    const k = inShownWalk;
    const say = $('in-say');
    if (k < 0) {
      say.textContent = 'This log has no floor plan';
      say.hidden = false;
      return;
    }
    const walk = indoorWalks()[k];
    const plan = inPlan(walk.plan);
    const view = inView(k);
    say.hidden = plan.state !== 'failed' && plan.state !== 'loading';
    say.textContent = plan.state === 'failed' ? 'The plan’s picture could not be read' : 'Opening the plan…';
    if (plan.state !== 'ready') return;
    ctx.imageSmoothingEnabled = true;
    ctx.imageSmoothingQuality = 'high';
    ctx.drawImage(plan.bitmap, view.ox, view.oy, plan.w * view.scale, plan.h * view.scale);
    const pins = walk.pins.map((p) => inScreen(view, p[1], p[2]));
    // The way: dark over a white halo, so that it shows on any plan.
    ctx.lineCap = 'round';
    ctx.lineJoin = 'round';
    for (const [color, width] of [['rgba(255, 255, 255, .85)', 3.5], ['rgba(31, 30, 29, .8)', 1.5]]) {
      if (pins.length < 2) break;
      ctx.beginPath();
      ctx.moveTo(pins[0][0], pins[0][1]);
      for (let p = 1; p < pins.length; p++) ctx.lineTo(pins[p][0], pins[p][1]);
      ctx.strokeStyle = color;
      ctx.lineWidth = width;
      ctx.stroke();
    }
    const { list } = inDots(k);
    const played = upTo(inDotsCache.times, moment);
    inPassed = played;
    const passed = played === 0 ? list.length : played;
    const { w, h } = inSize;
    const rim = 'rgba(11, 15, 18, .35)';
    const dot = (d, r, ahead) => {
      const [x, y] = inScreen(view, d.x, d.y);
      if (x < -6 || y < -6 || x > w + 6 || y > h + 6) return;
      ctx.beginPath();
      ctx.arc(x, y, r, 0, 2 * Math.PI);
      ctx.fillStyle = d.color;
      ctx.fill();
      if (ahead) {
        ctx.fillStyle = AHEAD_SHADE;
        ctx.fill();
      }
      ctx.lineWidth = 1;
      ctx.strokeStyle = rim;
      ctx.stroke();
    };
    for (let i = passed; i < list.length; i++) dot(list[i], 3.2, true);
    for (let i = 0; i < passed; i++) dot(list[i], 4, false);
    if (inChoice.pins) {
      const accent = getComputedStyle(document.documentElement).getPropertyValue('--accent').trim() || '#144E77';
      ctx.font = '700 10px "Nunito Sans", system-ui, sans-serif';
      ctx.textAlign = 'center';
      ctx.textBaseline = 'middle';
      pins.forEach(([x, y], n) => {
        ctx.beginPath();
        ctx.arc(x, y, 10, 0, 2 * Math.PI);
        ctx.fillStyle = '#FFFFFF';
        ctx.fill();
        ctx.beginPath();
        ctx.arc(x, y, 8.5, 0, 2 * Math.PI);
        ctx.fillStyle = accent;
        ctx.fill();
        ctx.fillStyle = '#FFFFFF';
        ctx.fillText(String(n + 1), x, y + 0.5);
      });
    }
  }

  /** The place at the moment on the way: the map's «where I am» circle. */
  function inMark() {
    const ctx = inCanvas('in-mark');
    const k = inShownWalk;
    if (k < 0) return;
    const walk = indoorWalks()[k];
    const plan = series.indoor.plans[walk.plan];
    if (plan.state !== 'ready') return;
    const here = inPlaceAt(walk, moment);
    if (!here) return;
    const [x, y] = inScreen(inView(k), here[0], here[1]);
    const place = getComputedStyle(document.documentElement).getPropertyValue('--place').trim();
    ctx.fillStyle = place;
    ctx.globalAlpha = 0.2;
    ctx.beginPath();
    ctx.arc(x, y, 16, 0, 2 * Math.PI);
    ctx.fill();
    ctx.globalAlpha = 1;
    ctx.beginPath();
    ctx.arc(x, y, 8, 0, 2 * Math.PI);
    ctx.fillStyle = '#FFFFFF';
    ctx.fill();
    ctx.beginPath();
    ctx.arc(x, y, 6, 0, 2 * Math.PI);
    ctx.fillStyle = place;
    ctx.fill();
  }

  /** The line over the plan: its name, the route walked on it, the pins (the app's title line); the walks' switch. */
  function inHeader() {
    const walks = indoorWalks();
    const k = inShownWalk;
    const line = $('in-line');
    if (k < 0) {
      line.textContent = '';
      $('in-walks').hidden = true;
      return;
    }
    const walk = walks[k];
    const plan = series.indoor.plans[walk.plan];
    line.textContent = [plan.name, plan.route, 'pins: ' + walk.pins.length].filter(Boolean).join(' · ');
    line.title = line.textContent;
    $('in-walks').hidden = walks.length < 2;
    $('in-which').textContent = 'Walk ' + (k + 1) + ' of ' + walks.length;
    $('in-prev').disabled = k <= 0;
    $('in-next').disabled = k >= walks.length - 1;
    $('in-pins').setAttribute('aria-pressed', String(inChoice.pins));
  }

  function inLegend() {
    const k = inShownWalk;
    const box = $('inlegend');
    box.hidden = k < 0;
    if (k < 0) return;
    inShownLetter = legendLetter();
    let cells = null;
    if (inMetric === 'cell') {
      // The walk's cells, the newest first, in their colours on the plan.
      const shown = inDots(k);
      cells = [...shown.cells].reverse().map(([id, cell]) => [CELL_COLORS[cell.order % CELL_COLORS.length], cellText(cell.rat, id, dataSim)]);
    }
    trackLegend(box, {
      metric: inMetric,
      picking: inPicking,
      folded: inChoice.legendFolded,
      what: 'What colours the readings',
      cells,
      onPicking: () => {
        inPicking = !inPicking;
        inLegend();
      },
      onFold: () => {
        inChoice.legendFolded = !inChoice.legendFolded;
        store('efira.mlog.indoor', inChoice);
        inPicking = false;
        inLegend();
      },
      onPick: (key) => {
        inMetric = key;
        inChoice.metric = key;
        store('efira.mlog.indoor', inChoice);
        inPicking = false;
        inDotsCache = null;
        inLegend();
        inRedraw();
      },
    });
  }

  /** Something the dots' colours hang on changed (the SIM, the legends, the NR leg): drawn again. */
  function indoorChanged() {
    inDotsCache = null;
    if (tab !== 'in' || !hasIndoor) return;
    inLegend();
    inRedraw();
  }

  /** The nearest reading on the plan to ([mx], [my]) within 10 px. */
  function inNearest(mx, my) {
    const k = inShownWalk;
    if (k < 0) return null;
    const view = inView(k);
    let best = null;
    let bestD = 100;
    for (const d of inDots(k).list) {
      const [x, y] = inScreen(view, d.x, d.y);
      const dd = (x - mx) * (x - mx) + (y - my) * (y - my);
      if (dd < bestD) {
        bestD = dd;
        best = { d, x, y };
      }
    }
    return best;
  }

  function inTip(found) {
    const box = $('in-tip');
    if (!found) {
      box.hidden = true;
      return;
    }
    box.replaceChildren(...readingLines(columns(dataSim), found.d.i, found.d.t, inMetric));
    box.style.left = found.x + 'px';
    box.style.top = found.y + 'px';
    box.classList.remove('below');
    box.hidden = false;
    if (found.y - box.offsetHeight - 12 < 4) box.classList.add('below');
  }

  /** The plan at [scale] (kept within half the fit and 16 times it), the point at ([mx], [my]) staying where it is. */
  function inZoom(view, scale, mx, my) {
    const s = Math.max(view.fit * 0.5, Math.min(Math.max(view.fit * 16, 4), scale));
    view.ox = mx - (mx - view.ox) * (s / view.scale);
    view.oy = my - (my - view.oy) * (s / view.scale);
    view.scale = s;
    view.fitted = false;
    inTip(null);
    inRedraw();
  }

  /** The plan taken to [goal] ({scale, ox, oy}) smoothly, quick and eased out; a hand on it stops it where it is. */
  function inFly(view, goal, ms) {
    cancelAnimationFrame(inFlight);
    inTip(null);
    if (matchMedia('(prefers-reduced-motion: reduce)').matches) {
      Object.assign(view, goal);
      inRedraw();
      return;
    }
    const from = { scale: view.scale, ox: view.ox, oy: view.oy };
    const t0 = performance.now();
    const stepFly = (now) => {
      const f = Math.min(1, (now - t0) / ms);
      const e = 1 - Math.pow(1 - f, 3);
      view.scale = from.scale * Math.pow(goal.scale / from.scale, e);
      view.ox = from.ox + (goal.ox - from.ox) * e;
      view.oy = from.oy + (goal.oy - from.oy) * e;
      inDirty = true;
      inMoment(false);
      inFlight = f < 1 ? requestAnimationFrame(stepFly) : 0;
    };
    inFlight = requestAnimationFrame(stepFly);
  }

  /** The whole plan (the app's double tap). */
  function inFitAll() {
    const k = inShownWalk;
    if (k < 0) return;
    const view = inView(k);
    const goal = { fit: view.fit };
    inFitView(goal, series.indoor.plans[indoorWalks()[k].plan]);
    view.fitted = true;
    inFly(view, { scale: goal.scale, ox: goal.ox, oy: goal.oy }, 350);
  }

  /** A zoom button: twice or half as near, round the middle of the plan's box. */
  function inStep(by) {
    const k = inShownWalk;
    if (k < 0) return;
    const view = inView(k);
    const { w, h } = inSize;
    const s = Math.max(view.fit * 0.5, Math.min(Math.max(view.fit * 16, 4), view.scale * by));
    view.fitted = false;
    inFly(view, { scale: s, ox: w / 2 - (w / 2 - view.ox) * (s / view.scale), oy: h / 2 - (h / 2 - view.oy) * (s / view.scale) }, 250);
  }

  /** The box took another size: a plan the hand has not moved fitted again, another kept where its middle was. */
  function inResized() {
    const was = inSize;
    inMeasure();
    if (!inSize.w || !inSize.h) return;
    for (const [planAt, view] of inViews) {
      if (view.fitted) {
        inFitView(view, series.indoor.plans[planAt]);
      } else {
        view.fit = Math.min(inSize.w / series.indoor.plans[planAt].w, inSize.h / series.indoor.plans[planAt].h) * 0.92;
        view.ox += (inSize.w - was.w) / 2;
        view.oy += (inSize.h - was.h) / 2;
      }
    }
    inRedraw();
  }

  /** Another walk from the switch: the player at its first pin (or where its plan went up). */
  function inGoTo(k) {
    const walk = indoorWalks()[k];
    if (!walk) return;
    pause();
    setMoment(walk.pins.length ? walk.pins[0][0] : walk.from);
  }

  function wireIndoor() {
    if (inWired) return;
    inWired = true;
    const box = $('inbox');
    const pointers = new Map();
    let drag = null;
    let pinch = null;
    const at = (e) => {
      const r = box.getBoundingClientRect();
      return { x: e.clientX - r.left, y: e.clientY - r.top };
    };
    const letGo = () => {
      pointers.clear();
      drag = null;
      pinch = null;
    };
    box.addEventListener('pointerdown', (e) => {
      if (e.target.closest('button, a, .maplegend') || inShownWalk < 0) return;
      if (e.pointerType === 'mouse' && e.button !== 0) return;
      cancelAnimationFrame(inFlight);
      try {
        box.setPointerCapture(e.pointerId);
      } catch (_) {
        // A pointer the browser has already let go of.
      }
      pointers.set(e.pointerId, at(e));
      if (pointers.size === 1) drag = { x: e.clientX, y: e.clientY, lx: e.clientX, ly: e.clientY, moved: 0 };
      if (pointers.size === 2) {
        const [a, b] = [...pointers.values()];
        pinch = { d: Math.hypot(a.x - b.x, a.y - b.y) };
        drag = null;
      }
    });
    box.addEventListener('pointermove', (e) => {
      if (inShownWalk < 0) return;
      const view = inView(inShownWalk);
      if (e.pointerType === 'mouse' && !e.buttons && pointers.size) letGo();
      if (pointers.has(e.pointerId)) pointers.set(e.pointerId, at(e));
      if (pinch && pointers.size === 2) {
        const [a, b] = [...pointers.values()];
        const d = Math.hypot(a.x - b.x, a.y - b.y);
        if (d > 0 && pinch.d > 0) inZoom(view, view.scale * d / pinch.d, (a.x + b.x) / 2, (a.y + b.y) / 2);
        pinch.d = d;
        return;
      }
      if (drag) {
        drag.moved = Math.max(drag.moved, Math.abs(e.clientX - drag.x) + Math.abs(e.clientY - drag.y));
        if (drag.moved > 4) {
          view.ox += e.clientX - drag.lx;
          view.oy += e.clientY - drag.ly;
          view.fitted = false;
          drag.lx = e.clientX;
          drag.ly = e.clientY;
          inTip(null);
          inRedraw();
        }
        return;
      }
      if (e.pointerType === 'mouse') {
        const p = at(e);
        inTip(inNearest(p.x, p.y));
      }
    });
    const up = (e) => {
      pointers.delete(e.pointerId);
      if (pointers.size < 2) pinch = null;
      if (drag && drag.moved < 5 && e.type === 'pointerup') {
        const p = at(e);
        const found = inNearest(p.x, p.y);
        if (found) {
          pause();
          setMoment(found.d.t);
          inTip(found);
        }
      }
      if (!pointers.size) drag = null;
    };
    box.addEventListener('pointerup', up);
    box.addEventListener('pointercancel', up);
    box.addEventListener('lostpointercapture', up);
    box.addEventListener('pointerleave', (e) => { if (e.pointerType === 'mouse' && !drag) inTip(null); });
    box.addEventListener('wheel', (e) => {
      if (inShownWalk < 0 || e.target.closest('.maplegend')) return;
      e.preventDefault();
      cancelAnimationFrame(inFlight);
      const px = e.deltaY * (e.deltaMode === 1 ? 33 : e.deltaMode === 2 ? 600 : 1);
      const dz = Math.max(-0.75, Math.min(0.75, -px / (e.ctrlKey ? 90 : 250)));
      const p = at(e);
      const view = inView(inShownWalk);
      inZoom(view, view.scale * 2 ** dz, p.x, p.y);
    }, { passive: false });
    box.addEventListener('dblclick', (e) => {
      if (e.target.closest('button, a, .maplegend')) return;
      inFitAll();
    });
    $('in-in').addEventListener('click', () => inStep(2));
    $('in-out').addEventListener('click', () => inStep(0.5));
    $('in-fit').addEventListener('click', inFitAll);
    $('in-prev').addEventListener('click', () => inGoTo(inShownWalk - 1));
    $('in-next').addEventListener('click', () => inGoTo(inShownWalk + 1));
    $('in-pins').addEventListener('click', () => {
      inChoice.pins = !inChoice.pins;
      store('efira.mlog.indoor', inChoice);
      $('in-pins').setAttribute('aria-pressed', String(inChoice.pins));
      inRedraw();
    });
    new ResizeObserver(() => { if (tab === 'in') inResized(); }).observe(box);
    // The pins are on the accent of the scheme.
    darkScheme.addEventListener('change', () => { if (tab === 'in') inRedraw(); });
  }
  // The list of numbers put away by a click elsewhere, or Escape.
  document.addEventListener('pointerdown', (e) => {
    if (inPicking && !e.target.closest('#inlegend')) {
      inPicking = false;
      inLegend();
    }
  });
  document.addEventListener('keydown', (e) => {
    if (e.key === 'Escape' && inPicking) {
      e.stopImmediatePropagation();
      inPicking = false;
      inLegend();
    }
  }, true);

  // ── A message opened ────────────────────────────────────────────────
  const sheet = $('sheet');
  const details = new Map();
  let openAt = -1;
  let lastFocus = null;

  async function openMessage(k) {
    if (k < 0 || k >= shown.length) return;
    const r = shown[k];
    openAt = k;
    pause();
    sigList.pick(r);
    sigList.following = true;
    $('sig-back').hidden = true;
    setMoment(r.at);
    if (sheet.hidden) {
      lastFocus = document.activeElement;
      sheet.hidden = false;
      requestAnimationFrame(() => sheet.classList.add('open'));
    }
    $('m-title').textContent = r.line;
    const sub = [(log.anonymous ? '' : dayFormat.format(r.at).split(', ')[0] + ' ') + clock(r.at)];
    if ($('sig-list').classList.contains('two')) sub.push('SIM ' + r.sim);
    sub.push(r.layer);
    if (r.dir === 1) sub.push('Uplink');
    else if (r.dir === 0) sub.push('Downlink');
    const where = place(r);
    if (where) sub.push(where);
    $('m-sub').textContent = sub.join(' · ');
    $('m-facts').replaceChildren(...r.facts.map(fact));
    $('m-prev').disabled = k === 0;
    $('m-next').disabled = k === shown.length - 1;
    $('m-same-prev').disabled = sameKind(k, -1) < 0;
    $('m-same-next').disabled = sameKind(k, 1) < 0;
    markCompare();
    const body = $('m-body');
    let detail = details.get(r.i);
    if (!detail) {
      body.replaceChildren(empty('Decoding…'));
      try {
        detail = await ask('/api/mlog/m/' + r.i);
        details.set(r.i, detail);
      } catch (failed) {
        if (openAt === k) body.replaceChildren(empty(reason(failed.status || 0, parse(failed.body || ''))));
        return;
      }
    }
    if (openAt !== k) return;
    const parts = [];
    // Pinned for comparing, another message opened: what differs from the pinned one, over the fields.
    if (pinned && pinned.i !== r.i) {
      const other = details.get(pinned.i);
      if (other) parts.push(differences(pinned, other, detail));
    }
    if (detail.header && looks.headers) parts.push(section('Log header', detail.header));
    parts.push(section('Fields', detail.fields || null));
    parts.push(section('Bytes', detail.hex || ''));
    body.replaceChildren(...parts.flat());
    body.scrollTop = 0;
    if (findOn) {
      findAt = 0;
      findMark(true);
    }
  }

  // ── The search in a message: over its header, fields and bytes; the same words looked for in each message opened ──
  let findOn = false;
  let findAt = 0;
  let findMarks = [];
  const findTexts = new WeakMap();

  function findToggle(on) {
    findOn = on == null ? !findOn : on;
    const wrap = $('m-findwrap');
    wrap.classList.toggle('on', findOn);
    wrap.inert = !findOn;
    $('m-find').setAttribute('aria-pressed', String(findOn));
    if (findOn) {
      $('m-q').focus({ preventScroll: true });
      $('m-q').select();
    } else if (wrap.contains(document.activeElement)) {
      $('m-find').focus({ preventScroll: true });
    }
    findAt = 0;
    findMark(findOn);
  }

  /** Marks what the search finds (SEARCH.fields) in the message's texts (not the differences); [reveal] the current one in sight. */
  function findMark(reveal) {
    const term = findOn ? $('m-q').value.trim() : '';
    findMarks = [];
    const pres = [...$('m-body').querySelectorAll('pre:not(.diff)')];
    for (const pre of pres) if (!findTexts.has(pre)) findTexts.set(pre, pre.textContent);
    const found = term ? SEARCH.fields(pres.map((pre) => findTexts.get(pre)), term) : [];
    pres.forEach((pre, n) => {
      const text = findTexts.get(pre);
      if (!term || !found[n].length) {
        if (pre.firstElementChild != null) pre.textContent = text;
        return;
      }
      const parts = [];
      let from = 0;
      for (const [start, end] of found[n]) {
        parts.push(text.slice(from, start));
        const mark = el('mark', null, text.slice(start, end));
        parts.push(mark);
        findMarks.push(mark);
        from = end;
      }
      parts.push(text.slice(from));
      pre.replaceChildren(...parts);
    });
    findAt = findMarks.length ? Math.min(findAt, findMarks.length - 1) : 0;
    findCurrent(reveal);
  }

  function findCurrent(reveal) {
    const term = $('m-q').value.trim();
    // As the app's: «3/12», a red «0» when nothing is found.
    $('m-fc').textContent = !findOn || !term ? '' : findMarks.length ? (findAt + 1) + '/' + findMarks.length : '0';
    $('m-fc').classList.toggle('none', Boolean(findOn && term && !findMarks.length));
    $('m-fprev').disabled = findMarks.length < 2;
    $('m-fnext').disabled = findMarks.length < 2;
    findMarks.forEach((mark, i) => mark.classList.toggle('cur', i === findAt));
    if (reveal && findMarks[findAt]) findMarks[findAt].scrollIntoView({ block: 'center', inline: 'nearest' });
  }

  /** The match before or after, round from the last to the first. */
  function findStep(direction) {
    if (!findMarks.length) return;
    findAt = (findAt + direction + findMarks.length) % findMarks.length;
    findCurrent(true);
  }

  $('m-find').addEventListener('click', () => findToggle());
  let findTyping = 0;
  $('m-q').addEventListener('input', () => {
    clearTimeout(findTyping);
    findTyping = setTimeout(() => {
      findAt = 0;
      findMark(true);
    }, 90);
  });
  $('m-q').addEventListener('keydown', (e) => {
    if (e.key === 'Enter') {
      e.preventDefault();
      clearTimeout(findTyping);
      if (!findMarks.length) findMark(true);
      findStep(e.shiftKey ? -1 : 1);
    } else if (e.key === 'Escape') {
      // The search put away; the message stays open.
      e.preventDefault();
      e.stopPropagation();
      findToggle(false);
    }
  });
  $('m-fprev').addEventListener('click', () => findStep(-1));
  $('m-fnext').addEventListener('click', () => findStep(1));

  // ── The message's kind, and comparing two messages ──
  /** A message's kind: its name (the line before «//» or « : ») and layer. */
  function kindOf(r) {
    return r.layer + '|' + r.line.split(/\/\/| : /)[0];
  }

  /** The next row of the same kind as row [k] of the list shown, [direction] ±1; −1 where there is none. */
  function sameKind(k, direction) {
    const kind = kindOf(shown[k]);
    for (let j = k + direction; j >= 0 && j < shown.length; j += direction) if (kindOf(shown[j]) === kind) return j;
    return -1;
  }

  /** The message pinned to compare others with (its row and its decoded fields). */
  let pinned = null;

  function markCompare() {
    const button = $('m-compare');
    const r = openAt >= 0 ? shown[openAt] : null;
    const self = !!(pinned && r && pinned.i === r.i);
    button.setAttribute('aria-pressed', String(self));
    button.textContent = self ? 'Pinned' : pinned ? 'Compare: pinned ' + clock(pinned.at).slice(0, 8) : 'Compare';
    button.title = self ? 'Pinned: open another message to see what differs; again to unpin' : pinned ? 'What differs from the pinned message is over the fields; pin this one instead' : 'Pin this message, then open another to see what differs';
  }

  $('m-compare').addEventListener('click', () => {
    const r = openAt >= 0 ? shown[openAt] : null;
    if (!r) return;
    pinned = pinned && pinned.i === r.i ? null : r;
    markCompare();
  });

  /**
   * The lines of the pinned message's fields against this one's: what only the pinned one has (−) and what only this one
   * has (+), with a line round them; the rest as «…». A line diff (the longest common subsequence), as a source diff.
   */
  function differences(a, aDetail, bDetail) {
    const head = el('h3', null, 'Differences from ' + clock(a.at) + ' · ' + a.line.split(/\/\/| : /)[0]);
    const x = (aDetail.fields || '').split('\n');
    const y = (bDetail.fields || '').split('\n');
    if (!aDetail.fields || !bDetail.fields) return [head, el('p', 'none', 'One of the two is not decoded.')];
    let ops = null;
    if (x.length * y.length <= 4e6) {
      const n = x.length;
      const m = y.length;
      const table = Array.from({ length: n + 1 }, () => new Uint16Array(m + 1));
      for (let i = n - 1; i >= 0; i--) for (let j = m - 1; j >= 0; j--) table[i][j] = x[i] === y[j] ? table[i + 1][j + 1] + 1 : Math.max(table[i + 1][j], table[i][j + 1]);
      ops = [];
      let i = 0;
      let j = 0;
      while (i < n || j < m) {
        if (i < n && j < m && x[i] === y[j]) { ops.push([' ', x[i]]); i++; j++; }
        else if (i < n && (j >= m || table[i + 1][j] >= table[i][j + 1])) { ops.push(['−', x[i]]); i++; }
        else { ops.push(['+', y[j]]); j++; }
      }
    } else {
      // Too long to align: the lines each has that the other has not, in their order.
      const inY = new Set(y);
      const inX = new Set(x);
      ops = x.filter((l) => !inY.has(l)).map((l) => ['−', l]).concat(y.filter((l) => !inX.has(l)).map((l) => ['+', l]));
    }
    const changed = ops.map(([op]) => op !== ' ');
    if (!changed.some(Boolean)) return [head, el('p', 'none', 'The fields are the same.')];
    const pre = el('pre', 'diff');
    let gap = false;
    ops.forEach(([op, text], k) => {
      const near = changed[k] || changed[k - 1] || changed[k + 1];
      if (!near) {
        if (!gap) pre.append(el('span', 'd-gap', '…'));
        gap = true;
        return;
      }
      gap = false;
      pre.append(el('span', op === '+' ? 'd-add' : op === '−' ? 'd-del' : null, op + ' ' + text));
    });
    return [head, pre];
  }

  function section(title, text) {
    const h = el('h3', null, title);
    if (text == null) return [h, el('p', 'none', 'Not decoded: Efira has no layout for these bytes yet.')];
    return [h, el('pre', null, text)];
  }

  function closeMessage() {
    if (sheet.hidden) return;
    sheet.classList.remove('open');
    openAt = -1;
    setTimeout(() => { if (openAt < 0) sheet.hidden = true; }, 220);
    if (lastFocus) lastFocus.focus({ preventScroll: true });
  }

  $('m-close').addEventListener('click', closeMessage);
  $('dim').addEventListener('click', closeMessage);
  $('m-prev').addEventListener('click', () => openMessage(openAt - 1));
  $('m-same-prev').addEventListener('click', () => { const j = sameKind(openAt, -1); if (j >= 0) openMessage(j); });
  $('m-same-next').addEventListener('click', () => { const j = sameKind(openAt, 1); if (j >= 0) openMessage(j); });
  $('m-next').addEventListener('click', () => openMessage(openAt + 1));
  document.addEventListener('keydown', (e) => {
    if (sheet.hidden) return;
    if ((e.ctrlKey || e.metaKey) && !e.altKey && e.key.toLowerCase() === 'f') {
      e.preventDefault();
      findToggle(true);
      return;
    }
    // Typed into the search: its letters and arrows are its own.
    if (e.target.closest && e.target.closest('input, textarea, select')) return;
    if (e.key === 'Escape') closeMessage();
    else if ((e.key === 'ArrowDown' || e.key === 'ArrowUp') && e.shiftKey) {
      e.preventDefault();
      const j = sameKind(openAt, e.key === 'ArrowDown' ? 1 : -1);
      if (j >= 0) openMessage(j);
    } else if (e.key === 'ArrowDown' || e.key === 'j') { e.preventDefault(); openMessage(openAt + 1); }
    else if (e.key === 'ArrowUp' || e.key === 'k') { e.preventDefault(); openMessage(openAt - 1); }
  });
  $('m-copy').addEventListener('click', async () => {
    if (openAt < 0) return;
    const r = shown[openAt];
    const detail = details.get(r.i);
    const text = [r.line, detail && detail.header && looks.headers ? detail.header + '\n' + (detail.fields || '') : detail && detail.fields, detail && detail.hex ? 'Bytes\n' + detail.hex : null].filter(Boolean).join('\n\n');
    try {
      await navigator.clipboard.writeText(text);
      const copied = $('m-copied');
      copied.classList.add('on');
      setTimeout(() => copied.classList.remove('on'), 1400);
    } catch (err) { /* no clipboard here */ }
  });

  // ── The file: downloaded, or handed to the app ───────────────────────
  // The button downloads the log itself («.mlog», not the app); the chevron beside it offers Summary's statistics (CSV)
  // and report (PDF) and, with a track, the track as CSV, GPX, KML.
  $('get').addEventListener('click', downloadLog);
  $('close-log').addEventListener('click', closeLog);
  $('get-more').addEventListener('click', () => downloadMenu());
  for (const item of $('getmenu').querySelectorAll('button')) {
    item.addEventListener('click', () => {
      downloadMenu(false);
      ({ mlog: downloadLog, csv: trackCsv, gpx: trackGpx, kml: trackKml, stats: statsCsv, report: printReport })[item.dataset.get]();
    });
  }
  document.addEventListener('pointerdown', (e) => {
    if (!$('getmenu').hidden && !e.target.closest('#getmenu, #get-more')) downloadMenu(false);
  });
  document.addEventListener('keydown', (e) => {
    if (e.key === 'Escape' && !$('getmenu').hidden) {
      e.stopImmediatePropagation();
      downloadMenu(false);
      $('get-more').focus();
    }
  }, true);
  $('p-link').addEventListener('click', copyMomentLink);

  async function downloadLog() {
    const button = $('get');
    button.setAttribute('aria-busy', 'true');
    const sent = Date.now();
    try {
      const answer = await fetch('/api/mlog/file', { headers: { 'X-Efira-Token': token } });
      if (answer.status !== 200) {
        if (answer.status === 401 || answer.status === 410) closed();
        else alert(reason(answer.status, parse(await answer.text())));
        return;
      }
      logUsed(sent);
      const blob = await answer.blob();
      const url = URL.createObjectURL(blob);
      const a = el('a');
      a.href = url;
      a.download = name + '.mlog';
      document.body.append(a);
      a.click();
      a.remove();
      setTimeout(() => URL.revokeObjectURL(url), 60_000);
    } catch (err) {
      alert(reason(0));
    } finally {
      button.removeAttribute('aria-busy');
    }
  }

  if (MODE === 'open') takeHandOff();

  // Android: efira://mlog/… — the app (release or debug, links/MlogLink.kt) takes the log by the page's token and opens
  // it on "Modem"; without the app, the download page.
  $('app-open').addEventListener('click', () => {
    location.href = 'intent://mlog/' + (LINK || 'view') + '#Intent;scheme=efira;S.efira_token=' + encodeURIComponent(token) +
      ';S.efira_name=' + encodeURIComponent(name) + ';S.browser_fallback_url=' + encodeURIComponent('https://efira.app/download/') + ';end';
  });
})();
