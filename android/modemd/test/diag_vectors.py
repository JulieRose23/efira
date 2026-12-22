#!/usr/bin/env python3
"""Generates log packets for test/diag_replay.c: for every log the DIAG helper decodes and every version of it in
layouts/diag_layouts.txt, packets with the version set, plausible counts and values where the readers look, random
bytes elsewhere, and lengths from too short to generous, mixed with "stats" and "tick" lines, on both SIMs. Nothing
here is recorded from a phone.

    python3 test/diag_vectors.py sweep <seed>                       one stream that visits every version (stdout)
    python3 test/diag_vectors.py sessions <seed> <count> <dir>      <count> streams of a few hundred packets each

test/diag_vectors.txt is "sweep 43". The streams compare two builds of the helper on far more packets than the
repository keeps (see the header of test/diag_replay.c).
"""
import os
import random
import re
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
rnd = random.Random()


# ── The tables ────────────────────────────────────────────────────────────────────────────────────────────────

class Row:
    def __init__(self, text, cells):
        self.text, self.cells = text, cells
        parts = text.split(".")
        self.version = int(parts[0]) if len(parts) == 1 else int(parts[0]) << 16 | int(parts[1])
        self.nr = len(parts) == 2

    def f(self, name, i=0):         # a field: (bit, width) or None
        return self.cells[name][i]

    def n(self, name, i=0):         # a number
        return self.cells[name][i]


def read_tables():
    """The rows of every log in layouts/diag_layouts.txt, by the log's code."""
    logs, columns_of, code = {}, {}, None
    for raw in open(os.path.join(HERE, "..", "layouts", "diag_layouts.txt"), encoding="utf-8"):
        words = raw.split()
        if not words or raw.lstrip().startswith("#") or words[0] == "fits":
            continue
        if words[0] == "log":
            code = words[1]
            logs[code] = []
        elif words[0] == "cols" and words[1] == "=":
            columns_of[code] = columns_of[words[2]]
        elif words[0] == "cols":
            columns_of[code] = [re.fullmatch(r"([a-z0-9_]+)(?:\[\d+\])?(=?)\??", w).groups() for w in words[1:]]
        elif len(words) == 3 and words[1] == "=":
            logs[code].append(Row(words[0], next(r for r in logs[code] if r.text == words[2]).cells))
        else:
            cells = {name: [0] if number else [None, None] for name, number in columns_of[code]}   # for those a row leaves out
            for word, (name, _) in zip(words[1:], columns_of[code]):
                cells[name] = [None if p == "-" else tuple(map(int, p.split(":"))) if ":" in p else int(p) for p in word.split(",")]
            logs[code].append(Row(words[0], cells))
    return logs


# ── Bytes ─────────────────────────────────────────────────────────────────────────────────────────────────────

def noise(n):
    return bytearray(rnd.getrandbits(8) for _ in range(max(0, n)))


