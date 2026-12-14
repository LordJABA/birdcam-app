#!/usr/bin/env python3
"""
Generate 8 EXIF-orientation JPEG fixtures (orient_1.jpg .. orient_8.jpg).

Convention (real-camera style): the stored pixels are PRE-TRANSFORMED exactly
the way a camera stores a photo taken in that orientation, and the EXIF
Orientation tag tells a viewer how to transform them back to upright.
So a tag-aware viewer (gallery) sees the SAME upright scene in all 8 files,
while a tag-blind viewer sees 8 different rotations/flips.

Correctness gates inside this script (no trust in any single library):
  1. Spec-table check: for each orientation value, a synthetic marker grid is
     remapped with the pure-python coordinate map derived from the EXIF spec
     ("0th row / 0th column" table) and the result is compared against the
     reference description (exiftool naming) semantics.
  2. PIL-op matching: the PIL Transpose op equal to the spec remap is found
     empirically (no hardcoded assumptions about ROTATE_90 direction etc.).
  3. Inverse check: baking uses the inverse op; display(op(stored)) == base
     is asserted pixel-exactly before saving.
  4. After writing the tag (exiftool if available, else Pillow), the file is
     re-read and: (a) tag value parsed from raw JPEG APP1 bytes with a tiny
     independent TIFF parser, (b) Pillow getexif, (c) ImageOps.exif_transpose
     normalization compared to the upright base within JPEG lossy tolerance.
"""
import os
import shutil
import struct
import sys

from PIL import Image, ImageDraw, ImageFont, ImageOps

W, H = 640, 480
OUT_DIR = "/opt/data/shared/birdcam/tests/orientation_fixtures"
FONT_BOLD = "/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf"

EXIFTOOL = shutil.which("exiftool")   # metadata-only tag writer (preferred)
for cand in sys.argv[1:]:             # explicit path override
    if os.path.isfile(cand) and os.access(cand, os.X_OK):
        EXIFTOOL = cand
        break

# ---------------------------------------------------------------- spec table
# EXIF Orientation values 1..8: where the stored image's 0th row and 0th
# column end up in the displayed (visual) image, per the EXIF 2.32 spec.
# Each orientation is one of the 8 dihedral symmetries; fixing row-0 and
# col-0 destinations fixes the map. We encode the DISPLAY transform
# (what a tag-aware viewer applies to stored pixels to show the scene
# upright), cross-checked against exiftool's printable names:
#   1 Horizontal (normal)                          identity
#   2 Mirror horizontal                            flip LR
#   3 Rotate 180                                   rot 180
#   4 Mirror vertical                              flip UD
#   5 Mirror horizontal and rotate 270 CW          transpose (main diagonal)
#   6 Rotate 90 CW                                 rot 90 CW
#   7 Mirror horizontal and rotate 90 CW           anti-transpose
#   8 Rotate 270 CW                                rot 90 CCW
# Returns (out_w, out_h, display_map) with display_map(sx, sy) -> (vx, vy).
def spec_display(n, w, h):
    if n == 1:
        return (w, h, lambda x, y: (x, y))
    if n == 2:
        return (w, h, lambda x, y: (w - 1 - x, y))
    if n == 3:
        return (w, h, lambda x, y: (w - 1 - x, h - 1 - y))
    if n == 4:
        return (w, h, lambda x, y: (x, h - 1 - y))
    if n == 5:
        return (h, w, lambda x, y: (y, x))
    if n == 6:
        return (h, w, lambda x, y: (h - 1 - y, x))
    if n == 7:
        return (h, w, lambda x, y: (h - 1 - y, w - 1 - x))
    if n == 8:
        return (h, w, lambda x, y: (y, w - 1 - x))
    raise ValueError(n)


def remap_apply(img, n):
    """Apply the spec display transform to an image via pure coordinate math
    (forward scatter; the map is a bijection so no inverse is needed)."""
    w, h = img.size
    ow, oh, f = spec_display(n, w, h)
    src = img.load()
    out = Image.new(img.mode, (ow, oh))
    dst = out.load()
    for sy in range(h):
        for sx in range(w):
            vx, vy = f(sx, sy)
            dst[vx, vy] = src[sx, sy]
    return out


