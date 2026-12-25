#!/bin/bash
# Builds mac/build/QuestMac.app and a zip of it.
# Set QUESTMAC_SIGN_ID to a code signing identity to keep macOS permissions across updates.
set -euo pipefail
cd "$(dirname "$0")/.."
swift build -c release --product QuestMac
app=build/QuestMac.app
rm -rf "$app" build/QuestMac.zip
mkdir -p "$app/Contents/MacOS"
cp .build/release/QuestMac "$app/Contents/MacOS/QuestMac"
cat > "$app/Contents/Info.plist" <<'P'
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
  <key>CFBundleExecutable</key><string>QuestMac</string>
  <key>CFBundleIdentifier</key><string>dev.questmac.mac</string>
  <key>CFBundleName</key><string>QuestMac</string>
  <key>CFBundlePackageType</key><string>APPL</string>
  <key>CFBundleShortVersionString</key><string>0.4</string>
  <key>CFBundleVersion</key><string>4</string>
  <key>LSMinimumSystemVersion</key><string>14.0</string>
  <key>LSUIElement</key><true/>
  <key>NSHighResolutionCapable</key><true/>
  <key>NSLocalNetworkUsageDescription</key><string>QuestMac streams your monitors to your headset over your own network.</string>
  <key>NSBonjourServices</key><array><string>_questmac._tcp</string></array>
</dict></plist>
P
plutil -lint "$app/Contents/Info.plist"
codesign --force --options runtime --sign "${QUESTMAC_SIGN_ID:--}" "$app"
codesign --verify --strict "$app"
ditto -c -k --keepParent "$app" build/QuestMac.zip
echo "Built $PWD/$app"
