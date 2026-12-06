# Automation API (Android)

Other apps, such as sleep managers or automation tools, can start, stop and query the proxy through RAOfflineProxy's content provider:

```
content://com.raofflineproxy.config
```

## Setup

Declare the control permission and make the provider visible to your app:

```xml
<uses-permission android:name="com.raofflineproxy.permission.CONTROL_PROXY" />

<queries>
    <provider android:authorities="com.raofflineproxy.config" />
</queries>
```

`status` needs no permission. `start` and `stop` throw a `SecurityException` without it.

The user grants the permission, like camera or location access. Request it at runtime, which works whichever app was installed first:

```kotlin
const val CONTROL_PROXY = "com.raofflineproxy.permission.CONTROL_PROXY"

if (checkSelfPermission(CONTROL_PROXY) != PackageManager.PERMISSION_GRANTED) {
    requestPermissions(arrayOf(CONTROL_PROXY), REQUEST_CODE)
}
```

Android asks "Allow ‹your app› to start and stop the RAOfflineProxy proxy?". If RAOfflineProxy isn't installed yet, the request is denied without a dialog, so ask again once it is. Check the permission before each call: the user can revoke it, and Android may revoke it from apps that go unused for months.

Apps that already hold the permission keep it when RAOfflineProxy updates.

## Methods

All methods go through `ContentResolver.call()` and return a `Bundle`. `start` and `stop` block until the work is done, so call them off the main thread.

```kotlin
val uri = Uri.parse("content://com.raofflineproxy.config")
val result = contentResolver.call(uri, "stop", null, null)
val code = result?.getString("result")
val status = result?.getString("status")
```

| Method | Does | Returns |
|---|---|---|
| `start` | Patches the enabled emulators and starts the proxy | `result`, `status` |
| `stop` | Stops the proxy and reverts the emulator patches | `result`, `status` |
| `status` | Nothing | `status` |

`start` and `stop` go through the same logic as the app: emulator patching, restart handling and cleanup work exactly as they do in the UI. They are idempotent, so calling `start` while the proxy is running or `stop` while it's stopped does nothing. Neither changes the **Autostart RAOfflineProxy at startup** setting.

### Result codes

| `result` | Meaning |
|---|---|
| `ok` | Done, or nothing to do |
| `no_emulator_enabled` | No emulator is enabled in RAOfflineProxy, and no app that [asks for the host](#emulators-that-ask-for-the-host) or brings its own proxy setting is installed |
| `port_unavailable` | Another app uses the proxy port |
| `patch_failed` | An emulator config couldn't be patched, open RAOfflineProxy to fix it |
| `foreground_service_not_allowed` | Android blocked starting the proxy from the background, see below |

### Starting from the background

Since Android 12, an app in the background may not start a foreground service. While RAOfflineProxy is in the background, `start` fails with `foreground_service_not_allowed`. Any emulator patches are rolled back and `shouldBeRunning` stays `false`. Setting RAOfflineProxy's battery usage to **Unrestricted** lifts this limit.

`start` returns `ok` once the service has been asked to start. `running` turns `true` once the proxy accepts connections. If Android refuses the service afterwards, which happens when RAOfflineProxy's battery usage is **Restricted**, the proxy stops again and `shouldBeRunning` turns `false`.

`stop` returns `ok` as soon as the proxy has been asked to stop. `running` turns `false` shortly after, once the service is gone.

## Status

```json
{
  "version": 3,
  "running": true,
  "shouldBeRunning": true,
  "online": true,
  "host": "127.0.0.1:8080",
  "queue": { "count": 342, "state": "waiting", "nextWindowAt": 1759230000000 },
  "pendingAwards": { "count": 3, "state": "syncing", "error": null }
}
```

| Field | Meaning |
|---|---|
| `version` | `3` since `host` was added, `2` since `pendingAwards` was added |
| `running` | The proxy accepts connections |
| `shouldBeRunning` | RAOfflineProxy intends the proxy to run. `true` while `running` is `false` means it's starting or about to restart |
| `online` | RetroAchievements is reachable |
| `host` | Where the proxy listens, as `host:port`. An emulator that asks the proxy itself uses it as its RetroAchievements host while `running` is `true` |
| `queue.count` | Games waiting in the [caching queue](/caching-games) |
| `queue.state` | See below |
| `queue.nextWindowAt` | Epoch milliseconds of the next caching batch while `waiting`, otherwise `null` |
| `pendingAwards.count` | Achievements unlocked offline that haven't been uploaded yet |
| `pendingAwards.state` | See below |
| `pendingAwards.error` | Why the upload failed while `blocked`, otherwise `null` |

| `queue.state` | Meaning |
|---|---|
| `idle` | The queue is empty |
| `caching` | Games are being cached right now |
| `waiting` | Waiting for the next caching window. RAOfflineProxy wakes the device for it |
| `blocked` | Won't progress without the user, e.g. the proxy is stopped or the login is invalid. Treat it like `idle` |

Pending awards are uploaded automatically when the proxy starts and whenever RetroAchievements becomes reachable again. A failed upload isn't retried until the next time that happens.

| `pendingAwards.state` | Meaning |
|---|---|
| `idle` | Nothing to upload |
| `waiting` | Awards will upload once RetroAchievements is reachable |
| `syncing` | Awards are being uploaded right now |
| `blocked` | The proxy is stopped, or the last upload failed and won't be retried until connectivity drops and returns. Treat it like `idle` |

| `pendingAwards.error` | Meaning |
|---|---|
| `auth` | The login was rejected, log in again in RAOfflineProxy |
| `chain_broken` | The pending awards failed their integrity check, open RAOfflineProxy |
| `refresh_failed` | The achievement data couldn't be refreshed from RetroAchievements |
| `upload_failed` | Some awards couldn't be uploaded, e.g. a network or server error |

## Observing changes

RAOfflineProxy notifies the provider URI whenever the status changes, so you can register a `ContentObserver` instead of polling. Android delivers them about 10 seconds late while your app is in the background, and right away while it's active, for example while it runs a foreground service.

```kotlin
contentResolver.registerContentObserver(uri, false, object : ContentObserver(handler) {
    override fun onChange(selfChange: Boolean) {
        val status = contentResolver.call(uri, "status", null, null)?.getString("status")
    }
})
```

## Emulators that ask for the host

An emulator can use the proxy without RAOfflineProxy patching anything: when a game starts, it calls `status`, and while `running` is `true` it sends its RetroAchievements requests to `host` for that session. Dolphin and PokeDaisy work this way.

Declare it in your manifest, so RAOfflineProxy never patches or reverts your config:

```xml
<meta-data
    android:name="com.raofflineproxy.PULLS_AUTOMATION_API"
    android:value="true" />
```

An app that only works this way, with no other supported emulator installed beside it, also needs to be in RAOfflineProxy's list of such apps (`HOST_PULLING_APPS`, and a `<package>` entry in its manifest's `<queries>`) for the proxy to start. Home then lists it as a dimmed, read-only row, checked, since the proxy can't stop it from asking. Open a pull request or an issue to be added.

