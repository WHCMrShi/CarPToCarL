"""Run with 'prepare', convert each input/*.pcm into best/ and linear/, then run 'report'."""

import argparse
from pathlib import Path

import numpy as np
from scipy import signal
from scipy.io import wavfile

ROOT = Path(__file__).resolve().parents[2]
BENCH = ROOT / ".tools/nav-bench"
DEST = ROOT / "dist/nav-resample"
SRC, DST = 16_000, 48_000
METHODS = ("best", "linear")
TONES = (1000, 5000, 7000)


def prepare(voices):
    folder = BENCH / "input"
    folder.mkdir(exist_ok=True)
    for path in voices:
        rate, pcm = wavfile.read(path)
        if rate != SRC or pcm.ndim != 1 or pcm.dtype != np.int16 or not pcm.size:
            raise ValueError(f"{path}: expected nonempty 16 kHz mono PCM16")
        pcm.astype("<i2", copy=False).tofile(folder / (path.stem + ".pcm"))
    impulse = np.zeros(SRC, dtype="<i2")
    impulse[SRC // 2] = 24_000
    impulse.tofile(folder / "impulse.pcm")
    phase = 2 * np.pi * np.arange(SRC) / SRC
    tones = np.concatenate([np.sin(f * phase) for f in TONES])
    np.rint(16_000 * tones).astype("<i2").tofile(folder / "tones.pcm")
    print(f"{folder}: {len(voices)} voice clips, impulse, tones (mono PCM16LE, {SRC} Hz)")


def read(folder, name):
    path = BENCH / folder / (name + ".pcm")
    if path.stat().st_size % 2:
        raise ValueError(f"{path}: partial PCM16 sample")
    return np.fromfile(path, dtype="<i2")


def db(power, reference):
    if reference == 0:
        return np.nan if power == 0 else np.inf
    return 10 * np.log10(power / reference) if power else -np.inf


def rails(pcm):
    return np.count_nonzero((pcm == -32768) | (pcm == 32767))


def tone_report(delay):
    print("\nTone: central 0.5 s of each 1 s segment, combined images at 16 kHz +/- f")
    print("method   Hz   gain dB   images dBc")
    for method in METHODS:
        pcm = read(method, "tones")[delay[method]:]
        for i, freq in enumerate(TONES):
            start = i * DST + DST // 4
            segment = pcm[start:start + DST // 2]
            if len(segment) != DST // 2:
                raise ValueError(f"{method}: tones output too short")
            power = np.abs(np.fft.rfft(segment) * 2 / len(segment)) ** 2
            fundamental = power[freq // 2]  # 2 Hz per bin
            images = power[(SRC - freq) // 2] + power[(SRC + freq) // 2]
            print(f"{method:6} {freq:4} {db(fundamental, 16_000**2):9.3f} {db(images, fundamental):12.2f}")


def report(voices):
    delay = {}
    for method in METHODS:
        impulse = read(method, "impulse").astype(np.int32)
        if not impulse.any():
            raise ValueError(f"{method}: missing impulse")
        lag = int(np.abs(impulse).argmax()) - DST // 2
        if not 0 <= lag < DST // 2:
            raise ValueError(f"{method}: unexpected impulse lag {lag}")
        delay[method] = lag
        print(f"{method}: impulse peak delay {lag} samples ({lag * 1000 / DST:.4f} ms)")
    tone_report(delay)

    # Independent zero-phase, double-precision reference. Do not fit a gain to either candidate.
    fir = signal.firwin(769, 1 / 3, window=("kaiser", 12))
    totals = {m: np.zeros(4) for m in METHODS}
    clips = {name: [] for name in ("original", *METHODS)}
    print("\nSpeech: 769-tap Kaiser reference SNR and Welch [8,24] / [0,8) kHz power")
    print("Lengths, delta from 3N and trims in 48 kHz samples. Rail hits indicate possible clipping.")
    print("clip                method      raw  delta  trim L/R     kept  rails   SNR dB   OOB dB")
    for path in voices:
        name = path.stem
        x = read("input", name)
        clips["original"].append(x)
        ref = signal.resample_poly(x.astype(np.float64), 3, 1, window=fir)
        raw = {m: read(m, name) for m in METHODS}
        keep = min(len(ref), *(len(raw[m]) - delay[m] for m in METHODS))
        if keep <= 0:
            raise ValueError(f"{name}: no common output after delay compensation")
        for m in METHODS:
            left = delay[m]
            right = len(raw[m]) - left - keep
            y = raw[m][left:left + keep]
            # Only the shared, real samples enter the metrics. Pad both WAVs to the original duration.
            clips[m].append(np.pad(y, (0, len(ref) - keep)))
            samples = y.astype(np.float64)
            hz, psd = signal.welch(samples, DST, nperseg=min(3072, keep), detrend=False)
            energy = psd * (DST / min(3072, keep)) * keep
            powers = (np.sum(ref[:keep] ** 2), np.sum((ref[:keep] - samples) ** 2),
                      energy[hz >= 8000].sum(), energy[hz < 8000].sum())
            totals[m] += powers
            print(f"{name:19} {m:6} {len(raw[m]):8} {len(raw[m])-len(ref):+6} "
                  f"{left:4}/{right:<4} {keep:8} {rails(raw[m]):6} "
                  f"{db(*powers[:2]):8.2f} {db(*powers[2:]):8.2f}")
        print(f"  input samples={len(x)}, rails={rails(x)}, WAV tail padding={len(ref)-keep} samples")
    for m, powers in totals.items():
        print(f"{m} pooled: SNR {db(*powers[:2]):.2f} dB, OOB {db(*powers[2:]):.2f} dB")

    DEST.mkdir(parents=True, exist_ok=True)
    for name, parts in clips.items():
        rate = SRC if name == "original" else DST
        gap = np.zeros(rate // 2, dtype=np.int16)
        joined = np.concatenate([part for clip in parts for part in (clip, gap)][:-1])
        wavfile.write(DEST / f"{name}-{rate // 1000}k.wav", rate, joined)
    print(f"Listening WAVs: {DEST}, same order as above, 0.5 s gaps, no gain changes.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("prepare", "report"))
    args = parser.parse_args()
    files = sorted((BENCH / "voices").glob("*.wav"))
    if not files or any(path.stem.lower() in {"impulse", "tones"} for path in files):
        parser.error(f"Add WAVs to {BENCH / 'voices'} and reserve the names impulse and tones.")
    (prepare if args.action == "prepare" else report)(files)
