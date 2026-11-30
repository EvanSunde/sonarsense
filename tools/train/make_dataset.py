"""Generates labelled sonar clips with the physics simulator and extracts features with the
app's own Kotlin code, so training sees exactly what the phone will compute.

Labels: 0 none, 1 toward, 2 away, 3 tap.
'none' covers the things that must NOT fire: empty room, a resting hand, slow fine-scroll
movements, someone moving across the room, ultrasonic noise bursts, and hands that are just
being repositioned slowly.
"""
import os, sys, struct, subprocess, numpy as np
from multiprocessing import Pool
sys.path.insert(0, os.path.join(os.path.dirname(__file__), "../sim"))
from sonar_sim import *

HERE = os.path.dirname(os.path.abspath(__file__))
JAR = os.path.join(HERE, "../jvmtest/harness.jar")
CANDIDATES = [18000 + 400 * i for i in range(9)]
DUR = 2.4
NS = int(DUR * FS)
RATE = 400
DELAY = 0.08  # tracker output delay


def frame(t):
    return int(t * RATE)


def make_clip(seed, label):
    rng = np.random.default_rng(seed)
    k = int(rng.choice([3, 4, 4, 4]))
    carriers = sorted(rng.choice(CANDIDATES, k, replace=False).tolist())
    kw = dict(noise=float(rng.uniform(2e-4, 6e-4)), hand_gain_10cm=float(rng.uniform(2e-3, 6e-3)))
    if rng.random() < 0.2:
        kw["bursts"] = int(rng.integers(1, 4))
    if rng.random() < 0.15:
        kw["body_motion"] = float(rng.uniform(0.3, 1.5))
    d0 = float(rng.uniform(0.06, 0.22))
    t0 = float(rng.uniform(1.0, 1.25))
    path = None
    if label == 1 or label == 2:
        dur = float(rng.uniform(0.15, 0.5))
        amp = float(rng.uniform(0.025, 0.09)) * (-1 if label == 1 else 1)
        if label == 1:
            amp = max(amp, -(d0 - 0.03))
        path = traj_move(d0, amp, t0, dur)
        end = t0 + dur
    elif label == 3:
        dur = float(rng.uniform(0.25, 0.6))
        depth = float(rng.uniform(0.015, min(0.05, d0 - 0.03)))
        path = traj_tap(d0, depth, t0, dur)
        end = t0 + dur
    else:
        kind = rng.choice(["empty", "static", "fine", "slow", "noise"])
        if kind == "static":
            path = traj_static(d0)
        elif kind == "fine":     # small scroll-style movement: not a flick
            path = traj_move(d0, float(rng.uniform(-0.012, 0.012)), t0, float(rng.uniform(0.3, 1.0)))
        elif kind == "slow":     # repositioning the hand slowly
            path = traj_move(d0, float(rng.uniform(-0.03, 0.03)), t0, float(rng.uniform(1.0, 1.3)))
        elif kind == "noise":
            kw["bursts"] = int(rng.integers(3, 8))
            path = traj_static(d0) if rng.random() < 0.5 else None
        end = float(rng.uniform(1.2, 2.2))
    x = simulate(carriers, DUR, hand_path=path, rng=rng, **kw)
    if label == 0:
        targets = [frame(float(rng.uniform(1.0, DUR - 0.05))) for _ in range(2)]
    else:
        targets = [frame(min(DUR - 0.03, end + DELAY + float(rng.uniform(0.0, 0.25)))) for _ in range(2)]
    return carriers, targets, x


def worker(args):
    wid, jobs = args
    path_in = f"/tmp/batch_{wid}.bin"
    path_out = f"/tmp/feat_{wid}.csv"
    labels = []
    with open(path_in, "wb") as f:
        f.write(struct.pack("<ii", len(jobs), NS))
        for seed, label in jobs:
            carriers, targets, x = make_clip(seed, label)
            f.write(struct.pack("<i", len(carriers)))
            f.write(struct.pack(f"<{len(carriers)}i", *carriers))
            f.write(struct.pack("<i", len(targets)))
            f.write(struct.pack(f"<{len(targets)}i", *targets))
            f.write(x.astype("<f4").tobytes())
            labels.append(label)
    subprocess.run(["java", "-Xmx1g", "-jar", JAR, "features", path_in, path_out], check=True, stderr=subprocess.DEVNULL)
    rows = np.loadtxt(path_out, delimiter=",", ndmin=2)
    y = np.array([labels[int(r[0])] for r in rows])
    os.remove(path_in)
    return rows[:, 2:], y


if __name__ == "__main__":
    n_per = int(sys.argv[1]) if len(sys.argv) > 1 else 600
    out = sys.argv[2] if len(sys.argv) > 2 else os.path.join(HERE, "dataset.npz")
    seed0 = int(sys.argv[3]) if len(sys.argv) > 3 else 0
    jobs = []
    for label, mult in [(0, 1.6), (1, 1), (2, 1), (3, 1)]:
        for i in range(int(n_per * mult)):
            jobs.append((seed0 + label * 100000 + i, label))
    rng = np.random.default_rng(seed0)
    rng.shuffle(jobs)
    chunks = [(i, jobs[i::16]) for i in range(16)]
    with Pool(2) as p:
        res = p.map(worker, chunks)
    X = np.concatenate([r[0] for r in res]); Y = np.concatenate([r[1] for r in res])
    np.savez(out, X=X.astype(np.float32), Y=Y)
    print("saved", X.shape, np.bincount(Y))
