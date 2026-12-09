#!/usr/bin/env python3
"""Regenerate the default-avatar pool bundled in src/main/resources/avatars/.

    python3 scripts/avatar-pool/generate.py [--per-style 30]

New accounts get one of these at random on their first sign-in (see DefaultAvatars.java). Faces
come from DiceBear's `lorelei` (CC0) and `adventurer` (CC BY 4.0) styles, which is why the folder
ships an ATTRIBUTION.md. The seeds are fixed, so re-running reproduces the same pool. Only run this
when you want a different pool; the result is committed, nothing calls DiceBear at runtime.
"""

import argparse
import urllib.request
from pathlib import Path

OUT = Path(__file__).resolve().parents[2] / "src/main/resources/avatars"
STYLES = ["lorelei", "adventurer"]
BACKGROUNDS = "b6e3f4,ffd5dc,d1d4f9,c0aede,ffdfbf,c1f0c8"

ATTRIBUTION = """# Default avatar credits

The default profile pictures in this folder are generated with DiceBear (https://www.dicebear.com,
MIT) from two illustration styles, both by Lisa Wischofsky:

- **Lorelei**: https://www.figma.com/community/file/1198749693280469639, CC0 1.0
  (https://creativecommons.org/publicdomain/zero/1.0/). No credit required.
- **Adventurer**: https://www.figma.com/community/file/1184595184137881796, licensed under
  CC BY 4.0 (https://creativecommons.org/licenses/by/4.0/). **Attribution is required**, so
  keep a visible credit for it wherever the product publishes its third-party notices.

Each face was produced by DiceBear's `png` endpoint, remixed by choosing a seed and a background
colour; nothing else was changed. Regenerate with `scripts/avatar-pool/generate.py`.
"""


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--per-style", type=int, default=30)
    count = parser.parse_args().per_style
    OUT.mkdir(parents=True, exist_ok=True)
    names = []
    for style in STYLES:
        for n in range(1, count + 1):
            name = f"{style}-{n:02d}.png"
            url = (f"https://api.dicebear.com/9.x/{style}/png?seed=zukx-{style}-{n:02d}"
                   f"&size=256&backgroundColor={BACKGROUNDS}")
            request = urllib.request.Request(url, headers={"User-Agent": "zukx-avatar-pool/1.0"})
            with urllib.request.urlopen(request, timeout=30) as response:
                (OUT / name).write_bytes(response.read())
            names.append(name)
    (OUT / "manifest.txt").write_text("\n".join(names) + "\n")
    (OUT / "ATTRIBUTION.md").write_text(ATTRIBUTION)
    print(f"Wrote {len(names)} avatars to {OUT}")


if __name__ == "__main__":
    main()
