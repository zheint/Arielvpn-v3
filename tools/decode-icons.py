#!/usr/bin/env python3
"""Decode baby launcher icons (stored base64 so text-only pushes work)."""
import base64, pathlib
cur=None
for line in pathlib.Path(__file__).with_name('icons.b64').read_text().splitlines():
    if line.startswith('=== '):
        cur=pathlib.Path(line[4:].strip()); cur.parent.mkdir(parents=True, exist_ok=True)
    elif line.strip() and cur:
        cur.write_bytes(base64.b64decode(line.strip()))
print('icons decoded')
