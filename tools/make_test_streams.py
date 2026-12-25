#!/usr/bin/env python3
"""Creates the scrolling code-editor HEVC clips the Quest probe decodes.
Needs Pillow, ffmpeg with libx265, and DejaVu Sans Mono. Output is Annex B with
access unit delimiters, no B-frames and one slice, like the live Mac encoder."""
import pathlib, random, subprocess, sys
from PIL import Image, ImageDraw, ImageFont

OUT = pathlib.Path(__file__).resolve().parent.parent / "quest/app/src/main/assets"
FONT = "/usr/share/fonts/truetype/dejavu/DejaVuSansMono.ttf"
FRAMES, STEP = 120, 4

def page(w, h):
    rnd = random.Random(1)
    img = Image.new("RGB", (w, h), (24, 26, 31))
    d = ImageDraw.Draw(img)
    y, n = 0, 1
    while y < h:
        size = (16, 20, 24, 28)[(n // 12) % 4]
        font = ImageFont.truetype(FONT, size)
        x = 20
        for word in [f"{n:4d} {size}px", "func", f"render_{rnd.randrange(999)}(frame:", "Frame)", "{", "queue.async", "{ il1| O0 }", f"// {rnd.random():.6f}", "return encoder.submit(frame)"]:
            d.text((x, y), word, font=font, fill=rnd.choice([(220, 220, 220), (120, 180, 255), (150, 220, 150), (240, 180, 110)]))
            x += int(font.getlength(word + " "))
        y += int(size * 1.5); n += 1
    return img

def make(w, h):
    tall = page(w, h + FRAMES * STEP)
    cmd = ["ffmpeg", "-v", "error", "-y", "-f", "rawvideo", "-pix_fmt", "rgb24", "-s", f"{w}x{h}", "-r", "60", "-i", "-",
           "-vf", "scale=out_color_matrix=bt709:out_range=tv", "-pix_fmt", "yuv420p",
           "-c:v", "libx265", "-preset", "fast", "-tune", "zerolatency", "-b:v", "16M",
           "-x265-params", "aud=1:repeat-headers=1:keyint=600:bframes=0:slices=1:log-level=error:colorprim=bt709:transfer=bt709:colormatrix=bt709",
           "-f", "hevc", str(OUT / f"code_{w}x{h}.h265")]
    p = subprocess.Popen(cmd, stdin=subprocess.PIPE)
    for i in range(FRAMES):
        p.stdin.write(tall.crop((0, i * STEP, w, i * STEP + h)).tobytes())
    p.stdin.close()
    sys.exit(p.returncode) if p.wait() else None

OUT.mkdir(parents=True, exist_ok=True)
for size in [(2560, 1440), (3440, 1440)]:
    make(*size)
