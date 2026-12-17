# M4B Chapter Shifter (Android)

A local Android utility for inspecting and editing M4B audiobook chapter metadata.

## Features
- Choose an M4B through Android's document picker.
- Inspect chapter titles and timestamps using FFprobe.
- **Renumber only:** first chapter becomes Chapter 0, second becomes Chapter 1, etc.; audio remains unchanged.
- **Remove first chapter:** trim through the first chapter's end, shift remaining timestamps, and number the remaining chapters from Chapter 1.
- Export to a new file; the original is never overwritten.
- Timestamped diagnostic log with a copy button.
- Works locally and streams file copies instead of loading the entire audiobook into RAM.

## Build
Open in Android Studio with JDK 17 and Android SDK 35, sync Gradle, then build the debug APK.

Or open **Actions → Build Android APK → Run workflow**. The workflow uploads the debug APK as the `M4B-Chapter-Shifter-debug` artifact.

## Notes
- The app makes a private working copy of the selected audiobook. Leave sufficient free storage for the working copy and output.
- Removing the first chapter uses FFmpeg stream copy to avoid re-encoding. Cuts occur on audio packet boundaries and may differ slightly from the chapter timestamp; sample-accurate trimming requires re-encoding.
- FFmpeg dependency: `dev.ffmpegkit-maintained:ffmpeg-kit-full:8.1.9` (LGPL-3.0). See https://github.com/ffmpegkit-maintained/ffmpeg and its license before redistributing builds.
