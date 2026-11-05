# BLE link test protocol (Phase A)

Describes exactly what `BleLinkTestActivity` and `BleLinkManager` do today, so a Swift app can join an Android host
(or host for an Android joiner) and run the same test. Written from the code:

- `app/src/main/java/com/opencall/relay/ble/BleLinkTestActivity.kt` (test messages and measurements)
- `app/src/main/java/com/opencall/relay/ble/BleLinkManager.kt` (GATT, PSM, host/join sequence)
- `app/src/main/java/com/opencall/relay/link/SecureLink.kt` (handshake and records)

Nothing here is part of the OCP wire. All integers are big-endian. Secure-link vectors: `docs/vectors/securelink-v1.json`.

## 1. GATT

| Item | UUID | Properties | Value |
|---|---|---|---|
| Service (primary) | `6f3c1a52-8b7e-4d21-9a63-0c5e7d9b2f41` | | |
| PSM characteristic | `6f3c1a53-8b7e-4d21-9a63-0c5e7d9b2f41` | read | 2 bytes |
| INFO characteristic | `6f3c1a54-8b7e-4d21-9a63-0c5e7d9b2f41` | read | 15 bytes |

No notifications, no descriptors, no pairing or encryption required.

**PSM encoding**: unsigned 16-bit, big-endian: `[psm >> 8, psm & 0xFF]`. The Android host takes the PSM from
`listenUsingInsecureL2capChannel()`. A joiner rejects any length other than 2.

**INFO layout** (`encodeInfo`, `parseInfo`):

