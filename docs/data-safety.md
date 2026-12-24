# OpenCall data safety (draft for the Play Console form)

Launch build: `ONLINE_IDENTITY`, `ONLINE_MESSAGING`, `PUSH`, `GATEWAY_TWIN` are **off** (ocp-node is not deployed). Rows marked *(flag off)* exist in the code but do not run in the launch build; list them only if a later build enables them.

| Data | Collected? | Where it goes | Why | Optional? |
|---|---|---|---|---|
| Display name (chosen at first run) | yes | Stays on the phone; sent to nearby phones in the same mesh group (encrypted) | Show who is calling / chatting | Yes (default name) |
| Device identity keys (Ed25519/X25519) | yes | Phone only (Android Keystore wrapped); the public key is shared with nearby peers | Sign and encrypt mesh traffic | No |
| Microphone audio, camera video | in calls only | Streamed directly to the other phones in the call (end-to-end group encryption). Not stored, not sent to any server | Calls and PTT | Per call |
| Chat messages, attachments, voice notes (offline mesh) | yes | Stored on the phone; sent to nearby peers (encrypted); store-and-forward carriers may hold encrypted copies | Messaging without internet | Yes |
| Precise location | SOS only (and "find"/position features the user starts) | Sent to nearby peers inside a signed SOS alert; stored on the phone; never to a server | Emergency alert | Yes (only when SOS is used) |
| Phone contacts / call log | read locally | Never uploaded | Dialer, caller names | Yes (permission) |
| Phone number dialed (PSTN dialing, International tab) | when the user dials | `opencall.space` web app and its signal server (HTTPS) to place the call | Place a call to a phone number | Yes (feature use) |
| IP address, request metadata | by connection | `opencall.space` (international tab, update check, privacy/terms pages) | Normal HTTPS | n/a |
| App version check | yes, on launch | `https://opencall.space/app/version.json` (only the HTTP request; no identifier sent) | Tell the user a newer version exists | No (fails silently) |
| Crash reports / non-fatal error codes | only if Firebase is configured in the build | Firebase Crashlytics: stack trace, device model, OS version, app version, fixed error codes. No names, numbers, message text, keys or node ids | Fix crashes | No |
| Online account: username, public keys, push token, online messages, directory lookups *(flag off)* | not in the launch build | `node.opencall.space`, `signal.opencall.space` | Internet calls and messages | Yes |

Security: mesh media and text are encrypted with a group key (ChaCha20-Poly1305) and signed per sender (Ed25519). Keys never leave the device unencrypted. No advertising SDKs, no analytics SDK, no data sold or shared for advertising.

Deletion: uninstalling removes all local data. There is no server-side account in the launch build.
