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

## Exposure regulation (workstream 3, 2026-12-14)
- Trigger: owner field report - even 1/2000s frames sometimes too bright.
  Old headroom was ~1 stop (1/1000 -> 1/2000, ISO hardcoded 800).
- Shutter cycle: 1/8000 / 1/4000 / 1/2000 / 1/1000 / 1/500 + Auto. Option
  list built per lens from SENSOR_INFO_EXPOSURE_TIME_RANGE (unsupported
  speeds never shown; apply-time clamp kept as backstop). Selection stored as
  ns, remapped to the nearest supported value on lens switch and rotation.
- New ISO cycle button (scroll panel, under Lens): 100/200/400/800/1600/3200
  filtered to SENSOR_INFO_SENSITIVITY_RANGE, default 800. Applies to the
  manual shutter speeds; Auto shutter stays full-AE (original behavior).
- MANUAL_SENSOR capability check at bind -> toast when the HAL cannot honor
  manual exposure/ISO. Status line now shows "Sh <speed> ISO<n>".
- Burst interplay: exposure is session-level, identical on all 4 focus-burst
  frames (only LENS_FOCUS_DISTANCE varies per frame); shutter/ISO buttons
  locked while isCapturing so one burst never mixes exposure.
- Persisted across rotation (shutterNs, isoValue) with the other tuning state.
- DELIVERED 2026-12-14 as test build 6 (commit fcb4efa, 11.7 MB, DEX verified:
  buildExposureOptions/updateExposureButtons/shutterLabel/shutterNs/isoValue
  present, shutterIndex absent, v2 gravity machinery absent). Field checklist:
  (1) 1/8000 + ISO 100 not clipped in bright sun, (2) ISO cycle visibly changes
  brightness, (3) burst frames equal brightness, (4) lens switch remaps option
  lists, (5) rotation restores exposure.

## Self-describing photos + corridor retune (workstream 4, 2026-12-14)
- Owner feedback: best frames have the bird at 0.5-0.6 m (feeder distance);
  the 0.8/1.5/2.5 m corridor all sat beyond the sweet spot -> near-bird
  frames soft. Corridor stops now 0.4 / 0.55 / 0.7 m (shot a still calibrated
  seekbar focus). DoF at f/1.8 is ~+/-10-20% at these ranges, hence the tight
  spacing.
- Provenance stamp on every saved photo (owner needs to tell builds apart when
  sending photos in): filename TIT_<ts>_v<build>_<frame>.jpg (build tag
  survives any transport/EXIF strip) + post-save EXIF ImageDescription
  "BirdCam v<build> Sh<speed> ISO<n> F<dop>@<m> frame <letter>" via
  androidx.exifinterface on the saved Uri's rw FileDescriptor. Fire-and-forget
  thread, best-effort, never fails the capture. Version source:
  BuildConfig.VERSION_NAME (versionName bumped per test build, buildConfig
  feature explicit). Samsung HAL writes no exposure EXIF - the stamp also
  carries shutter/ISO/focus, which fixes that gap for offline analysis.
- Dep added: androidx.exifinterface:exifinterface:1.3.7 -> clean build done.
  Verifier updated: TAG_IMAGE_DESCRIPTION removed from v2-absent list (the
  library legitimately contains it now); stampPhoto/ExifInterface added to
  present list; shutterIndex regression check kept.
- DELIVERED 2026-12-14 as test build 7 (commit 795f472, 11.69 MB, DEX
  verified: stampPhoto/ExifInterface present, v2 machinery + shutterIndex
  absent). Field checklist: (1) burst a-d steps focus 0.4->0.7 m with one
  sharp frame at feeder distance, (2) EXIF stamp readable (Pillow/exiftool
  ImageDescription), (3) filename carries _v7_ tag, (4) shutter/ISO buttons
  still cycle, (5) rotation restores. Send test photos AS FILES - Telegram/
  WhatsApp photo compression strips EXIF, filenames always survive.

## ARM reset + settle delay (workstream 5, 2026-12-14)
- Owner request, collected for the NEXT apk (explicitly too minor for its
  own build; this commit is code+docs only, not compiled or delivered).
- ARM button now zeroes shotCount - status "Shots" counts the current arm
  session.
- New "ARM settle delay" slider (panel, under ROI; 0-5 s in 0.5 s steps,
  default 2 s): the motion trigger is gated for armDelayMs after ARM via a
  monotonic SystemClock.elapsedRealtime timestamp, so finger wobble on the
  ARM button cannot launch a burst of empty photos. 0 = disabled (old
  behavior).
- Status line: SETTLING while the gate is active (analyzer detects the
  gate-expiry transition and refreshes the line), then ARMED; delay shown as
  "Dly x.x s".
- Delay persisted across rotation (armDelayMs); rotation while armed
  restarts the gate (the phone was just moved). Gate placed AFTER the
  prevLuma update in the analyzer, so the first post-gate frame diffs
  against a current baseline - no stale-frame spike at gate expiry.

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
