"""Runs the app's Kotlin sleep pipeline on simulated nights: breathing rates, a roll-over, no person."""
import subprocess, os, sys, numpy as np
from sonar_sim import *
JAR = os.path.join(os.path.dirname(__file__), "../jvmtest/harness.jar")
CARR = [18400, 19200, 20000, 20800]

def run(x):
    x.astype("<f4").tofile("/tmp/sleep.f32")
    subprocess.run(["java", "-Xmx2g", "-jar", JAR, "sleep", ",".join(map(str, CARR)), "/tmp/sleep.f32", "/tmp/sleep.csv"],
                   check=True, stderr=subprocess.DEVNULL)
    return np.genfromtxt("/tmp/sleep.csv", delimiter=",", names=True)

def chest(d0, bpm, rng, rollover_at=None, irregular=0.0, apnea=None):
    b = traj_breathing(d0, bpm, rng=rng, irregular=irregular)
    def f(t):
        d = b(t)
        if apnea:   # breathing stops (chest still) for a stretch
            a0, a1 = apnea
            m = (t > a0) & (t < a1)
            d[m] = d0 + 0.002
        if rollover_at is not None:  # turning over: big, irregular shift for ~4 s
            u = np.clip((t - rollover_at) / 4.0, 0, 1)
            d = d + 0.12 * smoothstep(u) + 0.03 * np.sin(2 * np.pi * 1.3 * t) * (u > 0) * (u < 1)
        return d
    return f

if __name__ == "__main__":
    cases = [
        ("14 bpm @0.6 m, roll-over at 150 s", dict(d0=0.6, bpm=14, rollover_at=150)),
        ("10 bpm @1.0 m", dict(d0=1.0, bpm=10)),
        ("20 bpm @0.8 m", dict(d0=0.8, bpm=20)),
        ("16 bpm @0.6 m, 20 s pause at 200 s", dict(d0=0.6, bpm=16, apnea=(200, 220))),
    ]
    for name, kw in cases:
        rng = np.random.default_rng(7)
        x = simulate(CARR, 240.0, chest_path=chest(rng=rng, **kw), rng=rng)
        r = run(x)
        print(f"== {name}")
        for e in r:
            print(f"   epoch {int(e['epoch'])}: move {e['movement']:.2f}  rate {e['rate']:.1f}  snr {e['snr']:.1f}  pauses {int(e['pauses'])}")
    rng = np.random.default_rng(8)
    r = run(simulate(CARR, 120.0, rng=rng))
    print("== empty room: rates", r["rate"], "snr", np.round(r["snr"], 1))
