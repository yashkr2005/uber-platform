#!/usr/bin/env python3
"""Every link in our documents must lead somewhere: to a file that exists, and to a heading in it.

Web addresses are not tried. `make docs-check`. Python standard library only.
"""
import pathlib
import re
import subprocess
import sys

ROOT = pathlib.Path(__file__).resolve().parents[2]


def anchors(page):
    """The names GitHub gives to the headings: small letters, no punctuation, "-1" when one comes twice."""
    seen, names = {}, set()
    for heading in re.findall(r"^#{1,6} +(.+?) *$", re.sub(r"^```.*?^```", "", page.read_text(), flags=re.M | re.S), re.M):
        name = re.sub(r"[^\w\- ]", "", re.sub(r"\[([^]]*)\]\([^)]*\)", r"\1", heading).lower()).replace(" ", "-")
        names.add(name if name not in seen else f"{name}-{seen[name]}")
        seen[name] = seen.get(name, 0) + 1
    return names


def main():
    listed = subprocess.run(["git", "ls-files", "--cached", "--others", "--exclude-standard", "*.md"], cwd=ROOT, capture_output=True, text=True, check=True).stdout.split()
    wrong, many = [], 0
    for page in (ROOT / name for name in listed if (ROOT / name).exists()):
        text = re.sub(r"^```.*?^```|`[^`\n]*`", "", page.read_text(), flags=re.M | re.S)
        for link in re.findall(r"\]\(([^)\s]+)\)", text):
            if re.match(r"[a-z]+:", link):
                continue
            many += 1
            file, _, name = link.partition("#")
            target = (page.parent / file).resolve() if file else page
            if not target.exists():
                wrong.append(f"{page.relative_to(ROOT)}: {link}: no such file")
            elif name and target.suffix == ".md" and name not in anchors(target):
                wrong.append(f"{page.relative_to(ROOT)}: {link}: no such heading")
    print("\n".join(wrong) or f"All {many} links in {len(listed)} documents lead somewhere.")
    sys.exit(bool(wrong))


if __name__ == "__main__":
    main()
