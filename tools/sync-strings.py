#!/usr/bin/env python3
"""Keeps Android strings.xml/plurals and the server's shared JSON strings in exact sync.

Usage:
  python3 tools/sync-strings.py --import-android   # canonical JSON <- Android XML
  python3 tools/sync-strings.py --write            # Android XML <- canonical JSON
  python3 tools/sync-strings.py --check            # verify zero drift (CI)
"""
from __future__ import annotations

import json
import pathlib
import re
import sys
import xml.etree.ElementTree as ET
from xml.sax.saxutils import escape

ROOT = pathlib.Path(__file__).resolve().parent.parent
JSON_PATH = ROOT / "core/src/main/resources/i18n/shared_strings.json"
FILES = {
    "en": ROOT / "app/src/main/res/values/strings.xml",
    "es": ROOT / "app/src/main/res/values-es/strings.xml",
}
SPEC = re.compile(r"%(?:\d+\$)?[a-zA-Z]")


def android_unescape(value: str) -> str:
    out = []
    i = 0
    while i < len(value):
        if value[i] == "\\" and i + 1 < len(value):
            nxt = value[i + 1]
            if nxt == "n":
                out.append("\n")
            elif nxt == "t":
                out.append("\t")
            elif nxt in ("'", '"', "\\"):
                out.append(nxt)
            else:
                out.append(nxt)
            i += 2
        else:
            out.append(value[i])
            i += 1
    return "".join(out)


def android_escape(value: str) -> str:
    value = value.replace("\\", "\\\\").replace("\n", "\\n").replace("\t", "\\t")
    value = value.replace("'", "\\'").replace('"', '\\"')
    return escape(value)


def parse_android(path: pathlib.Path):
    parser = ET.XMLParser()
    root = ET.parse(path, parser=parser).getroot()
    elems = root.findall("string")
    names = [e.attrib["name"] for e in elems]
    if len(names) != len(set(names)):
        dupes = sorted({n for n in names if names.count(n) > 1})
        raise SystemExit(f"Duplicate <string> entries in {path}: {dupes[:10]}")
    strings = {e.attrib["name"]: android_unescape("".join(e.itertext())) for e in elems}
    plurals = {
        e.attrib["name"]: {q.attrib["quantity"]: android_unescape("".join(q.itertext())) for q in e.findall("item")}
        for e in root.findall("plurals")
    }
    return strings, plurals


def load_canonical():
    raw = json.loads(JSON_PATH.read_text(encoding="utf-8"))
    strings = {lang: raw["strings"][lang] for lang in ("en", "es")}
    plurals = {lang: raw["plurals"][lang] for lang in ("en", "es")}
    return strings, plurals


def validate(strings, plurals):
    en_keys = set(strings["en"])
    es_keys = set(strings["es"])
    if en_keys != es_keys:
        raise SystemExit(f"String key mismatch: only en={sorted(en_keys - es_keys)[:10]}, only es={sorted(es_keys - en_keys)[:10]}")
    errors = []
    for key in sorted(en_keys):
        if sorted(SPEC.findall(strings["en"][key])) != sorted(SPEC.findall(strings["es"][key])):
            errors.append(f"format mismatch in {key}")
    for name, en_q in plurals["en"].items():
        es_q = plurals["es"].get(name, {})
        for q, txt in en_q.items():
            if q not in es_q:
                errors.append(f"missing plural quantity {name}:{q} in es")
            elif sorted(SPEC.findall(txt)) != sorted(SPEC.findall(es_q[q])):
                errors.append(f"plural format mismatch {name}:{q}")
    if errors:
        raise SystemExit("Parity errors:\n" + "\n".join(errors[:30]))


