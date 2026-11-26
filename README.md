# Triple-Click Reader (Android — Step 2)

What's new in Step 2:
- **Reading Speed Slider** (`0.5x` – `2.0x`) saved automatically and applied live on the next spoken chunk.
- **Draggable Floating `▶ Read` / `■ Stop` Button** powered by Android's Accessibility Overlay (no extra "Display over other apps" permission required), with an ON/OFF toggle in the app.
- **Triple-Tap Trigger** still works alongside the floating button.

## Update & Build via GitHub Actions

1. Replace the files in your `triple-click-reader` GitHub repository with the extracted contents of `triple-click-reader-android-step2.zip` and push to `main`.
2. Open the **Actions** tab and download **TripleClickReader-APK-Step2** once the build turns green.
3. If Android says "App not installed" due to a different debug signature between cloud runs, uninstall Step 1 first and install the new `app-debug.apk`.
