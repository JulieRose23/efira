#!/usr/bin/env python3
"""Writes ../diag_layouts.h from diag_layouts.txt (the format is described at the top of that file).

    python3 layouts/gen_layouts.py            # in android/modemd

The header is committed, so building the helper needs no Python.
"""
import os
import re
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
SOURCE = os.path.join(HERE, "diag_layouts.txt")
TARGET = os.path.join(HERE, "..", "diag_layouts.h")


class Log:
    def __init__(self, code, title):
        self.code, self.title = code, title
        self.columns = []      # (name, is_number, how many)
        self.optional = 0      # how many of the last columns a row may leave out
        self.shares = None     # the log whose columns these are
        self.fits = []         # (size: a number or a column, [(field, bits past its end)])
        self.rows = []         # (version text, cells: a list of lists)


def fail(line_number, text):
    sys.exit(f"{SOURCE}:{line_number}: {text}")


def version_number(text, line_number):
    parts = text.split(".")
    if not all(p.isdigit() for p in parts) or len(parts) > 2:
        fail(line_number, f"not a version: {text}")
    return int(parts[0]) if len(parts) == 1 else int(parts[0]) << 16 | int(parts[1])


def read_source():
    logs, log = [], None
    for number, raw in enumerate(open(SOURCE, encoding="utf-8"), 1):
        line = raw.split("#")[0].strip() if raw.lstrip().startswith("#") else raw.strip()
        if not line:
            continue
        words = line.split()
        if words[0] == "log":
            log = Log(words[1], " ".join(words[2:]))
            logs.append(log)
        elif log is None:
            fail(number, "a row before any log")
        elif words[0] == "cols" and words[1] == "=":
            log.shares = next((l for l in logs if l.code == words[2]), None) or fail(number, f"no log {words[2]}")
            log.columns, log.optional = log.shares.columns, log.shares.optional
        elif words[0] == "cols":
            for word in words[1:]:
                m = re.fullmatch(r"([a-z][a-z0-9_]*)(?:\[(\d+)\])?(=?)(\??)", word)
                if not m or (log.optional and not m.group(4)):
                    fail(number, f"not a column: {word}")
                log.columns.append((m.group(1), m.group(3) == "=", int(m.group(2) or 1)))
                log.optional += m.group(4) == "?"
        elif words[0] == "fits":
            size = words[1].rstrip(":")
            fields = [(w.split("+")[0], int(w.split("+")[1]) if "+" in w else 0) for w in words[2:]]
            log.fits.append((size, fields, number))
        elif len(words) == 3 and words[1] == "=":
            like = next((r for r in log.rows if r[0] == words[2]), None) or fail(number, f"no version {words[2]}")
            log.rows.append((words[0], like[1], number))
        else:
            missing = 1 + len(log.columns) - len(words)
            if not 0 <= missing <= log.optional:
                fail(number, f"{len(words) - 1} cells for {len(log.columns)} columns")
            for _, is_number, count in log.columns[len(log.columns) - missing:]:
                words.append(",".join(["0" if is_number else "-"] * count))
            cells = []
            for word, (name, is_number, count) in zip(words[1:], log.columns):
                parts = word.split(",")
                if len(parts) != count:
                    fail(number, f"{name}: {len(parts)} values for {count}")
                cells.append([parse_cell(p, is_number, name, number) for p in parts])
            log.rows.append((words[0], cells, number))
    return logs


def parse_cell(text, is_number, name, line_number):
    if is_number:
        if not re.fullmatch(r"-?\d+", text):
            fail(line_number, f"{name}: not a number: {text}")
        return int(text)
    if text == "-":
        return None
    m = re.fullmatch(r"(\d+):(\d+)", text)
    if not m or not 1 <= int(m.group(2)) <= 32 or int(m.group(1)) >= 1 << 24:
        fail(line_number, f"{name}: not a field: {text}")
    return int(m.group(1)), int(m.group(2))


def check(log):
    names = [c[0] for c in log.columns]
    seen = set()
    for version, cells, number in log.rows:
        if version_number(version, number) in seen:
            fail(number, f"version {version} twice")
        seen.add(version_number(version, number))
        for size, fields, fits_line in log.fits:
            if size.isdigit():
                room = int(size) * 8
            elif size in names and log.columns[names.index(size)][1]:
                room = cells[names.index(size)][0] * 8
            else:
                fail(fits_line, f"no number column {size}")
            for field, past in fields:
                if field not in names or log.columns[names.index(field)][1]:
                    fail(fits_line, f"no field column {field}")
                for value in cells[names.index(field)]:
                    if value and value[0] + value[1] + past > room:
                        fail(number, f"{field} ends past the {room // 8} bytes of {size}")


def write_header(logs):
    out = ["/* Where each version of a modem log keeps what the helper reads: one table per log, a row per version.",
           " * Written by layouts/gen_layouts.py from layouts/diag_layouts.txt — change that file, not this one.",
           " * A cell is a bit field (FLD(first bit, width), 0 when the version has none) or a plain number; the columns",
           " * are named by the enum above each table and read with the helpers of diag_read.h. */",
           "#ifndef DIAG_LAYOUTS_H", "#define DIAG_LAYOUTS_H", ""]
    for log in logs:
        check(log)
        owner = log.shares or log
        out.append(f"/* {log.code}: {log.title} */")
        if not log.shares:
            names, at = [f"{log.code}_VERSION"], 1
            for name, _, count in log.columns:
                names.append(f"{log.code}_{name.upper()}" + (f" = {at}" if count > 1 or at != len(names) else ""))
                at += count
            names.append(f"{log.code}_COLUMNS = {at}")
            text = "enum { "
            for name in names:
                if len(text.split("\n")[-1]) + len(name) > 114:
                    text += "\n       "
                text += name + ", "
            out.append(text.rstrip(", ") + " };")
        out.append(f"static const int32_t {log.code}_ROWS[][{owner.code}_COLUMNS] = {{")
        for version, cells, number in log.rows:
            v = version.split(".")
            row = [f"VER({v[0]}, {v[1]})" if len(v) == 2 else v[0]]
            for values in cells:
                for value in values:
                    row.append("0" if value is None else str(value) if isinstance(value, int) else f"FLD({value[0]}, {value[1]})")
            line = "    { "
            for cell in row:
                if len(line.split("\n")[-1]) + len(cell) > 114:
                    line += "\n      "
                line += cell + ", "
            out.append(line.rstrip(", ") + " },")
        out.append("};")
        out.append("")
    out.append("#endif")
    lines = [line.rstrip() for part in out for line in part.split("\n")]
    open(TARGET, "w", encoding="utf-8").write("\n".join(lines) + "\n")


if __name__ == "__main__":
    all_logs = read_source()
    write_header(all_logs)
    print(f"{os.path.normpath(TARGET)}: {len(all_logs)} logs, {sum(len(l.rows) for l in all_logs)} versions")
