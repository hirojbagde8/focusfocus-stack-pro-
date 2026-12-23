# Focus Stack Pro

An Android camera for macro focus stacking. It takes a series of photos at different focus distances, then merges
the sharp part of each into one picture that is in focus from front to back. Everything runs on the phone.

**[Download the APK](https://github.com/hirojbagde8/focusfocus-stack-pro-/raw/download/FocusStackPro.apk)** · 3.9 MB · Android 10 or newer

Open the file on your phone, and allow installing from your browser or file manager when Android asks.

| Camera | Phone camera | Stacked | Best single photo |
|---|---|---|---|
| ![Camera with frame count beside the shutter](https://raw.githubusercontent.com/hirojbagde8/focusfocus-stack-pro-/screenshots/2_range.webp) | ![Photos from the phone's camera app, ready to stack](https://raw.githubusercontent.com/hirojbagde8/focusfocus-stack-pro-/screenshots/11_phone_photos.webp) | ![Stacked result](https://raw.githubusercontent.com/hirojbagde8/focusfocus-stack-pro-/screenshots/6_result.webp) | ![Sharpest frame of the same series](https://raw.githubusercontent.com/hirojbagde8/focusfocus-stack-pro-/screenshots/7_single.webp) |

The camera picture shows the Android emulator's test scene. The circuit board is a real 7-frame series from
[PetteriAimonen/focus-stack](https://github.com/PetteriAimonen/focus-stack).

## Three ways to shoot

**Handheld** streams full-size frames while the lens steps through the subject, so a series takes seconds.

**Tripod** takes one careful photo at a time at the lowest ISO, with a longer shutter to match. This gives the cleanest picture.

**Phone camera** opens your phone's own camera app, with every lens and all of its processing. Take the series there
with manual focus, come back, and the new photos are ready to stack. Use this when the phone keeps its macro lens to itself.

## Taking a stack

1. Pick a lens and tap the subject.
2. Choose the number of **frames** beside the shutter, from 2 to 200. 15 to 30 suits most close-ups.
3. Press the shutter. The app measures where the subject begins and ends, then takes the series.
   To decide that yourself, focus on each end and press **Set near** and **Set far**.
4. Adjust light, sharpness, clarity, colour and noise, compare with the best single photo, and save.

Light matters most. In a dim room, turn on the light button or use Tripod.

## Stacking methods

| Method | Good for |
|---|---|
| **Detail** (default) | Most subjects. Finest detail, and smooth areas are averaged across frames to lower noise |
| **Depth map** | Smooth surfaces and exact colour. Pixels come straight from the sharpest frames |
| **Pyramid** | Hair, bristles and edges that cross in front of each other |

Frames that do not match the others, because of a bump or a stray photo, are left out automatically.

## Phone support

Manual controls depend on what the maker allows other apps to use. If a control is not available, the app says so.
A lens with fixed focus cannot take a series, and some phones hide their telephoto or macro lens from other apps.
Use **Phone camera** for those. To report a problem, open the ⋮ menu and choose **Copy camera report**.

## Building

GitHub Actions builds the APK and tests it in an emulator on every push to `main`, then updates the download link above.
Pushing a tag such as `v1.1.0` also publishes a GitHub release.
To build it yourself, open the folder in Android Studio, or run `./gradlew :app:assembleRelease`.

The checked-in `app/sideload.keystore` signs these builds so that a new APK can update an old one. It is public, so
use your own key for the Play Store: set `RELEASE_KEYSTORE`, `RELEASE_STORE_PASSWORD`, `RELEASE_KEY_ALIAS` and
`RELEASE_KEY_PASSWORD`.

## Code

| Path | What it does |
|---|---|
| `app/src/main/cpp/focus_stacker.cpp` | Stacking engine: alignment, focus measure, depth map, fusion. C++17, no dependencies |
| `app/src/main/java/.../camera/` | Camera2 controls, focus bracketing, range finder, lens maths |
| `app/src/main/java/.../stack/` | Loads frames into the engine, stores stacks, exports to the gallery |
| `app/src/main/java/.../ui/` | Screens, in Jetpack Compose |
| `tools/stack_cli.cpp` | Runs the engine on a desktop computer |
| `tools/device-test.sh` | Runs the tests on a phone or emulator |
