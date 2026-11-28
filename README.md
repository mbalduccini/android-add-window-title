# Android Window Title Caption Utility

This repo contains a small utility (`captionlib`) that lets you set a custom title inside the Android desktop caption bar (freeform/DeX/desktop) and optionally listen to inset/rect info. It also includes demo apps that show how to use it.

## Modules
- `captionlib`: reusable library with the `CaptionBarUtils` helper.
- `debugdemo`: debug/demo app showing insets/rects; includes optional debug listener usage.
- `simpledemo`: minimal “Hello World” layout with a fixed title.
- `titledemo`: button that changes the caption title from “Original Title” to “Modified Title”.

## Add to your project
1. Copy the `captionlib` module into your project (or add this repo as a submodule).
2. In your `settings.gradle`:
   ```kotlin
   include(":captionlib")
   ```
3. In your app module `build.gradle` dependencies:
   ```groovy
   implementation project(":captionlib")
   implementation "androidx.core:core-ktx:1.13.1"
   implementation "androidx.appcompat:appcompat:1.6.1"
   ```
4. Sync/build with `compileSdk/targetSdk` 35 (minSdk 26 in the demos).

## Usage
In your `Activity`:
```kotlin
import net.asklab.caption.CaptionBarUtils

override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)

    val binding = CaptionBarUtils.setWindowTitle(
        window = window,
        titleText = "My Window Title",
        titleIcon = getDrawable(R.drawable.my_window_icon), // optional per-window icon
        useChromeCaptionBackground = true,                // full-width Chrome-style gray
        placeActionAfterDrawableArea = false,             // keep action inside the safe area
        titleTextColor = getColor(android.R.color.black), // text color
    )

    // Later, change the title dynamically:
    binding.setTitle("Updated Title")
    binding.setIcon(getDrawable(R.drawable.another_icon)) // null removes the icon

    // (Optional) receive inset/rect info for debugging:
    // binding.addDebugListener { info -> /* use info.captionRects, etc. */ }
}
```

Notes:
- `setWindowTitle` automatically applies a transparent caption bar (Android 15+).
- `useChromeCaptionBackground = true` paints the full caption area with Chrome's light gray.
- Leave `useChromeCaptionBackground` false and pass `captionColor` to keep the previous title-box style.
- `placeActionAfterDrawableArea = true` is experimental; it places the action button just beyond the reported drawable title area. When a native decor caption supplies the controls instead of inset rectangles, the action stays inside the measured free area so those controls remain usable.
- If the OS omits caption control inset rectangles, the library measures visible clickable controls in the native caption and limits the entire custom header to the space between them. No device-version checks or fixed button widths are required.
- The library creates and overlays the caption header view for you; no extra layout wiring is needed.
- The optional icon is aspect-fitted beside the title inside the drawable caption area. It does not change caption height and is hidden when there is too little room for the title and controls.

## Demos
- `debugdemo`: shows caption insets/rects and how to listen to debug info while offsetting content.
- `simpledemo`: centered circle + “Hello World!” with a caption title.
- `titledemo`: button that changes the caption title from “Original Title” to “Modified Title”.

Build all demos: `./gradlew assembleDebug` (APK outputs under each module’s `build/outputs/apk`).
