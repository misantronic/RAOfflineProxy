# Wireless Debugging Setup

## Overview

On some devices, Android does not let RAOfflineProxy open the emulator settings folders under `Android/data`. The system folder picker greys out **Use this folder** or shows `To protect your privacy, choose another folder`.

**Use Wireless debugging** solves this without a computer and without extra apps. RAOfflineProxy connects to Android's built-in Wireless debugging on the same device and uses it to edit the emulator settings files.

If the normal [emulator patching](/cfg-patching) works on your device, you do not need this page.

## Requirements

- Android 11 or newer
- **Developer options** turned on (Settings > About phone > tap **Build number** 7 times; the exact place depends on your device)
- A Wi-Fi connection once after each restart of the device. Android only allows Wireless debugging on Wi-Fi. The network does not need internet.
- Notifications allowed for RAOfflineProxy. You type the pairing code into its notification.
- Your RetroAchievements login in the app. In this mode RAOfflineProxy cannot read the login from the emulator, so it asks for your username and password once. Only the resulting token is stored.

## Turn it on

1. Open **Settings** in RAOfflineProxy and turn on **Use Wireless debugging**.
2. Log in with your RetroAchievements username and password when the app asks.
3. Fully close RetroArch, Dolphin and PPSSPP.
4. Press **Start proxy**.

The first time, the app shows short instructions and a notification:

1. Open **Developer options** > **Wireless debugging** and turn it on.
2. Tap **Pair device with pairing code**.
3. Pull down the RAOfflineProxy notification, tap **Enter pairing code** and type the 6-digit code.

RAOfflineProxy then patches the emulators and starts the proxy by itself. Pairing is needed only once.

After that, you do not need to open Developer options again. When the app needs Wireless debugging, it turns it on for a moment by itself and turns it off again when it is done. Wi-Fi must be on for this.

## How it works

The first time RAOfflineProxy connects through Wireless debugging after a restart, it starts a small helper in the background. The helper keeps the access until the device restarts, also without Wi-Fi. So after that first connection, the proxy works just like on devices that do not need Wireless debugging:

- **Start proxy** patches the emulators.
- **Stop proxy** gives them their normal settings back, including hardcore mode.
- **After a restart**, the first **Start proxy** needs Wi-Fi. The app turns Wireless debugging on for a moment, starts the helper and turns Wireless debugging off again. If you are not on Wi-Fi, the patch from before stays in place when you stop the proxy, until the next time you are on Wi-Fi.
- On a Wi-Fi network that you have not used with Wireless debugging before, Android asks **Allow wireless debugging on this network?** Tap **Allow**. Check **Always allow on this network** so it does not ask again.
- If you change the proxy port, the next **Start proxy** patches the emulators again.
- **Turning the switch off** removes the patch from all emulators and stops the helper. Stop the proxy first.

::: warning
While the patch is in place, the emulators send RetroAchievements traffic to RAOfflineProxy. If the proxy is not running, achievements will not work. This can only happen when you stop the proxy after a restart without Wi-Fi. Start the proxy before you play, or start and stop it once on Wi-Fi to go back to normal.
:::

## Emulators

Wireless debugging is used for emulators that store their settings in a file:

| Emulator | File | What changes |
| --- | --- | --- |
| RetroArch | `retroarch.cfg` | Custom achievement server set to the proxy, hardcore mode off |
| Dolphin | `Config/RetroAchievements.ini` | `HostUrl` set to the proxy, hardcore mode off, saved login added. Game settings files that turn hardcore on are changed too, and restored later. |
| PPSSPP | `PSP/SYSTEM/ppsspp.ini` | `AchievementsHost` set to the proxy, hardcore mode off |

Before the first change, the app saves a copy of each file next to it, for example `retroarch.raofflineproxy.cfg`. When you turn the switch off, the original hardcore setting comes back.

Emulators that accept the proxy address directly (a host-override broadcast, see [Emulator Patching](/cfg-patching)) do not need Wireless debugging. This also applies to Dolphin builds that support it and to PPSSPP 2.0 and newer. For those, RAOfflineProxy sets the address each time you start the proxy, as usual.

### PPSSPP storage folder

This section only applies to PPSSPP versions older than 2.0. PPSSPP 2.0 and newer get the proxy address directly, so they need no settings file and no folder.

If you changed the PPSSPP storage folder, for example to a folder on your SD card, RAOfflineProxy searches internal storage and SD cards for `PSP/SYSTEM/ppsspp.ini`. This takes a few seconds and happens only once. The app remembers the folder.

If the app finds no file or more than one, it asks you to choose the PPSSPP folder. Choose the folder that contains the `PSP` folder.

If you have never started PPSSPP, there is no settings file yet. Start PPSSPP once, close it, then start the proxy again with Wireless debugging on.

## Safety

RAOfflineProxy only runs a small, fixed set of file commands over Wireless debugging: check if the emulator is running, read the settings file, save a backup, write the new file and check it. It cannot run other commands, and it only writes to the settings files listed above.

The background helper follows the same rules. It only accepts these file commands, checks every path again, and only answers RAOfflineProxy (each request needs a random key that only the app knows). It stops when you turn the switch off, when you uninstall the app, and when the device restarts.

To turn Wireless debugging on and off by itself, the app gives itself the Android permission **Modify secure system settings** (`WRITE_SECURE_SETTINGS`) on its first connection. It only uses it to switch Wireless debugging. When you turn the switch off, the app gives the permission back.

## Troubleshooting

**"Wireless debugging seems to be off"**
The app is waiting for Wireless debugging. Make sure you are on Wi-Fi. If it does not turn on by itself, turn it on in Developer options.

**"Wireless debugging is on, but the app cannot find it"**
Android does not always tell the app where Wireless debugging is, mostly on Android 12. Turn Wireless debugging off and on again in Developer options. After the first connection, the app does this by itself.

**"Pairing failed"**
Keep the pairing dialog in Developer options open while you type the code. If it closed, tap **Pair device with pairing code** again and type the new code.

**"RetroArch is running" (or Dolphin, PPSSPP)**
The app never changes a file while the emulator is open, because the emulator could overwrite it. Close the emulator fully (swipe it away in recent apps), then try again.

**"PPSSPP skipped: its settings file was not found"**
See [PPSSPP storage folder](#ppsspp-storage-folder). The proxy still starts for the other emulators.

**"Stop the proxy first"**
Turning the switch off removes the patch. This only works while the proxy is stopped.

**The emulator still uses old settings**
Fully close the emulator, then open it again after RAOfflineProxy is done.

## Related pages

- [Android Installation](./installation)
- [Emulator Config Patching](./cfg-patching)
- [Caveats](./caveats)
- [Troubleshooting / FAQ](./troubleshooting)
