#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Generates the TV sound effects and the background loop in
app/src/main/res/raw/.

The short effects are tiny mono 16-bit / 16 kHz WAV built from a few sine
partials with click-free envelopes; the seamless 24-second ambient loop for
questions is rendered with numpy and encoded to OGG Vorbis with ffmpeg, so the
whole set adds only ~250 KB to the APK and no external audio assets or licences
are needed.

Countdown ticks use a single base tick sample: SoundPool's playback rate
pitches it up across the last ten seconds.

Requirements: Python 3 with numpy, and ffmpeg (libvorbis) on PATH.

Run from the repository root:
    python tools/gen_sounds.py
"""

import math
import struct
import subprocess
import tempfile
import wave
from pathlib import Path

import numpy as np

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

    build_background_loop()


# --------------------------------------------------------------- background

BG_RATE = 22050
BG_SECONDS = 24.0
BG_BEAT = 0.75  # 80 BPM: 8 beats (6 s) per chord, 32 beats total

# A minor colour progression: Am7 - Fmaj7 - Cmaj7 - G6.
BG_CHORDS = [
    ("Am7", 110.00, [110.00, 164.81, 261.63, 392.00],
     [220.00, 261.63, 329.63, 392.00]),
    ("Fmaj7", 87.31, [87.31, 130.81, 220.00, 329.63],
     [174.61, 220.00, 261.63, 329.63]),
    ("Cmaj7", 130.81, [130.81, 196.00, 329.63, 493.88],
     [261.63, 329.63, 392.00, 493.88]),
    ("G6", 98.00, [98.00, 146.83, 246.94, 329.63],
     [196.00, 246.94, 293.66, 329.63]),
]
BG_ARP_PATTERN = [0, 1, 2, 1, 3, 2, 1, None]


def _wrap_add(buf, start_seconds, samples):
    """Adds samples into a circular buffer so tails wrap around the loop seam."""
    total = len(buf)
    start = int(round(start_seconds * BG_RATE)) % total
    count = len(samples)
    first = min(count, total - start)
    buf[start:start + first] += samples[:first]
    if first < count:
        buf[:count - first] += samples[first:]


def _note(freq, duration, amp, attack, decay, release, partials, detune=0.0):
    t = np.arange(int(round(duration * BG_RATE)), dtype=np.float64) / BG_RATE
    env = np.ones_like(t)
    if attack > 0:
        env *= np.clip(t / attack, 0.0, 1.0)
    if decay > 0:
        env *= np.exp(-t / decay)
    if release > 0:
        env *= np.clip((duration - t) / release, 0.0, 1.0)
    if detune:
        phase = 2 * np.pi * freq * (1.0 - detune) * t
        phase2 = 2 * np.pi * freq * (1.0 + detune) * t
        tone = sum(w * (np.sin(phase * p) + np.sin(phase2 * p)) for p, w in partials) * 0.5
    else:
        phase = 2 * np.pi * freq * t
        tone = sum(w * np.sin(phase * p) for p, w in partials)
    return amp * env * tone


def build_background_loop():
    total = int(round(BG_SECONDS * BG_RATE))
    buf = np.zeros(total, dtype=np.float64)
    chord_seconds = BG_SECONDS / len(BG_CHORDS)

    for index, (_name, bass, pad_notes, arp_notes) in enumerate(BG_CHORDS):
        chord_start = index * chord_seconds

        # Warm pad: slow attack/release, slight detune, wraps around the seam.
        for freq in pad_notes:
            pad = _note(
                freq, chord_seconds + 1.4, amp=0.034,
                attack=1.1, decay=0.0, release=1.5,
                partials=((1, 1.0), (2, 0.16), (3, 0.04)), detune=0.0016,
            )
            _wrap_add(buf, chord_start - 0.35, pad)

        # Soft bass pulse on the first and fifth beat of each chord.
        for beat in (0, 4):
            bass_note = _note(
                bass, 3.0, amp=0.150, attack=0.07, decay=1.15, release=0.5,
                partials=((1, 1.0), (2, 0.14)),
            )
            _wrap_add(buf, chord_start + beat * BG_BEAT, bass_note)

        # Sparse plucked arpeggio with two quiet echoes.
        for step, tone_index in enumerate(BG_ARP_PATTERN):
            if tone_index is None:
                continue
            freq = arp_notes[tone_index]
            accent = 1.12 if step in (0, 4) else 0.9
            pluck = _note(
                freq, 1.05, amp=0.165 * accent, attack=0.008,
                decay=0.32, release=0.25,
                partials=((1, 1.0), (2, 0.24), (3, 0.08)),
            )
            start = chord_start + step * BG_BEAT
            _wrap_add(buf, start, pluck)
            _wrap_add(buf, start + BG_BEAT, pluck * 0.30)
            _wrap_add(buf, start + 2 * BG_BEAT, pluck * 0.12)

    # Gentle low-pass smoothing keeps the loop soft behind a question.
    kernel = np.hanning(31)
    kernel /= kernel.sum()
    buf = np.convolve(np.concatenate([buf[-15:], buf, buf[:15]]), kernel, mode="same")[15:-15]

    peak = float(np.max(np.abs(buf))) or 1.0
    buf *= 0.60 / peak
    pcm = np.round(np.clip(buf, -1.0, 1.0) * 32767).astype("<i2")

    with tempfile.TemporaryDirectory() as tmp:
        wav_path = Path(tmp) / "bg.wav"
        with wave.open(str(wav_path), "wb") as wav:
            wav.setnchannels(1)
            wav.setsampwidth(2)
            wav.setframerate(BG_RATE)
            wav.writeframes(pcm.tobytes())
        out_path = OUT / "sound_question_bg.ogg"
        subprocess.run(
            [
                "ffmpeg", "-hide_banner", "-loglevel", "error", "-y",
                "-i", str(wav_path),
                "-c:a", "libvorbis", "-q:a", "2", "-ac", "1", "-ar", str(BG_RATE),
                str(out_path),
            ],
            check=True,
        )
    print(f"sound_question_bg.ogg: {BG_SECONDS:.1f} s, {out_path.stat().st_size} bytes")


if __name__ == "__main__":
    build_all()
