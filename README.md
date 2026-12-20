# MacDrop

Send files between an Android phone and a Mac with the Mac's own AirDrop. Free and open source.

Unofficial: not made by or connected to Apple. Tested only on macOS 26.5.1 with a Galaxy S22 Ultra (Android 16).

macOS allows AirDrop only over Apple's private Wi-Fi link, which Android apps cannot use.
So the Mac needs one small background script, the relay. It has no window, and you keep using the normal AirDrop.

## Set up the Mac (once)

1. Install Apple's Command Line Tools, which include Python. Skip this if you have them.

   ```
   xcode-select --install
   ```

2. Download this project (Code > Download ZIP) and unzip it.
3. Open Terminal, type `cd ` (with a space), drag the unzipped folder into the window and press Enter. Then run:

   ```
   python3 relay/relay.py install
   ```

   It shows a pairing code and starts the relay, now and at every login.
   If macOS asks for access to the local network, allow it.

## Set up the phone

Needs Android 10 or newer.

1. Download `MacDrop.apk` from this project's Releases page and install it. Allow unknown sources if Android asks.
2. Open MacDrop and enter the pairing code.
3. Allow notifications. When you first send a file, also allow "Nearby devices".

## Use

Phone and Mac must be on the same Wi-Fi.

- **Mac to phone:** Share > AirDrop > your phone. Tap Accept on the phone. Files go to Downloads/AirDrop.
- **Phone to Mac:** Share > "Mac (AirDrop)" in any app, then accept on the Mac.
  Bluetooth must be on for both, and Finder > AirDrop must be set to **Everyone**.

## Relay commands

| Command | What it does |
|---|---|
| `python3 relay/relay.py code` | shows the pairing code |
| `python3 relay/relay.py status` | shows if it is running, and its last messages |
| `python3 relay/relay.py uninstall` | stops it and removes everything |

## Limits

- macOS sends folders with ä, ö or ü in the folder name empty. The app warns you. Rename the folder.
- Files of 8 GB or more cannot be sent from the phone.
- One phone at a time.
- It uses private Apple behaviour, so a macOS update can break it.

## Build it yourself

Needs JDK 21, Gradle 8.14 and the Android SDK (platform 36), with `ANDROID_HOME` set.

```
gradle :core:test
gradle :app:assembleRelease
```

The APK is written to `app/build/outputs/apk/release/`. `gw` is the author's shortcut and needs a local `.toolchain` folder.
How it works: see [PLAN.md](PLAN.md).

## Support

MacDrop is free. If it helps you, you can [buy me a coffee](https://buymeacoffee.com/cyberxcyborg).

## License

[MIT](LICENSE)
