# Horizon Voice app (Android)

Phone app for voice chat with friends on a Minecraft (Paper) server. The audio engine is the Rust
crate in `../core`; this folder is the Kotlin UI and the background service.

## Get the APK
Open the repository's **Actions** tab, pick the latest **android** run, and download the
`HorizonVoiceChat-APK` artifact. Install the APK on the phone (allow "install unknown apps").

## First start
1. Choose a language (English, हिन्दी, বাংলা).
2. Allow the permissions one by one: microphone, notifications, display over other apps,
   run in the background (battery), auto-start.
3. Enter the server IP, the UDP port and your Minecraft name, then **Check connection**.
4. Press **Connect** once on the Home tab, then open Minecraft. Voice keeps running in the background.

## Notes
- The voice service must be started with the Connect button while the app is open (an Android rule).
- Use headphones for the cleanest sound; the phone speaker can echo into the microphone.


## Server screen
Server IP accepts a name (`play.example.com`) or a number (`203.0.113.10`). Port (UDP) is the number from the server's setup message (for example `24455`). If a name does not connect but the number does, the name goes through a host proxy: use the number.
