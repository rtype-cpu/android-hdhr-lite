"""Draws the app's banner (the wide tile on a TV's home screen): an aerial, a small box and a TV joined by
lines, with "HDHomeRun" under the box to say what kind of box it is, and a "LITE" tag in the bottom right
corner. No logo or colours of Silicondust's.

    python tools/make_banner.py            writes app/src/main/res/drawable-xhdpi/banner.png (640x360)
"""
import os

from PIL import Image, ImageDraw, ImageFont

S = 4                                               # drawn four times the size and reduced, for smooth edges
W, H = 640 * S, 360 * S
WHITE, GREEN, NAVY = (255, 255, 255), (58, 208, 106), (16, 32, 58)
SCALE, WIDTH = 1.12, 10                             # the drawing's size in the tile, and its line width
CX, CY = 337, 168                                   # the drawing's own middle, put at the tile's middle
im = Image.new("RGB", (W, H), NAVY)
d = ImageDraw.Draw(im)


def font(size):
    for name in ("segoeuib.ttf", "arialbd.ttf", "DejaVuSans-Bold.ttf"):
        try:
            return ImageFont.truetype(name, size)
        except OSError:
            pass
    return ImageFont.load_default()


def P(x, y):
    return ((320 + (x - CX) * SCALE) * S, (180 + (y - CY) * SCALE) * S)


def line(x0, y0, x1, y1):
    w = WIDTH * SCALE * S
    a, b = P(x0, y0), P(x1, y1)
    d.line([a, b], fill=WHITE, width=int(w))
    for x, y in (a, b):                             # round ends
        d.ellipse([x - w / 2, y - w / 2, x + w / 2, y + w / 2], fill=WHITE)


def box(x0, y0, x1, y1, radius):
    a, b = P(x0, y0), P(x1, y1)
    d.rounded_rectangle([a[0], a[1], b[0], b[1]], radius=radius * SCALE * S, outline=WHITE, width=int(WIDTH * SCALE * S))


def dot(x, y, r):
    c = P(x, y)
    r = r * SCALE * S
    d.ellipse([c[0] - r, c[1] - r, c[0] + r, c[1] + r], fill=GREEN)


# the aerial, and its lead into the box
line(118, 232, 118, 92)
line(84, 100, 152, 100)
line(92, 128, 144, 128)
line(100, 156, 136, 156)
line(118, 232, 250, 222)
# the box, with its light
box(250, 196, 366, 244, 12)
dot(281, 220, 9)
# the network: dots from the box to the TV
for k in range(5):
    dot(384 + k * 15, 214 - k * 9, 5)
# the TV
box(462, 96, 590, 186, 12)
line(496, 206, 556, 206)
# what the box is
f = font(int(30 * SCALE * S))
w = d.textlength("HDHomeRun", font=f)
c = P(308, 256)
d.text((c[0] - w / 2, c[1]), "HDHomeRun", fill=WHITE, font=f)
# the tag in the bottom right corner
f = font(26 * S)
w = d.textlength("LITE", font=f)
x1, y1 = 612 * S, 334 * S
d.rounded_rectangle([x1 - w - 36 * S, y1 - 44 * S, x1, y1], radius=22 * S, fill=GREEN)
d.text((x1 - w - 18 * S, y1 - 39 * S), "LITE", fill=NAVY, font=f)

out = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "app", "src", "main", "res", "drawable-xhdpi")
os.makedirs(out, exist_ok=True)
im.resize((640, 360), Image.LANCZOS).save(os.path.join(out, "banner.png"), optimize=True)
print("saved", os.path.join(out, "banner.png"))
