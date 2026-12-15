"""Independent EXIF-orientation handling for the birdcam orientation fixtures.

Deliberately does NOT use Pillow's ImageOps.exif_transpose or Image.transpose
for the display transform: the coordinate maps below are transcribed directly
from the EXIF spec (ISO 12234-2 / JEITA CP-3451, Orientation tag 0x0112,
row-0/column-0 table) so this module is an independent implementation of what
a conforming tag-aware viewer (Android system gallery via ExifInterface,
Google Photos, exiftool -auto-orient) must do.

Convention of the fixtures (real-camera style): stored pixels are PRE-TRANSFORMED;
the Orientation tag tells the viewer how to turn the stored pixels upright.
"""

# Display transform for each Orientation value, as a coordinate map
# (display x, y) -> (stored sx, sy), given stored dimensions (w, h).
# Output (display) size is (w, h) for orientations 1-4 and (h, w) for 5-8.
ORIENTATION_COORD_MAPS = {
    1: ("Horizontal (normal)", lambda x, y, w, h: (x, y)),
    2: ("Mirror horizontal", lambda x, y, w, h: (w - 1 - x, y)),
    3: ("Rotate 180", lambda x, y, w, h: (w - 1 - x, h - 1 - y)),
    4: ("Mirror vertical", lambda x, y, w, h: (x, h - 1 - y)),
    5: ("Mirror horizontal and rotate 270 CW", lambda x, y, w, h: (y, x)),
    6: ("Rotate 90 CW", lambda x, y, w, h: (y, h - 1 - x)),
    7: ("Mirror horizontal and rotate 90 CW", lambda x, y, w, h: (w - 1 - y, h - 1 - x)),
    8: ("Rotate 270 CW", lambda x, y, w, h: (w - 1 - y, x)),
}


def display_size(orientation: int, stored_w: int, stored_h: int):
    """Size a conforming viewer renders the image at (after the transform)."""
    if orientation in (1, 2, 3, 4):
        return stored_w, stored_h
    if orientation in (5, 6, 7, 8):
        return stored_h, stored_w
    raise ValueError(f"invalid orientation {orientation!r}")


def render_upright(stored_rgb, orientation: int):
    """Apply the spec display transform to stored pixels (PIL RGB image).

    Returns a new PIL image: what a tag-aware gallery must show on screen.
    """
    from PIL import Image

    if orientation not in ORIENTATION_COORD_MAPS:
        raise ValueError(f"invalid orientation {orientation!r}")
    w, h = stored_rgb.size
    out_w, out_h = display_size(orientation, w, h)
    src = stored_rgb.load()
    coord = ORIENTATION_COORD_MAPS[orientation][1]
    out = Image.new("RGB", (out_w, out_h))
    dst = out.load()
    for y in range(out_h):
        for x in range(out_w):
            sx, sy = coord(x, y, w, h)
            dst[x, y] = src[sx, sy]
    return out


def parse_orientation_tag(jpeg_path: str) -> int:
    """Read the EXIF Orientation tag (0x0112) with a raw APP1/IFD0 parse.

    No Pillow/exiftool dependency: walks the JPEG segment markers, finds the
    APP1 'Exif\\0\\0' block, parses the TIFF header and IFD0 entries directly.
    Returns the integer orientation value, or 0 if no EXIF/orientation tag.
    """
    with open(jpeg_path, "rb") as f:
        data = f.read()
    if data[0:2] != b"\xff\xd8":
        raise ValueError(f"{jpeg_path}: not a JPEG (no SOI)")
    pos = 2
    tiff_base = None
    while pos + 4 <= len(data):
        if data[pos] != 0xFF:
            raise ValueError(f"{jpeg_path}: expected marker at {pos}, got {data[pos]:#x}")
        marker = data[pos + 1]
        if marker == 0xDA:  # SOS: compressed data follows, stop scanning
            break
        if marker == 0xD8 or 0xD0 <= marker <= 0xD7 or marker == 0x01:
            pos += 2  # standalone markers with no length
            continue
        seg_len = int.from_bytes(data[pos + 2 : pos + 4], "big")
        payload = data[pos + 4 : pos + 2 + seg_len]
        if marker == 0xE1 and payload[:6] == b"Exif\x00\x00":
            tiff_base = pos + 4 + 6  # start of TIFF header after 'Exif\0\0'
            tiff = data[tiff_base:]
            byte_order = tiff[:2]
            if byte_order == b"II":
                endian = "little"
            elif byte_order == b"MM":
                endian = "big"
            else:
                raise ValueError(f"{jpeg_path}: bad TIFF byte order {byte_order!r}")
            magic = int.from_bytes(tiff[2:4], endian)
            if magic != 42:
                raise ValueError(f"{jpeg_path}: bad TIFF magic {magic}")
            ifd0_off = int.from_bytes(tiff[4:8], endian)
            ifd0 = tiff[ifd0_off:]
            n_entries = int.from_bytes(ifd0[0:2], endian)
            for i in range(n_entries):
                e = ifd0[2 + 12 * i : 2 + 12 * i + 12]
                tag = int.from_bytes(e[0:2], endian)
                typ = int.from_bytes(e[2:4], endian)
                count = int.from_bytes(e[4:8], endian)
                val_raw = e[8:12]
                if tag == 0x0112:  # Orientation
                    if typ != 3 or count != 1:
                        raise ValueError(f"{jpeg_path}: unexpected Orientation type/count {typ}/{count}")
                    return int.from_bytes(val_raw[0:2], endian)
            return 0  # IFD0 present, no Orientation tag -> spec default is 1
        pos += 2 + seg_len
    return 0
