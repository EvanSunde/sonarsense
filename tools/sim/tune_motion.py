"""Accuracy over many simulated phones: median error and false movement."""
import os, sys, numpy as np
from test_motion import run, CARR
from sonar_sim import *

CASES = [
    ("toward 50mm @15cm", lambda: traj_move(0.15, -0.05, 2.5, 0.35), -50, {}),
    ("away 40mm @10cm", lambda: traj_move(0.10, 0.04, 2.5, 0.35), 40, {}),
    ("tiny 5mm @12cm", lambda: traj_move(0.12, -0.005, 2.5, 0.5), -5, {}),
    ("tiny 3mm @20cm", lambda: traj_move(0.20, -0.003, 2.5, 0.5), -3, {}),
    ("flick 80mm/0.15s", lambda: traj_move(0.15, -0.08, 2.5, 0.15), -80, {}),
    ("tap 30mm", lambda: traj_tap(0.15, 0.03, 2.5, 0.5), 0, {}),
    ("toward 50mm + bursts", lambda: traj_move(0.15, -0.05, 2.5, 0.35), -50, {"bursts": 4}),
    ("toward 50mm, 2x noise", lambda: traj_move(0.15, -0.05, 2.5, 0.35), -50, {"noise": 6e-4}),
    ("no hand + bursts", lambda: None, 0, {"bursts": 8}),
    ("no hand, person 1.5m", lambda: None, 0, {"body_motion": 1.0}),
]
N = int(os.environ.get("N", 6))
for name, mk, truth, kw in CASES:
    ests = []
    for seed in range(N):
        x = simulate(CARR, 4.0, hand_path=mk(), rng=np.random.default_rng(100 + seed), **kw)
        ests.append(run(x)["delta_mm"].sum())
    ests = np.array(ests)
    err = np.abs(ests - truth)
    print(f"{name:24s} truth {truth:5.0f}  median {np.median(ests):7.1f}  median|err| {np.median(err):5.1f}  worst|err| {err.max():5.1f}")
