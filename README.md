# SonarSense

Turns an Android phone's loudspeaker and microphone into an ultrasonic sonar (18–21 kHz,
inaudible to most adults). No extra hardware, no internet, nothing recorded or uploaded.

## Features

| Mode | What it does |
|---|---|
| **Air scroll** | Quick push toward the phone = scroll down, pull away = scroll up, tap the air = play/pause. Small, slow hand movements scroll smoothly like dragging the page. Works in any app via an accessibility service. |
| **Media control** | Tap = play/pause, toward = next track, away = previous. |
| **Presence** | Pauses music/video when you walk away from the phone, resumes when you come back. |
| **Breathing** | Live breath wave and rate from up to ~1 m away, plus a slow-breathing coach (6/min and box breathing) that overlays your real breathing on the pacing guide. |
| **Sleep tracking** | Overnight breathing rate, movement, estimated stages (wake / light / deep / REM), wake-ups, sleep score, and counts of 10 s+ breathing pauses. Optional **smart alarm** that wakes you in light sleep inside a window you choose. |
| **Train on my hand** | Records 32 short examples and fine-tunes the gesture neural network on the phone itself, for your hand and your phone's speaker/mic. |

## Build

Requirements: Android Studio (or JDK 17 + Android SDK 35).

```bash
./gradlew assembleDebug        # APK at app/build/outputs/apk/debug/app-debug.apk
adb install app/build/outputs/apk/debug/app-debug.apk
```

Or open the folder in Android Studio and press Run. The app has **no third-party
dependencies**: only the Android SDK. Uses AGP 8.7.3, Kotlin 2.0.21, Gradle 8.14.3,
minSdk 26 (Android 8), targetSdk 35. If Android Studio offers to upgrade AGP, accepting is fine.

## First run

1. **Calibrate speaker + mic.** It plays nine candidate tones and keeps the four that reach your mic most cleanly. Phones differ a lot above 18 kHz.
2. For Air scroll in other apps: **Allow air-scroll** → turn on *SonarSense air gestures* in Accessibility settings.
3. Optional: **Train on my hand** (about 2 minutes).
4. Keep media volume above half, and take headphones out so the sound comes from the loudspeaker.

## How it works

```
speaker ── 4 tones on a 400 Hz grid ──► air / hand / chest ──► mic (UNPROCESSED source, 48 kHz)
                                                                  │
                              I/Q demodulation per tone (120-sample boxcar = exact null of
                              every other tone, its 2f image and DC) ─► 400 Hz echo phasors
                                                                  │
          ┌───────────────────────────────────────────────────────┼──────────────────────────┐
   MotionTracker                                          BreathingAnalyzer              guard tones
   multi-lag differences remove static echoes;            20 Hz, principal-axis          (silent grid
   phase speed → mm of hand movement;                     projection, 6–42 bpm           frequencies =
   lag chosen by speed (slow = long, averaged lag);       spectral peak, best tone       noise only)
   weighted median across tones + agreement score         per window
          │                                                       │
   GestureFeatures (0.8 s, 43 numbers) → GestureNet       SleepRecorder (30 s epochs) → SleepStager
   (43→32→16→4 MLP, on-device fine-tuning)                 → summary, smart alarm
```

**Noise handling, in layers**
1. *Grid-locked demodulation*: tones sit exactly on a 400 Hz grid, so each tone's filter cancels the others perfectly.
2. *Static-echo removal*: lagged differences cancel everything that isn't moving (speaker leakage, walls, a resting hand).
3. *Frequency diversity*: a hand moves every tone's echo by the same distance, while noise doesn't. The weighted median plus an agreement score rejects steps where the tones disagree.
4. *Guard tones*: two grid frequencies are never transmitted, so they only ever contain noise. Broadband interference (keys, rustling) lifts both, while a hand lifts the real tones far more. Output is delayed 80 ms so movement measured just before a burst is recognised can be cancelled retroactively.
5. *Neural network*: decides whether a window holds a deliberate gesture or just noise, body movement, slow repositioning or fine scrolling.
6. *Personal fine-tuning*: adapts the network to the real phone and hand.

## Test results (simulation)

`tools/sim/sonar_sim.py` models speaker leakage, room echoes, a moving hand (exact delay and Doppler), a breathing chest, mic noise, ultrasonic noise bursts, far-away body movement and a random per-phone frequency response. The tests run the app's **real Kotlin DSP** on that audio (`tools/jvmtest`).

Hand tracking, median over 8 simulated phones:

| Case | Truth | Median error |
|---|---|---|
| push toward 50 mm at 15 cm | −50 mm | 6 mm |
| pull away 40 mm at 10 cm | +40 mm | 1.5 mm |
| tiny move 5 mm at 12 cm | −5 mm | 0.9 mm |
| tiny move 3 mm at 20 cm | −3 mm | 1.3 mm |
| fast flick 80 mm in 0.15 s | −80 mm | 4 mm |
| no hand, ultrasonic noise bursts | 0 | 0 mm |

Gesture network on a held-out set (new simulated phones, hands, rooms): **91.6 %** of gestures recognised, **0.2 %** false fires on non-gestures. Kotlin inference matches the numpy model to 4×10⁻⁷.

Breathing: rates within ±0.5 breaths/min at 0.6–1 m (10, 14, 16, 20 bpm). An empty room gives no reading, a roll-over registers as movement, and a 20 s breathing pause is counted once.

Sleep stager on a synthetic 8-hour night: wake 97 %, deep 84 %, light 79 %, REM 68 % epoch recall.

**These are simulator numbers.** Real phones vary in speaker output above 18 kHz, mic filtering and case acoustics, which is why calibration and *Train on my hand* exist. Expect to tune `MotionTracker` thresholds and the scroll gain on a real device.

## Limits and honesty

- Sleep stages and breathing pauses are **estimates from movement and breathing**, not a medical test. Frequent pauses + snoring + daytime tiredness is worth raising with a doctor.
- Some young people and many pets (dogs, cats) can hear 18–20 kHz.
- Overnight tracking keeps the speaker and mic on: keep the phone charging.
- Continuous-wave sonar measures *movement*, not absolute distance.

## Retraining the factory model

```bash
cd tools/jvmtest && ./build.sh                        # needs kotlinc (KOTLINC=/path/to/kotlinc)
cd ../train
python3 make_dataset.py 1200 train.npz 0              # ~2 min, simulated clips → app's Kotlin features
python3 make_dataset.py 300 test.npz 777000
python3 train_gesture.py train.npz test.npz           # writes app/src/main/java/com/sonarsense/dsp/GestureModelData.kt
```

Other checks: `tools/sim/tune_motion.py`, `test_sleep.py`, `test_stager.py`.

## Code map

```
app/src/main/java/com/sonarsense/
  dsp/            pure Kotlin, no Android: Sonar (tones, demodulator), MotionTracker,
                  Breathing, Sleep (recorder, stager, smart alarm), Gesture (features, net, detector)
  SonarEngine     AudioTrack + AudioRecord threads, calibration
  SonarService    foreground service: scroll / media / presence / sleep + smart alarm
  ScrollAccessibilityService   performs swipes (never reads screen content)
  MainActivity, TrainActivity, BreathingActivity, SleepReportActivity, Ui (views in code)
tools/            simulator, JVM test harness, dataset + training scripts
```
