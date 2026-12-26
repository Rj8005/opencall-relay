# OpenCall data safety — facts from the launch build (versionCode 5, versionName 3.1)

Source of each statement: the code, `app/build.gradle`, and the merged release manifest. Anything not provable from those is marked **VERIFY**.

## Build configuration
- Release `BuildConfig`: `DEBUG=false`, `ONLINE_IDENTITY=false`, `ONLINE_MESSAGING=false`, `PUSH=false`, `GATEWAY_TWIN=false`, `ADAPTIVE_LADDER=false`.
- `android:allowBackup="false"`, and `dataExtractionRules` excludes all app data from cloud backup and device transfer. Cleartext HTTP is disabled (`network_security_config.xml`). The merged manifest has no `debuggable` attribute (= false).
- R8 strips `Log.v/d/i`. Mesh transport warning/error logs and the 30 sites named in the 2026-12-26 audit are redacted or log the exception class only; other direct `Log.w/e` calls are not filtered.

## Firebase
- Libraries included: `firebase-messaging` and `firebase-crashlytics` (BoM 33.5.1). No `google-services` plugin and no Crashlytics Gradle plugin (no mapping upload).
- Firebase is initialised only if `firebase.apiKey`, `firebase.appId` and `firebase.projectId` exist in the build machine's `local.properties`. On the machine this report was made on, **none of the four `firebase.*` keys are set**, so an APK built there has Crashlytics and push **off**. **VERIFY** the same on the machine that builds the store release.
- With keys present, Crashlytics would collect stack traces, device model, OS and app version, and the non-fatal codes in `NonFatal.kt` (fixed code + exception class name only). It would also record fatal crashes. **VERIFY** automatic collection settings in the Firebase console.
- Push registration is disabled by the `PUSH` flag regardless of keys; `com.google.android.c2dm.permission.RECEIVE` is in the manifest only because the library declares it.

## Permissions in the merged release manifest
Camera, record audio, fine location, nearby Wi-Fi devices, Bluetooth (legacy, admin, advertise, scan, connect), Wi-Fi state/change, network state, internet, foreground service (camera, microphone, location, connected device, data sync), post notifications, full-screen intent, wake lock, vibrate, modify audio settings, request ignore battery optimizations, read/write call log, read contacts, read phone state, call phone, answer phone calls, manage own calls.

## What leaves the phone in the launch build
| Data | Destination | Trigger |
|---|---|---|
| Voice, video, chat, attachments, SOS (incl. position) | Nearby phones over Wi-Fi Direct/BLE; signed. Encrypted with the group key **when the group has one**: a group without a key sends payloads unencrypted at the app layer, and anyone who obtains the group key can read them | Offline use. Other phones may carry messages and SOS and pass them on later |
| Display name, short node id, mesh public key, invite/waiting state | Any nearby device, over Wi-Fi Direct service discovery, unencrypted | While searching for or hosting a group |
| Node id and SOS flag | Any nearby Bluetooth scanner | While the BLE beacon runs |
| Name and position written into the Wi-Fi Direct device name | Anyone who can see the Wi-Fi list, app or not | Only if the user turns on the Wi-Fi-name SOS broadcast and accepts its consent dialog |
| The app's install file (APK) | Devices on the same local network that open the share link or QR | While "Share OpenCall" is running |
| SMS drafted for an emergency contact (SOS details) | The user's SMS app; sent only if the user presses send, then over the mobile network | An SOS relayed to a phone that has signal and saved emergency contacts |
| HTTPS request for `https://opencall.space/app/version.json` (IP address, no identifier) | opencall.space | At most once per 12 h at app start |
| Camera and microphone captured by the WebView page during a call | Wherever the `opencall.space` page sends it (**VERIFY**: signal server, media relay, the other party) | Only when the page asks, only for the `https://opencall.space` origin, and only if the app holds the matching Android permission. The camera permission is asked the first time the page requests video. Screenshots and recording of this tab are blocked in release builds |
| WebView page `https://opencall.space/` (International tab) and anything that page loads, including dialed numbers for PSTN calls | opencall.space and whatever hosts it uses (**VERIFY**: signal server, telephony provider) | When the International tab is opened / a number is dialed |
| Privacy and Terms pages | Opened in the external browser | When tapped |
| Crash and non-fatal reports | Firebase | Only if Firebase keys are present (see above) |

Native code makes **no** call to `node.opencall.space` or `signal.opencall.space` in the launch build: every such call site is guarded by `LaunchFlags` (directory, push, TURN, online session, gateway) and the SMS-invite button is hidden. `/account/delete` is called only when the phone holds an online account file (the launch build cannot create one), and the request is signed with that account's key (`OCP-Sig`). **VERIFY** that the server checks the signature. **VERIFY** by running the release APK with a packet capture.

## Stored on the phone only
Display name, device identity keys (Keystore-wrapped), group keys, chat history, attachments (at most 200 MB, 7 days), messages held for other people, location ledger, incident log, emergency contacts, SOS seen-ids, trust store, removed-member list, contacts added by the user. Phone contacts and call log are read locally and never uploaded. **VERIFY**: the WebView page's own cookies/storage are controlled by opencall.space.

## Deleting data
Settings > Delete account erases all of the app's files, preferences, cache and Keystore keys (`ActivityManager.clearApplicationUserData`), then the app closes. If an online account exists, the server is asked to delete it first; the phone is erased even if the server cannot be reached.

## Not present
No advertising SDK, no analytics SDK found in `app/build.gradle` dependencies (OkHttp, WebRTC, BouncyCastle, zxing, libphonenumber, Firebase messaging/crashlytics, AndroidX/Material).
