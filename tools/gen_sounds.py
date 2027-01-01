#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Generates the TV sound effects and the background loop in
app/src/main/res/raw/.

The short effects are tiny mono 16-bit / 16 kHz WAV built from a few sine
partials with click-free envelopes; the seamless 24-second understated jazz
loop for questions (soft Rhodes chords, walking bass, brushes, sparse
vibraphone) is rendered with numpy and encoded to OGG Vorbis with ffmpeg, so
the whole set adds only ~130 KB to the APK and no external audio assets or
licences are needed.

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
BG_BEAT = 0.75  # 80 BPM: 8 bars of 4 beats (3 s each), 8 bars total
BG_BAR = BG_BEAT * 4


def _mtof(midi):
    return 440.0 * (2.0 ** ((midi - 69) / 12.0))


# An understated jazz turnaround in C: ii-V-I-vi, then ii-V-iii-VI7.
# Each bar: (name, Rhodes voicing MIDI notes, walking bass MIDI notes).
BG_BARS = [
    ("Dm9", [50, 53, 57, 60, 64], [38, 41, 45, 47]),
    ("G9", [55, 59, 62, 65, 69], [43, 47, 50, 52]),
    ("Cmaj9", [48, 52, 55, 59, 62], [36, 40, 43, 47]),
    ("Am9", [57, 60, 64, 67, 71], [45, 48, 52, 50]),
    ("Dm9", [50, 53, 57, 60, 64], [38, 41, 45, 47]),
    ("G9", [55, 59, 62, 65, 69], [43, 47, 50, 52]),
    ("Em7", [52, 55, 59, 62], [40, 43, 47, 50]),
    ("A13", [57, 61, 66, 67], [45, 49, 52, 50]),
]

# Sparse vibraphone answers (bar index, beat offset, MIDI note, amplitude).
BG_VIBES = [
    (0, 2.0, 69, 0.050),
    (1, 1.5, 71, 0.045),
    (2, 1.5, 74, 0.050),
    (3, 2.0, 72, 0.042),
    (4, 2.5, 65, 0.046),
    (5, 1.5, 67, 0.048),
    (6, 1.5, 71, 0.050),
    (7, 2.0, 66, 0.045),
]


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


def _brush_swish(duration, amp, seed):
    """Soft brushed-snare swish: band-limited noise with a short envelope."""
    rng = np.random.default_rng(seed)
    n = int(round(duration * BG_RATE))
    noise = rng.standard_normal(n)
    smooth = np.convolve(noise, np.ones(9) / 9.0, mode="same")
    band = noise - smooth
    t = np.arange(n) / BG_RATE
    env = np.clip(t / 0.025, 0.0, 1.0) * np.exp(-t / 0.075)
    env *= np.clip((duration - t) / 0.04, 0.0, 1.0)
    return amp * env * band


def _ride_ping(freq, amp):
    """Tiny metallic brush-ride tick built from inharmonic partials."""
    return _note(
        freq, 0.35, amp=amp, attack=0.002, decay=0.055, release=0.08,
        partials=((1, 1.0), (1.47, 0.5), (2.09, 0.3), (2.56, 0.18)),
    )


def build_background_loop():
    total = int(round(BG_SECONDS * BG_RATE))
    buf = np.zeros(total, dtype=np.float64)
    assert len(BG_BARS) * BG_BAR == BG_SECONDS

    for bar_index, (_name, voicing, bass_line) in enumerate(BG_BARS):
        bar_start = bar_index * BG_BAR

        # Soft Rhodes-like electric piano comping: one warm chord on beat 1
        # and a quieter syncopated answer on the "and of 3".
        for hit_beat, hit_amp in ((0.0, 1.0), (2.5, 0.48)):
            for midi in voicing:
                chord_note = _note(
                    _mtof(midi), 1.9, amp=0.024 * hit_amp,
                    attack=0.012, decay=0.85, release=0.35,
                    partials=((1, 1.0), (2, 0.34), (3, 0.10), (4, 0.04)),
                    detune=0.0007,
                )
                _wrap_add(buf, bar_start + hit_beat * BG_BEAT, chord_note)

        # Walking upright bass: one soft plucked quarter note per beat.
        for beat, midi in enumerate(bass_line):
            bass_note = _note(
                _mtof(midi), 0.74, amp=0.155, attack=0.010,
                decay=0.42, release=0.10,
                partials=((1, 1.0), (2, 0.32), (3, 0.09), (4, 0.03)),
            )
            _wrap_add(buf, bar_start + beat * BG_BEAT, bass_note)

        # Brushes on 2 and 4, plus a quiet ride pulse on every beat.
        for beat in (1.0, 3.0):
            _wrap_add(
                buf,
                bar_start + beat * BG_BEAT,
                _brush_swish(0.24, 0.030, seed=bar_index * 10 + int(beat)),
            )
        for beat in (0.0, 1.0, 2.0, 3.0):
            _wrap_add(
                buf,
                bar_start + beat * BG_BEAT,
                _ride_ping(3100.0, 0.014 if beat in (0.0, 2.0) else 0.010),
            )

    # Sparse vibraphone answers, wrapped around the loop seam.
    for bar_index, beat, midi, amp in BG_VIBES:
        vibe = _note(
            _mtof(midi), 1.25, amp=amp, attack=0.006,
            decay=0.55, release=0.25,
            partials=((1, 1.0), (4, 0.20), (10, 0.05)),
        )
        t = np.arange(len(vibe)) / BG_RATE
        vibe *= 0.86 + 0.14 * np.sin(2 * np.pi * 4.6 * t)
        _wrap_add(buf, bar_index * BG_BAR + beat * BG_BEAT, vibe)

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