## Awards

Frontends can show what's being played and the achievements unlocked offline before they upload, for example with a "pending" mark. This needs its own permission, separate from the control one:

```xml
<uses-permission android:name="com.raofflineproxy.permission.READ_AWARDS" />
```

Request it at runtime like `CONTROL_PROXY`. Android asks "Allow ‹your app› to read your RAOfflineProxy achievements?". Without it, `awards` throws a `SecurityException`.

```kotlin
val awards = contentResolver.call(uri, "awards", null, null)?.getString("awards")
```

```json
{
  "version": 1,
  "game": { "id": 1234, "title": "Banjo-Kazooie", "since": 1759230000000, "lastActivityAt": 1759230120000 },
  "pending": [
    {
      "achievementId": 5678,
      "title": "Jiggy Hunter",
      "points": 10,
      "gameTitle": "Banjo-Kazooie",
      "badgeUrl": "https://media.retroachievements.org/Badge/12345.png",
      "gameIconUrl": "https://media.retroachievements.org/Images/012345.png",
      "queuedAt": 1759230060000
    }
  ]
}
```

| Field | Meaning |
|---|---|
| `version` | `1` |
| `game` | The game an emulator last told the proxy about while it runs, or `null`. Kept until the proxy stops or, offline, until the emulator has been quiet for a while |
| `game.id` | RetroAchievements game ID |
| `game.title` | Its title once the proxy has it cached, otherwise `null` |
| `game.since` | Epoch milliseconds when the proxy first heard about this game |
| `game.lastActivityAt` | Epoch milliseconds the emulator last talked to the proxy, pings included, or `null`. Emulators ping every couple of minutes while a game runs, so an old value means it has stopped |
| `pending` | Achievements unlocked offline that haven't been uploaded yet, oldest first |
| `pending[].queuedAt` | Epoch milliseconds when it was unlocked |

Only what RAOfflineProxy shows on its own Pending awards screen is handed out. Your login, your token and the queued requests never leave the app.

Observe `content://com.raofflineproxy.config/awards` to hear when the game or the pending achievements change. Observers of the plain provider URI aren't told about these, so a status observer isn't woken by every game change.

## Example: sleep manager

Before sleep:

- `queue.state` is `idle` or `blocked`: call `stop`, start again on wake
- `queue.state` is `caching` or `waiting`: leave the proxy running until the queue is done, or let the user decide

To sync achievements in a maintenance window, turn Wi-Fi on and keep it on until `online` is `true` and `pendingAwards.state` is `idle` or `blocked`.
