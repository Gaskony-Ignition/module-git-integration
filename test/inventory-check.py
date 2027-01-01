#!/usr/bin/env python3
"""Checks docs/TESTING.md's Action inventory against the tests it names.

Every quoted name in a Test cell must be the name of a check in the file named before it (a
dz/dzk/check/test call in a .js suite, a method in a Java test), so a renamed or deleted test cannot
leave a row that only looks covered. Run from the repository root; exits 1 on any miss.
"""
import re
import sys
from pathlib import Path

doc = Path("docs/TESTING.md").read_text()
part = doc.split("## Action inventory", 1)[1].split("\n## ", 1)[0]
rows = [l for l in part.splitlines() if l.startswith("|")][2:]
cache = {}
miss = 0


def text(path):
    if path not in cache:
        p = Path(path)
        cache[path] = p.read_text() if p.is_file() else None
    return cache[path]


def js_unescape(s):
    return s.replace("\\'", "'").replace('\\"', '"').replace("\\\\", "\\")


def found(q, names):
    """A name, or one shortened with an ellipsis: its pieces in order inside one check's name.
    Only check names count: a name that survives only in a comment or a string is not a test."""
    if q in names:
        return True
    parts = [x.strip() for x in q.split("…") if x.strip()]
    if not parts:
        return False
    for n in names:
        at = 0
        for x in parts:
            at = n.find(x, at)
            if at < 0:
                break
            at += len(x)
        else:
            return True
    return False


for row in rows:
    cells = [c.strip() for c in row.strip().strip("|").split("|")]
    if len(cells) < 4:
        continue
    action, test = cells[0], cells[2]
    # Each backticked path, and the quoted names after it up to the next path.
    for m in re.finditer(r"`([^`]+)`((?:(?!`).)*)", test):
        path, rest = m.group(1), m.group(2)
        body = text(path)
        if body is None:
            if "/" in path or "." in path.split("/")[-1]:
                print(f"MISSING FILE {path}: {action}")
                miss += 1
            continue
        if path.endswith(".js"):
            names = {js_unescape(x) for x in re.findall(r"""(?<![\w.])(?:dz|dzk|check|step|test|it|t)\(\s*'((?:[^'\\]|\\.)*)'""", body)}
            names |= {js_unescape(x) for x in re.findall(r"""(?<![\w.])(?:dz|dzk|check|step|test|it|t)\(\s*"((?:[^"\\]|\\.)*)\"""", body)}
            names |= {x for x in re.findall(r"(?<![\w.])(?:dz|dzk|check|step|test|it|t)\(\s*`([^`$]*)`", body)}
            # Names built in a loop (`History › search by ${field} …`): a pattern, ${…} any text.
            pats = [re.compile("^" + ".*".join(re.escape(x) for x in re.split(r"\$\{[^}]*\}", t)) + "$")
                    for t in re.findall(r"(?<![\w.])(?:dz|dzk|check|step|test|it|t)\(\s*`([^`]*\$\{[^`]*)`", body)]
            for q in re.findall(r'"((?:[^"\\]|\\.)*)"', rest):
                q = q.replace('\\"', '"')
                if not found(q, names) and not any(
                        pt.match(q) or all(x in pt.pattern.replace("\\", "") for x in q.split("…") if x.strip())
                        for pt in pats):
                    print(f"NO TEST {path} \"{q}\": {action}")
                    miss += 1
        elif path.endswith(".java"):
            for w in re.findall(r"\b([a-z][A-Za-z0-9]+)\b", rest.split('"')[0]):
                if re.search(r"[A-Z]", w) and not re.search(rf"\b{w}\s*\(", body):
                    print(f"NO METHOD {path} {w}: {action}")
                    miss += 1
print(f"{len(rows)} rows, {miss} missing")
sys.exit(1 if miss else 0)
