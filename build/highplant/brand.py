# Copyright highplant contributors. Licensed under Apache-2.0.
"""Create the icon, splash and desktop artwork for an edition."""

import io

import cairosvg
from PIL import Image, ImageDraw, ImageFont

EDITIONS = {
  "rust": ("#ff9466", "Rust", "Cargo"),
  "cpp": ("#5bd7ff", "C / C++", "CMake"),
  "java": ("#ff6468", "Java", "JVM"),
  "kotlin": ("#b6a1ff", "Kotlin", "JVM"),
  "python": ("#ffd35c", "Python", "Python 3"),
}


def icon(edition, size=128):
  color = EDITIONS[edition][0]
  return f"""<svg xmlns="http://www.w3.org/2000/svg" width="{size}" height="{size}" viewBox="0 0 128 128">
  <rect x="2" y="2" width="124" height="124" rx="26" fill="#0b191d"/>
  <path fill="#9afbc4" d="M23 27h19v34l29-15v21L42 82v21H23z"/>
  <path fill="{color}" d="M78 56h20v47H78zM74 47C72 25 85 16 109 17c0 21-11 33-35 30z"/>
</svg>""".encode()


def raster(edition, size):
  return Image.open(io.BytesIO(cairosvg.svg2png(bytestring=icon(edition, size)))).convert("RGBA")


def image_bytes(image, fmt="PNG", **options):
  stream = io.BytesIO()
  image.save(stream, fmt, **options)
  return stream.getvalue()


def splash(edition, version, scale=1):
  accent, language, tooling = EDITIONS[edition]
  w, h = 640, 400
  s = 3
  canvas = Image.new("RGB", (w * s, h * s), "#0b191d")
  d = ImageDraw.Draw(canvas)
  mark = raster(edition, 96 * s)
  canvas.paste(mark, (22 * s, 24 * s), mark)

  def label(x, y, text, size, fill, font="DejaVuSans"):
    d.text((x * s, y * s), text, fill, font=ImageFont.truetype(f"{font}.ttf", size * s))

  def curve(x, y, end_x, end_y, offset, color):
    points = []
    for n in range(101):
      t = n / 100
      x1 = x + (end_x - x) * (t * t * (3 - 2 * t)) + offset
      y1 = y + (end_y - y) * t
      points.append((x1 * s, y1 * s))
    d.line(points, color, width=s)

  for i in range(24):
    curve(632, -42, 413, 476, i * 6, "#37565b" if i % 4 else accent)
  label(38, 141, "highplant-" + edition, 40, "#f6fffc", "DejaVuSans-Bold")
  label(40, 208, language + "  /  " + tooling, 17, accent, "DejaVuSansMono")
  label(40, 344, version, 14, "#b6c7c4", "DejaVuSansMono")
  return image_bytes(canvas.resize((w * scale, h * scale), Image.Resampling.LANCZOS))