def spec_constraint_check():
    """Verify each spec_display map against the EXIF spec's row0/col0 table
    using mid-edge probe points (corners are ambiguous, edges are not)."""
    probes = {
        # orientation: (row0-edge destination, col0-edge destination)
        # destination named from the VISUAL image's perspective
        1: ("top", "left"),
        2: ("top", "right"),
        3: ("bottom", "right"),
        4: ("bottom", "left"),
        5: ("left", "top"),
        6: ("right", "top"),
        7: ("right", "bottom"),
        8: ("left", "bottom"),
    }
    w, h = 640, 480
    ok = True
    for n, (row0_dest, col0_dest) in probes.items():
        ow, oh, f = spec_display(n, w, h)
        # stored row-0 middle point and col-0 middle point
        vx, vy = f(w // 2, 0)      # a point on stored row 0
        cx, cy = f(0, h // 2)      # a point on stored col 0
        def edge_of(x, y):
            if y == 0: return "top"
            if y == oh - 1: return "bottom"
            if x == 0: return "left"
            if x == ow - 1: return "right"
            return "interior"
        r = edge_of(vx, vy)
        c = edge_of(cx, cy)
        good = (r == row0_dest) and (c == col0_dest)
        ok &= good
        print(f"  spec check orient {n}: row0->{r} (want {row0_dest}), "
              f"col0->{c} (want {col0_dest}) {'OK' if good else 'FAIL'}")
    return ok


# ---------------------------------------------------------------- PIL op matching
PIL_OPS = {
    "identity": None,
    "FLIP_LEFT_RIGHT": Image.Transpose.FLIP_LEFT_RIGHT,
    "ROTATE_180": Image.Transpose.ROTATE_180,
    "FLIP_TOP_BOTTOM": Image.Transpose.FLIP_TOP_BOTTOM,
    "TRANSPOSE": Image.Transpose.TRANSPOSE,
    "TRANSVERSE": Image.Transpose.TRANSVERSE,
    "ROTATE_90": Image.Transpose.ROTATE_90,
    "ROTATE_270": Image.Transpose.ROTATE_270,
}


def apply_pil_op(img, op):
    return img.copy() if op is None else img.transpose(op)


def match_ops(base):
    """For each orientation, find (a) the PIL op equal to the spec display
    map, and (b) the PIL op that inverts it (the bake transform)."""
    matching = {}
    for n in range(1, 9):
        expected = remap_apply(base, n)
        display_op = None
        for name, op in PIL_OPS.items():
            if apply_pil_op(base, op) == expected:
                display_op = (name, op)
                break
        assert display_op, f"no PIL op matches spec display for orientation {n}"
        # inverse: op2 such that op2(display(base)) == base
        bake_op = None
        for name, op in PIL_OPS.items():
            if apply_pil_op(apply_pil_op(base, display_op[1]), op) == base:
                bake_op = (name, op)
                break
        assert bake_op, f"no inverse op for orientation {n}"
        matching[n] = {"display": display_op, "bake": bake_op}
    return matching


# ---------------------------------------------------------------- base scene
def build_base():
    img = Image.new("RGB", (W, H), (235, 235, 235))
    d = ImageDraw.Draw(img)
    # vertical gradient (light top -> darker bottom): 180-degree rotation obvious
    for y in range(H):
        v = int(238 - 70 * y / (H - 1))
        d.line([(0, y), (W - 1, y)], fill=(v, v, v))
    f_huge = ImageFont.truetype(FONT_BOLD, 200)
    f_big = ImageFont.truetype(FONT_BOLD, 72)
    f_small = ImageFont.truetype(FONT_BOLD, 40)

    # distinct edge bars: blue left, green right (swap under flips, move under rotates)
    d.rectangle([0, 0, 15, H - 1], fill=(0, 87, 255))
    d.rectangle([W - 16, 0, W - 1, H - 1], fill=(0, 190, 80))

    # big red arrow pointing UP, left of center
    cx = 200
    d.polygon([(cx, 60), (cx - 90, 160), (cx - 32, 160), (cx - 32, 360),
               (cx + 32, 360), (cx + 32, 160), (cx + 90, 160)], fill=(210, 0, 0))

    # huge "UP" text right of the arrow
    t = "UP"
    bb = d.textbbox((0, 0), t, font=f_huge)
    tw, th = bb[2] - bb[0], bb[3] - bb[1]
    tx = 330 + (W - 330 - tw) // 2 - bb[0]
    ty = (H - th) // 2 - bb[1]
    d.text((tx, ty), t, font=f_huge, fill=(15, 15, 15))

    # TOP / BOTTOM center labels
    for label, y in (("TOP", 14), ("BOTTOM", H - 58)):
        bb = d.textbbox((0, 0), label, font=f_big)
        tw = bb[2] - bb[0]
        d.text(((W - tw) // 2 - bb[0], y), label, font=f_big, fill=(60, 60, 60))

    # corner labels (diagnostic for every flip/rotate)
    corners = [("TL", 24, 64), ("TR", W - 24, 64), ("BL", 24, H - 96), ("BR", W - 24, H - 96)]
    for label, x, y in corners:
        bb = d.textbbox((0, 0), label, font=f_small)
        tw, th = bb[2] - bb[0], bb[3] - bb[1]
        ax = x - tw // 2 if label in ("TL", "BL") else x - tw + tw // 2
        ax = min(max(ax, 20), W - tw - 20)
        d.text((ax, y), label, font=f_small, fill=(40, 40, 40))
    return img


# ---------------------------------------------------------------- EXIF helpers
def parse_orientation_from_jpeg(path):
    """Independent minimal JPEG/EXIF parser: returns Orientation (tag 0x0112)
    or None. No Pillow, no exiftool - raw byte level."""
    with open(path, "rb") as fh:
        data = fh.read()
    if data[:2] != b"\xff\xd8":
        return None
    pos = 2
    while pos + 4 <= len(data):
        if data[pos] != 0xFF:
            pos += 1
            continue
        marker = data[pos + 1]
        if marker in (0xD8, 0xD9) or 0xD0 <= marker <= 0xD7:
            pos += 2
            continue
        if marker == 0xDA:  # start of scan - header ends here
            return None
        seg_len = struct.unpack(">H", data[pos + 2:pos + 4])[0]
        payload = data[pos + 4:pos + 2 + seg_len]
        if marker == 0xE1 and payload[:6] == b"Exif\x00\x00":
            tiff = payload[6:]
            bo = ">" if tiff[:2] == b"MM" else "<"
            if tiff[:2] not in (b"MM", b"II") or struct.unpack(bo + "H", tiff[2:4])[0] != 42:
                return None
            ifd0_off = struct.unpack(bo + "I", tiff[4:8])[0]
            p = ifd0_off
            count = struct.unpack(bo + "H", tiff[p:p + 2])[0]
            p += 2
            for _ in range(count):
                tag, typ, cnt = struct.unpack(bo + "HHI", tiff[p:p + 8])
                val = tiff[p + 8:p + 12]
                if tag == 0x0112 and typ == 3 and cnt == 1:
                    return struct.unpack(bo + "H", val[:2])[0]
                p += 12
            return None
        pos += 2 + seg_len
    return None


def write_orientation_with_exiftool(path, n):
    import subprocess
    r = subprocess.run([EXIFTOOL, "-overwrite_original", "-Orientation=%d" % n,
                        "-n", path], capture_output=True, text=True)
    if r.returncode != 0:
        raise RuntimeError(f"exiftool failed: {r.stdout} {r.stderr}")


def write_orientation_with_pillow(path, n):
    img = Image.open(path)
    exif = Image.Exif()
    exif[274] = n
    img.save(path, "JPEG", quality=92, exif=exif.tobytes())


def pixel_stats(a, b):
    """Per-pixel max-channel abs diff between two same-size RGB images:
    mean, 99.9th percentile, max. (JPEG edge ringing makes raw max spike on a
    handful of pixels; mean and p99.9 are the meaningful gates.)"""
    diffs = [max(abs(x - y) for x, y in zip(pa, pb))
             for pa, pb in zip(a.getdata(), b.getdata())]
    diffs.sort()
    n = len(diffs)
    return {"mean": sum(diffs) / n, "p999": diffs[int(n * 0.999)], "max": diffs[-1]}


def structurally_equal(a, b):
    """Downscale-compare: kills sparse JPEG ringing, keeps any real
    rotation/flip/transform error loudly visible."""
    sa = a.convert("RGB").resize((160, 120), Image.LANCZOS)
    sb = b.convert("RGB").resize((160, 120), Image.LANCZOS)
    return pixel_stats(sa, sb)["max"] <= 12


# ---------------------------------------------------------------- main
def main():
    print("=== EXIF orientation fixture generator ===")
    print(f"exiftool binary: {EXIFTOOL or 'NOT FOUND (will use Pillow EXIF writer)'}")

    print("\n[1/5] EXIF spec row0/col0 constraint check on coordinate maps:")
    assert spec_constraint_check(), "spec table mismatch - aborting"

    base = build_base()
    base_path = os.path.join(OUT_DIR, "_base_upright_reference.png")
    os.makedirs(OUT_DIR, exist_ok=True)
    base.save(base_path)
    print(f"\n[2/5] upright base scene saved: {base_path} ({W}x{H})")

    print("\n[3/5] matching PIL transpose ops to spec display transforms:")
    matching = match_ops(base)
    for n in range(1, 9):
        m = matching[n]
        print(f"  orient {n}: display={m['display'][0]:<16} bake(inverse)={m['bake'][0]}")

    print("\n[4/5] baking stored pixels (inverse transform) + writing tag:")
    results = []
    for n in range(1, 9):
        stored = apply_pil_op(base, matching[n]["bake"][1])
        path = os.path.join(OUT_DIR, f"orient_{n}.jpg")
        stored.save(path, "JPEG", quality=95, subsampling=0)
        pre = Image.open(path).convert("RGB")
        if EXIFTOOL:
            write_orientation_with_exiftool(path, n)   # metadata-only edit
            post = Image.open(path).convert("RGB")
            pixel_identical = pre.tobytes() == post.tobytes()
            assert pixel_identical, f"exiftool tag write altered pixels for orient_{n}!"
        else:
            write_orientation_with_pillow(path, n)
        results.append((n, path))
        print(f"  orient_{n}.jpg  stored={stored.size[0]}x{stored.size[1]}  "
              f"tag written ({'exiftool' if EXIFTOOL else 'pillow'})")

    print("\n[5/5] verification of written files:")
    print(f"  {'file':<14} {'stored':<10} {'APP1':<5} {'PIL':<5} "
          f"{'norm==base':<11} {'norm mean/p99.9':<18} {'bake mean/p99.9':<18} verdict")
    all_ok = True
    for n, path in results:
        raw_tag = parse_orientation_from_jpeg(path)
        im = Image.open(path)
        pil_tag = im.getexif().get(274)
        im_rgb = im.convert("RGB")
        norm = ImageOps.exif_transpose(im_rgb)   # what a tag-aware viewer shows
        st_norm = pixel_stats(norm, base)
        st_bake = pixel_stats(im_rgb, apply_pil_op(base, matching[n]["bake"][1]))
        struct_norm = structurally_equal(norm, base)
        struct_bake = structurally_equal(im_rgb, apply_pil_op(base, matching[n]["bake"][1]))
        ok = (raw_tag == n and pil_tag == n and struct_norm and struct_bake
              and st_norm["mean"] < 2.0 and st_bake["mean"] < 2.0)
        all_ok &= ok
        print(f"  orient_{n}.jpg   {im.size[0]}x{im.size[1]:<5} {str(raw_tag):<5} {str(pil_tag):<5} "
              f"{'yes' if norm.size == (W, H) else 'NO':<11} "
              f"{st_norm['mean']:.2f}/{st_norm['p999']:<3}        "
              f"{st_bake['mean']:.2f}/{st_bake['p999']:<3}        "
              f"{'OK' if ok else '*** FAIL ***'}")
    print("\nALL CHECKS PASSED" if all_ok else "\nSOME CHECKS FAILED")
    return 0 if all_ok else 1


if __name__ == "__main__":
    sys.exit(main())
