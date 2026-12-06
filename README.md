# PulseCam

An Android app that measures your heart rate with the phone's rear camera and flash (photoplethysmography).

## How it works

You cover the rear camera and flash with a fingertip. The flash shines through your finger, and each heartbeat changes how much blood is in the skin, which makes the image slightly darker. The app:

1. Turns on the torch and reads small camera frames at about 30 fps (Camera2 API, YUV).
2. Averages the red level in the centre of each frame and checks that a finger is covering the lens (the image must be bright and strongly red).
3. Filters out slow drift and sensor noise, and shows the live pulse waveform.
4. Works out BPM from the autocorrelation of the last 8 seconds of signal, which stays accurate when the waveform has a second bump in each beat, then shows the median of recent estimates.

A first reading appears after about 7–8 seconds.

## Build the APK

**Option A – Android Studio**
1. File › Open › select the `PulseCam` folder.
2. Let Gradle sync (Android Studio will set up the Gradle wrapper and SDK).
3. Build › Build App Bundle(s) / APK(s) › Build APK(s).
4. The APK is at `app/build/outputs/apk/debug/app-debug.apk`.

**Option B – GitHub (no Android Studio needed)**
1. Push this folder to a new GitHub repository.
2. The included workflow (`.github/workflows/build-apk.yml`) builds it automatically.
3. Open the Actions tab › latest run › download the `PulseCam-apk` artifact.

**Option C – command line** (with the Android SDK and Gradle 8.9+ installed):
```
gradle assembleDebug
```

## Install
Copy the APK to the phone and open it. Allow "Install unknown apps" for your file manager or browser when asked.

## Tips for a good reading
- Rest your fingertip lightly over both the camera and the flash. Pressing hard squeezes the blood out and weakens the signal.
- Keep still and stay warm. Cold fingers give a weak signal.
- The flash makes the lens area warm after a minute or so.

## Details
- Package: `uk.co.auroras.pulsecam` (change `namespace`/`applicationId` in `app/build.gradle` and the Java package if you like)
- minSdk 23 (Android 6.0), targetSdk 34
- Plain Java, no third-party libraries

For general interest only. This is not a medical device.
