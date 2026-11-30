"""Runs the app's Kotlin MotionTracker on simulated hand movements and checks accuracy."""
import subprocess, sys, os, numpy as np
sys.path.insert(0, os.path.dirname(__file__))
from sonar_sim import *

JAR = os.path.join(os.path.dirname(__file__), "../jvmtest/harness.jar")
CARR = [18400, 19200, 20000, 20800]


def run(x):
    x.astype("<f4").tofile("/tmp/sim.f32")
    subprocess.run(["java", "-jar", JAR, "motion", ",".join(map(str, CARR)), "/tmp/sim.f32", "/tmp/out.csv"],
                   check=True, stderr=subprocess.DEVNULL)
    return np.genfromtxt("/tmp/out.csv", delimiter=",", names=True)


def report(name, x, truth_mm):
    r = run(x)
    est = r["delta_mm"].sum()
    act = r["active"].mean() * 100
    print(f"{name:38s} truth {truth_mm:7.1f} mm   measured {est:7.1f} mm   active {act:5.1f}% of time")
    return est


if __name__ == "__main__":
    rng = np.random.default_rng(1)
    # 2 s of quiet first so the tracker learns the static echo and noise floor.
    cases = [
        ("hand toward 50 mm (15 cm)", traj_move(0.15, -0.05, 2.5, 0.35), -50, {}),
        ("hand away 40 mm (10 cm)", traj_move(0.10, 0.04, 2.5, 0.35), 40, {}),
        ("tiny move toward 5 mm", traj_move(0.12, -0.005, 2.5, 0.5), -5, {}),
        ("tiny move 3 mm at 20 cm", traj_move(0.20, -0.003, 2.5, 0.5), -3, {}),
        ("fast flick 80 mm in 0.15 s", traj_move(0.15, -0.08, 2.5, 0.15), -80, {}),
        ("tap 30 mm deep (back to start)", traj_tap(0.15, 0.03, 2.5, 0.5), 0, {}),
        ("toward 50 mm + noise bursts", traj_move(0.15, -0.05, 2.5, 0.35), -50, {"bursts": 6}),
        ("toward 50 mm, 4x mic noise", traj_move(0.15, -0.05, 2.5, 0.35), -50, {"noise": 1.2e-3}),
        ("no hand, noise bursts only", None, 0, {"bursts": 8}),
        ("no hand, person moving 1.5 m away", None, 0, {"body_motion": 1.0}),
    ]
    for name, path, truth, kw in cases:
        x = simulate(CARR, 4.0, hand_path=path, rng=rng, **kw)
        report(name, x, truth)
