# Offline PTT

Android push-to-talk app with automatic Wi-Fi Aware mesh and Wi-Fi Direct fallback. Wi-Fi Aware relays compact voice frames through nearby phones for up to eight application-level hops. If Wi-Fi Aware is unavailable or no nearby Aware peer is found, the app falls back to one Wi-Fi Direct group. Wi-Fi Direct does not extend range beyond that group's radio coverage.

No router, mobile data, or internet connection is required. Wi-Fi must be enabled. Nearby devices running Offline PTT discover each other automatically; Android may ask to approve a Wi-Fi Direct connection. The app uses a persistent notification while relaying in the background. Keep the service running on phones that are acting as relays.

## Requirements and behavior

- Android 8.0 (API 26) or newer; Wi-Fi Aware mesh requires compatible phone hardware
- Allow microphone, nearby-device, and notification permissions
- Keep Wi-Fi enabled; battery-saving policies from phone manufacturers may pause background discovery
- Hold **PODRŽ PRO MLUVENÍ** to talk. The button becomes active when a peer is found.
- Voice is compressed to 8 kHz mono μ-law for small multi-hop frames. Simultaneous speakers may overlap.

## Build APK

Push to `main`/`master` or manually run **Build Offline PTT APK**. Download the debug APK from the run's **Artifacts** section as `offline-ptt-debug-apk`.
