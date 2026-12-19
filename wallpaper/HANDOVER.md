# Parallax Wallpaper — handover

Goal: a live wallpaper for the user's Nothing phone. The background picture shifts as the phone tilts (gyro parallax), so the home-screen icons and widgets look like they float above it (like the old iPhone "perspective zoom"). The user wants to start with their **current wallpaper** and be able to **change the picture any time** without losing the effect. We are NOT building a custom launcher.

## Done so far
- `wallpaper/` Gradle project (copied from `pico/`): settings, root build, gradle.properties, `app/build.gradle.kts` (package `dev.parallaxwall`, minSdk 28, targetSdk 34, same signing key + `KEYSTORE_PASS` secret as Pico Bridge, no dependencies).
- `AndroidManifest.xml` (SettingsActivity launcher + `ParallaxWallpaperService` with BIND_WALLPAPER, MANAGE_EXTERNAL_STORAGE permission), `res/xml/wallpaper.xml`, `strings.xml`.

## Still to do (items 1-3 written, awaiting first build; remaining: check build, install, test)
1. `app/src/main/java/dev/parallaxwall/SettingsActivity.kt`: plain `Activity` (no AndroidX), layout built in code:
   - **Use my current wallpaper**: `WallpaperManager.getDrawable()` needs all-files access on Android 13+. If `!Environment.isExternalStorageManager()`, open `Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION` (with `package:` uri) and retry in onResume. Must be done BEFORE setting the live wallpaper, because after that getDrawable no longer returns their picture.
   - **Choose a picture**: `ACTION_GET_CONTENT` with `image/*`. Decode with `ImageDecoder` (it handles EXIF rotation), using a software allocator and a target size about 1.3x screen height. Save it as a JPEG to `filesDir/bg.jpg`, then bump the `imageVersion` pref.
   - Strength SeekBar (pref `strength` 1–10, default 5), **Invert direction** checkbox (pref `invert`).
   - **Set as wallpaper**: `WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER` with `EXTRA_LIVE_WALLPAPER_COMPONENT` pointing at the service.
2. `ParallaxWallpaperService.kt`: Engine.
   - When visible, register `TYPE_GYROSCOPE` at SENSOR_DELAY_GAME on a HandlerThread. Unregister when it's invisible, to save battery.
   - Leaky integrator: `ox += gyroY*dt/0.35; oy += gyroX*dt/0.35; ox,oy *= exp(-dt/1.2)`, clamped to ±1. Negate both if `invert` is on.
   - Draw with `lockHardwareCanvas`. Scale the image to cover the screen × (1+2m), where m = strength*0.012, centred and offset by (ox*m*W, oy*m*H). Only redraw when the offset moves more than 0.5 px.
   - Reload `bg.jpg` from an OnSharedPreferenceChangeListener on `imageVersion`. If there's no image yet, draw a dark gradient with the text "Open Parallax Wallpaper to pick a picture".
3. `.github/workflows/build-wallpaper.yml`: copy `build-pico.yml`, set the paths to `wallpaper/**`, `working-directory: wallpaper`, the APK name `ParallaxWallpaper.apk`, and release tag `wallpaper-latest` (`--latest=false`).
4. Push, then check the Actions run. Install with the Phone connector (see the android-apk-via-github-actions skill), and the user taps Install. Open the app, then **Use my current wallpaper** (Claude can toggle all-files access on the phone), then **Set as wallpaper**. Check the tilt direction feels right; flip **Invert** if not.

## Update: picture wallpaper built and installed; now the "Orange Code Tunnel" live wallpaper
- Picture parallax (ParallaxWallpaperService) works and is installed on the phone.
- New: `TunnelWallpaperService` draws a warm-orange code-rain tunnel in real time with a shader (`app/src/main/assets/tunnel.vert/.frag`, GLES 2.0 via EGL14, about 30 fps, full resolution (setFixedSize crashes on the Nothing phone, do not use it), runs only while visible). Inspired by a first-person corridor walk video and a green digital-rain tunnel still the user supplied.
- Why a shader and not a baked video: it never loops (scroll and rain are periodic, so no seam), flares are random so they never repeat, and tilt moves the vanishing point for real 3D parallax.
- Rare flares: electrical bursts (0.8 s) and solar eruptions (4 s), off centre. About one every 75 s on average, min 12 s apart, 28% eruptions (see `update()`). "Show me a flare" button in the app triggers one (alternates kinds).
- Test the shader on the workspace without a phone: `pip install moderngl`, create an EGL standalone context, and prepend `#version 100` to the shader files (this is what preview.py did). Mesa llvmpipe is installed.
- Tilt strength and invert settings are shared with the picture wallpaper.
- Dec 15 later: tunnel now has industrial detail drawn in the shader (pipes with flanges on walls and ceiling, steel grating floor with two rails, cross-beam rings every 3.5 units), warm orange haze everywhere, bloom around glyphs, and full black only at the vanishing point. All periodic in depth (wrap 7.0; flanges every 1.4, beams every 3.5). Pipe size/brightness constants are in `pipes()` and its two call sites; `preview.py` approach (moderngl + `#version 100`) is the quick way to look at changes.
- Industrial pass 2: pipes are dark steel with bolted flanges (every 1.4) and support clamps (every 1.75), one insulated (banded) and one with a painted ID band per set; floor grating has real bars and holes (code glows through the holes) plus toe plates and two rails; ceiling has long light fittings, a cable tray with rungs and pipes; walls have panel seams every 1.75; cross beams are wider with a web line.

## The Helm (Dec 2026)
- `HelmWallpaperService.kt`: GLES 3.0 port of `helm.html` from the PC project (C:\Games\parallax\mech). Shaders in `assets/helm/` (scene.frag is the PC scene shader unchanged; post.frag is the PC post pass without the window-slab code). Plates are WebP copies of the PC plates.
- Same beat sheet as the PC version (eye finds you, head rises through 7 drawings, lightning silhouette, red eye, steam, shake). Gyro tilt stands in for webcam head tracking.
- Settings has a "Set The Helm wallpaper" button. Set on home and lock screen 19 Dec 2026.
