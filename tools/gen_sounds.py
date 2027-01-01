#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Generates the short TV sound effects in app/src/main/res/raw/.

Every sample is a tiny mono 16-bit / 16 kHz WAV built from a few sine partials
with click-free envelopes, so the whole set adds only tens of kilobytes to the
APK and no external audio assets or licences are needed.

Countdown ticks use a single base tick sample: SoundPool's playback rate
pitches it up across the last ten seconds.

Run from the repository root:
    python tools/gen_sounds.py
"""

import math
import struct
import wave
from pathlib import Path

RATE = 16000
OUT = Path(__file__).resolve().parent.parent / "app" / "src" / "main" / "res" / "raw"
PEAK = 0.86

C5, E5, G5, C6, E6, G6, C7 = 523.25, 659.25, 783.99, 1046.50, 1318.51, 1567.98, 2093.00
G4, C4 = 392.00, 261.63


def add_note(buf, start, dur, freq, amp, decay=0.0,
             partials=((1, 1.0), (2, 0.22), (3, 0.08))):
    """Adds one plucked/blended tone at `start` seconds with a soft envelope."""
    offset = int(round(start * RATE))
    count = int(round(dur * RATE))
    for i in range(count):
        t = i / RATE
        attack = min(1.0, t / 0.004)
        release = min(1.0, (dur - t) / 0.012)
        env = attack * release
        if decay > 0:
            env *= math.exp(-t / decay)
        phase = 2 * math.pi * freq * t
        value = sum(weight * math.sin(phase * mult) for mult, weight in partials)
        index = offset + i
        if 0 <= index < len(buf):
            buf[index] += amp * env * value


def new_buf(seconds):
    return [0.0] * int(round(seconds * RATE))


def write_wav(name, buf):
    peak = max(1e-9, max(abs(s) for s in buf))
    scale = PEAK / peak if peak > PEAK else 1.0
    frames = bytearray()
    for sample in buf:
        clamped = max(-1.0, min(1.0, sample * scale))
        frames += struct.pack("<h", int(round(clamped * 32767)))
    path = OUT / name
    with wave.open(str(path), "wb") as wav:
        wav.setnchannels(1)
        wav.setsampwidth(2)
        wav.setframerate(RATE)
        wav.writeframes(bytes(frames))
    print(f"{name}: {len(buf) / RATE:.3f} s, {path.stat().st_size} bytes")


def build_all():
    OUT.mkdir(parents=True, exist_ok=True)

    # Countdown tick (~60 ms, 440 Hz base). Played at rate 1.0..1.98 it gives
    # the rising pitch of the last ten seconds.
    buf = new_buf(0.070)
    add_note(buf, 0.0, 0.064, 440.0, 0.80, decay=0.016,
             partials=((1, 1.0), (2, 0.28), (4, 0.08)))
    write_wav("sound_tick.wav", buf)

    # Question start: a short rising three-note chime (C5-E5-G5).
    buf = new_buf(0.360)
    add_note(buf, 0.00, 0.110, C5, 0.55, decay=0.085)
    add_note(buf, 0.08, 0.110, E5, 0.58, decay=0.085)
    add_note(buf, 0.16, 0.190, G5, 0.62, decay=0.120)
    write_wav("sound_question_start.wav", buf)

    # Time is up: a low descending two-note signal (G4 -> C4).
    buf = new_buf(0.480)
    add_note(buf, 0.00, 0.140, G4, 0.58, decay=0.110,
             partials=((1, 1.0), (3, 0.22), (5, 0.08)))
    add_note(buf, 0.12, 0.340, C4, 0.64, decay=0.170,
             partials=((1, 1.0), (2, 0.20), (3, 0.16)))
    write_wav("sound_time_up.wav", buf)

    # Round results: C5-E5-G5-C6 arpeggio with a soft chord on top.
    buf = new_buf(0.660)
    add_note(buf, 0.00, 0.150, C5, 0.50, decay=0.100)
    add_note(buf, 0.08, 0.150, E5, 0.52, decay=0.100)
    add_note(buf, 0.16, 0.150, G5, 0.55, decay=0.100)
    add_note(buf, 0.24, 0.390, C6, 0.62, decay=0.200)
    add_note(buf, 0.24, 0.390, E6, 0.24, decay=0.190)
    add_note(buf, 0.24, 0.390, G6, 0.18, decay=0.180)
    write_wav("sound_round_result.wav", buf)

    # Final results: a longer, fuller version of the round fanfare.
    buf = new_buf(1.060)
    add_note(buf, 0.00, 0.150, C5, 0.50, decay=0.100)
    add_note(buf, 0.08, 0.150, E5, 0.52, decay=0.100)
    add_note(buf, 0.16, 0.150, G5, 0.55, decay=0.100)
    add_note(buf, 0.24, 0.170, C6, 0.60, decay=0.110)
    add_note(buf, 0.40, 0.620, C6, 0.50, decay=0.320)
    add_note(buf, 0.40, 0.620, E6, 0.30, decay=0.300)
    add_note(buf, 0.40, 0.620, G6, 0.24, decay=0.290)
    add_note(buf, 0.40, 0.620, C7, 0.15, decay=0.270)
    add_note(buf, 0.40, 0.620, C5, 0.18, decay=0.320)
    write_wav("sound_final.wav", buf)


if __name__ == "__main__":
    build_all()
