#!/bin/bash
# Runs the lid-closed test twice: with normal macOS behavior, then with the sleep override.
# The override is always put back, including after Ctrl-C.
set -u
cd "$(dirname "$0")/.."
swift build -c release --product qmprobe || exit 1
probe=.build/release/qmprobe

if ! pmset -g batt | grep -q "AC Power"; then
  echo "Plug the Mac into power first, then run this again."
  exit 1
fi

echo "TEST 1 of 2: normal macOS behavior."
"$probe" lid 60

echo
echo "TEST 2 of 2: with sleep turned off (pmset disablesleep 1)."
echo "This needs your Mac password. Keep the Mac on a desk, not in a bag, while it runs."
was=$(pmset -g | awk '/SleepDisabled/ {print $2}')
restore() {
  sudo pmset -a disablesleep "${was:-0}" && echo "Sleep setting restored." ||
    echo "COULD NOT RESTORE SLEEP. Run: sudo pmset -a disablesleep 0"
}
sudo -v || exit 1
trap restore EXIT
trap 'exit 130' INT TERM HUP
sudo pmset -a disablesleep 1 || exit 1
"$probe" lid 60