def write_android(strings, plurals):
    for lang, path in FILES.items():
        text = path.read_text(encoding="utf-8")
        seen = set()
        # Whole-pass regex substitution keeps XML comments and surrounding formatting intact.
        # Existing non-name attributes (formatted="false", translatable="false") are preserved,
        # and any duplicate <string> blocks left by earlier runs are collapsed to one.
        def sub_string(m):
            attrs = m.group(1)
            key_match = re.search(r'name="([^"]+)"', attrs)
            if not key_match:
                return m.group(0)
            key = key_match.group(1)
            if key in seen:
                return ""
            seen.add(key)
            if key not in strings[lang]:
                return m.group(0)
            extra = "".join(
                f' {attr[0]}="{attr[1]}"'
                for attr in re.findall(r'([a-zA-Z_:-]+)="([^"]*)"', attrs)
                if attr[0] != "name"
            )
            value = strings[lang][key]
            # Values with a literal % and no format specifiers need formatted="false" on Android.
            if "formatted=" not in extra and "%" in value and not SPEC.search(value):
                extra += ' formatted="false"'
            return f'<string name="{key}"{extra}>{android_escape(value)}</string>'
        text = re.sub(r'<string\b([^>]*)>(.*?)</string>', sub_string, text, flags=re.S)

        def sub_plural(m):
            name = m.group(1)
            if name not in plurals[lang]:
                return m.group(0)
            items = "".join(
                f'\n        <item quantity="{q}">{android_escape(v)}</item>'
                for q, v in plurals[lang][name].items()
            ) + "\n    "
            return f'<plurals name="{name}">{items}</plurals>'
        text = re.sub(r'<plurals\s+name="([^"]+)"\s*>.*?</plurals>', sub_plural, text, flags=re.S)

        missing_keys = sorted(set(strings[lang]) - seen)
        additions = "".join(
            f'    <string name="{key}">{android_escape(strings[lang][key])}</string>\n'
            for key in missing_keys
        )
        missing_plurals = sorted(set(plurals[lang]) - set(re.findall(r'<plurals\s+name="([^"]+)"', text)))
        for name in missing_plurals:
            items = "".join(
                f'\n        <item quantity="{q}">{android_escape(v)}</item>'
                for q, v in plurals[lang][name].items()
            ) + "\n    "
            additions += f'    <plurals name="{name}">{items}</plurals>\n'
        if additions:
            text = text.replace("</resources>", additions + "</resources>")
        path.write_text(text, encoding="utf-8")


def check_against_android(strings, plurals):
    problems = []
    for lang, path in FILES.items():
        actual_s, actual_p = parse_android(path)
        expected_s = strings[lang]
        expected_p = plurals[lang]
        for key, value in expected_s.items():
            if actual_s.get(key) != value:
                problems.append(f"{path.name}:{key}: Android={actual_s.get(key)!r} JSON={value!r}")
        extra_s = set(actual_s) - set(expected_s)
        if extra_s:
            problems.append(f"{path.name}: extra strings not in JSON: {sorted(extra_s)[:10]}")
        extra_p = set(actual_p) - set(expected_p)
        if extra_p:
            problems.append(f"{path.name}: extra plurals not in JSON: {sorted(extra_p)[:10]}")
        for name, qs in expected_p.items():
            if actual_p.get(name) != qs:
                problems.append(f"{path.name}: plural {name} differs from JSON")
    if problems:
        raise SystemExit("Strings drift detected:\n" + "\n".join(problems[:25]) + "\nRun: python3 tools/sync-strings.py --write")


def main():
    mode = sys.argv[1] if len(sys.argv) > 1 else "--check"
    if mode == "--import-android":
        en_s, en_p = parse_android(FILES["en"])
        es_s, es_p = parse_android(FILES["es"])
        strings = {"en": en_s, "es": es_s}
        plurals = {"en": en_p, "es": es_p}
        validate(strings, plurals)
        JSON_PATH.parent.mkdir(parents=True, exist_ok=True)
        JSON_PATH.write_text(
            json.dumps({"strings": strings, "plurals": plurals}, ensure_ascii=False, indent=2) + "\n",
            encoding="utf-8",
        )
        check_against_android(strings, plurals)
        print(f"Wrote {len(en_s)} strings and {len(en_p)} plurals per language to {JSON_PATH.relative_to(ROOT)}")
    elif mode == "--write":
        strings, plurals = load_canonical()
        validate(strings, plurals)
        write_android(strings, plurals)
        check_against_android(strings, plurals)
        print("Android strings.xml files updated and verified against JSON.")
    elif mode == "--check":
        strings, plurals = load_canonical()
        validate(strings, plurals)
        check_against_android(strings, plurals)
        print("Strings parity OK.")
    else:
        raise SystemExit(__doc__)


if __name__ == "__main__":
    main()
