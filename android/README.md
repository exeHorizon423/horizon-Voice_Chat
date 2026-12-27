# Horizon Voice app (Android)

Phone app for voice chat with friends on a Minecraft (Paper) server. The audio engine is the Rust
crate in `../core`; this folder is the Kotlin UI and the background service.

## Get the APK
Open the repository's **Actions** tab, pick the latest **android** run, and download the
`HorizonVoice-debug-apk` artifact. Install the APK on the phone (allow "install unknown apps").

## First start
1. Choose a language (English, हिन्दी, বাংলা).
2. Allow the permissions one by one: microphone, notifications, display over other apps,
   run in the background (battery), auto-start.
3. Enter the server IP, the TCP port, the UDP port and your Minecraft name, then **Check connection**.
4. Press **Connect** once on the Home tab, then open Minecraft. Voice keeps running in the background.

## Notes
- The voice service must be started with the Connect button while the app is open (an Android rule).
- Use headphones for the cleanest sound; the phone speaker can echo into the microphone.