| Offset | Size | Field | Android host writes |
|---|---|---|---|
| 0 | 1 | `linkVer` | 1 (joiner rejects any other value) |
| 1 | 8 | `nodeId` (host's OCP node id, i64 BE) | |
| 9 | 1 | `wireVer` | 3 (joiner does not check it) |
| 10 | 1 | `caps` | **0** today (not the HELLO caps byte; the joiner does not check it) |
| 11 | 1 | `flags` | bit0 `0x01` hostCapable, bit1 `0x02` groupOpen, bit2 `0x04` hosting, bit3 `0x08` full |
| 12 | 1 | `slotsFree` | free link slots, 0..255 |
| 13 | 2 | reserved | 0 |

The Android host always sets `hostCapable | hosting`, plus `groupOpen` when `slotsFree > 0`, else `full`. A joiner
accepts a value of 15 bytes or more (extra bytes ignored), then requires `hosting` set and `full` clear.
Joiner failure strings: `peer isn't hosting`, `host is full`, `unsupported info (link version)`.

Reads are served at any offset (offset > length -> `GATT_INVALID_OFFSET`). INFO is rebuilt at every read, so
`slotsFree`/`flags` are live.

## 2. Advertising and scanning

- Host: connectable advertisement, mode balanced, TX power medium, no timeout, **no device name**; primary
  advertising data contains the 128-bit service UUID. Scan response carries OCP beacon manufacturer data (company id
  `0xFFFF`). A Swift host only needs the service UUID.
- Joiner: scan with a filter on the service UUID only (low-latency mode).

## 3. Host sequence (Android)

1. Create an insecure L2CAP server channel (no BLE pairing); read its PSM.
2. Open the GATT server with the service and the two read-only characteristics.
3. When the service is added, start advertising.
4. Accept loop: for each accepted L2CAP socket, if `links + handshaking >= maxLinks` (default and maximum **7**)
   close it at once. Otherwise run the secure handshake **as responder** on its own thread. On success the link is
   up. On failure the socket is closed.
5. The host never initiates anything else; either side may send test messages once the handshake completes.

## 4. Join sequence (Android) and timeouts

Per attempt:

1. Scan with the service filter. Wait up to **8 s** for the first result; if one appears wait a further **1.2 s** to
   collect more; stop the scan. Nothing found -> attempt fails (`no host found nearby`).
2. Sort candidates by RSSI descending, try at most the **3** strongest, one after the other.
3. For a candidate:
   1. `connectGatt` (transport LE, no autoConnect); wait up to **8 s** for connected.
   2. Request high connection priority and, if the phone supports 2M PHY, prefer it (both optional, failures ignored).
   3. Discover services (wait up to **5 s**); require the service and both characteristics.
   4. Read INFO (up to **5 s**) and check `hosting` and not `full`.
   5. Read PSM (up to **5 s**), length must be 2.
   6. Open an insecure L2CAP channel to the PSM; connect timeout **10 s** (the socket is closed if exceeded).
   7. Run the secure handshake **as initiator**; overall timeout **5 s**.
   8. Link up. The GATT connection is kept (RSSI is read every 2 s) but the link survives a GATT disconnect.
4. A failed candidate closes its socket and GATT and moves on. If all fail, the attempt fails and is retried after a
   backoff of **1 s, 2 s, 4 s, then 10 s** repeatedly, until the user stops. Once a link is up the joiner does
   **not** retry automatically after the link drops; the user taps Join again.

A joiner holds exactly one link. A host holds up to 7.

## 5. SecureLink handshake framing (as implemented)

Three fixed-size messages written raw on the L2CAP stream, then records. Initiator = joiner, responder = host.
All reads are exact-length; EOF during the handshake is an error.

```
HS1  initiator -> responder   141 bytes
     "OCPB"(4 ASCII) | ver=1 (1) | ephI (32, X25519 public) | nodeIdI (8, BE) | edPubI (32) | sigI (64)
     sigI  = Ed25519( SHA-256( "OCP-BLE-HS1" | 0x01 | ephI | nodeIdI ) )          (the digest is the message)
HS2  responder -> initiator   141 bytes, same layout with ephR / nodeIdR / edPubR / sigR
     sigR  = Ed25519( SHA-256( "OCP-BLE-HS2" | ephI | ephR | nodeIdR | nodeIdI ) )
HS3  initiator -> responder   64 bytes
     sigI2 = Ed25519( SHA-256( "OCP-BLE-HS3" | ephI | ephR | nodeIdI | nodeIdR ) )
```

Checks on each received hello (`parseHello`), in order: exact length 141; magic `OCPB`; version byte == 1;
`SHA-256(edPub)[0..8] == nodeId` (BE); then the signature. The responder sends HS2 only after HS1 verified; the
initiator sends HS3 after HS2 verified; the responder verifies HS3 last. Any failure throws and closes the socket.
Labels are plain ASCII with no terminator.

Keys: `shared = X25519(ephPriv, peerEph)`; `th = SHA-256(HS1 | HS2)` (the full 141-byte messages);
`okm = HKDF-SHA256(ikm = shared, salt = th, info = "OCP-BLE-LINK-v1 keys", L = 64)`;
`k_i2r = okm[0..32]`, `k_r2i = okm[32..64]`. The initiator sends with `k_i2r`.

Records, per direction: `[u16 BE ctLen][ciphertext || 16-byte Poly1305 tag]`, ChaCha20-Poly1305, nonce = 4 zero
bytes + 8-byte BE counter starting at 0 (separate counter per direction), AAD = ASCII `OCPB1`, plaintext 1..4096
bytes per record (`ctLen` 17..4112). Larger writes are split. Bad length, bad tag or an exhausted counter ends the link.
Record boundaries mean nothing to the layer above.

Timing: the whole handshake must complete within 5 s of starting (initiator: from sending HS1; responder: from
accept).

## 6. Test message framing (inside the SecureLink plaintext stream)

The plaintext stream carries test messages, **not** OCP frames, on a link opened by the test screen:

```
[u16 BE length][u8 type][payload]        length = 1 + payload size
```

Valid `length` is 1..8192; anything else closes the link (`bad test message length`). A message is processed only
when fully read. Unknown `type` values are read and ignored (framing stays intact).

| Type | Name | Payload |
|---|---|---|
| 1 | PING | `[seq i32][sendNanos i64][zero padding]`, total payload **32** bytes |
| 2 | PONG | the **first 12 bytes** of the PING or DATA being answered, nothing else |
| 3 | DATA | `[seq i32][sendNanos i64][kind u8][zero padding]`; kind 0 = audio-sized, total payload **60** bytes; kind 1 = video-sized, total payload **1200** bytes |
| 4 | REPORT | UTF-8 text, at most 8184 bytes (cut on a byte boundary if longer, possibly mid-character) |

`sendNanos` is the sender's `System.nanoTime()`; the receiver never interprets it, only echoes it, so clocks need
not match. `seq` comes from one counter per process starting at 1, incremented for every PING/DATA sent (shared
across all links).

**Receiver behaviour** (every device, always, whether or not it is running a test):

- PING or DATA with payload >= 12 bytes -> immediately send PONG with the first 12 payload bytes. Shorter -> ignore.
- PONG with payload >= 12 bytes -> `rtt = now - sendNanos` using its own clock; store by `seq`; update the link's
  displayed RTT.
- REPORT -> display the text as "peer report".

Sends go through a queue per link written by one thread (so ordering is preserved and queued bytes are measurable).
There is no acknowledgement, retransmission or flow control above the link.

## 7. How "Run test" is driven

Pressing Run test on a device (host or joiner) runs the whole sequence below, **one linked peer after another**
(a host with several joiners tests them sequentially). The other side needs no button press; it just echoes. If there
is no linked peer, the screen reports `no linked peer: Host or Join first`; if a test is running,
`a test is already running`. Stop cancels.

Per peer (`runAllOn`):

1. Print `== test with <last 6 hex digits of peer nodeId> rssi=<dBm or n/a> ==`.
2. **Ping phase** (`runPings`): 100 times: send a PING (payload 32 B); wait until its PONG arrives or **2000 ms**;
   sleep **50 ms**. Report line:
   `ping x<n> (32B): ok <k>, lost <l>, rtt ms p50 <x.x> p95 <x.x> max <x.x>`
   Percentile index = `round((count-1) * p)` into the sorted RTTs; values are RTT in ms with one decimal; `-1.0`
   when nothing was echoed.
3. **Throughput steps** for `kbps` in **50, 100, 200, 400**, each (`runStep`):
   - `target = kbps * 125` bytes/s. Audio share = 50 messages/s * 60 B = 3000 B/s. Video share = `max(0, target - 3000)`.
   - Duration **8000 ms**, tick every **20 ms**. Each tick: send one DATA kind 0 (60 B); add
     `videoShare * 0.020` to a byte budget and, while the budget >= 1200, send a DATA kind 1 (1200 B) and subtract 1200.
   - Each tick, sample `queuedBytes` (bytes accepted for sending but not yet written to the link). Remember the
     maximum. If `queuedBytes > 2 * target` stop the step early.
   - After sending, wait up to **1500 ms** for the remaining PONGs.
   - `acked` = DATA whose PONG arrived. `goodput = ackedPayloadBytes * 8 / sendMs` (kbps), where payload bytes are
     60 or 1200 per DATA. `wrote = (bytes written to the link during the step, including the 3-byte message
     header) * 8 / sendMs`. Delay = half the echoed RTT.
   - Report line (all `%.0f` or `%.1f` as shown):
     `<kbps> kbps: wrote <w> kbps, goodput <g> kbps, queue max <B> B (<ms> ms), delay ms p50 <x.x> p95 <x.x>, lost <l>/<sent>`
     with `<ms> = queueMax * 1000 / target` and a suffix `, stopped early (queue over 2s)` when it stopped early.
   - After the step wait up to **5000 ms** for the send queue to drain, then forget unmatched echoes. If it does not
     drain, print `queue did not drain: stopping the remaining steps` and stop the steps.
4. Send one REPORT containing the lines above (ping line, then each step line, plus
   `queue did not drain: remaining steps skipped` if applicable), `\n` separated. The peer displays it.
5. After all peers: print `capacity: <N> links now, <M> at most so far` (`M` = highest simultaneous link count
   seen since this role started).

A Swift app implementing "Run test" must send exactly these message sizes and rates to be comparable. A Swift app
that only echoes needs just PING/DATA -> PONG, PONG handling (optional) and REPORT display.

What each side reports: the device that pressed Run test prints its own result lines locally and sends them as a
REPORT; the other device prints `peer report:` followed by that text. Both screens also log link up/down events:
`link up with <id6> (joined|accepted)`, `link down <id6>: <reason>`, `error: <reason>`.

## 8. Quick checklist for a Swift joiner

1. Scan for the service UUID; connect; discover; read INFO then PSM; check `linkVer == 1`, `hosting`, not `full`.
2. `openL2CAPChannel(PSM)`; run the initiator handshake (section 5) within 5 s.
3. Wrap the streams in the record layer; read test messages with the framing in section 6; echo PING/DATA as PONG.
4. Optionally implement Run test (section 7).

Hosting from Swift: publish an unencrypted L2CAP channel, put the PSM in the PSM characteristic, serve INFO with
`hosting` set (and `full` clear while a slot is free), advertise the service UUID, accept the L2CAP stream and
respond to the handshake.
