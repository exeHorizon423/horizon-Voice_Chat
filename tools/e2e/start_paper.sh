#!/usr/bin/env bash
# Starts a real Paper server with the Horizon Voice plugin and Alice, Bob and Carol whitelisted.
# usage: start_paper.sh <plugin-jar> <java-binary> <voice-port>
set -euo pipefail
PLUGIN_JAR=$(realpath "$1")
JAVA=$2
PORT=${3:-24551}
MC_VERSION=${MC_VERSION:-26.3}
ROOT=$(pwd)/paper-e2e
rm -rf "$ROOT"
mkdir -p "$ROOT/plugins/HorizonVoice"
cd "$ROOT"

# --- download Paper
API="https://fill.papermc.io/v3/projects/paper/versions/$MC_VERSION/builds"
URL=""
if curl -fsSL "$API/latest" -o build.json; then
  URL=$(jq -r '.downloads["server:default"].url // empty' build.json)
fi
if [ -z "$URL" ]; then
  echo "latest endpoint gave nothing usable, trying the build list"
  curl -fsSL "$API" -o builds.json
  URL=$(jq -r '[.[] | select(.downloads["server:default"] != null)][0].downloads["server:default"].url // empty' builds.json)
fi
if [ -z "$URL" ]; then
  echo "could not find a Paper download for $MC_VERSION"; head -c 2000 build.json builds.json 2>/dev/null || true; exit 1
fi
echo "Paper: $URL"
curl -fsSL "$URL" -o paper.jar

# --- world settings
echo "eula=true" > eula.txt
cat > server.properties <<PROPS
online-mode=false
white-list=true
enforce-whitelist=false
server-port=$PORT
view-distance=2
simulation-distance=2
spawn-protection=0
generate-structures=false
level-type=minecraft\:flat
max-players=5
PROPS
python3 - <<'PY'
import hashlib, json, uuid
out = []
for n in ("Alice", "Bob", "Carol"):
    d = hashlib.md5(("OfflinePlayer:" + n).encode()).digest()
    out.append({"uuid": str(uuid.UUID(bytes=d, version=3)), "name": n})
json.dump(out, open("whitelist.json", "w"))
PY

# --- plugin and its config
cp "$PLUGIN_JAR" plugins/
cat > plugins/HorizonVoice/config.yml <<CFG
public-host: "play.example.test"
udp-port: auto
server-name: "CI Paper"
allow-second-device: false
CFG

# --- run (stdin kept open the way a hosting panel does)
: > "$ROOT/console.in" # commands for the server console are appended to this file
( tail -f "$ROOT/console.in" | "$JAVA" -Xmx1G -jar paper.jar --nogui > "$ROOT/paper.log" 2>&1 & )

echo "waiting for the server (first start downloads Minecraft, this can take a few minutes)"
for i in $(seq 1 90); do
  if grep -q "Done (" "$ROOT/paper.log" 2>/dev/null; then break; fi
  if grep -q "Voice server listening" "$ROOT/paper.log" 2>/dev/null && grep -q "Done (" "$ROOT/paper.log"; then break; fi
  sleep 4
done
if ! grep -q "Done (" "$ROOT/paper.log"; then echo "Paper did not finish starting"; tail -60 "$ROOT/paper.log"; exit 1; fi
if ! grep -q "Voice server listening on UDP port $PORT" "$ROOT/paper.log"; then
  echo "The plugin did not report that it is listening"; grep -i -B2 -A8 "horizonvoice" "$ROOT/paper.log" | head -60; exit 1
fi
sleep 8 # the plugin refreshes its whitelist snapshot every 5 seconds
grep -i "horizonvoice\|voice server" "$ROOT/paper.log" | head -20
echo "Paper is up with the plugin"

# --- the /voice command shows the setup message (console output is plain text)
echo "voice" >> "$ROOT/console.in"
for i in $(seq 1 10); do grep -qF "Port (UDP): $PORT" "$ROOT/paper.log" && break; sleep 1; done
for want in "Horizon Voice Chat" "https://github.com/exeHorizon423/horizon-Voice_Chat" "Server: CI Paper" "IP: play.example.test" "Port (UDP): $PORT"; do
  if ! grep -qF "$want" "$ROOT/paper.log"; then echo "The /voice message is missing: $want"; tail -40 "$ROOT/paper.log"; exit 1; fi
done
echo "/voice shows the setup message (udp-port auto = the Minecraft port $PORT)"
