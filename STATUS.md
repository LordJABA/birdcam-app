# BirdCam - status / resume brief

**Date:** 2026-12-06
**State:** BASELINE PROMOTED. main = sensor-orientation build (commits
55a60a3 sensor UI + capture-time EXIF, 7b14c3b responsive panel, 5ec217d
state persistence). Field-verified by owner 2026-12-06: rotation follows the
phone, EXIF Orientation tag matches the physical orientation at capture,
motion trigger fires with no crash, and all tuning state (focus, threshold,
ROI, shutter, lens, shot count, ARM) survives rotation. THIS IS THE
EXPERIMENT BASELINE - branch new work off main.

## What the baseline contains (vs the original pasted source)
- 2026-12-03 fixes intact: focus units (diopters, was meters), ROI motion
  window (4 sliders, min 10%), ISO clamp, LEGACY HAL warning, compile fix,
  lens switcher.
- Orientation: manifest `screenOrientation="sensor"`; `takeBirdPhoto()`
  calls `imageCapture.setTargetRotation(previewView.display.rotation)` at
  CAPTURE time (not bind time). No hardcoded constants, no gravity sensor,
  no rebind-on-rotation, no post-save EXIF stamp.
- Layout: responsive ConstraintLayout panel (bottom 65% via guideline),
  sliders in a bounded ScrollView, status line + ARM/shutter pinned below
  the scroll area (primary action never clipped). Dep added:
  `androidx.constraintlayout:constraintlayout:2.1.4`.
- State: `onSaveInstanceState`/`onCreate` restore of focus, threshold, ROI,
  shutter, lens, shot count, ARM. Bar positions restored BEFORE listeners
  attach so no spurious callbacks.

## History (preserved off main's tree)
- Orientation v2 crash regression (e3014e3: gravity listener + rebind +
  post-save stamp): force-closed on trigger, no photo saved. Full
  forensics, ranked suspects, logcat recipe: branch `orientation-v2-crash`
  (its STATUS.md). Root-cause direction: gravity-triggered
  `bindSelectedLens()` rebind racing the capture.
- The original EXIF bug: manifest portrait lock -> display.rotation=0 ->
  CameraX target 0 -> tag 6 written on upright landscape pixels.
- Known-good revert base: ca8e811 / branch `working-revert-20261203`
  (sideways photos, working shutter).

## Motion-trigger clutter rejection (workstream 2, parked)
- Corpus 2026-12-06: 2 frames 9 s apart (pre-fix build), analyzed at
  /opt/data/.tmp/birdcam_sessions/075113 (diff_analysis.py, previews,
  overlay). Scene: overcast flat light, pine crown upper right, bare trees
  center, blurred feeder object on the glass at left, sill bottom.
- Pair diff changed ratio: 61.4% @thr10 (global light drift), 24.2% @30
  (full-height left strip = the blurred glass object), 6.8% @60 (pine
  crown + center branch band). App defaults mirrored: motionThreshold=22,
  minChangedPixelsRatio=0.008, step=4 subsample.
- Clutter zones: left blurred glass object, upper-right pine crown, center
  bare branches, bottom sill. Global light drift is real - a fixed
  per-pixel threshold leaks; the background-model approach is validated.
- CAUTION: a 9 s diff OVERSTATES the live ~33 ms trigger signal; real
  thresholds need burst pairs (0.7-2 s apart) or the ring-buffer debug dump
  (last ~2 s of 1/16-res luma + change mask + blob stats on trigger).
- Next: ring-buffer debug build to collect labeled bird/clutter sequences,
  then tune compactness + persistence layers offline. Cheap interim lever:
  ROI shaping away from the left blur strip and pine crown.

## Build + deliver (firefly2, user-level, no root)
- Build source: this repo's main; scp changed files to firefly2:~/birdcam
  (plain copy, not a git repo).
- Build:
  `ssh firefly2 'cd ~/birdcam && env JAVA_HOME=/home/lordjaba/jdks/temurin-21 ANDROID_HOME=/home/lordjaba/Android/Sdk /home/lordjaba/gradle-8.9/bin/gradle clean assembleDebug'`
  ALWAYS clean after dependency changes (stale FROM-CACHE dex merges once
  packaged e3014e3-era content into a "revert" build - 20.5 MB instead of
  10.6).
- APK: ~/birdcam/app/build/outputs/apk/debug/app-debug.apk (~11.7 MB).
- Telegram delivery: /opt/data/.tmp/birdcam_sessions/telegram_send.py
  <file> <caption> (token from /home/hermes/.hermes/.env, never printed;
  urllib with retries + curl --resolve fallback - this box's route to
  api.telegram.org is flaky).
- EXIF reads: /opt/data/.tmp/Image-ExifTool-13.65/exiftool, but the
  terminal lifecycle guard blocks direct exiftool calls on the 7 MB JPEGs -
  read EXIF via Pillow in a script (exif_read.py in the sessions dir).
- firefly2 is a laptop: it sleeps. ssh/scp timeouts mean "go wake it",
  not "go find another build box". No java/gradle/Android SDK on this box.

## Resume pointers
- Owner git rules: commit author lordjaba@gmail.com, never push.
- session_search "birdcam" for the full history.
- README.md: focus calibration flow, honest limits.
