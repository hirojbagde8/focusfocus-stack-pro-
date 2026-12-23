# Focus Stack Pro

An Android camera for macro focus stacking. It takes a series of photos at different focus distances, then merges
the sharp part of each into one picture that is in focus from front to back. Then you edit the picture in the same
app. Everything runs on the phone.

**[Download the APK](https://github.com/hirojbagde8/focusfocus-stack-pro-/raw/download/FocusStackPro.apk)** · 4.2 MB · Android 10 or newer

Open the file on your phone, and allow installing from your browser or file manager when Android asks.

| Bracket | Best single photo | Stacked | Edited |
|---|---|---|---|
| ![Camera with near and far on a 0 to 1 focus scale](https://raw.githubusercontent.com/hirojbagde8/focusfocus-stack-pro-/screenshots/2_range.webp) | ![Sharpest frame of the series](https://raw.githubusercontent.com/hirojbagde8/focusfocus-stack-pro-/screenshots/7_single.webp) | ![Stacked result](https://raw.githubusercontent.com/hirojbagde8/focusfocus-stack-pro-/screenshots/6_result.webp) | ![Edited and cropped](https://raw.githubusercontent.com/hirojbagde8/focusfocus-stack-pro-/screenshots/26_edited_result.webp) |

| Looks | Colour | Backdrop | Crop |
|---|---|---|---|
| ![Ready-made looks](https://raw.githubusercontent.com/hirojbagde8/focusfocus-stack-pro-/screenshots/21_edit_looks.webp) | ![Colour mixer](https://raw.githubusercontent.com/hirojbagde8/focusfocus-stack-pro-/screenshots/22_edit_colour.webp) | ![Choosing where the backdrop starts](https://raw.githubusercontent.com/hirojbagde8/focusfocus-stack-pro-/screenshots/23_edit_background_guide.webp) | ![Crop and straighten](https://raw.githubusercontent.com/hirojbagde8/focusfocus-stack-pro-/screenshots/25_edit_crop.webp) |

The camera picture shows the Android emulator's test scene. The circuit board is a real 7-frame series from
[PetteriAimonen/focus-stack](https://github.com/PetteriAimonen/focus-stack).

## Three ways to shoot

**Handheld** streams full-size frames while the lens steps through the subject, so a series takes seconds.

**Tripod** takes one careful photo at a time at the lowest ISO, with a longer shutter to match. This gives the cleanest picture.

**Phone camera** opens your phone's own camera app, with every lens and all of its processing. Take the series there
with manual focus, come back, and the new photos are ready to stack. Use this when the phone keeps its macro lens to itself.

## Taking a stack

1. Pick a lens and tap the subject. The magnifier shows that spot 4 times larger; drag inside it to look around.
2. Set the span. Focus on the nearest part and press **Set near**, then on the farthest and press **Set far**.
   Focus runs from 0.00 (closest) to 1.00 (infinity). Leave both on Auto and the app measures the subject for you.
3. Choose the number of **frames** beside the shutter, from 2 to 200. They are spaced evenly over the span.
   15 to 30 suits most close-ups.
4. Press the shutter. The app takes the series, lines the frames up and merges them.
5. Under **Frames and anchor**, pick the frame where your subject is clearest. The others line up with it, so it sets
   the framing. To choose it before the first stack, turn on **Choose anchor first** in the ⋮ menu.

Light matters most. In a dim room, turn on the light button or use Tripod.

## Editing

Press **Edit** on a stack. The stack itself is kept, so you can come back and change or remove any edit later.

| Tab | Tools |
|---|---|
| **Looks** | Ten ready-made looks with adjustable strength |
| **Light** | Exposure, contrast, highlights, shadows, whites, blacks, fade, vignette |
| **Colour** | Warmth, tint, vibrance, saturation, and a mixer for eight colours |
| **Detail** | Sharpness, texture, clarity, dehaze, noise |
| **Backdrop** | Darken, blur or mute everything behind the subject, using the depth found while stacking |
| **Crop** | Shapes, straighten, turn, mirror |
| **Retouch** | Tap dust away, or paint over a stacking error to copy that part from a single frame |

**Auto** sets light and colour for you. Hold the compare button to see the picture before editing. Tap a tool twice to reset it.

## Stacking methods

| Method | Good for |
|---|---|
| **Detail** (default) | Most subjects. Finest detail, and smooth areas are averaged across frames to lower noise |
| **Depth map** | Smooth surfaces and exact colour. Pixels come straight from the sharpest frames |
| **Pyramid** | Hair, bristles and edges that cross in front of each other |

Frames that do not match the others, because of a bump or a stray photo, are left out automatically.
**Alignment** can be Fast, Balanced or Precise. Use Precise for handheld series and Off for a solid tripod.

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
| `app/src/main/cpp/photo_editor.cpp` | Editing engine: light, colour, detail, backdrop, healing, crop |
| `app/src/main/java/.../edit/` | Edit settings, undo, rendering previews and full-size pictures |
| `app/src/main/java/.../camera/` | Camera2 controls, focus bracketing, range finder, lens maths |
| `app/src/main/java/.../stack/` | Loads frames into the engine, stores stacks, exports to the gallery |
| `app/src/main/java/.../ui/` | Screens, in Jetpack Compose |
| `tools/stack_cli.cpp`, `tools/edit_cli.cpp` | Run the engines on a desktop computer |
| `tools/device-test.sh` | Runs the tests on a phone or emulator |
