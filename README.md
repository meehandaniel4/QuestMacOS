# QuestMac

Use a Mac on floating monitors in Meta Quest 3 passthrough. Personal, sideloaded project.

**Status: Phase 2, not yet tried on a real headset.** Up to six monitors, each movable and resizable anywhere in the room, with the MacBook's own screen as an option. Streaming is over USB or Wi-Fi. The final glass design, saved layouts, and settings come in later phases.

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
3. Three monitors appear around you. On the Mac they are normal displays named Center, Left and Right: drag windows onto them. The built-in screen just mirrors Center.

| To | Hands | Controller |
|---|---|---|
| Click or drag | Pinch thumb and index | Trigger |
| Right-click | Pinch thumb and ring finger | Grip |
| Scroll | Pinch thumb and middle finger, move | Thumbstick |
| Move a monitor | Pinch the bar under it. Reach out or in to change the distance. | Same, thumbstick for distance |
| Tilt it freely while moving | Pinch with the other hand first | Hold the grip first |
| Resize | Drag any edge or corner of the frame | Same |
| Open its menu | Click the dot beside the bar | Same, or the menu button for the general menu |

**+ Add Monitor** and **Main Screen** sit above the center monitor. **Main Screen: On** brings the MacBook's own screen into the room. In a monitor's menu, **Resizing** chooses between making everything bigger and getting more space at the same text size; **More…** has live delay numbers and moves everything in front of you.

The Mac's own keyboard and trackpad keep working across all monitors, and so do a keyboard and mouse paired to the headset.

**Get your normal displays back:** choose **Restore Displays Now** or **Quit** in the Mac's menu bar. Or press **Control-Option-Command-R**, which also works when you can't reach the menu bar. If the headset disconnects, all its monitors go away by themselves: at once when you quit or take it off, after 5 seconds when the connection drops. If the app crashes, macOS removes them.

**Over USB:** plug the headset into the Mac and allow USB debugging. QuestMac uses the cable by itself the next time the headset connects, and goes back to Wi-Fi when you unplug it. Pair over Wi-Fi first. The general menu shows which one is in use. On Wi-Fi, use a 5 or 6 GHz network: 2.4 GHz is too slow for several monitors.

If the headset can't find the Mac, connect by address:

```bash
adb shell am start -S -n dev.questmac/.MainActivity --es host 192.168.1.20
```

## Something went wrong? Send the logs

Every problem has a code, like **M201** or **H101**. Both apps write a log, and the headset also sends its log to the Mac whenever it connects, so usually one file is enough.

**From the Mac:** menu bar > QuestMac > **Save Logs…**. It puts `QuestMac-logs-….txt` in Downloads and shows it in Finder.

**From the headset, over USB,** when it couldn't connect to the Mac:

```bash
adb pull /sdcard/Android/data/dev.questmac/files/logs
```

The logs hold times, sizes, delays, errors, device models and app versions. They never hold what is on your screen, what you type, or pairing codes and keys. The Mac's log may name your displays and network errors.

| Code | Meaning | What to do |
|---|---|---|
| M201 | The Mac may not share its screen | Allow Screen & System Audio Recording, then reopen QuestMac |
| M202 | The Mac may not be controlled | Allow Accessibility |
| M203 | The Mac app can't accept connections | Quit other copies of QuestMac and reopen it |
| M204 | Someone declined pairing on the Mac | Pair again and click Codes Match |
| M205 | A monitor couldn't be made | Try again, then restart the Mac |
| M206 | No more monitors fit | Remove one |
| M207 | The Mac used the closest size it accepts | Nothing, or pick another size |
| M208 | macOS stopped sharing a monitor | It restarts by itself. If not, remove it and add it again |
| M209 | Main Screen needs an open lid | Open the lid |
| M210 | The Mac may sleep with its lid closed | Keep it on power or keep the lid open |
| M211 | The video connection couldn't open | Reopen QuestMac on the Mac |
| M212 | The headset went quiet | Check its Wi-Fi. It reconnects by itself |
| M213 | macOS refused a display arrangement | Restore Displays Now, then reconnect |
| H101 | The headset can't reach the Mac | Put both on the same Wi-Fi, not a guest network |
| H102 | The Mac is there, QuestMac isn't running | Open QuestMac on the Mac |
| H103 | The Mac stopped answering | Wake it or check its network |
| H104 | The Mac closed the connection | Nothing, the headset reconnects |
| H105 | The pairing no longer matches | Try again and pair again |
| H106 | The apps have different versions | Update both |
| H107 | The headset can't show another video | Remove a monitor or make one smaller |
| H108 | Another network error | Send the logs |
| H109 | The headset's display system failed | Reopen the app, then send the logs |
| H110 | The headset app crashed last time | Send the logs |
| H111 | The place in the room couldn't be saved | Allow spatial data for QuestMac in the headset's settings |
| H112 | The saved arrangement was damaged or couldn't be saved | Nothing, it starts with the standard one |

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

- At most six monitors, Main Screen included. How many your Mac and headset really manage hasn't been measured yet. Monitors you aren't looking at run at a lower frame rate.
- A resize is instant in the headset; the Mac takes a few seconds to switch to the new resolution.
- Streaming over USB needs `adb` in `~/platform-tools`, the Android SDK folder or Homebrew, and USB debugging allowed. No audio, clipboard or curve yet.
- The headset's delay number ends at its video decoder. Showing the picture adds roughly one or two display frames that it can't see.
- Hands appear behind monitors, because monitors are drawn over the passthrough view.
- With the lid closed the Mac should stay awake while a headset is connected. This depends on a private macOS call and is untested with a real closed lid.
- While control is in use, the Mac has one cursor: the trackpad and the headset both move it.
- Virtual displays use `CGVirtualDisplay`, a private Apple API that a macOS update could break. Only `mac/Sources/CVirtualDisplay` touches it.
- Apple's supported lid-closed mode needs power and a real external display. Running without one is what the lid test checks.
- QuestMac Probe plays built-in video. It measures decoding, not network or Mac-to-headset delay.
- Copy-protected video may appear black in captures.
