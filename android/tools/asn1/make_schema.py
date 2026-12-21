#!/usr/bin/env python3
"""Turns 3GPP RRC ASN.1 definitions into the compact schema the app's unaligned-PER decoder reads.

    make_schema.py <out.schema> <root type>[,<root type>...] <file.asn>...

The definitions are compiled with asn1tools (which resolves every reference, constraint and parameter), then the
compiled tree is written out with identical subtrees shared: a list of nodes that name their children by number.

Node shapes (JSON arrays):
  ["I", min, max, ext]                     INTEGER; min/max null when unbounded
  ["B"]  ["N"]                             BOOLEAN, NULL
  ["E", [names], ext, [added names]]       ENUMERATED
  ["BS", min, max, ext]  ["OS", …]         BIT STRING, OCTET STRING with their size bounds; a string that holds a
                                           type of its own (CONTAINING) names it fifth: ["OS", …, "TypeName"]
  ["L", element, min, max, ext]            SEQUENCE OF
  ["Q", ext, [[name, type, optional]…], [[name, type, optional] | ["", group]…]]
                                           SEQUENCE: root members, then extension additions (a group is a "Q" itself)
  ["C", ext, [[name, type]…], [[name, type]…]]   CHOICE: root alternatives, then the added ones
  ["R", "TypeName"]                        a recursive reference, by the name in "named"
  ["CS", min, max, ext, bpc, alphabet]     character string; alphabet is null (direct bpc-bit code point),
                                           a sorted re-indexing string (X.691 §30.5.3 when ub >= 2^bpc), or "UTF8"
  ["T", kind]                              another type the decoder only skips or shows raw
"""
import gzip
import json
import re
import sys

sys.setrecursionlimit(200000)
import asn1tools  # noqa: E402


def containing(files):
    """
    The strings that hold a type of their own, «x OCTET STRING (CONTAINING T)» (and BIT STRING, as 25.331 writes
    its extension containers): asn1tools reads the constraint
    but keeps nothing of it, so it is taken from the text. Keyed by the type the field is written in and the field's
    name ("SystemInformationBlockType1-v890-IEs", "lateNonCriticalExtension"); a type that is such a string itself
    («T1 ::= OCTET STRING (CONTAINING T)») by its own name and None. Also returns every type name the text defines.
    """
    found, defined = {}, set()
    definition = re.compile(r"^([A-Za-z][\w-]*)\s*::=", re.M)
    field = re.compile(r"(::=|[a-z][\w-]*)\s+(?:OCTET|BIT)\s+STRING\s*\(\s*CONTAINING\s+([A-Z][\w-]*)\s*\)")
    for path in files:
        text = re.sub(r"--[^\n]*", "", open(path, encoding="utf-8").read())
        starts = [(m.start(), m.group(1)) for m in definition.finditer(text)]
        defined.update(name for _, name in starts)
        for m in field.finditer(text):
            owner = None
            for at, name in starts:
                if at > m.start():
                    break
                owner = name
            found[(owner, None if m.group(1) == "::=" else m.group(1))] = m.group(2)
    return found, defined


