"""Third-party conforming-renderer cross-check: ffmpeg auto-rotation.

ffmpeg's JPEG decoder applies the EXIF Orientation tag on decode (auto
rotation), the same contract the Android system gallery fulfills via
ExifInterface. This script:
  1. decodes each fixture through ffmpeg (no transform flags),
  2. asserts the output is landscape 640x480 for all 8 (tags 5-8 store
     portrait 480x640, so a size swap proves the rotation happened),
  3. pixel-diffs the ffmpeg render against the upright reference.

Result JSON: evidence/ffmpeg_autorotate_results.json
Exit 0 = all 8 rendered upright within JPEG-noise tolerance.
"""

import json
import os
import subprocess
import sys

from PIL import Image

HERE = os.path.dirname(os.path.abspath(__file__))
FIX = HERE  # fixtures live next to this script
REF = os.path.join(HERE, "_base_upright_reference.png")
WORK = "/opt/data/.tmp/ffmpeg_autorotate"
os.makedirs(WORK, exist_ok=True)

reference = Image.open(REF).convert("RGB")
ra = reference.load()
w, h = reference.size

results = {}
ok_all = True
for n in range(1, 9):
    src = os.path.join(FIX, f"orient_{n}.jpg")
    dst = os.path.join(WORK, f"ff_{n}.jpg")
    if os.path.exists(dst):
        os.remove(dst)
    r = subprocess.run(
        ["ffmpeg", "-y", "-loglevel", "error", "-i", src, "-frames:v", "1", dst],
        capture_output=True, text=True,
    )
    if r.returncode != 0 or not os.path.isfile(dst):
        print(f"orient_{n}.jpg: ffmpeg FAILED rc={r.returncode} {r.stderr.strip()[:120]}")
        ok_all = False
        continue
    im = Image.open(dst).convert("RGB")
    entry = {"ffmpeg_size": list(im.size)}
    if im.size != (w, h):
        print(f"orient_{n}.jpg: ffmpeg render size {im.size} != {(w, h)} (rotation not applied?)")
        entry["verdict"] = "FAIL_SIZE"
        ok_all = False
    else:
        da = im.load()
        total = w * h
        sum_abs = 0
        max_abs = 0
        for y in range(h):
            for x in range(w):
                pr, pg, pb = ra[x, y]
                dr, dg, db = da[x, y]
                md = max(abs(pr - dr), abs(pg - dg), abs(pb - db))
                sum_abs += (abs(pr - dr) + abs(pg - dg) + abs(pb - db)) / 3.0
                max_abs = max(max_abs, md)
        entry["mean_abs_diff"] = round(sum_abs / total, 3)
        entry["max_abs_diff"] = max_abs
        if entry["mean_abs_diff"] >= 3.0:
            entry["verdict"] = "FAIL_DIFF"
            ok_all = False
        else:
            entry["verdict"] = "PASS_UPRIGHT"
    results[f"orient_{n}.jpg"] = entry
    print(f"orient_{n}.jpg: ffmpeg size={entry['ffmpeg_size']} "
          f"mean_abs_diff={entry.get('mean_abs_diff')} max={entry.get('max_abs_diff')} "
          f"-> {entry['verdict']}")

print("FFMPEG AUTO-ROTATE CROSS-CHECK:", "PASS - all 8 rendered upright" if ok_all else "FAIL")
with open(os.path.join(HERE, "evidence", "ffmpeg_autorotate_results.json"), "w") as f:
    json.dump(results, f, indent=2)
sys.exit(0 if ok_all else 1)
