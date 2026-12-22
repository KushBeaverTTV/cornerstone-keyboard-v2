#!/usr/bin/env python3
"""Synthesize the "creamy thock" key sounds (our own; no samples from anywhere)."""
import math, random, struct, wave
from pathlib import Path

RATE = 48000
OUT = Path(__file__).resolve().parent.parent / "app/src/main/res/raw"

def thock(name, body_hz, ms, noise, seed):
    rng, n, low, out = random.Random(seed), int(RATE * ms / 1000), 0.0, []
    for i in range(n):
        t = i / RATE
        # Pitch drops slightly as the cap bottoms out, which is what reads as "thock" not "click".
        f = body_hz * (1 + 0.35 * math.exp(-t / 0.006))
        body = math.sin(2 * math.pi * f * t) * math.exp(-t / 0.018)
        case = 0.35 * math.sin(2 * math.pi * body_hz * 2.6 * t + 0.4) * math.exp(-t / 0.009)
        low += 0.16 * (rng.uniform(-1, 1) - low)   # one-pole low-pass keeps the contact noise soft
        tap = noise * low * math.exp(-t / 0.004)
        attack = min(1.0, t / 0.0008)
        tail = min(1.0, (n - i) / (RATE * 0.006))
        out.append((body + case + tap) * attack * tail)
    peak = max(abs(x) for x in out)
    with wave.open(str(OUT / f"{name}.wav"), "wb") as w:
        w.setnchannels(1); w.setsampwidth(2); w.setframerate(RATE)
        w.writeframes(b"".join(struct.pack("<h", int(x / peak * 0.8 * 32767)) for x in out))

OUT.mkdir(parents=True, exist_ok=True)
thock("thock_1", 215, 70, 2.2, 1)
thock("thock_2", 228, 68, 2.0, 2)
thock("thock_3", 204, 72, 2.4, 3)
thock("thock_space", 142, 95, 2.6, 4)
thock("thock_enter", 172, 85, 2.8, 5)
