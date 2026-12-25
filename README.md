# QuestMac

Use a Mac on floating monitors in Meta Quest 3 passthrough. Personal, sideloaded project.

**Status: Phase 1.** One monitor streams from the Mac into your room, with pairing and input. More monitors, resizing, layouts, settings and the glass design come in later phases.

| Folder | What it is |
|---|---|
| `mac/` | The Mac menu bar app, plus `qmprobe`, a hardware test |
| `quest/questmac` | The headset app |
| `quest/core` | The headset's networking, encryption and pointing code, testable without a headset |
| `quest/app` | QuestMac Probe, a headset hardware test |
| `protocol/` | How the two apps talk, with test vectors both must match |

## Install the Mac app

Needs macOS 14 or later. Build it with Xcode or its Command Line Tools (`xcode-select --install`):

```bash
mac/scripts/make-app.sh
```

Move `mac/build/QuestMac.app` to **Applications** and open it. Every successful `build` run on GitHub also has the app as `QuestMac-mac`. macOS blocks that download the first time: open **System Settings > Privacy & Security** and choose **Open Anyway**.

QuestMac sits in the menu bar and asks for:

| Permission | Why |
|---|---|
| Screen & System Audio Recording | To send the monitor's picture. Reopen QuestMac after allowing it. |
| Accessibility | To move the cursor, click and type |
| Local Network | To talk to the headset |

If the macOS firewall is on, also allow incoming connections.

**Updates can reset permissions.** The app isn't signed with an Apple developer identity, so macOS may treat a new build as a different app. If a permission looks on but doesn't work, remove QuestMac from that list with the minus button and add it again. To avoid this, create a code signing certificate in Keychain Access (**Certificate Assistant > Create a Certificate**, type **Code Signing**) and build with its name:

```bash
QUESTMAC_SIGN_ID="My Certificate" mac/scripts/make-app.sh
```

## Install the headset app

1. Turn on developer mode for the headset in the Meta Horizon phone app, connect it by USB, and accept the USB debugging prompt in the headset.
2. Use the APK from a `build` run, or build it (needs the Android SDK and JDK 17 or later) with `cd quest && ./gradlew :questmac:assembleDebug`. Then:

   ```bash
   adb install -r questmac-debug.apk
   ```

If installing says the signatures don't match, uninstall first with `adb uninstall dev.questmac`. You'll need to pair again.

## Use it

1. Open QuestMac on the Mac, then **QuestMac** from Unknown Sources in the headset. Both must be on the same Wi-Fi, ideally 5 or 6 GHz, with the Mac on Ethernet or close to the router.
2. Pick your Mac. Both screens show a 6-digit code. If they match, confirm on **both**.
3. A new monitor named Quest Monitor appears on the Mac and in front of you. Drag windows onto it, or make it the main display in **System Settings > Displays**.

| To | Hands | Controller |
|---|---|---|
| Click or drag | Pinch thumb and index | Trigger |
| Right-click | Pinch thumb and ring finger | Grip |
| Scroll | Pinch thumb and middle finger, move | Thumbstick |
| Open options | Click the dot under the monitor | Dot or menu button |

Options shows live delay numbers and lets you bring the monitor back in front of you or disconnect. The Mac's own keyboard and trackpad keep working, and so do a keyboard and mouse paired to the headset.

**Get your normal displays back:** choose **Disconnect and Restore Displays** or **Quit** in the menu bar. If the headset vanishes, QuestMac waits 30 seconds for it to return, then removes the monitor. If the app crashes, macOS removes it.

If the headset can't find the Mac, connect by address:

```bash
adb shell am start -S -n dev.questmac/.MainActivity --es host 192.168.1.20
```

## Tests

`cd mac && swift test` (needs full Xcode) and `cd quest && ./gradlew :core:test` need no hardware. `mac/scripts/live-test.sh` runs the headset's network code against the real Mac app on one Mac. It needs screen recording permission for the terminal.

### Mac hardware test

Needs macOS 14 or later and Xcode or its Command Line Tools (`xcode-select --install`).

```bash
cd mac
swift build -c release
.build/release/qmprobe all
```

The first run asks for screen recording permission. Allow your terminal app in **System Settings > Privacy & Security > Screen & System Audio Recording**, quit and reopen the terminal, and run it again. Screens will flicker as displays come and go.

Lid-closed test, on power:

```bash
./scripts/lid-test.sh
```

It runs once with normal macOS behavior and once with sleep turned off, which needs your password. It restores the sleep setting when it ends. If your Mac loses power or crashes during the second part, restore it yourself:

```bash
sudo pmset -a disablesleep 0
```

Reports are saved in `mac/reports/`.

If virtual displays ever get stuck, quit `qmprobe`. macOS removes them when their process ends.

### Quest hardware test

1. Set the headset up for sideloading, as above.
2. Install the probe:

   ```bash
   adb install -r app-debug.apk
   ```

3. Open **QuestMac Probe** from Unknown Sources. Look straight ahead when it starts.
4. Keep the headset on while it adds 1 to 6 monitors, about a minute. It then runs three monitors until you quit.
5. Copy the report:

   ```bash
   adb pull /sdcard/Android/data/dev.questmac.probe/files/quest-report.txt
   ```

If installing says the signatures don't match, uninstall first: `adb uninstall dev.questmac.probe`.

## Known limits

- One monitor, 1920x1080 points, rendered at 2x and sent as 2560x1440 at up to 60 fps.
- Wi-Fi only for now. No audio, clipboard or curve yet.
- The headset's delay number ends at its video decoder. Showing the picture adds roughly one or two display frames that it can't see.
- Hands appear behind monitors, because monitors are drawn over the passthrough view.
- Closing the lid can put the Mac to sleep and end the session.
- While control is in use, the Mac has one cursor: the trackpad and the headset both move it.
- Virtual displays use `CGVirtualDisplay`, a private Apple API that a macOS update could break. Only `mac/Sources/CVirtualDisplay` touches it.
- Apple's supported lid-closed mode needs power and a real external display. Running without one is what the lid test checks.
- QuestMac Probe plays built-in video. It measures decoding, not network or Mac-to-headset delay.
- Copy-protected video may appear black in captures.
