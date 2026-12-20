# Native AirDrop between Android and this Mac

Goal: an Android app that works with the Mac's own AirDrop, with no new Mac app.
Examined: macOS 26.5.1 (25F80), `/usr/libexec/sharingd`, arm64e,
universal file SHA-256 `8c6b1c8f4b4b1d8e764f3a272a1377f6ca2e69e6936edf83ef3b127c68a1eaf0`.

## What I found

| Question | Answer | Evidence |
|---|---|---|
| Does AirDrop accept a non-Apple device? | Yes, at discovery. Sending a file is not tested yet. | Live test: a fake phone with a self-signed certificate got `/Discover`; sharingd logged "completed discovery" and "Endpoint discovered" |
| Can the Mac send over normal Wi-Fi? | No | The peer must be seen on an interface named `awdl0` (0x10060f81c). The connection also requires `wifi_awdl`; the live test ended in "No network route" |
| Can the Mac receive over normal Wi-Fi? | No, according to the code. Not tested live. | The Bonjour server creates its listener on `awdl0` by name (0x1006137d0, used by 0x1006179b8) |
| Does `BrowseAllInterfaces` help? | No | It let the new engine see the phone on Wi-Fi, but the `awdl0` check still rejected it. Setting removed again |
| Does a listener on the Mac's own `awdl0` address work? | Yes, at discovery | Same live test as the first row. It needs the `SO_RECV_ANYIF` socket option |

AWDL is Apple's private Wi-Fi link. Android gives normal apps no access to it.
That is why an ordinary Android app alone cannot do this on macOS 26.5.

## Routes

1. **Quick Share, built into some phones.** Google added AirDrop support to certain
   models. Needs no app and no Mac change. The Mac must be set to "Everyone".
2. **Android app + small background relay on the Mac.** You use the normal AirDrop
   window. The relay has no window; it passes data between `awdl0` and the phone on
   the same Wi-Fi. Works with ordinary phones, no root.
3. **Rooted phone running AWDL itself.** No Mac change, but only for a few Wi-Fi chips
   that allow monitor mode and frame injection. High risk.

## Build plan for route 2

1. `core/`: AirDrop protocol in plain Kotlin (TLS, `/Discover`, `/Ask`, `/Upload`, CPIO),
   so the phone's real code can be tested against this Mac without a phone.
2. `app/`: Android app. Send from the share menu, receive with Accept/Decline,
   save to Downloads.
3. `relay/`: one background script with install and uninstall commands.
   It only forwards to a phone you have paired.
4. Tests: protocol tests, then Mac to core, core to Mac, then the real phone.


## Decision (2026-12-19)

Phone: Pixel 9 or 10. The user approved the relay (route 2).
Test route 1 first, because it needs no app and nothing on the Mac:

- Google's Pixel help: send to iPhone, iPad and Mac from Pixel 8a or later; receive on
  Pixel 9 or later except 9a. https://support.google.com/pixelphone/answer/9286773
- Not tested on this Mac yet. If it fails in either direction, build route 2.

## Result (2026-12-20)

The phone turned out to be a Galaxy S22 Ultra (SM-S908B, Android 16), which is not on Google's
Quick Share with AirDrop list. Route 2 was built and tested on it with the Mac's own AirDrop:
files in both directions (60 MB, umlaut and emoji names, matching SHA-256), links, declining,
and receiving while the phone was in forced deep sleep.

Found while building:
- Uploads are "DVZip": frames of [u32 length][zlib]; top bit set means not compressed. Inside is CPIO "odc".
- macOS starts its receiver (port 8770) only after an AirDrop Bluetooth signal
  (Apple 0x004C, type 0x05). The app sends it while sharing.
- Both listening and connecting sockets on awdl0 need SO_RECV_ANYIF (0x1104).