def main():
    out, roots, files = sys.argv[1], sys.argv[2].split(","), sys.argv[3:]
    spec = asn1tools.compile_files(files, "uper")
    holds, defined = containing(files)
    nodes, ids, wanted, named = [], {}, [], {}
    owners = []

    def keep(node):
        key = json.dumps(node, separators=(",", ":"), ensure_ascii=False)
        if key not in ids:
            ids[key] = len(nodes)
            nodes.append(node)
        return ids[key]

    def bound(value):
        return value if isinstance(value, int) else None

    def member(m):
        return [m.name, export(m, m.name), 1 if (m.optional or m.default is not None) else 0]

    def export(t, field=None):
        # The type a field is written in: the nearest one with a name of its own («SEQUENCE» of a type written
        # inline is not one), before the field's own type is entered.
        outer = owners[-1] if owners else None
        own = getattr(t, "type_name", None)
        own = own if own in defined else None
        if own:
            owners.append(own)
        try:
            return export_kind(t, field, own, outer)
        finally:
            if own:
                owners.pop()

    def export_kind(t, field, own, outer):
        kind = type(t).__name__
        ext = 1 if getattr(t, "has_extension_marker", False) else 0
        if kind == "Integer":
            return keep(["I", bound(t.minimum), bound(t.maximum), ext])
        if kind == "Boolean":
            return keep(["B"])
        if kind == "Null":
            return keep(["N"])
        if kind == "Enumerated":
            root = [t.root_index_to_data[i] for i in sorted(t.root_index_to_data)]
            added = t.additions_index_to_data
            return keep(["E", root, 1 if added is not None else 0, [added[i] for i in sorted(added)] if added else []])
        if kind in ("BitString", "OctetString"):
            code = "BS" if kind == "BitString" else "OS"
            held = holds.get((own, None)) if own else None
            if held is None and field is not None:
                held = holds.get((outer, field))
            if held is None:
                return keep([code, bound(t.minimum), bound(t.maximum), ext])
            if held not in named and held not in wanted:
                wanted.append(held)
            return keep([code, bound(t.minimum), bound(t.maximum), ext, held])
        if kind == "SequenceOf":
            return keep(["L", export(t.element_type, field), bound(t.minimum), bound(t.maximum), ext])
        if kind in ("Sequence", "AdditionGroup", "Set"):
            additions = []
            for a in t.additions or []:
                additions.append(["", export(a)] if type(a).__name__ == "AdditionGroup" else member(a))
            return keep(["Q", 1 if t.additions is not None else 0, [member(m) for m in t.root_members], additions])
        if kind == "Choice":
            root = [[m.name, export(m, m.name)] for _, m in sorted(t.root_index_to_member.items())]
            added = t.additions_index_to_member
            return keep(["C", 1 if added is not None else 0, root, [[m.name, export(m, m.name)] for _, m in sorted(added.items())] if added else []])
        if kind == "UTF8String":
            return keep(["CS", None, None, 0, 8, "UTF8"])
        if kind in (
            "VisibleString", "IA5String", "PrintableString", "NumericString",
            "UTCTime", "GeneralizedTime", "BMPString", "UniversalString",
            "GeneralString", "GraphicString", "TeletexString", "T61String",
        ):
            codes = sorted(t.permitted_alphabet.decode_map.values())
            bpc = max(1, (len(codes) - 1).bit_length())
            ub = codes[-1]
            # Per ITU-T X.691 §30.5.3, re-index only when the largest code point does not fit in bpc bits.
            alphabet = "".join(chr(c) for c in codes) if ub >= (1 << bpc) else None
            return keep(["CS", bound(t.minimum), bound(t.maximum), ext, bpc, alphabet])
        if kind == "Recursive":
            if t.type_name not in named and t.type_name not in wanted:
                wanted.append(t.type_name)
            return keep(["R", t.type_name])
        return keep(["T", kind])

    def export_named(name):
        owners.append(name)
        try:
            return export(spec.types[name]._type)
        finally:
            owners.pop()

    result_roots = {name: export_named(name) for name in roots}
    while wanted:
        name = wanted.pop()
        named[name] = None
        named[name] = export_named(name)
    kinds = {}
    for node in nodes:
        kinds[node[0]] = kinds.get(node[0], 0) + 1
    data = json.dumps({"roots": result_roots, "named": named, "nodes": nodes}, separators=(",", ":"), ensure_ascii=False).encode("utf-8")
    with gzip.GzipFile(out, "wb", mtime=0) as file:
        file.write(data)
    held = sum(1 for node in nodes if node[0] in ("OS", "BS") and len(node) > 4)
    print("%s: %d nodes %s, %d holding a type, %d bytes of JSON" % (out, len(nodes), kinds, held, len(data)), file=sys.stderr)


if __name__ == "__main__":
    main()
