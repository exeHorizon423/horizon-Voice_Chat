# Horizon Voice plugin (Paper)

Relays voice between phones running the Horizon Voice app. It never decodes audio.

## Install
1. Download `HorizonVoice-*.jar` from the latest "plugin" run under the repo's Actions tab.
2. Put it in your server's `plugins/` folder and start the server once.
3. Edit `plugins/HorizonVoice/config.yml`:
   - `public-ip`: your server's public IP (this is what players type into the app)
   - `tcp-port` and `udp-port`: the two ports (default 24454 and 24455)
   - `server-name`: shown in the app
4. In your hosting panel open BOTH ports: TCP `tcp-port` and UDP `udp-port`.
5. Turn the server whitelist on (`/whitelist on`). Only whitelisted names can log in to the app.
6. `/horizonvoice status` shows the ports and connected phones. `/horizonvoice reload` restarts it.

## Notes
- No identity check beyond the whitelist: anyone who knows a whitelisted name can use it. This is a
  deliberate choice of the server owner.
- Paper 26.x needs Java 25 on the server. The API version is set in `paper/build.gradle.kts`
  (`paperApiVersion`, default `26.3.build.+`).
- Tests of the voice logic: `bash plugin/run-core-tests.sh` (needs only a JDK).
