# Horizon Voice plugin (Paper)

Relays voice between phones running the Horizon Voice app. It never decodes audio.

## Install
1. Download `HorizonVoice-*.jar` from the latest "plugin" run under the repo's Actions tab.
2. Put it in your server's `plugins/` folder and start the server once.
3. Edit `plugins/HorizonVoice/config.yml`:
   - `public-host`: optional. A name (`play.example.com`) or an IP to show players. Empty = players see the address they joined with (a numeric IP is never shown unless you set it here)
   - `udp-port`: `auto` (default) uses the Minecraft server port, or set the UDP port your host gave you (e.g. 24455)
   - `server-name`: shown in the app
4. In your hosting panel open the port as UDP (`udp-port`).
5. Turn the server whitelist on (`/whitelist on`). Only whitelisted names can log in to the app.
6. `/horizonvoice status` shows the ports and connected phones. `/horizonvoice reload` restarts it.

## Notes
- No identity check beyond the whitelist: anyone who knows a whitelisted name can use it. This is a
  deliberate choice of the server owner.
- Paper 26.x needs Java 25 on the server. The API version is set in `paper/build.gradle.kts`
  (`paperApiVersion`, default `26.3.build.+`).
- Tests of the voice logic: `bash plugin/run-core-tests.sh` (needs only a JDK).
