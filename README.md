# Focus Stack Pro

An Android camera for focus stacking. It takes a series of photos at different focus distances, then merges
the sharp part of each into one picture that is in focus from front to back. Everything runs on the phone.

**[Download the APK](https://github.com/hirojbagde8/focusfocus-stack-pro-/raw/download/FocusStackPro.apk)** · 3.5 MB · Android 10 or newer

Open the file on your phone, and allow installing from your browser or file manager when Android asks.

| Camera | Stacked | Single shot | Depth map |
|---|---|---|---|
| ![Camera with manual controls](https://raw.githubusercontent.com/hirojbagde8/focusfocus-stack-pro-/screenshots/2_manual.webp) | ![Stacked result](https://raw.githubusercontent.com/hirojbagde8/focusfocus-stack-pro-/screenshots/6_result.webp) | ![One frame of the same bracket](https://raw.githubusercontent.com/hirojbagde8/focusfocus-stack-pro-/screenshots/7_single.webp) | ![Depth map](https://raw.githubusercontent.com/hirojbagde8/focusfocus-stack-pro-/screenshots/8_depth.webp) |

The camera picture shows the Android emulator's test scene. The circuit board is a real 7-frame bracket from
[PetteriAimonen/focus-stack](https://github.com/PetteriAimonen/focus-stack).

## Taking a stack

1. Put the phone on a tripod or rest it on something solid, close to the subject.
2. Tap the **nearest** part you want sharp, then **Set near**. Tap the **farthest** part, then **Set far**.
   Or press **Find range** and let the app sweep the lens.
3. Choose the number of **Frames**, from 2 to 150. On Auto, the app works out how many it takes to leave no soft gaps.
4. Set ISO, shutter and white balance if you want them. The lowest ISO gives the cleanest result.
5. Press the shutter, or a volume key, and hold still. Stacking starts by itself.

Exposure and white balance stay fixed for the whole series, even on Auto.

## Stacking methods

| Method | Good for |
|---|---|
| **Detail** (default) | Most subjects. Finest detail, and smooth areas are averaged across frames to lower noise |
| **Depth map** | Smooth surfaces and exact colour. Pixels come straight from the sharpest frames |
| **Pyramid** | Hair, bristles and edges that cross in front of each other |

**Radius** sets how large an area is used to judge sharpness: small for fine texture, large for noisy pictures.
**Smoothing** sets how even the depth map is.

## Phone support

Manual controls depend on what the maker allows other apps to use. If a control is not available, the app says so.
A camera with a fixed lens, as many ultrawide and front cameras have, cannot take a bracket. You can still import one.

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
