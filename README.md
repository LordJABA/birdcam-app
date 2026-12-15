# BirdCam

Locked-focus, motion-triggered bird photographer for shooting small fast birds
(tits, etc.) through window glass. Jetpack CameraX + Camera2Interop, single
activity, Kotlin.

## What changed vs the original pasted source

- **FOCUS UNITS FIX (critical):** `LENS_INFO_MINIMUM_FOCUS_DISTANCE` is in
  METERS; `LENS_FOCUS_DISTANCE` is in DIOPTERS (1/m). The focus seekbar now
  spans 0 .. 1/minFocusMeters (left = infinity, right = closest macro).
  The original multiplied seekbar progress by the meters value, so on a typical
  phone (min focus ~0.10 m) the bar spanned 0-0.1D and focus sat at ~10 m -
  every bird at 40 cm was permanently out of focus.
- **ROI motion window:** four sliders (X, Y, W, H as % of frame, min 10%) restrict
  the luma-diff trigger to the feeder rectangle. Cuts false triggers from car
  headlights, cloud shadows, rain streaks on the pane, and people moving inside
  behind the phone. Default = full frame (original behavior).
- **ISO clamped** to `SENSOR_INFO_SENSITIVITY_RANGE` (was hardcoded 800).
- **Hardware level check:** LEGACY HAL devices get a warning that manual focus
  is ignored (LEGACY cannot do `AF_MODE_OFF` + manual focus distance).
- **Compile fix:** `bindToLifecycle` now receives non-null local vals. The
  original passed the nullable `imageCapture` field into a `vararg UseCase` -
  that does not compile.
- **Lens switcher:** a "Lens" button (hidden on single-camera phones) cycles
  every back-facing camera the device exposes, labeled with focal length and
  camera id (e.g. "24mm [cam 2]"). Switching rebinds preview + analyzer +
  capture pinned to that exact camera id, and the focus slider range
  recalibrates because each lens has its own minimum focus distance. Your
  diopter setting carries over across lenses (clamped to the new lens range).
- **Full Gradle scaffolding added:** settings.gradle.kts, root build.gradle.kts
  (AGP 8.6.1, Kotlin 2.0.21), gradle.properties (`android.useAndroidX=true`,
  without which the build fails), gradle wrapper properties (Gradle 8.9).

## Build

Needs JDK 17 + Android SDK (platform 35) - i.e. Android Studio on "thecore"
or any desktop.

### Android Studio (easiest)
1. Open this folder as a project.
2. Wait for Gradle sync (downloads CameraX 1.4.1, appcompat, core-ktx).
3. Build > Build APK(s). Debug APK: `app/build/outputs/apk/debug/app-debug.apk`.

### CLI
```
export ANDROID_HOME=~/Android/Sdk    # or create local.properties with sdk.dir=...
gradle wrapper                       # only if ./gradlew is missing its jar
./gradlew assembleDebug
adb install app/build/outputs/apk/debug/app-debug.apk
```
If you prefer not to use adb: copy the APK to the phone, open it, allow
"install from this source".

## Automated APK builds

Every push and pull request builds the debug APK in GitHub Actions. To download
it, open the completed workflow run and download the `birdcam-debug-apk`
artifact. Artifacts are retained for 14 days. This is a debug APK, not a
release-signed build.

## Use

1. Point the back camera at the feeder/perch outside the window.
2. **Focus calibration (the whole game):** put a twig or ruler at the exact
   perch distance outside, slide Focus Distance until the bark texture is
   razor sharp in the preview. Focus then never hunts - glass reflections,
   smudges and raindrops cannot pull it.
3. Optional: set ROI sliders to the feeder rectangle so only motion there fires
   the shutter.
4. Shutter: cycle button spans 1/8000s - 1/500s plus Auto. The list is built
   from the current lens's `SENSOR_INFO_EXPOSURE_TIME_RANGE`, so speeds the
   sensor cannot do never appear (no silent clamping). Too bright in sun:
   1/4000s or 1/8000s, and/or drop the ISO button (under Lens) from 800 to
   100 - together that is 5 stops of headroom over 1/1000s + ISO 800. ISO
   cycles 100-3200 within the sensor's reported range and applies to the
   manual shutter speeds; Auto shutter leaves ISO to the device. Shutter and
   ISO buttons are ignored while a focus burst is in flight.
5. Press ARM. The shot counter resets to 0 (status `Shots` counts the current
   arm session) and the motion trigger stays gated for the ARM settle delay
   (slider in the panel, 0-5 s in 0.5 s steps, default 2 s; status shows
   SETTLING while gated) so finger wobble on the ARM button cannot fire a
   burst of empty photos. Photos land in `Pictures/BirdCam` via MediaStore
   (no storage permission needed, minSdk 29). Every photo is self-describing:
   the filename carries the build tag (`TIT_<ts>_v<build>_<frame>.jpg`) and
   the EXIF ImageDescription stamp carries build + shutter + ISO + focus +
   frame letter. When sending photos for analysis, send them AS FILES -
   Telegram and WhatsApp photo compression strips EXIF, filenames always
   survive.

## Honest limits

- LEGACY camera HAL devices ignore manual focus entirely (the app warns).
- Some phones present their multiple back lenses as ONE logical camera to
  CameraX (a "logical multi-camera"). On such devices the Lens button shows a
  single entry - switching physical sub-lenses is not possible through
  CameraX there; use the default lens.
- Fixed exposure + fixed ISO = guaranteed shutter speed but no auto brightness
  compensation. That is the price of freezing a tit's head at 1/1000s.
- The trigger is luma-diff: a bird that lands and sits still is not re-shot
  (700 ms cooldown, only change fires).
- Shutter/ISO regulation needs the MANUAL_SENSOR capability; the app warns
  when the HAL lacks it (LEGACY devices ignore manual exposure entirely,
  same as manual focus).
- Exposure is session-level: all 4 frames of the focus-bracketing burst share
  the same shutter/ISO - only `LENS_FOCUS_DISTANCE` varies per frame, so
  a/b/c/d always match in brightness and culling is purely by focus.
- Some OEM Camera2 implementations clamp exposure ranges; the code clamps to
  whatever `SENSOR_INFO_EXPOSURE_TIME_RANGE` reports.
- Press the phone lens bezel flush against the glass (or use a dark cloth
  collar) to kill indoor reflections - contrast stays high and the ROI trigger
  stays clean.

## Build status (2026-12-03)
Compiled successfully headless on firefly2 (Gradle 8.9, Temurin JDK 21, AGP 8.6.1,
Kotlin 2.0.21, compileSdk 35). Debug APK 10.5 MB at
`app/build/outputs/apk/debug/app-debug.apk`. Rebuild on firefly2:
`cd ~/birdcam && env JAVA_HOME=~/jdks/temurin-21 ANDROID_HOME=~/Android/Sdk ~/gradle-8.9/bin/gradle assembleDebug`
(wrapper files included, `./gradlew` works too). Only warnings: two benign `@OptIn`
notices from CameraX 1.4.1.
