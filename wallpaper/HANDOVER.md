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
