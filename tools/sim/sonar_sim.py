"""Physics simulator for phone sonar: what the microphone hears.

Models: speaker-to-mic leakage, static room echoes, a moving hand echo (delay and
Doppler follow its exact path), a breathing chest, background body movement, mic noise,
broadband ultrasonic noise bursts (keys, rustling) and random per-phone frequency response.
Used to test the Kotlin DSP and to generate training data for the gesture network.
"""
import numpy as np

FS = 48000
C = 343.0


def tone_bank(carriers, t, delay, gains, phases):
    """Sum of carriers, each delayed by delay(t) (seconds, array or scalar)."""
    out = np.zeros_like(t)
    for f, g, p in zip(carriers, gains, phases):
        out += g * np.cos(2 * np.pi * f * (t - delay) + p)
    return out


def smoothstep(x):
    x = np.clip(x, 0, 1)
    return x * x * (3 - 2 * x)


def simulate(carriers, dur, hand_path=None, chest_path=None, rng=None,
             noise=3e-4, leak=0.3, hand_gain_10cm=3e-3, bursts=0, body_motion=0.0,
             freq_tilt=True):
    """Returns float32 mic samples.

    hand_path / chest_path: callables t -> distance in metres (or None).
    """
    rng = rng or np.random.default_rng()
    n = int(dur * FS)
    t = np.arange(n) / FS
    amp = 0.6 / len(carriers)
    phases = np.array([i * 2.39996 for i in range(len(carriers))])
    # Per-phone speaker+mic response: random gain per carrier (tiny speakers roll off up high).
    if freq_tilt:
        resp = amp * 10 ** (rng.uniform(-12, 0, len(carriers)) / 20)
    else:
        resp = np.full(len(carriers), amp)

    x = tone_bank(carriers, t, 0.00015, resp * leak, phases)                # direct leakage
    for _ in range(4):                                                      # walls / desk
        d = rng.uniform(0.3, 2.5)
        x += tone_bank(carriers, t, 2 * d / C, resp * 0.02 / d, phases + rng.uniform(0, 6.28))
    if hand_path is not None:
        d = hand_path(t)
        g = hand_gain_10cm * (0.10 / np.maximum(d, 0.03)) ** 2
        x += g * tone_bank(carriers, t, 2 * d / C, resp, phases)
    if chest_path is not None:
        d = chest_path(t)
        x += tone_bank(carriers, t, 2 * d / C, resp * 3e-4 / np.mean(d) ** 2, phases)
    if body_motion > 0:  # someone shifting a meter or two away: slow random drift
        drift = np.cumsum(rng.normal(0, 1, n)) / FS
        drift = 1.5 + body_motion * (drift - drift.mean()) * 3
        x += tone_bank(carriers, t, 2 * drift / C, resp * 4e-4, phases)
    x += rng.normal(0, noise, n)
    for _ in range(bursts):  # broadband ultrasonic clicks/rustles
        s = rng.integers(0, max(1, n - 4800))
        L = rng.integers(400, 4800)
        b = rng.normal(0, noise * rng.uniform(5, 40), L) * np.hanning(L)
        x[s:s + L] += b
    x = np.clip(np.round(x * 32767), -32768, 32767) / 32768.0
    return x.astype(np.float32)


# ---------- gesture trajectories (distance in metres vs time) ----------

def traj_static(d0):
    return lambda t: np.full_like(t, d0)


def traj_move(d0, delta, t0, dur):
    """Smooth move by delta metres starting at t0, lasting dur."""
    return lambda t: d0 + delta * smoothstep((t - t0) / dur)


def traj_tap(d0, depth, t0, dur):
    """Push toward the phone and back."""
    def f(t):
        u = np.clip((t - t0) / dur, 0, 1)
        return d0 - depth * np.sin(np.pi * u) ** 2
    return f


def traj_breathing(d0, rate_bpm, depth=0.004, rng=None, irregular=0.0):
    rng = rng or np.random.default_rng()
    def f(t):
        # Rate wanders slowly; irregular > 0 adds REM-like variability.
        wander = np.cumsum(rng.normal(0, 1, t.size)) / np.sqrt(t.size) * irregular
        rate = rate_bpm / 60 * (1 + 0.03 * np.sin(2 * np.pi * t / 90) + wander * 0.2)
        ph = 2 * np.pi * np.cumsum(rate) / FS
        return d0 + depth * (0.5 - 0.5 * np.cos(ph))
    return f
