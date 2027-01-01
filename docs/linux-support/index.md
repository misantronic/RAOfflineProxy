# Linux Support

Linux support now exists in `RAOfflineProxy` and is currently in **alpha**.

## Overview

The Linux version is for handheld Linux devices where you want the same basic offline flow as on Android:

- Start the proxy
- Play a game online once so it is cached
- Keep earning casual achievements while offline
- Let queued awards sync later when you reconnect

## Supported Targets

- KNULLI
- Onion
- muOS
- ROCKNIX
- spruce (built into spruceOS 4.5.0+)
- Allium
- dArkOS

## Specifics

:::tabs key:linux-target

== KNULLI

It is currently intended for [KNULLI Scarab](https://github.com/knulli-cfw/knulli-linux/releases/tag/20260511) and [KNULLI Gladiator II](https://github.com/knulli-cfw/distribution/releases/tag/20250813).

== Onion

It is currently compatible with [Onion V4.4.0-beta-20260120](https://github.com/OnionUI/Onion/releases/tag/latest) and newer versions, including forks such as RedOnion 4.5.0.

[OnionOS v4.3.1-1](https://github.com/OnionUI/Onion/releases/tag/v4.3.1-1) ships an older bundled RetroArch build whose achievements client is not reliably compatible with a custom host. RAOfflineProxy detects this on launch and refuses to run, showing an unsupported-version error instead.

== muOS

It is currently compatible with [MustardOS 2601.1 Funky Jacaranda](https://muos.dev/release/archive/2601_1) up to [2612 Supernova](https://muos.dev/release/current/2612). 2612 needs a RAOfflineProxy version newer than 3.3.0-alpha1.

The muOS target ships as a `.muxapp` package installed through Archive Manager and runs the same SDL menu used on the other Linux targets.

> muOS 2606.0 Andromeda introduced Pickles, a new libretro frontend with native offline achievements support: it caches achievement data for games you have played online and sends unlocks when RetroAchievements is reachable again. Pickles talks to RetroAchievements directly, so RAOfflineProxy is not used with it. RAOfflineProxy still works with RetroArch on muOS.

== ROCKNIX

It is currently compatible with [ROCKNIX 20260701](https://github.com/ROCKNIX/distribution/releases/tag/20260701) or newer.

The ROCKNIX target ships as a self-extracting installer and runs the same SDL menu used on the other Linux targets. The app installs under `/storage/.local/share/raofflineproxy` and appears in the **Tools** menu.

Both RetroArch and standalone PPSSPP are supported on ROCKNIX. Starting the proxy patches both `retroarch.cfg` and, when present, `ppsspp.ini`.

== spruce

RAOfflineProxy is built into [spruceOS v4.5.0](https://github.com/spruceUI/spruceOS/releases/tag/v4.5.0) and later, so there is nothing to install.

spruce runs the proxy itself: it starts and stops it with its own network services, and you pick games to cache from spruce's game list. There is no RAOfflineProxy app or menu on spruce. Cached games are marked in the game list and managed in spruce's **RetroAchievements Settings**.

== Allium

It is currently compatible with [Allium v1.0.1](https://github.com/goweiwen/Allium/releases), tested on a Miyoo Mini Plus.

Allium is a Miyoo-only launcher, so this target covers exactly the devices Allium itself runs on: the Miyoo Mini, Mini Plus and Mini Flip.

== dArkOS

Community-contributed target for [dArkOS](https://github.com/christianhaitian/dArkOS) ("Debian based ArkOS"), tested on a Powkiddy RGB30 (dArkOS 07282026) and a Miniloong Pocket 1 (dArkOS 08062026). Reports from other dArkOS devices are welcome.

Current rough edges:

- dArkOS is systemd-native (no `custom.sh`-style startup hook), so autostart installs a systemd unit instead — this uses passwordless `sudo` for the device user (dArkOS's own Tools scripts rely on the same mechanism), and is silently skipped with an on-screen hint if that's not available
- `pygame` comes from `apt` rather than a bundled runtime; the installer installs it automatically via `sudo`, otherwise install it manually if the menu fails to launch

:::

## Important Notes

- Linux support is currently in alpha and should still be treated as a prerelease feature.
- Linux install, startup, and UI behavior can vary a lot by firmware and frontend.
- Always check the correct tab for your device instead of assuming KNULLI, Onion, muOS, ROCKNIX, spruce, Allium, and dArkOS behave the same way.
