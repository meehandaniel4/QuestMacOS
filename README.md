# QuestMac

Use a Mac on floating monitors in Meta Quest 3 passthrough. Personal, sideloaded project.

**Status: Phase 0.** This repo holds hardware test tools, not the finished app. They answer whether the risky parts work on a given Mac and headset.

| Folder | What it is |
|---|---|
| `mac/` | `qmprobe`, a Swift command-line test, and the virtual display code the app will use |
| `quest/` | QuestMac Probe, an OpenXR app that shows and times test video on up to 6 monitors |
| `tools/` | Generator for the test video |

## Mac test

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

## Quest test

1. Turn on developer mode for the headset in the Meta Horizon phone app, connect it by USB, and accept the USB debugging prompt in the headset.
2. Install the app, using the APK from the latest successful `build` run or your own build (`cd quest && ./gradlew assembleDebug`):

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

- Virtual displays use `CGVirtualDisplay`, a private Apple API that a macOS update could break. Only `mac/Sources/CVirtualDisplay` touches it.
- Apple's supported lid-closed mode needs power and a real external display. Running without one is what the lid test checks.
- The Quest probe plays built-in video. It measures decoding, not network or Mac-to-headset delay.
- Copy-protected video may appear black in captures.
