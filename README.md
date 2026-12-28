# Dynamic Island for Android

A personal Android app that adds an interactive island around the camera cutout. Built and tested on a Pixel 10a.

## What it does

- Shows music, calls, timers and live notifications in a pill that expands on touch.
- Drops notifications down as banners you can drag, dismiss, open or pull down to read.
- Animates apps shrinking into the island and growing back out of it.

## How it is built

- Kotlin and Android views, with spring animations from `androidx.dynamicanimation`.
- An accessibility service draws the island above other apps.
- A notification listener reads notifications, calls and the playing media session. The app does not request internet access.

## Performance

On a Pixel 10a at 120 Hz, dropped frames in the app-to-island animation went from 1.8% to about 0.3%. Part of the fix was a card that was being cut off for its first few frames.

## Run it

Open the folder in Android Studio and run the `app` module, or use `gradlew :app:assembleDebug`. Then turn on the accessibility service and notification access in Settings.

Designed and directed by Ishaan Juyal, built with the help of Claude Code. Not affiliated with Apple. The code is shared for viewing; no licence is granted for reuse.