def put(buf, base, field, value):
    """Writes a field of the piece starting at byte `base`; whatever falls outside the buffer is dropped."""
    if not field:
        return
    bit, width = field
    for i in range(width):
        at = base * 8 + bit + i
        if at // 8 < len(buf):
            buf[at // 8] = buf[at // 8] & ~(1 << (at % 8)) | ((value >> i) & 1) << (at % 8)


def version_head(buf, row):
    if row.nr:
        buf[0:4] = bytes([row.version & 255, row.version >> 8 & 255, row.version >> 16 & 255, row.version >> 24 & 255])
    else:
        buf[0] = row.version


def pick(*choices):
    return rnd.choice(choices)


def q7(db):
    return int(db * 128) & 0xFFFFFFFF


# The made-up network's cells: LTE (EARFCN, PCI) and NR (PCI, SSB channel, carrier channel, band).
LTE_CELLS = [(1650, 101), (3500, 215), (150, 330), (6200, 44), (1325, 471)]
NR_CELLS = [(101, 431070, 431190, 1), (202, 155130, 155150, 28), (303, 636666, 635000, 78), (404, 2071667, 2070833, 258),
            (505, 520110, 520110, 41)]


# ── LTE ───────────────────────────────────────────────────────────────────────────────────────────────────────

def b173(row):
    if row is None:                 # the two early versions, written into the reader itself
        v = pick(3, 4)
        out = bytearray([v, 0, rnd.getrandbits(8), rnd.getrandbits(8)])
        records = pick(0, 1, 1, 2, 3)
        out[1] = records
        for _ in range(records):
            blocks = pick(0, 1, 1, 2, 2, 3, 5)
            rec = noise(6 + 6 * blocks + (0 if v == 3 else 2 + (12 * (2 - blocks) if blocks < 2 else 0)))
            rec[4] = blocks
            rec[3] = pick(1, 2, 3, 4)
            for t in range(min(blocks, 2)):
                rec[6 + 6 * t + 1] = pick(0, 0, 0, 1, 2, 5) | pick(0, 16)
                rec[6 + 6 * t + 4] = rnd.randrange(32)
            out += rec
        return out
    records = pick(0, 1, 1, 2, 3, 5)
    out = noise(row.n("first") + records * row.n("size"))
    put(out, 0, row.f("records"), records)
    for i in range(records):
        base = row.n("first") + i * row.n("size")
        put(out, base, row.f("carrier"), pick(0, 0, 0, 1, 2, 7))
        put(out, base, row.f("blocks"), pick(0, 1, 1, 2, 2, 3))
        put(out, base, row.f("layers"), pick(1, 2, 3, 4))
        for t in range(2):
            tb = base + row.n("tb_first") + t * row.n("tb_size")
            put(out, tb, row.f("rnti"), pick(0, 0, 0, 1, 2, 5))
            put(out, tb, row.f("mcs"), pick(*range(32)))
            put(out, tb, row.f("mod"), pick(2, 4, 6, 8, 10, 2, 0, 3))
    return out


def counted(row, records, carriers=(0, 0, 1, 2)):
    out = noise(row.n("first") + records * row.n("size"))
    put(out, 0, row.f("records"), records)
    for i in range(records):
        put(out, row.n("first") + i * row.n("size"), row.f("carrier"), pick(*carriers))
    return out


def b139(row):
    records = pick(0, 1, 2, 3, 6)
    out = counted(row, records, (0, 0, 1, 2, 3))
    for i in range(records):
        base = row.n("first") + i * row.n("size")
        put(out, base, row.f("dropped"), pick(0, 0, 0, 1))
        put(out, base, row.f("mod"), pick(0, 1, 2, 3))
    return out


def b16e(row):
    return counted(row, pick(0, 1, 2, 4))


def b16d(row):
    records = pick(0, 1, 2, 3, 5)
    out = bytearray([row.version, rnd.getrandbits(8), rnd.getrandbits(8), records])
    for _ in range(records):
        ca = pick(0, 0, 1) if row.f("ca") else 0
        rec = noise(row.n("size") + ca * row.n("ca_size"))
        put(rec, 0, row.f("ca"), ca)
        put(rec, 0, row.f("pusch"), pick(0, 1, 1))
        put(rec, 0, row.f("carrier"), pick(0, 0, 1, 2))
        mcs = row.f("mcs")
        if mcs:
            put(rec, 0, (mcs[0] + 8 * ca * row.n("ca_size"), mcs[1]), pick(*range(32)))
        retx = row.f("retx")
        if retx:
            put(rec, 0, (retx[0] + 8 * ca * row.n("ca_size"), retx[1]), pick(0, 0, 0, 1, 2))
        out += rec
    return out


def b126(row):
    records = pick(1, 1, 2, 4)
    out = noise(max(8, row.n("first") + records * row.n("size")))
    put(out, 0, row.f("carrier"), pick(0, 0, 1, 2, 9))
    put(out, 0, row.f("records"), records)
    for i in range(records):
        put(out, row.n("first") + i * row.n("size"), row.f("rnti"), pick(0, 0, 0, 1, 2))
    return out


def b184(row):
    scells = pick(0, 1, 1, 2, 3, 7, 9, 33)
    out = noise(row.n("first") + min(scells, 9) * row.n("size") + pick(0, 0, 4))
    put(out, 0, row.f("scells"), scells)
    cell = pick(*LTE_CELLS[:2])
    put(out, row.n("pcell"), row.f("p_earfcn"), cell[0])
    put(out, row.n("pcell"), row.f("p_pci"), cell[1])
    put(out, row.n("pcell"), row.f("p_bw"), pick(0, 3, 5, 50, 100, 7))
    for i in range(min(scells, 9)):
        base = row.n("first") + i * row.n("size")
        cell = pick(*LTE_CELLS)
        put(out, base, row.f("s_earfcn"), cell[0])
        put(out, base, row.f("s_pci"), cell[1])
        put(out, base, row.f("s_state"), pick(0, 1, 2, 1))
        put(out, base, row.f("s_slot"), pick(i + 1, i + 1, 2, 0, 9))
        put(out, base, row.f("s_bw"), pick(0, 5, 75, 100))
    return out


def b193_cell(row, cell, size):
    out = noise(size)
    put(out, 0, row.f("pci"), cell[1])
    put(out, 0, row.f("index"), pick(0, 0, 0, 1, 2, 3))
    put(out, 0, row.f("serving"), pick(1, 1, 1, 0))
    put(out, 0, row.f("valid_rx"), pick(15, 15, 3, 1, 5, 0))
    level = rnd.uniform(-125, -60)
    far = row.n("rsrp_plus") if rnd.random() < 0.9 else 640 - row.n("rsrp_plus")
    tidy = rnd.random() < 0.7       # a record as a modem writes it: no receiver with a level out of the blue
    put(out, 0, row.f("rsrp"), pick(int((level + 180) * 16) - far, int((level + 180) * 16) - far, 0, 0xFFF, 0x961, rnd.getrandbits(12))
        if not tidy or rnd.random() < 0.2 else int((level + 180) * 16) - far)
    put(out, 0, row.f("rsrq"), pick(int((rnd.uniform(-20, -3) + 30) * 16), 0x1FF, 0x281, rnd.getrandbits(10)))
    for i in range(4):
        put(out, 0, row.f("rsrp_rx", i), pick(int((level + rnd.uniform(0, 6) + 180) * 16), int((level + 180) * 16), 0, 0x961,
                                             int((level + 180) * 16) if tidy else rnd.getrandbits(12)))
        put(out, 0, row.f("rsrq_rx", i), pick(int((rnd.uniform(-20, -3) + 30) * 16), rnd.getrandbits(10)))
        snr = rnd.uniform(-8, 30)
        if row.n("snr_linear"):
            put(out, 0, row.f("snr_rx", i), pick(int(64768 * 10 ** (snr / 10)), 0, rnd.getrandbits(32)))
        else:
            put(out, 0, row.f("snr_rx", i), pick(int((snr + 20) * 10), int((snr + 20) * 10), 0x1FF, 501, 601, rnd.getrandbits(10)))
    if row.f("rsrp_rx") and row.f("rsrp_rx")[0] - row.f("pci")[0] == 138 and rnd.random() < 0.8:
        base, sfn = row.f("pci")[0], rnd.randrange(1024)
        put(out, 0, (base + 32, 10), sfn)
        put(out, 0, (base + 115, 10), (sfn - pick(0, 0, 1, 5)) % 1024)
        put(out, 0, (base + 65, 19), pick(222879, 307199, 307200, rnd.randrange(307200)))
        put(out, 0, (base + 96, 19), rnd.randrange(307200))
    return out


def b193(row):
    subs = bytearray()
    count = pick(1, 1, 1, 2, 3)
    for _ in range(count):
        if rnd.random() < 0.15:     # a subpacket of another kind
            body, kind, version = noise(pick(0, 4, 20, 80)), pick(0x18, 0x1A, 0x02), rnd.getrandbits(8)
        else:
            kind, version = 0x19, row.version
            cells = pick(1, 1, 2, 3, 4) if row.f("cells") else 1
            earfcn, pci = pick(*LTE_CELLS)
            size = row.n("size") if rnd.random() < 0.8 else max(8, row.n("size") + pick(-16, -8, 8, 16))
            body = noise(row.n("first"))
            put(body, 0, row.f("cells"), pick(cells, cells, cells, cells + 1, 0))
            for c in range(cells):
                body += b193_cell(row, (earfcn, pci if c == 0 else pick(*LTE_CELLS)[1]), size)
            put(body, 0, row.f("earfcn"), earfcn)
            if rnd.random() < 0.06:
                body = body[:rnd.randrange(len(body) + 1)]
        size = len(body) + pick(4, 4, 0)
        subs += bytes([kind, version, size & 255, size >> 8]) + body
    return bytearray([pick(1, 1, 1, 1, 1, 1, 1, 2), pick(count, count, count, count + 1), 0, 0]) + subs


def b168(row):
    out = noise(pick(row.n("length"), row.n("length") + 4, 40))
    put(out, 0, row.f("cell"), pick(0, 0, 0, 1))
    put(out, 0, row.f("ta_included"), pick(1, 1, 1, 0))
    put(out, 0, row.f("ta"), pick(rnd.randrange(1283), rnd.randrange(1283), 1283, 0xFFFF))
    return out


def b179(row):
    out = noise(pick(row.n("length"), row.n("length") + 6, 60))
    cell = pick(*LTE_CELLS)
    put(out, 0, row.f("index"), pick(0, 0, 1, 2, 2, 3))
    put(out, 0, row.f("carrier"), pick(0, 1, 1, 2))
    put(out, 0, row.f("earfcn"), cell[0])
    put(out, 0, row.f("pci"), pick(cell[1], cell[1], cell[1], 504, rnd.getrandbits(16)))
    put(out, 0, row.f("rsrp"), pick(rnd.randrange(320, 2560), rnd.randrange(320, 2560), rnd.getrandbits(16)))
    put(out, 0, row.f("rsrq"), pick(rnd.randrange(0, 480), rnd.getrandbits(16)))
    return out


def csf(code):                      # B14D, B14E: not in the tables
    out = noise(pick(16, 20, 12, 4))
    out[0] = pick(162, 163, 163, 142, 161, 165, 150)
    put(out, 0, (22, 4), pick(0, 1, 1, 2))
    put(out, 0, (26, 5), pick(0, 1, 2, 2, 3))
    put(out, 0, (34, 4), pick(2, 3, 4, 1))
    return out


def b115(_):
    cell = pick(*LTE_CELLS)
    if rnd.random() < 0.4:
        # Version 128 (X105): the count in the top four bits of byte 1, the channel in 18 bits from bit 46, 20-byte
        # entries from byte 28 and four bytes after them; sometimes a count the log is too short for.
        count = pick(0, 1, 2, 3)
        out = noise(28 + 20 * count + pick(4, 4, 4, 0, -20))
        out[0] = 128
        out[1] = pick(count, count, count + 2) << 4 | out[1] & 15
        put(out, 0, (46, 18), cell[0])
        for k in range(count):
            put(out, 28 + 20 * k, (16, 9), cell[1] if k == 0 else rnd.getrandbits(9))
        return out
    out = noise(pick(24, 40, 56, 20))
    out[0] = pick(122, 122, 122, 121)
    out[4:8] = cell[0].to_bytes(4, "little")
    put(out, 8, (16, 9), cell[1])
    return out


# ── NR ────────────────────────────────────────────────────────────────────────────────────────────────────────

def nr_channel(cell):
    return pick(cell[1], cell[1], cell[2])


def b825(row):
    skips = [pick(0, 0, 1, 2, 70) if row.f("skip", k) else 0 for k in range(2)]
    cells = pick(0, 1, 1, 2, 3, 4, 11, 40)
    out = noise(row.n("lists") + sum(min(s, 4) * row.n("skip_size", k) for k, s in enumerate(skips)) + min(cells, 12) * row.n("size"))
    for k in range(2):
        put(out, 0, row.f("skip", k), skips[k])
    put(out, 0, row.f("cells"), cells)
    base = len(out) - min(cells, 12) * row.n("size")
    for i in range(min(cells, 12)):
        cell = pick(*NR_CELLS)
        put(out, base, row.f("cc"), pick(i, i, i, 7, 8, 9, 0))
        put(out, base, row.f("pci"), cell[0])
        put(out, base, row.f("dl_arfcn"), cell[2])
        put(out, base, row.f("ssb_arfcn"), pick(cell[1], cell[1], 0))
        put(out, base, row.f("band"), pick(cell[3], cell[3], 0))
        put(out, base, row.f("bw"), rnd.randrange(20))
        put(out, base, row.f("mu"), rnd.randrange(6))
        put(out, base, row.f("max_layers"), pick(0, 1, 2, 4))
        if rnd.random() < 0.5:
            out[base + 7:base + 11] = pick(cell[2] - 1000, 3279166, 0).to_bytes(4, "little")
        base += row.n("size")
    put(out, 0, row.f("state"), rnd.randrange(12))      # the RRC state: every code of both numberings, and past them
    return out


def b823(row):
    out = noise(pick(64, 80, 48, 20))
    cell = pick(*NR_CELLS)
    put(out, 0, row.f("pci"), cell[0])
    put(out, 0, row.f("dl_arfcn"), nr_channel(cell))
    put(out, 0, row.f("band"), cell[3])
    return out


def b887(row):
    records = pick(1, 1, 2, 3)
    out = noise(row.n("first"))
    put(out, 0, row.f("records"), pick(records, records, records, records + 1))
    for _ in range(records):
        blocks = pick(1, 1, 2, 3, 0, 17)
        head = noise(row.n("head"))
        put(head, 0, row.f("blocks"), blocks)
        out += head
        for _ in range(min(blocks, 4)):
            block = noise(row.n("size"))
            cell = pick(*NR_CELLS)
            put(block, 0, row.f("rnti"), pick(0, 0, 0, 3, 1, 2))
            put(block, 0, row.f("pci"), pick(cell[0], cell[0], cell[0], rnd.getrandbits(10)))
            put(block, 0, row.f("arfcn"), nr_channel(cell))
            put(block, 0, row.f("scell"), pick(0, 0, 1, 2, 9))
            put(block, 0, row.f("bw"), rnd.randrange(16))
            put(block, 0, row.f("fr2"), pick(0, 0, 0, 1))
            put(block, 0, row.f("mcs"), rnd.randrange(32))
            put(block, 0, row.f("mod"), rnd.randrange(7))
            out += block
    return out


def b883(row):
    records = pick(1, 1, 2, 3)
    out = noise(row.n("first"))
    put(out, 0, row.f("records"), records)
    for _ in range(records):
        carriers = pick(1, 1, 2, 0)
        head = noise(row.n("head"))
        put(head, 0, row.f("carriers"), carriers)
        out += head
        for _ in range(carriers):
            channels = pick(1, 1, 1, 1, 3, 5, 9, 15, 2, 4, 8, 0) if rnd.random() < 0.97 else 16
            chead = noise(row.n("carrier_head"))
            put(chead, 0, row.f("carrier"), pick(0, 0, 0, 1, 2, 9))
            put(chead, 0, row.f("channels"), channels)
            out += chead
            if channels & 1:
                pusch = noise(row.n("pusch"))
                put(pusch, 0, row.f("mcs"), rnd.randrange(32))
                put(pusch, 0, row.f("mcs_table"), rnd.randrange(5))
                put(pusch, 0, row.f("tx_mode"), rnd.randrange(4))
                put(pusch, 0, row.f("mod"), rnd.randrange(8))
                put(pusch, 0, row.f("tx_type"), pick(row.n("retx"), 0, 1, 2, 3))
                for k in range(2):
                    put(pusch, 0, row.f("ports", k), pick(0, 1, 15, 15))
                out += pusch
            for fixed, item in (("pucch", "pucch_item"), ("srs", "srs_item")):
                if channels & (2 if fixed == "pucch" else 4):
                    n = pick(0, 1, 1, 2)
                    block = noise(row.n(fixed) + n * row.n(item))
                    block[0] = n
                    out += block
            if channels & 8:
                out += noise(row.n("prach"))
    return out


def b884(row):
    records = pick(1, 1, 2)
    out = noise(row.n("first"))
    put(out, 0, row.f("records"), records)
    for _ in range(records):
        carriers = pick(1, 1, 2)
        head = noise(row.n("head"))
        put(head, 0, row.f("carriers"), carriers)
        out += head
        for _ in range(carriers):
            blocks = pick(1, 2, 3)
            chead = noise(row.n("carrier_head"))
            put(chead, 0, row.f("blocks"), blocks)
            out += chead
            for _ in range(blocks):
                block = noise(row.n("size"))
                put(block, 0, row.f("carrier"), pick(0, 0, 1, 2, 9))
                put(block, 0, row.f("channel"), pick(4, 4, 4, 5, 5, 1, 3) if rnd.random() < 0.97 else 2)
                put(block, 0, row.f("power"), rnd.randrange(-400, 240) & 0xFFF)
                put(block, 0, row.f("most"), rnd.randrange(150, 260) & 0xFFF)
                out += block
    return out


def b8d2(_):                        # not in the tables
    inner = bytearray()
    for _ in range(pick(1, 2, 4)):
        length = pick(16, 20, 24)
        sub = noise(length)
        sub[0:4] = (pick(0x5A, 0x5A, 0x5A, 0x33) | length << 8).to_bytes(4, "little")
        sub[4] = pick(4, 4, 4, 3)
        put(sub, 5, (24, 3), pick(0, 0, 1, 2))
        put(sub, 5, (27, 5), pick(1, 1, 2, 3, 4))
        put(sub, 5, (32, 12), rnd.randrange(-300, 140) & 0xFFF)
        inner += sub
    return bytearray((pick(1, 1, 1, 2)).to_bytes(4, "little")) + (0xFC | (len(inner) + 4) << 8).to_bytes(4, "little") + inner


def b97f(row, many=False):
    layers = pick(1, 1, 2, 3)
    out = noise(row.n("first"))
    put(out, 0, row.f("layers"), pick(layers, layers, layers, layers + 1))
    for _ in range(layers):
        cells = pick(4, 6) if many else pick(0, 1, 1, 2, 3)
        serving = pick(*NR_CELLS)
        layer = noise(row.n("layer_size"))
        put(layer, 0, row.f("arfcn"), pick(serving[1], serving[1], serving[1], 0, serving[1] + 40))
        put(layer, 0, row.f("cc"), pick(0, 0, 1, 2, 9))
        put(layer, 0, row.f("cells"), cells)
        put(layer, 0, row.f("serving_pci"), pick(serving[0], serving[0], serving[0], 0xFFFF))
        put(layer, 0, row.f("serving_cell"), pick(0, 0, 1, 255))
        ssb = pick(0, 1, 2, 3, 255)
        put(layer, 0, row.f("serving_ssb"), ssb)
        for k in range(2):
            if row.f("rx23", k):
                put(layer, 0, row.f("rx23", k), pick(q7(rnd.uniform(-120, -70)), 0, q7(-156)))
        if row.f("block"):          # 3.2 on: a counted block after the header's first 12 bytes
            entries = pick(0, 1, 2, 2, 4, 6)
            put(layer, 0, row.f("block"), entries)
            block = noise(entries * row.n("block_size"))
            for k in range(entries):      # 3.3: a receiver's RSRP and SNR, or none (0, 0x8000 below zero)
                put(block, k * row.n("block_size"), row.f("block_rsrp"), pick(q7(rnd.uniform(-120, -70)), 0))
                put(block, k * row.n("block_size"), row.f("block_snr"), pick(q7(rnd.uniform(-5, 30)), 0xFFFF8000))
            layer = layer[:12] + block + layer[12:]
        out += layer
        for c in range(cells):
            beams = pick(5, 7) if many else pick(0, 1, 2, 3)
            cell = noise(row.n("cell_size"))
            put(cell, 0, row.f("pci"), serving[0] if c == 0 and rnd.random() < 0.8 else rnd.randrange(1008) if many else pick(*NR_CELLS)[0])
            put(cell, 0, row.f("beams"), beams)
            put(cell, 0, row.f("rsrp"), pick(q7(rnd.uniform(-125, -65)), q7(rnd.uniform(-125, -65)), 0, q7(-170)))
            put(cell, 0, row.f("rsrq"), pick(q7(rnd.uniform(-22, -5)), q7(rnd.uniform(-22, -5)), 0))
            put(cell, 0, row.f("cell_snr"), pick(q7(rnd.uniform(-5, 30)), 0, q7(-100)))
            out += cell
            for b in range(beams):
                beam = noise(row.n("beam_size"))
                put(beam, 0, row.f("beam_ssb"), b if many else pick(ssb, b, b, 70, 3))
                for k in range(2):
                    if row.f("rx01", k):
                        put(beam, 0, row.f("rx01", k), pick(q7(rnd.uniform(-120, -70)), q7(rnd.uniform(-120, -70)), 0))
                put(beam, 0, row.f("beam_rsrp"), pick(q7(rnd.uniform(-125, -65)), q7(rnd.uniform(-125, -65)), 0, q7(-10)))
                put(beam, 0, row.f("beam_rsrq"), q7(rnd.uniform(-22, -5)))
                put(beam, 0, row.f("beam_l2_rsrp"), pick(q7(rnd.uniform(-125, -65)), 0))
                put(beam, 0, row.f("beam_l2_rsrq"), q7(rnd.uniform(-22, -5)))
                out += beam
    return out


def serving_snr(row):
    need = max((row.f(n, i)[0] + row.f(n, i)[1] + 7) // 8 for n in ("carrier", "trs", "snr", "pci", "arfcn") for i in range(4 if n == "snr" else 1) if row.f(n, i))
    out = noise(row.n("length") or need + pick(0, 4, 16))
    cell = pick(*NR_CELLS)
    put(out, 0, row.f("carrier"), pick(0, 0, 1, 2, 9))
    put(out, 0, row.f("trs"), pick(0, 1))
    put(out, 0, row.f("pci"), cell[0])
    put(out, 0, row.f("arfcn"), cell[1])
    for i in range(6):
        if row.f("snr", i):
            put(out, 0, row.f("snr", i), pick(int(1024 * 10 ** (rnd.uniform(-10, 35) / 10)), int(1024 * 10 ** (rnd.uniform(-10, 35) / 10)), 0, rnd.getrandbits(32)))
    return out


def b96a(row):
    def groups(count):
        part = bytearray()
        for _ in range(count):
            cell, beams = pick(*NR_CELLS), pick(0, 1, 2, 3)
            head = noise(row.n("group_size"))
            put(head, 0, row.f("arfcn"), pick(cell[1], cell[1], cell[1], 123456))
            put(head, 0, row.f("beams"), beams)
            part += head
            for _ in range(beams):
                beam = noise(row.n("beam_size"))
                put(beam, 0, row.f("beam_pci"), pick(cell[0], cell[0], pick(*NR_CELLS)[0]))
                for k in range(2):
                    put(beam, 0, row.f("rsrp", k), pick(int(rnd.uniform(-120, -70) * 128) & 0xFFFF, rnd.getrandbits(16)))
                    put(beam, 0, row.f("snr", k), pick(int(rnd.uniform(-5, 30) * 128) & 0xFFFF, rnd.getrandbits(16)))
                part += beam
        return part
    if row.f("parents"):
        parents = pick(1, 1, 2, 0)
        out = noise(row.n("parents_first"))
        put(out, 0, row.f("parents"), parents)
        for _ in range(parents):
            count = pick(1, 1, 2, 0)
            head = noise(row.n("parent_size"))
            put(head, 0, row.f("parent_groups"), count)
            out += head + groups(count)
        return out
    out = noise(row.n("groups_first"))
    put(out, 0, row.f("pci"), pick(*NR_CELLS)[0])
    return out + groups(pick(1, 1, 2, 3, 0))


def b8a7(row):
    records = pick(1, 1, 2)
    out = noise(row.n("first"))
    put(out, 0, row.f("records"), records)
    for _ in range(records):
        reports = pick(1, 1, 2, 3, 0)
        head = noise(row.n("head"))
        put(head, 0, row.f("reports"), reports)
        out += head
        for _ in range(reports):
            report = noise(row.n("size") or pick(60, 60, 8, 20))
            put(report, 0, row.f("carrier"), pick(0, 0, 1, 2, 9))
            put(report, 0, row.f("quantity"), pick(0, 1, 2, 5, 32, 33))
            out += report
    return out


def b88a(row):
    out = noise(pick(row.n("length"), row.n("length"), row.n("length") + 12, row.n("length") - 1))
    put(out, 0, row.f("msg2"), pick(1, 1, 1, 0))
    put(out, 0, row.f("ta"), pick(rnd.randrange(3847), rnd.randrange(3847), 3847, 0xFFFF))
    return out


def b975(row):
    out = noise(row.n("length") + pick(0, 0, 12, 16))
    put(out, 0, row.f("pci"), pick(*NR_CELLS)[0])
    put(out, 0, row.f("carrier"), pick(0, 0, 1, 2))
    put(out, 0, row.f("rsrp"), (rnd.randrange(-150 * 128, -40 * 128)) & 0xFFFFFFFF)
    put(out, 0, row.f("rsrq"), (rnd.randrange(-20 * 128, -5 * 128)) & 0xFFFFFFFF)
    return out


MAKERS = {"B173": b173, "B139": b139, "B16E": b16e, "B16D": b16d, "B126": b126, "B184": b184, "B193": b193, "B168": b168,
          "B179": b179, "B825": b825, "B823": b823, "B887": b887, "B883": b883, "B884": b884, "B97F": b97f, "B975": b975,
          "B8D8": serving_snr, "B8DD": serving_snr, "B96A": b96a, "B8A7": b8a7, "B88A": b88a}
EXTRA = {"B14D": csf, "B14E": csf, "B115": b115, "B8D2": b8d2}   # readers with their places in the code


def packet(code, row):
    """One stream line: a log of this code and version, sometimes truncated, lengthened or without a version."""
    if code in EXTRA:
        out = EXTRA[code](code)
    elif row is None:
        out = b173(None)
    else:
        out = b97f(row, True) if code == "B97F" and rnd.random() < 0.08 else MAKERS[code](row)
        if code != "B193":
            version_head(out, row)
    chance = rnd.random()
    if chance < 0.07:
        out = out[:rnd.randrange(len(out) + 1)]
    elif chance < 0.12:
        out += noise(pick(1, 4, 12, 64))
    elif chance < 0.15 and len(out) > 4:
        for _ in range(pick(1, 2, 8)):
            out[rnd.randrange(len(out))] = rnd.getrandbits(8)
    elif chance < 0.17 and len(out) > 1:
        out[0] = rnd.getrandbits(8)
    return f"{code} {pick(1, 1, 1, 2)} {out.hex()}"


def rtp_calls(seed):
    """0x1568 "IMS RTP SN and Payload" (diag_ims.h): calls in every known version (1–22) and one after, packets
    each way, sometimes lost, repeated, late, a telephone event or truncated, mixed with "stats". They use their own
    generator and come after everything else, so the lines before them stay unchanged."""
    r = random.Random(seed)
    lines = []
    for version in list(range(1, 23)) + [23]:
        sim = r.choice((1, 2))
        ssrc, seq, ts = [r.getrandbits(32) for _ in range(2)], [r.getrandbits(16) for _ in range(2)], [r.getrandbits(32) for _ in range(2)]
        codec = r.choice((0, 1, 1, 7, 7, 5))
        for i in range(r.choice((3, 12, 25))):
            for sent in (0, 1):
                step = r.choice((1, 1, 1, 1, 1, 1, 2, 0, -1))
                seq[sent] = (seq[sent] + step) & 0xFFFF
                ts[sent] = (ts[sent] + 320 * step) & 0xFFFFFFFF
                size = r.choice((13, 33, 61, 0))
                if version == 1:
                    out = bytearray([1, sent]) + ssrc[sent].to_bytes(4, "little") + seq[sent].to_bytes(2, "little")
                    out += ts[sent].to_bytes(4, "little") + bytes([r.choice((96, 104, 102))]) + size.to_bytes(2, "little") + bytes(2)
                else:
                    head = sent | (r.choice((1, 3)) << 3 if version >= 6 else 0)
                    out = bytearray([version, head]) + seq[sent].to_bytes(2, "little") + ssrc[sent].to_bytes(4, "little")
                    out += ts[sent].to_bytes(4, "little") + bytes([r.choice((codec,) * 6 + (9, 2)), r.choice((0,) * 9 + (1,))])
                    out += size.to_bytes(2, "little") + (4).to_bytes(2, "little") + noise_of(r, 4)
                if r.random() < 0.05:
                    out = out[:r.randrange(len(out) + 1)]
                lines.append(f"1568 {sim} {out.hex()}")
            if r.random() < 0.15:
                lines += [f"tick {r.choice((200, 1000, 1000, 3000))}", f"stats {sim}"]
        for _ in range(r.choice((1, 5))):
            lines += ["tick 1000", f"stats {sim}"]
    return lines


def noise_of(r, n):
    return bytearray(r.getrandbits(8) for _ in range(n))


def pause():
    lines = [f"tick {pick(20, 200, 400, 400, 1000, 1000, 2500, 3500, 5500, 11000)}"]
    lines += [f"stats {s}" for s in pick((1,), (1,), (2,), (1, 2), (2, 1), (1,), (2,), (1, 2), (0,), (3, 2))]
    return lines


def sweep(tables):
    """Every version of every log twice, at least four rounds of each log."""
    lines, codes = [], sorted(tables) + sorted(EXTRA)
    for turn in range(max(len(rows) for rows in tables.values())):
        for code in codes:
            rows = tables.get(code, [])
            if turn >= max(len(rows), 4):
                continue
            for _ in range(2):
                lines.append(packet(code, rows[turn % len(rows)] if rows else None))
            if code == "B173" and turn < 4:
                lines.append(packet("B173", None))
            if rnd.random() < 0.12:
                lines += pause()
        lines += pause()
    return lines


def session(tables, number, packets=160):
    """A stream as from one modem: mostly one version of each log, picked by the stream number."""
    lines, codes = [], sorted(tables) + sorted(EXTRA)
    own = {code: rows[number % len(rows)] for code, rows in tables.items()}
    heavy = ["B193", "B173", "B97F", "B887", "B883", "B179", "B825"]
    if number % 5 == 3:             # a phone that mostly measures
        heavy += ["B193"] * 24 + ["B179", "B184", "B14D"] * 3
    for _ in range(packets):
        code = rnd.choice(codes + heavy)
        if code == "B173" and rnd.random() < 0.15:
            lines.append(packet("B173", None))
        else:
            rows = tables.get(code)
            lines.append(packet(code, None if rows is None else own[code] if rnd.random() < 0.85 else rnd.choice(rows)))
        if rnd.random() < (0.09 if number % 7 else 0.02):   # some modems are asked rarely: long windows
            lines += pause()
    return lines + pause()


if __name__ == "__main__":
    # Logs whose rows have no maker here yet are left out rather than stopping the run.
    all_tables = {code: rows for code, rows in read_tables().items() if code in MAKERS}
    if len(sys.argv) == 3 and sys.argv[1] == "sweep":
        rnd.seed(int(sys.argv[2]))
        print("\n".join(sweep(all_tables) + rtp_calls(int(sys.argv[2]))))
    elif len(sys.argv) == 5 and sys.argv[1] == "sessions":
        rnd.seed(int(sys.argv[2]))
        os.makedirs(sys.argv[4], exist_ok=True)
        for k in range(int(sys.argv[3])):
            with open(os.path.join(sys.argv[4], f"s{k:04d}.txt"), "w") as f:
                f.write("\n".join(session(all_tables, k)) + "\n")
    else:
        sys.exit(__doc__)
