#!/usr/bin/env python3
"""
Builds app/src/main/assets/plmn.tsv: MCC → country (ISO 3166) and MCC+MNC → network name.

Sources (Apache 2.0, the Android Open Source Project): the carrier ID list (assets/latest_carrier_id/carrier_list.textpb
of packages/providers/TelephonyProvider) and MccTable.java (frameworks/opt/telephony). Downloaded when no paths are
given:

    python3 tools/plmn_list.py [carrier_list.textpb MccTable.java]

A code's name is the carrier the list matches by the code alone (the network's owner); where every entry also asks
for a GID, SPN or IMSI prefix (MVNOs on the network), the name most of them carry. plmn_fixes.tsv beside this script
replaces the names the list keeps from before a rename, merger or reassignment of the code, legal names where the
network has a brand, placeholders and names in non-Latin script. plmn_wikipedia.tsv (CC BY-SA 4.0, see its head)
adds the networks the list does not have; where the list has the code, its name stays. plmn_satellite.tsv names the
operators' satellite networks as phones show them, over both.
"""
import base64
import codecs
import collections
import os
import re
import sys
import urllib.request

BASE = "https://android.googlesource.com/platform"
CARRIERS = BASE + "/packages/providers/TelephonyProvider/+/refs/heads/main/assets/latest_carrier_id/carrier_list.textpb?format=TEXT"
MCC_TABLE = BASE + "/frameworks/opt/telephony/+/refs/heads/main/src/java/com/android/internal/telephony/MccTable.java?format=TEXT"

HERE = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.join(HERE, "..", "app", "src", "main", "assets", "plmn.tsv")
FIXES_FILE = os.path.join(HERE, "plmn_fixes.tsv")
ADDED_FILE = os.path.join(HERE, "plmn_wikipedia.tsv")
SATELLITE_FILE = os.path.join(HERE, "plmn_satellite.tsv")

# Attribute keys that do not narrow the match to part of the code's subscribers.
NOT_NARROWING = {"mccmnc_tuple", "privilege_access_rule"}


def fetch(url):
    # googlesource serves ?format=TEXT as base64.
    with urllib.request.urlopen(url, timeout=60) as response:
        return base64.b64decode(response.read()).decode("utf-8")


def unquote(raw):
    # Text-format strings: UTF-8, some non-ASCII written as octal escapes of its bytes.
    return codecs.escape_decode(raw.encode("utf-8"))[0].decode("utf-8")


def carriers(text):
    for block in re.split(r"\ncarrier_id \{", "\n" + text)[1:]:
        cid = int(re.search(r"canonical_id: (\d+)", block).group(1))
        name = re.search(r'carrier_name: "((?:[^"\\]|\\.)*)"', block)
        if not name:
            continue
        for attribute in re.findall(r"carrier_attribute \{(.*?)\n  \}", block, re.S):
            codes = re.findall(r'mccmnc_tuple: "(\d+)"', attribute)
            keys = set(re.findall(r"^\s+(\w+):", attribute, re.M))
            yield cid, unquote(name.group(1)).strip(), codes, not (keys - NOT_NARROWING)


def table(path):
    with open(path, encoding="utf-8") as source:
        rows = [line.rstrip("\n").split("\t") for line in source if line.strip() and not line.startswith("#")]
    return {code: name.strip() for code, name in rows}


def countries(source):
    return {int(mcc): iso for mcc, iso in re.findall(r'new MccEntry\((\d+),\s*"([a-z]{2})"', source)}


def clean(name, iso):
    # "T-Mobile - US", "C Spire-US": the country is shown apart.
    if iso:
        name = re.sub(r"\s*-\s*" + iso + r"$", "", name, flags=re.I)
    return name.strip()


def main():
    if len(sys.argv) == 3:
        carrier_text = open(sys.argv[1], encoding="utf-8").read()
        mcc_text = open(sys.argv[2], encoding="utf-8").read()
    else:
        carrier_text, mcc_text = fetch(CARRIERS), fetch(MCC_TABLE)
    version = re.search(r"^version: (\d+)", carrier_text, re.M)
    iso_of = countries(mcc_text)
    owner, others = {}, collections.defaultdict(collections.Counter)
    for cid, name, codes, whole in carriers(carrier_text):
        for code in codes:
            if not 5 <= len(code) <= 6:
                continue
            if whole:
                if code not in owner or cid < owner[code][0]:
                    owner[code] = (cid, name)
            else:
                others[code][name] += 1
    names = {code: name for code, (_, name) in owner.items()}
    for code, counted in others.items():
        names.setdefault(code, counted.most_common(1)[0][0])
    fixed = table(FIXES_FILE)
    # A fix the list has caught up with, or a code it no longer has, is worth dropping from the file.
    for code, name in fixed.items():
        if code not in names:
            print(f"plmn_fixes.tsv: {code} is not in the list", file=sys.stderr)
        elif clean(names[code], iso_of.get(int(code[:3]))) == name:
            print(f"plmn_fixes.tsv: {code} {name!r} is already the list's name", file=sys.stderr)
    names.update(fixed)
    added = 0
    for code, name in table(ADDED_FILE).items():
        if code in names:
            print(f"plmn_wikipedia.tsv: {code} is in the list now", file=sys.stderr)
        else:
            names[code] = name
            added += 1
    satellite = table(SATELLITE_FILE)
    names.update(satellite)
    lines = ["# MCC → ISO 3166 country; MCC+MNC → network. Android Open Source Project data (Apache 2.0), carrier list version "
             + (version.group(1) if version else "?") + f"; {len(fixed)} names replaced by tools/plmn_fixes.tsv; {added} networks"
             " added from the English Wikipedia lists of mobile network codes (CC BY-SA 4.0), tools/plmn_wikipedia.tsv;"
             f" {len(satellite)} satellite networks named by tools/plmn_satellite.tsv."]
    lines += [f"{mcc:03d}\t{iso}" for mcc, iso in sorted(iso_of.items())]
    for code in sorted(names, key=lambda c: (int(c[:3]), int(c[3:]), len(c))):
        name = clean(names[code], iso_of.get(int(code[:3])))
        if name and "\t" not in name:
            lines.append(f"{code}\t{name}")
    with open(OUT, "w", encoding="utf-8") as out:
        out.write("\n".join(lines) + "\n")
    print(f"{OUT}: {len(iso_of)} countries, {len(lines) - 1 - len(iso_of)} networks, {os.path.getsize(OUT)} bytes")


if __name__ == "__main__":
    main()
