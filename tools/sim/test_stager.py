"""Synthetic 8-hour night (per-epoch signals) through the Kotlin stager, compared with the truth."""
import subprocess, os, numpy as np
JAR = os.path.join(os.path.dirname(__file__), "../jvmtest/harness.jar")
rng = np.random.default_rng(3)
truth = []
truth += ["WAKE"] * 30                       # 15 min falling asleep
for cyc in range(5):                         # 90-min cycles: light, deep (less later), light, REM (more later)
    deep = max(4, 40 - cyc * 9); rem = 10 + cyc * 8
    truth += ["LIGHT"] * 30 + ["DEEP"] * deep + ["LIGHT"] * 20 + ["REM"] * rem
    if cyc in (1, 3): truth += ["WAKE"] * 4  # brief awakenings
truth = truth[:960]
rows = []
base = 14.0
for st in truth:
    if st == "WAKE":   m, r, snr = rng.uniform(0.2, 0.7), np.nan, 5
    elif st == "DEEP": m, r, snr = 0.0, base - 1 + rng.normal(0, 0.15), rng.uniform(300, 600)
    elif st == "LIGHT":m, r, snr = (rng.uniform(0.02, 0.1) if rng.random() < 0.15 else 0.0), base + rng.normal(0, 0.6), rng.uniform(80, 250)
    else:              m, r, snr = 0.0, base + 1 + rng.normal(0, 1.8), rng.uniform(40, 150)
    rows.append([m, r, snr, 0])
open("/tmp/night.csv", "w").write("\n".join(",".join("NaN" if np.isnan(v) else f"{v:.4f}" for v in r) for r in rows))
out = subprocess.run(["java", "-jar", JAR, "stager", "/tmp/night.csv", "/tmp/stages.txt"], capture_output=True, text=True).stdout
print(out.strip())
pred = open("/tmp/stages.txt").read().split()
pred, truth = np.array(pred), np.array(truth)
print("epoch agreement with truth: %.0f%%" % (100 * np.mean(pred == truth)))
for s in ["WAKE", "LIGHT", "DEEP", "REM"]:
    m = truth == s
    print(f"  {s:5s} truth {m.sum()/2:5.0f} min   estimated {np.sum(pred == s)/2:5.0f} min   recall {100*np.mean(pred[m] == s):.0f}%")
