"""Generates text-only Taproom Quiz launcher assets (icon + Android TV banner).

Just the name "Taproom Quiz" on a navy Taproom gradient: no icons, pills, bars
or taglines. Run from the repository root:
    python tools/generate_branding.py
"""
from pathlib import Path

from PIL import Image, ImageDraw, ImageFilter, ImageFont

ROOT = Path(__file__).resolve().parent.parent
FONT_PATH = ROOT / "app" / "src" / "main" / "res" / "font" / "inter.ttf"
RES_DIR = ROOT / "app" / "src" / "main" / "res"

NAVY_DARK = (10, 23, 48, 255)
NAVY_TOP = (13, 29, 58, 255)
TEXT = (242, 245, 251, 255)
AMBER = (235, 168, 60, 255)


def font(size: int, weight: str = "ExtraBold") -> ImageFont.FreeTypeFont:
    f = ImageFont.truetype(str(FONT_PATH), size)
    try:
        f.set_variation_by_name(weight)
    except Exception:
        pass
    return f


def vertical_gradient(size, top, bottom):
    w, h = size
    strip = Image.new("RGBA", (1, h))
    px = strip.load()
    for y in range(h):
        t = y / max(1, h - 1)
        px[0, y] = tuple(int(top[i] + (bottom[i] - top[i]) * t) for i in range(4))
    return strip.resize((w, h))


def radial_glow(size, center, radius, color):
    layer = Image.new("RGBA", size, (0, 0, 0, 0))
    draw = ImageDraw.Draw(layer)
    steps = 36
    for i in range(steps, 0, -1):
        r = radius * i / steps
        a = int(color[3] * (1 - i / steps) ** 1.8)
        draw.ellipse((center[0] - r, center[1] - r, center[0] + r, center[1] + r),
                     fill=(color[0], color[1], color[2], a))
    return layer.filter(ImageFilter.GaussianBlur(radius * 0.07))


def resize(img: Image.Image, size) -> Image.Image:
    return img.resize(size, Image.LANCZOS)


def make_banner(scale: int = 3) -> Image.Image:
    W, H = 640 * scale, 360 * scale

    def s(v):
        return int(round(v * scale))

    img = vertical_gradient((W, H), NAVY_TOP, NAVY_DARK)
    # Very soft ambient light so the navy does not look flat.
    img.alpha_composite(radial_glow((W, H), (s(110), s(330)), s(380), (235, 168, 60, 42)))
    img.alpha_composite(radial_glow((W, H), (s(560), s(40)), s(360), (99, 179, 232, 34)))
    draw = ImageDraw.Draw(img)

    # Fit a single "Taproom Quiz" line into the safe area.
    title = "Taproom Quiz"
    size = s(86)
    while size > s(40):
        f = font(size, "ExtraBold")
        if draw.textlength(title, font=f) <= s(560):
            break
        size -= s(2)
    f = font(size, "ExtraBold")
    total = draw.textlength(title, font=f)
    x = (W - total) / 2
    y = H / 2
    draw.text((x, y), "Taproom", font=f, fill=TEXT, anchor="lm")
    x += draw.textlength("Taproom ", font=f)
    draw.text((x, y), "Quiz", font=f, fill=AMBER, anchor="lm")
    return resize(img, (640, 360))


def make_icon(scale: int = 2) -> Image.Image:
    S = 512 * scale
    img = vertical_gradient((S, S), NAVY_TOP, NAVY_DARK)
    img.alpha_composite(radial_glow((S, S), (int(S * 0.18), int(S * 0.86)), int(S * 0.72),
                                    (235, 168, 60, 58)))
    img.alpha_composite(radial_glow((S, S), (int(S * 0.88), int(S * 0.12)), int(S * 0.62),
                                    (99, 179, 232, 40)))
    draw = ImageDraw.Draw(img)

    # Two centred lines: Taproom (white) / Quiz (amber). No other elements.
    max_width = S * 0.82
    size = int(S * 0.215)
    while size > int(S * 0.10):
        f = font(size, "ExtraBold")
        if max(draw.textlength("Taproom", font=f), draw.textlength("Quiz", font=f)) <= max_width:
            break
        size -= max(1, int(S * 0.004))
    f = font(size, "ExtraBold")
    draw.text((S / 2, S * 0.395), "Taproom", font=f, fill=TEXT, anchor="mm")
    draw.text((S / 2, S * 0.615), "Quiz", font=f, fill=AMBER, anchor="mm")
    return resize(img, (512, 512))


def main():
    icon = make_icon()
    for folder, size in [("mdpi", 48), ("hdpi", 72), ("xhdpi", 96), ("xxhdpi", 144), ("xxxhdpi", 192)]:
        out = RES_DIR / f"mipmap-{folder}"
        out.mkdir(parents=True, exist_ok=True)
        icon.resize((size, size), Image.LANCZOS).save(out / "ic_launcher.png")

    banner_dir = RES_DIR / "drawable-xhdpi"
    banner_dir.mkdir(parents=True, exist_ok=True)
    make_banner().save(banner_dir / "tv_banner.png")
    print("Generated text-only 'Taproom Quiz' launcher icon and TV banner")


if __name__ == "__main__":
    main()
