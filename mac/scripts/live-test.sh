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
# The headset's log must have reached the Mac, next to the Mac's own.
grep -q "live test log line" ~/Library/Logs/QuestMac/headset.log && [ -s ~/Library/Logs/QuestMac/mac.log ] || { echo "error: the log files are incomplete"; ls -la ~/Library/Logs/QuestMac; tail -5 ~/Library/Logs/QuestMac/headset.log; result=1; }
# Nobody may be left with invisible monitors after a headset vanishes. The app is still running here.
for m in 1 3; do grep -q "Removed monitor $m" build-live.log || { echo "error: monitor $m stayed after the headset vanished"; result=1; }; done
echo "--- Mac app log"
awk '/^pointer/ { if (n++ % 60) next } { print }' build-live.log | head -120
exit $result
