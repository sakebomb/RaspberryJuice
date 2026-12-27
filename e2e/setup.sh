#!/usr/bin/env bash
# Fetch the jars the in-game e2e test needs into e2e/.server (gitignored):
#   - the latest Paper 26.3 build, checked against the SHA-256 the Paper API publishes;
#   - ViaVersion + ViaBackwards, pinned by SHA-512, so the 26.1 Mineflayer bots can join.
#     They exist only on this test server and are never shipped with the plugin.
#   - the plugin jar from target/ (run ./mvnw package first).
set -euo pipefail

cd "$(dirname "$0")"
SERVER=.server
UA="raspberryjuice-e2e/1.0"
VIA_VERSION_URL="https://cdn.modrinth.com/data/P1OZGk5p/versions/kKCCUxhD/ViaVersion-5.13.2.jar"
VIA_VERSION_SHA512="0d296ca31012ebe50d35c34a218be10291d1f670c7ae2b63a5adcb817fdb2607b0a6e3a880c6c7da3ce59e6ebfae5e8fc0649a0e5a8953046ecba3a4e1da0db2"
VIA_BACKWARDS_URL="https://cdn.modrinth.com/data/NpvuJQoq/versions/dEwi3U1a/ViaBackwards-5.13.2.jar"
VIA_BACKWARDS_SHA512="6ac2e023ece0e9b2d4a5400fe2ca48a899a5049b5a446e2bdcc0b4e3b9d5f7167b47e546f5ca755e54dbb3ae1265ecf85f75350c5da915bd7ff38fde3749c33b"

mkdir -p "$SERVER/plugins"

read -r paper_url paper_sha256 < <(curl -sf -H "User-Agent: $UA" \
	"https://fill.papermc.io/v3/projects/paper/versions/26.3/builds/latest" \
	| python3 -c "import sys,json; d=json.load(sys.stdin)['downloads']['server:default']; print(d['url'], d['checksums']['sha256'])")
curl -sf -H "User-Agent: $UA" -o "$SERVER/paper.jar" "$paper_url"
echo "$paper_sha256  $SERVER/paper.jar" | sha256sum -c -

fetch_pinned() {
	local url=$1 sha512=$2 dest=$3
	curl -sf -H "User-Agent: $UA" -o "$dest" "$url"
	echo "$sha512  $dest" | sha512sum -c -
}
fetch_pinned "$VIA_VERSION_URL" "$VIA_VERSION_SHA512" "$SERVER/plugins/ViaVersion.jar"
fetch_pinned "$VIA_BACKWARDS_URL" "$VIA_BACKWARDS_SHA512" "$SERVER/plugins/ViaBackwards.jar"

rm -f "$SERVER"/plugins/raspberryjuice-*.jar
shopt -s nullglob
jars=(../target/raspberryjuice-*.jar)
if [ ${#jars[@]} -ne 1 ]; then
	echo "Expected exactly one target/raspberryjuice-*.jar; run ./mvnw -B package -DskipTests first." >&2
	exit 1
fi
cp "${jars[0]}" "$SERVER/plugins/"
echo "e2e server ready in e2e/$SERVER"
