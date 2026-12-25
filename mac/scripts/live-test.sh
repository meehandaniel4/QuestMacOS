#!/bin/bash
# End-to-end test: the headset's network code against the real Mac app, on this Mac.
set -u
cd "$(dirname "$0")/.."
swift build --product QuestMac || exit 1
QUESTMAC_TEST_AUTOPAIR=1 .build/debug/QuestMac 2> build-live.log &
app=$!
trap 'kill $app 2>/dev/null' EXIT
sleep 2
(cd ../quest && QUESTMAC_LIVE=1 ./gradlew --no-daemon --console=plain :core:test --tests '*LiveMacTest*')
result=$?
echo "--- Mac app log"
awk '/^pointer/ { if (n++ % 60) next } { print }' build-live.log | head -80
exit $result
