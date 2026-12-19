> [!NOTE]
> **LibrePods Universal** is an **unofficial GPL-3.0 fork** of [`librepods-org/librepods`](https://github.com/librepods-org/librepods) (by Kavish Devar and LibrePods contributors). It is not affiliated with, endorsed by, or maintained by the upstream LibrePods project. For the official upstream app, please visit [`librepods-org/librepods`](https://github.com/librepods-org/librepods).
>
> Copyright (C) 2025 LibrePods contributors; fork modifications (C) 2026 ghuyphan. Distributed under the GNU General Public License v3.0 (see [LICENSE](./LICENSE)).

> [!WARNING]
> librepods.org is not an official website of the LibrePods project. It inaccurately claims to be the official website of the project by claiming copyrights and using the LibrePods logo in the footer. And at the same time, they say that the project is not affiliated with the LibrePods project or its developers.
> 
> Please report any other such websites to [me@kavish.xyz](mailto:me@kavish.xyz)
 
<picture>
  <source media="(prefers-color-scheme: dark)" srcset="./imgs/banner-dark.png" />
  <source media="(prefers-color-scheme: light)" srcset="./imgs/banner.png" />
  <img alt="LibrePods" src="./imgs/banner.png" />
</picture>

<div align="center" style="margin: 20px 0px;">
<a href="https://github.com/ghuyphan/LibrePods-Universal/releases/latest"><img src="https://img.shields.io/github/v/release/ghuyphan/LibrePods-Universal?label=Fork%20Release" alt="Fork Release" /></a>
<a href="https://github.com/ghuyphan/LibrePods-Universal/issues"><img src="https://img.shields.io/github/issues/ghuyphan/LibrePods-Universal" alt="Issues" /></a>
<a href="https://github.com/librepods-org/librepods"><img src="https://img.shields.io/badge/Upstream-librepods--org%2Flibrepods-blue" alt="Upstream" /></a>
</div>

# What is LibrePods?

LibrePods allows you to use AirPods features that are exclusive to Apple devices. It implements the proprietary protocol used to exchange data between AirPods and Apple devices, enabling features like changing noise control modes, fast ear detection, accurate battery status, head gestures, conversational awareness, and more on non-Apple platforms.

## About This Fork (LibrePods Universal / LibrePods+)

This is an unofficial **GPL-3.0** fork of [`librepods-org/librepods`](https://github.com/librepods-org/librepods) that adds **rootless Airoha RACE / YFY (TigerBuilder / FlyCC) RFCOMM support** while keeping the genuine Apple AirPods L2CAP (`PSM 0x1001`) path untouched.

### Supported Devices (Android)
- **Genuine Apple AirPods** — full upstream L2CAP/AACP support (unchanged).
- **Airoha / TigerBuilder (FlyCC) replicas** advertising SPP UUID `00000000-0000-0000-0099-aabbccddeeff` — auto-fallback when L2CAP `0x1001` is rejected, with MAC caching (`airoha_macs`) for faster reconnects:
  - `AB1561M` / `AB1562x` / `AB1562AE` / `AB1562E` / `AB1563E` / `AB1571AM` (e.g., `S505`, `S605`, `S62`, `S705`, `S865`, `H20`, `H25`)
  - *Tested live on hardware: `AB1563E` (`S62_cc pro`, fw `31.6.62.17`, model `A3059`).*
- **HR / BullSuper (`HrSppManager.kt`, AT-over-SPP `0x1101`)** — gated behind Apple's AACP UUID (`74ec2172-...`) + rejected L2CAP `0x1001` + `AT+CB` handshake verification (`CB=` / `VER=`), with MAC caching (`hr_macs`). Supports battery (`AT+CC`), ANC (`AT+CE`), cycle mask (`AT+CI`), ear detection (`AT+CD`), and Conversation Awareness (`AT+VAD`).
  - *Implemented from the BullSuper / `airreps-studio` spec — not yet tested on physical HR hardware.*
- **Other chips checked:**
  - **Huilian / StarFun (`0xC0` over SPP `0x1101`, e.g. `247`/`277`/`377`/`377H3`)** — requires 16-bit LFSR handshake (`poly 0xD103`) + CRC-8/MAXIM & CRC-16/CCITT; not implemented yet.
  - **Bluetrum (`BT892x`/`BT893x` over SPP `0x1101`)** — mostly RAM-only EQ/ANC without battery, gesture, or popup telemetry; not implemented yet.
  - *Because HR, Huilian, and Bluetrum share generic SPP UUID `0x1101` with non-earbud devices, auto-fallback only probes them when the device also advertises Apple's AACP UUID (`74ec2172-...`) and rejects L2CAP `0x1001`.*

### What’s Added in This Fork
- **Auto-mapped YFY RACE backend (`AirohaRaceManager.kt`):**
  - Zero-boxing primitive `ByteArray` frame parser, coalesced writes, deduplicated callbacks, `BuildConfig.DEBUG`-gated hex logging, and lifecycle-safe cleanup.
  - Supports both new (`0x0F`) and legacy (`0x0B`) YFY write protocols; guards every write against missing/`0xFF` bytes.
  - **Battery & charging:** L / R / Case via `0x2100/0x09` and `0x2100/0x0D` (`0x00`, `0x01`, `0x05`, `0x06`) with `TWS_GET_BATTERY` (`0x0CD6`) fallback.
  - **Listening Modes:** Off / Noise Cancellation / Transparency / Adaptive (`0x0D` ↔ setting `9`), synced bidirectionally and refreshed on `ON_RESUME`.
  - **Ear Detection:** toggle (setting `1`) + live wear state (`0D 03`).
  - **Settings mappings (auto-applied when supported by firmware):** Press Speed / Hold Duration (setting `19`), Call Control / End Call (setting `26`), Case Chime (setting `23`), Digital Crown direction (setting `24`, `H20`/`H25`), Adaptive ANC (setting `28`), Conversation Awareness (setting `33`), and EMP multipoint (setting `36`).
  - **Device & firmware info:** Name (`0xF203` → `0xF202` → `0x3901`), Model (`0xFB02`), Serials (`0xFB01`/`0xFB17`/`0xFB18`), FW (`0xFC06` → `0x1C07`), AE info (`0x1C09`), SDK build (`0x1E08`), and auto-detected chip label (`AB15xx/RACE`).
- **UI / Notification Polish (preserving stock LibrePods UI):**
  - Quiet ongoing notification (`IMPORTANCE_LOW`) with **`Off` / `ANC` / `Trans`** quick actions and a padded 3D AirPods icon.
  - Separate L / R battery percentages whenever they differ (`leftLevel != rightLevel`).
  - Dimmed saved AirPods artwork + `"Connecting…"` spinner on reconnect/cold start.
- **Fixes & Optimization:**
  - Preserved `AACPManager.controlCommandListeners` across disconnects and fixed duplicate `controlCommandStatusList` entries.
  - Guarded `AirPodsViewModel.onCleared()` against uninitialized `lateinit` access.
  - `fossRelease` builds shrink to ~13 MB (`arm64-v8a`, R8 minified, resource-shrunk, ART baseline profile).

> **Note:** Features requiring Apple ATT + root VendorID (`0x004C`) spoofing (Hearing Aid, Loud Sound Reduction, Transparency tuning) remain Apple-only. Non-YFY extras like Game Mode, Wind Noise, and EQ presets are not yet exposed in the UI.

# Feature availability

| Feature                                                     | Linux | Android |
| ----------------------------------------------------------- | ----- | ------- |
| Changing Listening Mode                                     | ✅     | ✅       |
| Ear detection                                               | ✅     | ✅       |
| Battery status                                              | ✅     | ✅       |
| Renaming AirPods <details><summary>Note for Android</summary>On Android, you need to re-pair your AirPods after renaming them because Android might not use the latest name.</details>                                            | ✅     | ✅       |
| Loud Sound Reduction                                        | 🔴     | ⚪       |
| Head Gestures                                               | ⛔     | ✅       |
| Conversational Awareness                                    | ✅     | ✅       |
| Automatically connect to AirPods                            | ✅     | ✅       |
| Hearing Aid                                                 | 🔴     | ⚪       |
| Transparency Mode customization                             | 🔴     | ⚪       |
| Multi-device connectivity (Bluetooth Multipoint; 2 devices only) | ⚪     | ⚪       |
| <details><summary>Other accessibility configs (click to expand)</summary><ul><li>Press speed</li><li>Press and Hold duration</li><li>Noise Cancellation with single AirPod</li><li>Volume control on swipe</li><li>Volume swipe speed</li></ul></details>       | 🔴     | ✅       |
| <details><summary>Other general configs</summary><ul><li>Press and Hold to cycle between listening modes/invoke digital assistant (invoking digital assistant needs a recent firmware)</li><li>Configure call controls</li><li>Personalized volume</li><li>Loud Sound Reduction (needs <a href="#vendorid-spoofing">VendorID spoofing</a>)</li><li>Microphone side</li><li>Pause media when falling asleep (needs a recent firmware)</li><li>Enable <code>Off listening mode</code> to switch to <code>Off</code></li></ul></details>                   | 🔴     | ✅       |
| [Head-tracked Spatial Audio](#spatial-audio)                | ❓     | ❓       |
| [Heart Rate Monitoring](#heart-rate-monitoring)             | 🔴     | 🟡       |
| [Find My](#find-my)                                         | ❓     | ❓       |
| [High quality two-way audio](#high-quality-two-way-audio)   | 🟡     | 🟡       |

| Symbol | Meaning                                                             |
| ------ | ------------------------------------------------------------------- |
| ✅     | Implemented and works well                                          |
| ⚪     | Needs [VendorID spoofing](#vendorid-spoofing); use at your own risk |
| 🟡     | Experimental/Work in progress                                       |
| 🔴     | Not implemented yet; planned                                        |
| ⛔     | Will not be implemented                                             |
| ❓     | Unknown                                                             |

## Find My

The following features related to Find My are planned, but require further RE and might need root on Android:

- Add your AirPods to the Find My network
- Play sound through charging case to find it
- Notify when leaving behind
- Toggle case charging sounds

## Spatial Audio

The app does not currently provide head tracking information to Android for the OS to perform HRTF. This has not been explored completely, and it might need root. 

Spatializing stereo sound is beyond this project's scope and will never be available. Many OEMs have an implementation of their own for this.

## Heart Rate Monitoring

### Android

Available in the `android/rewrite` branch. [builds](https://github.com/librepods-org/librepods/actions/workflows/ci-android.yml?query=branch%3Aandroid%2Frewrite)

### Linux

Not available yet (doesn't seem like something that would be useful on a computer anyway. If you have any suggestions, create a discussion.)

## High quality two-way audio
On iOS/iPadOS, you can continue using A2DP while AirPods send the hi-res (AAC-ELD mono 64kHz?) audio stream from its microphone over AACP.

### Android
Record audio within the app using the AirPods' microphone without switching to Headset/Handsfree profile degrading the playback quality. But, making this available to other apps/telephony might need root, if possible at all.

Recorder is work in progress; available in the `android/rewrite` branch. [builds](https://github.com/librepods-org/librepods/actions/workflows/ci-android.yml?query=branch%3Aandroid%2Frewrite)

### Linux

Check out [PR #655](https://github.com/librepods-org/librepods/pull/655).

# Installation

- [**Android**](/android/README.md)
- [**Linux**](/linux/README.md)

# VendorID Spoofing

Turns out, if you change the VendorID in DID Profile to that of Apple, you get access to several special features!

You can do this on Linux by editing the DeviceID in `/etc/bluetooth/main.conf`. Add this line to the config file `DeviceID = bluetooth:004C:0000:0000`. For android you can enable the `act as Apple device` setting in the app's settings (shown only when Xposed is available and LibrePods module is enabled).

## Multi-device Connectivity

Upto two devices can be simultaneously connected to AirPods, for audio and control both. Seamless connection switching. The same notification shows up on Apple device when Android takes over the AirPods as if it were an Apple device ("Move to iPhone"). Android also shows a popup when the other device takes over.

## Accessibility Settings and Hearing Aid

Accessibility settings like customizing transparency mode (amplification, balance, tone, conversation boost, and ambient noise reduction), and loud sound reduction can be configured.

All hearing aid customizations can be done from Android (linux soon), including setting the audiogram result. The app doesn't provide a way to take a hearing test because it requires much more precision. It is much better to use an already available audiogram result. 

# Protocol and Reverse Engineering

Please refer to the Wireshark dissector plugin by Nojus ([@pabloaul](https://github.com/pabloaul)) for more information on the protocols used: [pabloaul/apple-wireshark](https://github.com/pabloaul/apple-wireshark)

The dissector had not been used in LibrePods for most of the implementation; I had reverse engineered the protocol myself before this dissector was made. But many (future) features including two-way high quality audio and spatial audio would not have been possible without their RE efforts!

# Use of AI

## Android app

These parts of the app were completely AI-generated: 
- Head Gestures - all of it, including logic and the UI
- The offset setup with r2+the xposed module (both versions)
- Troubleshooter and LogCollector

Rest everything- the background service, the Bluetooth manager classes (AACP and ATT), the entire UI, even the smallest components were written manually.

Some parts of the UI components were borrowed from [Kyant0's demo app](https://github.com/Kyant0/AndroidLiquidGlass/tree/master/catalog), which is licensed under [Apache License 2.0](https://www.apache.org/licenses/LICENSE-2.0).

## Linux (rewrite)

The `aacp.rs` and the `att.rs` files were translated from Kotlin to Rust with AI. Some parts of the `media_controller.rs` file, mainly the pulse integration, was also AI-generated.

# Supporters

A huge thank you to everyone supporting the project!

<table>
  <tr>
    <td align="center">
      <a href="https://github.com/davdroman">
        <img src="https://github.com/davdroman.png?size=48" width="48" height="48"alt="davdroman"/><br />
        @davdroman
      </a>
    </td>
    <td align="center">
      <a href="https://github.com/tedsalmon">
        <img src="https://github.com/tedsalmon.png?size=48" width="48" height="48"alt="tedsalmon"/><br />
        @tedsalmon
      </a>
    </td>
    <td align="center">
      <a href="https://github.com/wiless">
        <img src="https://github.com/wiless.png?size=48" width="48" height="48"alt="wiless"/><br />
        @wiless
      </a>
    </td>
  </tr>
  <tr>
    <td align="center">
      <a href="https://github.com/SmartMsg">
        <img src="https://github.com/SmartMsg.png?size=48" width="48" height="48"alt="SmartMsg"/><br />
        @SmartMsg
      </a>
    </td>
    <td align="center">
      <a href="https://github.com/lunaroyster">
        <img src="https://github.com/lunaroyster.png?size=48" width="48" height="48"alt="lunaroyster"/><br />
        @lunaroyster
      </a>
    </td>
    <td align="center">
      <a href="https://github.com/ressiwage">
        <img src="https://github.com/ressiwage.png?size=48" width="48" height="48"alt="ressiwage"/><br />
        @ressiwage
      </a>
    </td>
  </tr>
  <tr>
    <td align="center">
      <a href="https://github.com/kkjdroid">
        <img src="https://github.com/kkjdroid.png?size=48" width="48" height="48"alt="kkjdroid"/><br />
        @kkjdroid
      </a>
    </td>
    <td align="center">
      <a href="https://github.com/CitrusJoules">
        <img src="https://github.com/CitrusJoules.png?size=48" width="48" height="48"alt="CitrusJoules"/><br />
        @CitrusJoules
      </a>
    </td>
    <td align="center">
      <a href="https://github.com/DanielReyesDev">
        <img src="https://github.com/DanielReyesDev.png?size=48" width="48" height="48"alt="DanielReyesDev"/><br />
        @DanielReyesDev
      </a>
    </td>
  </tr>
  <tr>
    <td align="center">
      <a href="https://github.com/sumitduster">
        <img src="https://github.com/sumitduster.png?size=48" width="48" height="48"alt="sumitduster"/><br />
        @sumitduster
      </a>
    </td>
    <td align="center">
      <a href="https://github.com/GrifTheDev">
        <img src="https://github.com/GrifTheDev.png?size=48" width="48" height="48"alt="GrifTheDev"/><br />
        @GrifTheDev
      </a>
    </td>
  </tr>
</table>

# Special Thanks
- @tyalie for making the first documentation on the protocol! ([tyalie/AAP-Protocol-Definition](https://github.com/tyalie/AAP-Protocol-Defintion))
- @rithvikvibhu and folks over at lagrangepoint for helping with the hearing aid feature ([gist](https://gist.github.com/rithvikvibhu/45e24bbe5ade30125f152383daf07016))
- @devnoname120 for helping with the first root patch
- @timgromeyer for making the first version of the linux app
- @hackclub for hosting [High Seas](https://highseas.hackclub.com) and [Low Skies](https://low-skies.hackclub.com)!
- Of course, everyone who has contributed to the project in any way, including by testing, sharing feedback, or just showing interest!

# Alternates for other platforms:
- CAPod - A companion app for AirPods on Android. ([play store](https://play.google.com/store/apps/details?id=eu.darken.capod) | [source code](https://github.com/d4rken-org/capod)). Use this if you're using Android version 16 QPR3 or below and are not rooted.
- MagicPods for Steam Deck ([website](https://magicpods.app/steamdeck/))
- MagicPods - if you're looking for "LibrePods for Windows"  ([ms store](https://apps.microsoft.com/store/detail/9P6SKKFKSHKM) [installer](https://magicpods.app/installer/MagicPods.appinstaller) | [website](https://magicpods.app/))

# Star History

<a href="https://www.star-history.com/?repos=librepods-org%2Flibrepods&type=date&legend=top-left">
 <picture>
   <source media="(prefers-color-scheme: dark)" srcset="https://api.star-history.com/chart?repos=librepods-org/librepods&type=date&theme=dark&legend=top-left&sealed_token=CS9QF2Wcx-_EN6M7lBhwvTa2WBd5eB8FbQa5FWt3SV14v1OcQdy2aCGsXxHoytVaoylP_pTxj1h2U-odoXDV_EwTqMxM-MQwG_WpvV_1g_yH-Jh3ux2BuWCmS98LxLqfox2ibLOlFDHu_-geTLFsTmqTc1SjX6-NYxVHXF5DaqnxFOAyjLPL5_WtXVew" />
   <source media="(prefers-color-scheme: light)" srcset="https://api.star-history.com/chart?repos=librepods-org/librepods&type=date&legend=top-left&sealed_token=CS9QF2Wcx-_EN6M7lBhwvTa2WBd5eB8FbQa5FWt3SV14v1OcQdy2aCGsXxHoytVaoylP_pTxj1h2U-odoXDV_EwTqMxM-MQwG_WpvV_1g_yH-Jh3ux2BuWCmS98LxLqfox2ibLOlFDHu_-geTLFsTmqTc1SjX6-NYxVHXF5DaqnxFOAyjLPL5_WtXVew" />
   <img alt="Star History Chart" src="https://api.star-history.com/chart?repos=librepods-org/librepods&type=date&legend=top-left&sealed_token=CS9QF2Wcx-_EN6M7lBhwvTa2WBd5eB8FbQa5FWt3SV14v1OcQdy2aCGsXxHoytVaoylP_pTxj1h2U-odoXDV_EwTqMxM-MQwG_WpvV_1g_yH-Jh3ux2BuWCmS98LxLqfox2ibLOlFDHu_-geTLFsTmqTc1SjX6-NYxVHXF5DaqnxFOAyjLPL5_WtXVew" />
 </picture>
</a>

# License

LibrePods - AirPods liberated from Apple’s ecosystem
Copyright (C) 2025 LibrePods contributors

This program is free software: you can redistribute it and/or modify
it under the terms of the GNU General Public License as published by
the Free Software Foundation, either version 3 of the License, or
any later version.

This program is distributed in the hope that it will be useful,
but WITHOUT ANY WARRANTY; without even the implied warranty of
MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
GNU General Public License for more details.

You should have received a copy of the GNU General Public License
along with this program.  If not, see <https://www.gnu.org/licenses/>.

# Trademark Notice

The GPL does not grant any rights to use the LibrePods name, logo, or branding. The LibrePods name and logo may not be used for software, websites, domains, products, services, or other projects in a manner that suggests affiliation with, endorsement by, or association with the official LibrePods project without prior permission.

If you see any misuse of the LibrePods name or logo, please report it to [me@kavish.xyz](mailto:me@kavish.xyz).

The SF Pro font used in the Android app is the property of Apple Inc.. This will be removed in future versions of the app and replaced with an open alternative soon.

AirPods, AirPods Pro, AirPods Max, and the AirPods logo are trademarks of Apple Inc. The LibrePods project is not affiliated with or endorsed by Apple Inc. in any way.
