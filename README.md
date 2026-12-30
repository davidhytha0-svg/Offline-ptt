# Offline PTT

Android push-to-talk app that connects nearby phones directly using Wi-Fi Direct. No router, mobile data, or internet connection is needed; Wi-Fi must be enabled on each phone. The app discovers nearby phones running Offline PTT and initiates a group connection automatically. Android may show a system connection approval prompt.

## Use

- Android 8.0 (API 26) or newer; Wi-Fi Direct support is required
- Keep the app open on each phone and grant microphone and nearby-device permissions
- Accept the Android Wi-Fi Direct connection prompt when it appears
- Hold **PODRŽ PRO MLUVENÍ** to talk; release to stop

The group owner relays voice frames to other connected phones. This first version is intended for phones running the app at the same time and in range. Android keeps the radio connection local; the PTT audio is carried over a TCP connection inside the Wi-Fi Direct group.

## Build APK

Push to `main`/`master` or manually run **Build Offline PTT APK**. Download the debug APK from the run's **Artifacts** section as `offline-ptt-debug-apk`.
