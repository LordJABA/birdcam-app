# BirdCam - status / resume brief

**Date:** 2026-12-03
**State:** COMPILED + ON-DEVICE VERIFIED (owner confirmed "Works", 2026-12-03); debug APK built on firefly2

## Build result
- `BUILD SUCCESSFUL in 32s`, 35 tasks (Gradle 8.9, Temurin JDK 21, AGP 8.6.1, Kotlin 2.0.21)
- APK: `app/build/outputs/apk/debug/app-debug.apk` (10.5 MB) - identical copy pulled back to
  `/opt/data/shared/birdcam/app/build/outputs/apk/debug/app-debug.apk` on this box
- aapt verified: package `com.local.birdcam`, versionCode 1, minSdk 29, target/compileSdk 35,
  label BirdCam, CAMERA permission
- Only warnings: 2x benign `@OptIn has no effect` (CameraX 1.4.1 does not mark
  `ExperimentalCamera2Interop` with `@RequiresOptIn`; the interop options still apply)

## Build environment on firefly2 (all user-level, no sudo needed)
- JDK: Temurin 21.0.13 at `~/jdks/temurin-21` (Android Studio's bundled JBR 25 is too new for AGP 8.6.1)
- Gradle 8.9 at `~/gradle-8.9`; project now also carries `gradlew` + `gradle-wrapper.jar`
  (generated on firefly2, pulled back to this box too - Android Studio sync works either way)
- SDK `~/Android/Sdk`: defaults had only android-37 + build-tools 36; added cmdline-tools
  (`cmdline-tools/latest`), `platforms;android-35`, `build-tools;35.0.0`
- Project copy on firefly2: `~/birdcam`

## Rebuild (on firefly2)
```
cd ~/birdcam
env JAVA_HOME=~/jdks/temurin-21 ANDROID_HOME=~/Android/Sdk \
  ~/gradle-8.9/bin/gradle assembleDebug     # or ./gradlew assembleDebug
```

## Next (owner action)
- Install on the phone: plug it into firefly2 and run
  `adb install ~/birdcam/app/build/outputs/apk/debug/app-debug.apk`
  (no device was attached at build time), or copy the APK to the phone and open it
- Focus calibration per README (the whole game): twig/ruler at the exact perch distance,
  slide Focus Distance until razor sharp in the preview
- Optional: ROI sliders to the feeder rectangle so only motion there fires the shutter

## Fixes already in the source (vs the owner's pasted code)
1. Focus units (critical): `LENS_INFO_MINIMUM_FOCUS_DISTANCE` is METERS, `LENS_FOCUS_DISTANCE`
   is DIOPTERS; seekbar maps 0..1/minFocusMeters (original mapped meters as diopters - focus
   sat at ~10 m, birds at 40 cm always soft)
2. ROI motion window (X/Y/W/H sliders, min 10%) - cuts false triggers from headlights,
   cloud shadows, rain streaks, indoor movement
3. ISO clamped to `SENSOR_INFO_SENSITIVITY_RANGE` (was hardcoded 800)
4. LEGACY HAL warning (manual focus ignored on such devices)
5. Compile fix: `bindToLifecycle` got non-null locals (original passed nullable `imageCapture`
   into a `vararg UseCase`)
6. Lens switcher: button cycles all back-facing cameras (labeled with focal length + camera id,
   e.g. "24mm [cam 2]"), rebinds preview/analysis/capture to that exact camera id; focus slider
   range recalibrates per lens (each lens has its own min focus distance); hidden on
   single-back-camera phones

## Resume pointers
- `README.md` in the project: build steps, focus calibration flow, honest limits
- session_search "birdcam" for the full 2026-12-03 conversation
