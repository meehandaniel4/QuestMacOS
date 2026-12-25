#!/bin/bash
# End-to-end test: the headset's network code against the real Mac app, on this Mac.
set -u
cd "$(dirname "$0")/.."
swift build --product QuestMac || exit 1
# Compile first, retrying: Maven Central sometimes refuses shared runners.
for i in 1 2 3 4; do (cd ../quest && ./gradlew --no-daemon -q :core:testClasses) && break; [ $i = 4 ] && exit 1; sleep 45; done
QUESTMAC_TEST_AUTOPAIR=1 .build/debug/QuestMac 2> build-live.log &
app=$!
trap 'kill $app 2>/dev/null' EXIT
sleep 2
(cd ../quest && QUESTMAC_LIVE=1 ./gradlew --no-daemon --console=plain :core:test --tests '*LiveMacTest*')
result=$?
echo "--- Mac app log"
awk '/^pointer/ { if (n++ % 60) next } { print }' build-live.log | head -80
exit $result
