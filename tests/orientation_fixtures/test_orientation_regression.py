"""Regression test: EXIF orientation metadata is read correctly and the
rendered (tag-aware) output matches the expected upright transform for all
8 Orientation values.

Covers the birdcam gallery-orientation requirement: photos stored by a camera
with any Orientation tag 1-8 must display upright in a tag-aware viewer.

Two independent assertions per fixture:
  1. Orientation tag 0x0112 is read back correctly via a raw APP1/IFD0 parse
     (no Pillow/exiftool dependency) and equals the file's intended value.
  2. Applying the EXIF-spec display transform (coordinate maps transcribed
     from the spec table, NOT Pillow's exif_transpose) to the stored pixels
     reproduces the upright reference scene within JPEG-noise tolerance.

Runs standalone (python3 test_orientation_regression.py) or under pytest.
Exit code 0 = all assertions passed.
"""

import os
import sys

from PIL import Image

import orientation_lib

HERE = os.path.dirname(os.path.abspath(__file__))
REFERENCE = os.path.join(HERE, "_base_upright_reference.png")

# Fixture i stores a pre-transformed (camera-style) image with tag i.
# Stored size: 640x480 for tags 1-4, 480x640 (portrait) for tags 5-8.
EXPECTED = {
    1: ("Horizontal (normal)", (640, 480)),
    2: ("Mirror horizontal", (640, 480)),
    3: ("Rotate 180", (640, 480)),
    4: ("Mirror vertical", (640, 480)),
    5: ("Mirror horizontal and rotate 270 CW", (480, 640)),
    6: ("Rotate 90 CW", (480, 640)),
    7: ("Mirror horizontal and rotate 90 CW", (480, 640)),
    8: ("Rotate 270 CW", (480, 640)),
}

# Tolerances (per channel, 0-255): fixtures are single-generation JPEG q95 4:4:4
# vs a lossless PNG reference, so residual is pure JPEG quantization noise.
# Measured 2026-12-05: mean ~0.2-0.3, max < 30. Thresholds kept tight so a
# wrong transform (rotation/flip mix-up) fails loudly while noise passes.
MEAN_ABS_TOLERANCE = 3.0
MAX_ABS_TOLERANCE = 64.0


def _render_stats(rendered, reference):
    ra = reference.load()
    da = rendered.load()
    w, h = reference.size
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
    return sum_abs / total, max_abs


def test_orientation_tags_read_correctly():
    """Raw APP1/IFD0 parse reads the intended Orientation value on all 8 files."""
    for n in range(1, 9):
        path = os.path.join(HERE, f"orient_{n}.jpg")
        assert os.path.isfile(path), f"missing fixture {path}"
        tag = orientation_lib.parse_orientation_tag(path)
        assert tag == n, f"orient_{n}.jpg: Orientation tag is {tag}, expected {n}"


def test_stored_sizes_match_camera_convention():
    """Tags 1-4 store landscape 640x480; tags 5-8 store portrait 480x640."""
    for n, (_, size) in EXPECTED.items():
        path = os.path.join(HERE, f"orient_{n}.jpg")
        with Image.open(path) as img:
            assert img.size == size, f"orient_{n}.jpg: stored size {img.size}, expected {size}"


def test_rendered_output_matches_expected_transform():
    """Spec display transform renders every orientation upright (pixel-diff)."""
    reference = Image.open(REFERENCE).convert("RGB")
    assert reference.size == (640, 480), f"reference must be 640x480, got {reference.size}"
    for n in range(1, 9):
        path = os.path.join(HERE, f"orient_{n}.jpg")
        tag = orientation_lib.parse_orientation_tag(path)
        assert tag == n, f"orient_{n}.jpg: tag {tag} != {n}"
        with Image.open(path) as stored:
            rendered = orientation_lib.render_upright(stored.convert("RGB"), tag)
        assert rendered.size == (640, 480), (
            f"orient_{n}.jpg: rendered size {rendered.size}, expected (640, 480)"
        )
        mean_abs, max_abs = _render_stats(rendered, reference)
        assert mean_abs < MEAN_ABS_TOLERANCE, (
            f"orient_{n}.jpg (tag {n}): rendered mean abs diff {mean_abs:.3f}/255 "
            f">= {MEAN_ABS_TOLERANCE} - transform does not produce the upright scene"
        )
        assert max_abs < MAX_ABS_TOLERANCE, (
            f"orient_{n}.jpg (tag {n}): rendered max abs diff {max_abs}/255 "
            f">= {MAX_ABS_TOLERANCE} - transform does not produce the upright scene"
        )
        print(f"orient_{n}.jpg: tag={n} rendered upright "
              f"(mean abs diff {mean_abs:.3f}/255, max {max_abs}/255) OK")


def test_transform_maps_are_self_consistent():
    """The spec coordinate maps must agree pixel-exactly with Pillow's
    exif_transpose (a second, independently written conforming implementation)
    on all 8 fixtures: if either the maps or Pillow's pairing of
    transpose/rotate ops were wrong, pixels would diverge here."""
    import PIL.ImageOps as ops

    for n in range(1, 9):
        fx = os.path.join(HERE, f"orient_{n}.jpg")
        with Image.open(fx) as im:
            mine = orientation_lib.render_upright(im.convert("RGB"), n)
            theirs = ops.exif_transpose(im.convert("RGB"))
        assert mine.size == theirs.size, f"orient_{n}: size mismatch vs Pillow"
        a, b = mine.load(), theirs.load()
        diffs = sum(1 for yy in range(mine.height) for xx in range(mine.width) if a[xx, yy] != b[xx, yy])
        assert diffs == 0, f"orient_{n}: {diffs} pixels differ from Pillow exif_transpose"
    print("transform maps match Pillow exif_transpose pixel-exactly for all 8 orientations OK")


def main():
    tests = [v for k, v in sorted(globals().items()) if k.startswith("test_")]
    failed = 0
    for t in tests:
        print(f"--- {t.__name__} ---")
        try:
            t()
            print(f"PASS {t.__name__}")
        except AssertionError as e:
            failed += 1
            print(f"FAIL {t.__name__}: {e}")
    print(f"\n{len(tests) - failed}/{len(tests)} tests passed")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
