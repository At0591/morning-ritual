"""Prepare the alarm tunes so they loop smoothly and are equally loud.

The downloaded recordings fade in and out, so every loop dipped to silence
and came back. They also differed by about 20 dB. For each tune this script:
  1. cuts the quiet fades at both ends
  2. evens out slow swings in loudness (by half, so birds still sound alive)
  3. blends the end into the start, so the loop has no dip
  4. sets every tune to the same loudness, with the peaks held below full

Needs: pip install numpy imageio-ffmpeg
Usage: python scripts/prepare-tunes.py ORIGINALS_DIR OUTPUT_DIR
Run it on the original recordings (git show 5346a8d:assets/sounds/tunes/...),
not on its own output.
"""
import subprocess
import sys
from pathlib import Path

import imageio_ffmpeg
import numpy as np

FFMPEG = imageio_ffmpeg.get_ffmpeg_exe()
RATE = 44100
BLEND = 3 * RATE
TARGET_DB = -23.0  # average level, a little above the original ocean tune
PEAK = 0.89

# Seconds to cut from the start and end: the fades baked into the recordings.
TRIM = {
    'ocean-atlantic': (5, 5),
    'forest-bird': (0.5, 0.5),
    'forest-slovenia': (1, 2),
    'stream-river-light': (3, 3),
    'wind-chime': (0.5, 0.5),
}


def db(x):
    return 20 * np.log10(np.sqrt(np.mean(x**2)) + 1e-9)


def smooth(x, seconds):
    n = int(seconds * RATE)
    padded = np.pad(x, (n // 2, n - n // 2 - 1), mode='reflect')
    total = np.cumsum(np.insert(padded, 0, 0.0))
    return (total[n:] - total[:-n]) / n


def even_out(x):
    power = smooth(np.mean(x**2, axis=1), 2.0)
    level = 10 * np.log10(np.maximum(power, 1e-10))
    gain = np.clip((np.median(level) - level) * 0.5, -6, 6)
    return x * (10 ** (smooth(gain, 1.0) / 20))[:, None]


def limit(x):
    """Turn the gain down smoothly around peaks instead of clipping them."""
    block = RATE // 200
    n = -(-len(x) // block)
    peaks = np.array([np.abs(x[i * block:(i + 1) * block]).max() for i in range(n)])
    around = np.array([peaks[max(0, i - 8):i + 9].max() for i in range(n)])
    gain = np.minimum(1, PEAK / np.maximum(around, 1e-9))
    gain = np.convolve(np.pad(gain, 4, mode='edge'), np.ones(9) / 9, mode='valid')
    at = (np.arange(n) + 0.5) * block
    return np.clip(x * np.interp(np.arange(len(x)), at, gain)[:, None], -PEAK, PEAK)


def loop(x):
    """The last seconds fade out under the first seconds fading in."""
    t = np.linspace(0, np.pi / 2, BLEND)[:, None]
    out = x[:-BLEND].copy()
    out[:BLEND] = x[:BLEND] * np.sin(t) + x[-BLEND:] * np.cos(t)
    return out


def main(source, target):
    target.mkdir(parents=True, exist_ok=True)
    for name, (start, end) in TRIM.items():
        raw = subprocess.run(
            [FFMPEG, '-v', 'error', '-i', source / f'{name}.mp3', '-f', 'f32le', '-ac', '2', '-ar', str(RATE), '-'],
            capture_output=True, check=True).stdout
        x = np.frombuffer(raw, np.float32).reshape(-1, 2).astype(np.float64)
        x = x[int(start * RATE):len(x) - int(end * RATE)]
        x = loop(even_out(x))
        for _ in range(3):  # limiting lowers the average a little: settle it
            x = limit(x * 10 ** ((TARGET_DB - db(x)) / 20))
        subprocess.run(
            [FFMPEG, '-v', 'error', '-y', '-f', 'f32le', '-ac', '2', '-ar', str(RATE), '-i', '-',
             '-c:a', 'libmp3lame', '-b:a', '96k', '-map_metadata', '-1', target / f'{name}.mp3'],
            input=x.astype(np.float32).tobytes(), check=True)
        print(f'{name}: {len(x) / RATE:.1f}s, {db(x):.1f} dB, peak {np.abs(x).max():.2f}')


if __name__ == '__main__':
    main(Path(sys.argv[1]), Path(sys.argv[2]))
