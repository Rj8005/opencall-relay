# OCP wire protocol v3

Status: descriptive. Written by reading the Android implementation, not from memory. Where the code is ambiguous the
text says `UNRESOLVED: <question>`; all of them are repeated in section 18.

This is the contract an iPhone (Swift) implementation has to meet to join a mesh with Android phones. It describes
bytes only. It does not change any behaviour of the Android app.

Source of truth (file:line are as of the commit that introduced this document):

| What | Where |
|---|---|
| Envelope codec | `offline/RoutingTable.kt:26-73` (`MeshFrame`) |
| Type numbers, caps, TTLs | `offline/OfflineMediaTransport.kt:394-1110` (companion) |
| Receive loop | `OfflineMediaTransport.kt:4659-4715` (`runReadLoop`) |
| Routing / forwarding | `OfflineMediaTransport.kt:4844-5281` (`routeFrame`, `forwardBroadcast`, `forwardUnicast`) |
| Local dispatch | `OfflineMediaTransport.kt:5302-5537` (`dispatchLocal`) |
| Send path | `OfflineMediaTransport.kt:3794-3850` (`writeRawFrame`) |
| Signing | `offline/MeshSigner.kt` (`signIfNeeded`, `verifyIncoming`, `verifyHello`, `verifyCarried`). The pure parts (signed material, trailer, node id) are in `offline/WireSigning.kt` after the S2 refactor; `MeshSigner` keeps same-named wrappers. |
| Location payload | `offline/MeshLocation.kt` |
| Store-and-forward | `offline/MeshCarrier.kt` |
| Election | `offline/MeshElection.kt` |

Conventions: all multi-byte integers are **big-endian** unless a field says otherwise (the only little-endian items
are the Opus `OpusHead` blob you build locally, section 12, and raw PCM samples, section 12). `u8/u16/u32` are
unsigned, `i8/i16/i32/i64` are two's complement. "BE" = big-endian.

Test vectors for everything in sections 2 to 9 are in `docs/vectors/wire-v3.json` (see `docs/vectors/README.md`).

---

## 1. Transports and what carries the frames

The frame stream is a plain byte stream of back-to-back frames, no extra delimiter, no length prefix other than the
one inside the envelope.

| Transport | How the stream is carried |
|---|---|
| Wi-Fi Direct / local Wi-Fi | TCP, port **8889**, raw frames (`MEDIA_PORT`, `OfflineMediaTransport.kt:395`). Socket read timeout 5 s (`:1102`). |
| BLE | L2CAP channel, inside the `SecureLink` record layer (`docs/ocp-ble-link-v1.md`). The plaintext stream is the same frame stream. |

A node first sends its HELLO (section 6) on every new link, immediately after the link is up
(`startPeerLink`, `OfflineMediaTransport.kt:4021`), and anything it receives before the peer's HELLO has resolved
the link is dropped (`:4699`).

## 2. Identifiers

- **nodeId**: 64-bit, `SHA-256(ed25519PublicKey)[0..8]` read as a BE `i64` (`MeshSigner.deriveNodeId`,
  `WireSigning.deriveNodeId`). Signed: the top bit makes about half of all ids negative.
- **Text form** (logs, UI, maps keys on Android): `String.format("%016x", id)`, i.e. the 16 hex digits of the
  two's-complement bit pattern. `-1` prints `ffffffffffffffff`, `-2` prints `fffffffffffffffe`. A Swift port must
  use `String(UInt64(bitPattern: id), radix: 16)` zero-padded to 16, never a signed formatter.
- Reserved values:

| Value | Name | Meaning | Where |
|---|---|---|---|
| `-1` (`0xFFFFFFFFFFFFFFFF`) | `BROADCAST_ID` | dst only: everyone | `RoutingTable.kt:31` |
| `-2` (`0xFFFFFFFFFFFFFFFE`) | `PENDING_ID` | local sentinel for "this link has not sent HELLO yet". Never on the wire. | `RoutingTable.kt:35` |
| `-3` | `NO_SPEAKER_ID` | only inside a `SPEAKER` payload: nobody is speaking | `OfflineMediaTransport.kt:1039` |
| `Long.MIN_VALUE` (`0x8000000000000000`) | `TREE_ROOT_SENTINEL` | only inside a `TREE_ASSIGN` payload: "parent is the group owner" | `:1013` |
| `-100` | `GO_MIX_DECODER_KEY` | local map key, never on the wire | `:1021` |

A real node id equal to one of the sentinels has probability ~2^-62 and is not handled specially.

## 3. Envelope (23-byte header)

```
offset size field
0      1    ver      = 0x03
1      8    srcId    i64 BE
9      8    dstId    i64 BE
17     1    ttl      i8  (signed!)
18     1    type     i8
19     4    length   i32 BE, bytes of payload that follow (includes any signature trailer)
23     n    payload
```

Encoder: `MeshFrame.encode`. Decoder: `MeshFrame.decodeHeader` reads the 23 bytes with `readByte/readLong/readInt`.
`type` is a **signed** byte; types 1..43 are all positive.

### 3.1 Receive checks, in this exact order (`runReadLoop`)

1. `ver != 3` -> log once, **tear the link down** ("Update the app on both phones", not retryable). The payload is
   not read. (`:4664`)
2. `length < 0` -> tear the link down. (`:4672`)
3. `ttl <= 0` (as a signed byte, so `0x80..0xFF` also count as `<= 0`) -> drop: skip `length` payload bytes, keep the
   link. (`:4677`)
4. `length > maxPayloadFor(type)` -> drop: skip `length` payload bytes, keep the link. (`:4685`, caps in section 5)
5. Read exactly `length` bytes of payload.
6. `type == 7 (HELLO)` -> `handleHelloFrame` (section 6) and stop; HELLO never reaches `routeFrame`. (`:4695`)
7. link has not completed HELLO -> drop. (`:4699`)
8. `routeFrame` (section 8).

Stream-level failures: an `IOException` (EOF, reset) ends the link via `handlePeerDisconnected`. A truncated frame
is therefore the same as a closed link. A `SocketTimeoutException` is swallowed and the loop continues (`:4706`);
see the quirk in section 17 (it can desynchronise a TCP stream mid-frame).

### 3.2 TTL rules

- Sender (`writeRawFrame`, `:3796`): `ttl = 6` if `dst == BROADCAST_ID`, else `ttl = 8`. HELLO uses 6
  (`TTL_BROADCAST`, `:1068`; `TTL_UNICAST`, `:1061`).
- A frame is **delivered locally first and forwarded second**; TTL only limits forwarding. Forwarding decrements by
  1 and drops the frame (still after local delivery) when the result is `<= 0` (`forwardBroadcast :5144`,
  `forwardUnicast :5267`). So a frame that arrives with `ttl = 1` is delivered but never forwarded.
- Only the group owner (GO), or a node that has tree children (`hasChildren()`), forwards. A plain client never
  forwards. A unicast frame that is not for us and that we may not forward is dropped (`:4992`).
- TTL is **not** covered by the signature, so relays may change it freely.
- Because `ttl` is read as a signed byte, the largest usable value is 127.

## 4. Signing

### 4.1 Which types are signed

`MeshSigner.isSignedType(type) = type !in {1, 2, 3, 37, 38, 39, 40, 49}`. It is a complement: **every other type,
including numbers not defined here, is signed** (`MeshSigner.kt`, `UNSIGNED_TYPES`).

| Unsigned | Name |
|---|---|
| 1 | CONFIG |
| 2 | FRAME |
| 3 | AUDIO |
| 37 | FRAME_TS |
| 38 | AUDIO_TS |
| 39 | CONFIG_LOW |
| 40 | FRAME_LOW |
| 49 | PTT_AUDIO (B6, live push-to-talk) |

Everything else (4..36, 41..43, and any unknown number) is signed.

### 4.2 Signed material and trailer

For a signed type, the sender appends a 68-byte trailer to the payload and the envelope `length` covers both:

```
payload' = payload || timestamp (u32 BE, unix seconds) || signature (64 bytes, Ed25519)

signed material (the exact bytes Ed25519 signs; pure Ed25519, no pre-hash):
    srcId (8, BE) || dstId (8, BE) || type (1) || timestamp (4, BE) || payload (n)
```

`timestamp = System.currentTimeMillis() / 1000` truncated to 32 bits. `ver`, `ttl` and `length` are **not**
signed. A relay forwards the original payload with the trailer untouched and never re-signs. The signature is
verified against the key of `srcId` (from HELLO or ROSTER). A node's own frames use its own key regardless of what
it forwards.

Ed25519 is RFC 8032: 32-byte public key, 64-byte signature, deterministic. Swift `Curve25519.Signing` produces
identical bytes for the same seed (the vectors rely on that).

### 4.3 Verification of an incoming signed frame (`verifyIncoming`)

In this order:

1. Payload shorter than 68 bytes -> reject. (`STRICT_SIGNING = true` is a compile-time constant.)
2. Split off the trailer. Local clock `now = unix seconds`. If `abs(now - timestamp) > 120` -> reject (replay
   window, both directions; `REPLAY_WINDOW_SEC = 120`).
3. Seen-signature cache: key = the 64 signature bytes. Present -> reject. Otherwise insert. The cache is a
   `LinkedHashMap` in insertion order, capacity **512**, oldest evicted first, **no time expiry** (an entry stays
   until 512 newer signatures push it out).
4. Look up the pubkey for `srcId` (own key if `srcId == local`). Unknown -> frame is **queued** (max 32 per
   srcId, 3 s timeout) and not processed or forwarded. See quirk Q2: the retry can never succeed.
5. Verify Ed25519 over the signed material. Bad -> reject.
6. Accepted: dispatch uses the payload without the trailer; forwarding uses the original payload with it.

"Reject" means the frame is dropped silently (debug log). It never closes the link. Order matters for vectors: a
replayed signature that is also outside the window is reported as out-of-window.

The pubkey cache entry is only created after a self-certifying check: `SHA-256(pubkey)[0..8] == claimed nodeId`
and `pubkey.size == 32` (`recordVerifiedPubkey`). A pubkey that contradicts a QR-verified record for the same node
id is refused as impersonation (`PeerTrustStore`).

### 4.4 Unsigned media

Types 1, 2, 3, 37..40 carry no authentication at all: `srcId` on them is whatever the sender wrote. This is a
documented decision (`MeshSigner` class doc), not an oversight. See Q11.

## 5. Payload size limits (`maxPayloadFor`, `OfflineMediaTransport.kt:5803`)

`wireMax = base + (68 if signed)`. A frame whose envelope `length` exceeds `wireMax` is dropped (step 4 above),
the link survives.

| Type | base | wireMax | Constant |
|---|---|---|---|
| 1 CONFIG | 4096 | 4096 | `MAX_CONFIG_PAYLOAD_BYTES` |
| 2 FRAME | 262144 | 262144 | `MAX_VIDEO_PAYLOAD_BYTES` = 256*1024 |
| 3 AUDIO | 4096 | 4096 | `MAX_AUDIO_PAYLOAD_BYTES` |
| 4 CHAT | 4096 | 4164 | `MAX_CHAT_PAYLOAD_BYTES` |
| 25 STORE_FWD | 4206 | 4274 | `42 + MAX_CHAT_PAYLOAD_BYTES + 68` (v2 signed inner, A1.3) |
| 37 FRAME_TS | 262152 | 262152 | video + 8 |
| 38 AUDIO_TS | 4104 | 4104 | audio + 8 |
| 39 CONFIG_LOW | 4096 | 4096 | config |
| 40 FRAME_LOW | 262144 | 262144 | video |
| 41 ATTACHMENT_META | 535 | 603 | `16+1+4+2+512` |
| 42 ATTACHMENT_REQUEST | 1024 | 1092 | `MAX_CONTROL_PAYLOAD_BYTES` |
| 43 ATTACHMENT_DATA | 262160 | 262228 | `16 + MAX_ATTACHMENT_BODY_BYTES` (256*1024) |
| 5,6,7,8,9,11..19 | 1024 | 1092 | `MAX_CONTROL_PAYLOAD_BYTES` |
| everything else (10, 20..24, 26..36, unknown) | 1024 | 1092 | `else` branch |

Notes:

- Some per-type payloads can legitimately exceed 1092 bytes while the cap is 1092 (TREE_ASSIGN with more than ~49
  entries, ROSTER with more than ~14 members). With the 8-participant ceiling this never occurs today.
- `MeshLocation` payloads are at most 98 bytes; chat text is capped at 4096 UTF-8 bytes at send
  (`enqueueChatSend :2443`) and again at dispatch (`handleChatFrame :5629`).

## 6. HELLO (type 7) and capabilities

`dst = BROADCAST` (-1), `ttl = 6`, signed, unicast to the peer on that link only (it is written straight into the
link, not routed; the receiver never forwards it).

```
inner payload (before the 68-byte trailer):
0     8     nodeId     i64 BE   must equal envelope srcId
8     1     version    = 3
9     32    pubkey     Ed25519 public key
41    1     nameLen    u8
42    n     name       UTF-8, n = nameLen
42+n  1     caps       u8   (optional on decode; Android always sends it)
```

Android sends `caps = 0x03`. Bits (`OfflineMediaTransport.kt:736-740`):

| Bit | Name | Meaning |
|---|---|---|
| 0x01 | `CAP_FRAME_AGE` | peer understands types 37 and 38. Without it you only receive 2 and 3. |
| 0x02 | `CAP_SIMULCAST` | peer understands types 39 and 40 and the second list in SUBSCRIBE. Without it you receive neither. |

A new capability takes the next free bit. Decoding: a missing caps byte reads as 0. Trailing bytes after caps are
ignored. An iPhone that advertises `caps = 0` receives only types 2 and 3 for media, which is the simplest start.

Verification (`MeshSigner.verifyHello`, differs from the generic path because the pubkey is inside the payload):

1. Payload shorter than 68 -> reject. Split the trailer.
2. `decodeHelloInner` needs at least 42 bytes (`8+1+32+1`). Fewer -> reject.
3. `decoded.nodeId != header.srcId` -> reject.
4. Replay window and seen-signature cache, same rules as 4.3 steps 2 and 3.
5. Ed25519 verify using the **embedded** pubkey over the signed material (with the header's own `dstId`, type 7).
6. `SHA-256(pubkey)[0..8] == nodeId` and `pubkey.size == 32`, plus the QR-trust check (4.3, last paragraph).
7. `version != 3` in the payload -> the link is torn down ("Update the app on both phones", not retryable).

Any failure in 1 to 6 closes the link (`handleHelloFrame` -> `handlePeerDisconnected(... "Identity verification
failed", retryable=false)`, `:4059`). A second HELLO on an already-resolved link is ignored (`:4074`), but only after it has passed the checks above
(a byte-identical repeat fails the seen-signature check and closes the link). If another
link already resolved to the same node id, the newer link is closed (`:4088`).

### 6.1 Names

- Sender: `UTF-8(name)`, and if it is longer than **32 bytes** it is cut to its first 32 bytes
  (`copyOf(MAX_NAME_BYTES)`, `:4030`, `:4611`). The cut is by **bytes**, with no regard for code points, so it can
  end in the middle of a multi-byte character.
- Receiver: reads `nameLen` bytes (HELLO: `min(nameLen, remaining)`), decodes with Java `String(bytes, UTF_8)`.
  Java replaces a malformed or truncated sequence with U+FFFD; a truncated final character becomes one U+FFFD.
  The receiver does **not** re-apply the 32-byte limit and does not reject on it.
- HELLO only: an empty name is replaced by the 16-hex-digit node id (`:4072`). ROSTER does not do that.
- A Swift sender should cut on a Unicode scalar boundary so it never produces U+FFFD on Android. A Swift receiver
  must tolerate the cut: decode with a lossy UTF-8 decoder, never reject the peer.

## 7. Frame types

Direction column: who sends. "dst" is what the sender puts in `dstId`. All payloads below are the **inner**
payload (without the trailer); signed types carry the trailer after them. "exact N" means the receiver drops
any other length (`ignoring` + log); "min N" means longer is accepted.

| # | Name | Signed | dst | Payload |
|---|---|---|---|---|
| 1 | CONFIG | no | partner (1:1) or BROADCAST (group) | section 11 |
| 2 | FRAME | no | same | section 11 |
| 3 | AUDIO | no | same; or a single client for a GO-mixed frame | section 12 |
| 4 | CHAT | yes | BROADCAST (group chat) or a nodeId (direct) | UTF-8 text, 0..4096 bytes, no length prefix, no terminator. `String(payload, UTF_8)`. |
| 5 | MODE | yes | callee | exact 1: `CallMode` 1=video 2=audio 3=chat |
| 6 | AUDIO_CODEC | yes | same dst as audio | exact 1: 1=OPUS 2=PCM. Unknown id is ignored. |
| 7 | HELLO | yes | BROADCAST | section 6 |
| 8 | HANGUP | yes | call partner | empty |
| 9 | BUSY | yes | whoever sent MODE | empty = busy with another 1:1 call; or `[reason u8 =1][current u8][max u8]` (call full; only the first byte is required, `current`/`max` are read if present) |
| 10 | SUBSCRIBE | yes | current uplink, one hop | `[highCount u8][highCount * i64 srcId][lowCount u8][lowCount * i64 srcId]`. The low block is optional. Never forwarded. `count = 0` is a real "no video" value; absent is "everyone". |
| 11 | ROSTER | yes | BROADCAST, GO only | `[count u8]` then per member `[nodeId i64][pubkey 32][nameLen u8][name]`. Includes the GO itself. At most 255. A truncated roster is dropped whole; an entry whose pubkey does not hash to its nodeId is skipped and the rest are kept. Ignored by the GO itself. |
| 12 | CALL_INVITE | yes | BROADCAST (and unicast replay to a late joiner) | exact 9: `[mode u8: 1=audio 2=video][callId i64]` |
| 13 | CALL_ACCEPT | yes | the GO | exact 8: `[callId i64]` |
| 14 | CALL_LEAVE | yes | the GO | exact 8: `[callId i64]` |
| 15 | VAD | yes | the sender's uplink | **exact 4**: `[speaking u8: 0/1][energy u16 BE][counter u8]`. `counter` is a free-running send counter so that identical heartbeats get different signatures; the receiver reads only the length. Heartbeat 300 ms. Only a node with children acts on it. |
| 16 | SPEAKER | yes | BROADCAST, GO only | min 8: `[nodeId i64][pinned u8 optional]`. `nodeId = -3` means nobody. Sent as exactly 9. Ignored by the GO. |
| 17 | PARTICIPANTS | yes | BROADCAST, GO only | `[count u8][count * i64]`. Ignored by the GO. Ignored when not in a group call. |
| 18 | CAM | yes | client -> GO (request), GO -> BROADCAST (announcement) | exact 9: `[nodeId i64][on u8: 0/1]`. A request is dropped if `nodeId != srcId`. |
| 19 | CAM_DENIED | yes | the requester | empty |
| 20 | SOS | yes | BROADCAST | MeshLocation (section 9). `hasFix=0` and message `"CLEAR"` cancels. Re-sent every 30 s while active. |
| 21 | FIND_REQ | yes | one nodeId | MeshLocation with no fix (only `msgSeq` and `unixSeconds` matter) |
| 22 | FIND_RESP | yes | the requester | MeshLocation. One reply per requester per 10 s. |
| 23 | POSITION | yes | BROADCAST | MeshLocation. Every 30 s. |
| 24 | SOS_ACK | yes | the SOS sender | empty |
| 25 | STORE_FWD | yes | one hop or BROADCAST | section 10 |
| 26 | SF_ACK | yes | whoever handed us the STORE_FWD | min 16: `[msgId 16]` (UUID bytes: mostSignificantBits BE then leastSignificantBits BE) |
| 27 | GO_HEARTBEAT | yes | BROADCAST | empty, every 10 s from whoever believes it is the GO. Payload ignored. |
| 28 | ELECTION_STATUS | yes | BROADCAST | **3 bytes**: `[battery u8 0..100][visiblePeers u8][charging u8: 0/1]`. Every 10 s from every node. Receiver accepts min 2 (a 2-byte legacy payload reads `charging=false`). Verified against sender `MeshElection.kt:163-167` and receiver `:208-214`. The comment block in `OfflineMediaTransport.kt:504-508` that says 2 bytes is out of date. |
| 29 | KEYFRAME_REQUEST | yes | a srcId | empty. The target forces an IDR. |
| 30 | LINK_REPORT | yes | BROADCAST | `[rttToUplinkMs i64 (-1 = unknown)][count u8][count * ([nodeId i64][rssiDbm i8])]`. GO consumes. |
| 31 | LINK_PROBE | yes | current uplink, one hop | min 8: `[echoToken i64]` |
| 32 | LINK_PROBE_ACK | yes | requester | min 8: the token echoed back (the whole payload is echoed) |
| 33 | TREE_ASSIGN | yes | BROADCAST, GO only | `[genId i32][count u8]` then per node `[nodeId i64][parentNodeId i64 (Long.MIN_VALUE = GO)][ipv4 4][port u16]`. An all-zero ipv4 means unknown. A copy with `genId <= current` is ignored once a tree exists. |
| 34 | UPLINK_STATUS | yes | BROADCAST (GO acts on it) | min 9: `[actualParentNodeId i64][mode u8: 0=assigned 1=fallback to GO]` |
| 35 | PHRASE | yes | BROADCAST or a nodeId | **exact 5**: `[code u8][seq u32 BE]`. `code` indexes a fixed table of canned phrases (see `PhraseCode`, `OfflineMediaTransport.kt:257`); code 7 is reserved; an unknown code still decodes and is shown as "unknown message". No free text. |
| 36 | (VOICE_NOTE) | - | - | retired, number reserved. Never sent. If received it is signed-by-default, capped at 1092, and the dispatcher logs "unknown frame type" and skips it. |
| 37 | FRAME_TS | no | as 2 | section 11 |
| 38 | AUDIO_TS | no | as 3 | section 12 |
| 39 | CONFIG_LOW | no | BROADCAST | section 11 |
| 40 | FRAME_LOW | no | BROADCAST | section 11 |
| 41 | ATTACHMENT_META | yes | BROADCAST | section 13 |
| 42 | ATTACHMENT_REQUEST | yes | the original sender | min 16: `[msgId 16]` |
| 43 | ATTACHMENT_DATA | yes | the requester only | min 16: `[msgId 16][body ...]`, body up to 262144 bytes |

Numbers 44 and above: see section 19 (44 GROUP_KEY is defined; 45–50 are reserved). Any other number is treated as a signed type with a 1092-byte cap, verified, forwarded
by a relay, then dropped by the local dispatcher with a one-time log (`dispatchLocal`, `else` branch `:5531`).

### 7.1 Call setup in short

- 1:1: caller sends MODE to the callee; the callee accepts implicitly (starts sending) or answers BUSY. HANGUP ends.
  Each side announces its own audio codec with AUDIO_CODEC before its first AUDIO.
- Group: any member broadcasts CALL_INVITE; the GO is authoritative for the participant set. Members send
  CALL_ACCEPT / CALL_LEAVE to the GO; the GO broadcasts PARTICIPANTS and SPEAKER. A late joiner gets, unicast from
  the GO, CALL_INVITE, PARTICIPANTS, SPEAKER (if any), the sender's own last CONFIG, and a CAM(on) per live camera
  (`sendGroupCallStateTo`, `:3361`). Maximum 8 participants; the 9th gets BUSY `[1][current][8]`.
- Camera: `MAX_LIVE_CAMERAS` is derived from the GO's decoder probe (2..8); a CAM(on) beyond that gets CAM_DENIED.

## 8. Routing (`routeFrame`)

For every accepted frame (after section 3.1):

1. Verify (section 4). Reject / queued -> stop.
2. Types 37/38: strip the 8-byte capture timestamp, compute age (section 12.3), maybe drop as stale. Types 39/40 are
   renamed to 1/2 internally and flagged "low layer".
3. SOS family (20..23): duplicate check on `(srcId, type, msgSeq)` (see 9.2). STORE_FWD: duplicate check on `msgId`
   (section 10). Duplicates are dropped, including from forwarding.
4. Type 10 (SUBSCRIBE) is handled against the link it arrived on and never forwarded.
5. `dst == self` -> dispatch. `dst == BROADCAST` -> dispatch **and**, on the GO or a node with children, forward to
   all other links (except the one it came from) with `ttl-1`. Anything else -> forward unicast if allowed, else drop.
6. Types 4, 11, 20..26, 35 take a delayed, duplicate-suppressed relay path (`RELAY_SUPPRESSION_ALLOWLIST`,
   `:854`); the bytes on the wire are unchanged. Everything else is forwarded immediately.
7. Video (type 2 only) to a given downstream link is filtered by that link's SUBSCRIBE list.

A frame is never re-signed or re-encoded by a relay, except that a relay rewrites 2/3 <-> 37/38 per link
depending on that link's `CAP_FRAME_AGE`, and 39/40 only toward `CAP_SIMULCAST` links.

## 9. MeshLocation (types 20, 21, 22, 23)

Big-endian. Written only in v2; decoded as v1 or v2.

```
offset size field
0      1    payloadVersion   1 or 2 (anything else -> decode fails)
1      1    flags            bit0 hasFix, bit1 isMoving, bit2 batteryLow, bit3 isUpdate (A21: a flagged low-rate refresh after every known peer acked the SOS; an old decoder ignores bit3)
2      4    msgSeq           u32, per-sender monotonic, the dedupe key
6      4    latE7            i32 degrees*1e7   (written 0 when hasFix = 0)
10     4    lonE7            i32               (written 0 when hasFix = 0)
14     2    accuracyMeters   u16, 0xFFFF = unknown
16     2    altitudeMeters   i16, 0x8000 = unknown
18     1    batteryPercent   u8,  0xFF = unknown
19     4    unixSeconds      u32, when the fix was taken
23     1    messageLength    u8, 0..64
24     n    message          UTF-8, n = messageLength
---- v1 ends here: total 24+n ----
24+n   1    locTier          0 none, 1 GPS live, 2 GPS stale, 3 passive (other values decode as 0)
25+n   1    rssiToGo         reserved, always written 0xFF, never read
26+n   2    altitudeBaroM    i16, 0x8000 = unavailable
28+n   2    pressureHpaX10   u16 hPa*10, 0 = unavailable
30+n   1    headingDeg       u8: degrees/2 (0..179), 0xFF = unknown. Decoded as value*2.
31+n   1    speedCms         u8, capped 254, 0xFF = unknown
32+n   2    seqSinceBoot     u16
---- v2 total: 34+n, at most 98 ----
```

Rules:

- `decode`: needs at least 24 bytes; `messageLength > 64` or fewer bytes than declared -> null (frame dropped). A v2
  payload needs the full 10-byte extension or it is dropped. Bytes after the end are ignored. With `hasFix = 0` the
  coordinates are forced to 0 regardless of what arrived. A v1 payload decodes with `locTier = 1` if `hasFix` else
  `0`.
- `encode` truncates the message to 64 **bytes** (`copyOf(64)`), which can cut a multi-byte character (same
  behaviour as names in 6.1). Heading is written as `clamp(deg/2, 0..179)`.
- CLEAR convention: SOS with `hasFix = 0` and message exactly `"CLEAR"` ends the alert.
- SOS_ACK has no payload. FIND_REQ is a no-fix MeshLocation.

### 9.1 Timing

SOS: immediately, then every 30 s until cleared (`SOS_REPEAT_INTERVAL_MS`). POSITION: every 30 s
(`DEFAULT_POSITION_BROADCAST_INTERVAL_MS`). FIND_RESP rate limit: one per requester per 10 s.

### 9.2 Duplicate suppression

Key `(srcId, type, msgSeq)`, 5 minute lifetime, 128 entries (`MeshSosManager`, `DEDUPE_*`). Applies to types 20..23
only, not to 24. Computed on the verified, trailer-stripped payload.

## 10. STORE_FWD (type 25) and SF_ACK (type 26)

Outer frame: an ordinary signed frame. `srcId` is the node physically handing the message over (the "carrier"),
signed by the carrier's own key. Inner payload (`MeshCarrier.encode`):

```
0    16   msgId        UUID bytes (msb BE, lsb BE)
16   8    originId     i64  true originator
24   8    finalDstId   i64  node id or BROADCAST
32   1    innerType    type of the carried frame
33   4    createdUnix  u32
37   2    expiryMins   u16, 0 = never
39   1    hopCount     u8
40   2    innerLen     u16
42   n    inner        the carried payload
```

Total `42 + n`, wire max 4274 including the outer trailer (A1.3: room for a 68-byte inner trailer). `decode` returns null if shorter than 42 or if `innerLen`
exceeds what is left.

Behaviour on receipt (`MeshCarrier.handleStoreFwdFrame`): `hopCount > 8` -> dropped. If `finalDstId` is us or
BROADCAST, the inner frame is dispatched as if it had arrived live, with `srcId = originId` and `ttl = 8`, and an
SF_ACK (`[msgId 16]`, dst = the carrier) is sent back. For a BROADCAST message the receiver also queues it to carry
on, with `hopCount + 1`. Dedupe is by `msgId`, 30 minutes, 512 entries.

### 10.1 Inner signing

- **SOS family (types 20..23) carried inside STORE_FWD**: the inner payload must be the **original signed wire
  payload, trailer included** (`payload' = payload || ts || sig`). The receiver re-derives the signed material from
  `originId`, `finalDstId`, `innerType`, the trailer timestamp and the stripped payload, and verifies against the
  originator's pubkey (`MeshSigner.verifyCarried`). Differences from a live frame: **no replay window** (a carried
  SOS can be hours old); a payload shorter than 68 bytes is always rejected, regardless of `STRICT_SIGNING`; the
  seen-signature cache still applies; if the originator's pubkey is unknown the frame is queued and retried when
  the pubkey arrives (this works, unlike Q2, because the cache is written after the key lookup on this path). The
  age shown to the user is taken from the signed timestamp.
- **All other inner types (CHAT, PHRASE, ATTACHMENT_META, ...)**: the inner is the plain payload with **no trailer
  and no verification**. Only the outer frame's carrier signature is checked. See Q3.
- The outer STORE_FWD is itself signed with `dst` = the next hop or BROADCAST, like any other signed frame.

### 10.2 Signed inner, format v2 (A1.3)

Bit `0x80` of the on-wire `innerType` byte (offset 32 of the envelope) marks **signed-inner format v2**. The real type is
`innerType & 0x7F`. In v2 the inner is the **original signed wire payload for every carried type**
(`payload || timestamp || signature`, signed by the originator for `dst = finalDstId`, `type = innerType & 0x7F`) and the
receiver verifies it with `verifyCarried` (no replay window, pubkey lookup before the seen-signature record) before
dispatch. This now includes the originator's own SOS and carried CHAT, PHRASE and ATTACHMENT_META; it supersedes the
"no verification" bullet above and quirks Q3/Q4 for v2 senders. A bit-clear (v1) inner is no longer accepted (A1.8):
SOS-family v1 inners are still verified as before; other v1 inners are dropped and logged once per origin per minute (`ACCEPT_LEGACY_UNSIGNED_CARRIED = false`
in `MeshCarrier`).  The STORE_FWD cap grows by the 68-byte inner trailer (`42 + 4096 + 68`). Pre-v2 builds treat a flagged
type as unknown and ignore it.

Carried types in practice: CHAT (broadcast only), PHRASE, ATTACHMENT_META (24 h expiry), and SOS (expiry
`SOS_CARRY_EXPIRY_MINS`).

## 11. Video

### 11.1 CONFIG (1, 39) and FRAME (2, 40, 37)

- Codec: H.264 (AVC) from Android `MediaCodec` "video/avc". Output is **Annex-B**: NAL units separated by
  `00 00 00 01` start codes (3-byte `00 00 01` is also accepted on the receive side).
- **CONFIG payload** = the encoder's `CODEC_CONFIG` buffers concatenated in the order they were emitted, which on
  the devices seen is `00 00 00 01 <SPS> 00 00 00 01 <PPS>` as one blob. The receiver passes the whole
  concatenation as `csd-0` to its decoder (no separate `csd-1`). Sent **once per encoder lifetime**, immediately
  before the first FRAME after the encoder starts; sent again when the encoder is rebuilt (resolution tier change,
  camera toggle). It is also replayed (unicast) by the GO's late-join step. A receiver that already has a decoder
  for that `srcId` and receives a new CONFIG rebuilds the decoder (group calls only).
- **FRAME payload** = one access unit in Annex-B, exactly the bytes of one encoder output buffer (non-config):
  zero or more of AUD/SEI, then the slice NAL(s) of one picture. IDR frames contain a type-5 NAL; the encoder is
  asked for an IDR every 1 s (`KEY_I_FRAME_INTERVAL = 1`) and on request. SPS/PPS are **not** repeated in-band
  with IDRs by this code; a decoder needs the CONFIG.
- **IDR detection** (`PeerLink.frameCarriesIdr`, `RoutingTable.kt:147`, on a whole encoded frame from byte 23;
  `payloadCarriesIdr` on a bare payload): scan for `00 00 01` or `00 00 00 01`, take the following byte,
  `& 0x1F == 5`. Used only to decide which queued frame to evict under load and whether an over-age frame may
  still be kept; it never gates decode. The decoder accepts either start-code length; the encoder emits the
  4-byte form.
- No B-frames are assumed; frames are sent in decode order, one frame per envelope.
- Encoder settings, sender side: Surface input, default tier 1280x720 @ 30 fps, 2 000 000 bit/s; group ladder tiers
  640x360 @ 20 fps 700 kbit/s and 320x240 @ 15 fps 300 kbit/s; low layer (types 39/40, group calls above 4
  participants) 320x240 @ 15 fps 250 kbit/s. No `KEY_PROFILE`/`KEY_LEVEL` is set, so profile and level are whatever
  the device's default AVC encoder picks. A decoder must take size from the SPS, not from the table.
- A FRAME can be dropped anywhere on the path; there is no retransmission. After a drop the decoder recovers at the
  next IDR (up to 1 s), or sooner via KEYFRAME_REQUEST.

### 11.2 FRAME_TS (37) and the capture timestamp

```
payload = [captureMicros i64 BE] [the same bytes a FRAME (2) would carry]
```

`captureMicros = System.nanoTime() / 1000` on the **sender**: monotonic microseconds since an arbitrary point
(typically boot), not wall-clock, and unrelated between devices. It is stamped when the encoder output is handed to
`writeFrame`. It exists only to measure queueing delay: the receiver keeps a per-source baseline
(`offset = now - theirStamp` on the first frame, and again whenever the stamp goes backwards) and computes
`age = (now - theirStamp) - offset`. Frames older than 250 ms (video) or 200 ms (audio) are dropped before decode
and before forwarding, **except** an IDR that is at least as new as the last accepted IDR. A stamp is therefore
meaningful only as a delta between two frames from the same source. A payload shorter than 8 bytes is treated as
type 2/3 with the bytes as they are.

Sent only to links whose HELLO set `CAP_FRAME_AGE`. A receiver that did not advertise it only ever gets types 2
and 3.

### 11.3 Low layer (39, 40)

Same payload shapes as 1 and 2, no timestamp prefix and no age budget. CONFIG_LOW is broadcast to links with
`CAP_SIMULCAST`. FRAME_LOW goes only to links that listed this `srcId` in the **second** list of their SUBSCRIBE;
for the high layer, "no SUBSCRIBE ever received" means "send everything".

### 11.4 Orientation

What the code does today, exactly:

- There is **no rotation or orientation information anywhere on the wire**: no field in any frame, no rotation
  SEI, no `KEY_ROTATION`, no aspect hint. The sender never reads `SENSOR_ORIENTATION`, never sets a JPEG/recorder
  orientation, never applies a transform before the encoder (`OfflineMediaTransport.kt`: `startEncoderThenCamera
  :6066`, `startCaptureSession :6718`, request template `TEMPLATE_PREVIEW :6747`, `createVideoFormat("video/avc", WIDTH, HEIGHT)`).
  Camera2 delivers the sensor image into the encoder's input surface at the configured size with the camera's
  natural sensor orientation.
- Every encoder configuration in the code is **landscape-shaped** (width > height: 1280x720, 640x360, 320x240).
  Nothing configures a portrait-shaped (height > width) video.
- The call screens are locked to **portrait** (`android:screenOrientation="portrait"` in `AndroidManifest.xml`).
- The Android receiver decodes to a Surface, reads the decoder's output crop size (which comes from the SPS), and
  **letterboxes** the unrotated picture into its tile (`OfflineCallActivity.letterbox :5877`). It does not rotate.

What a receiver must therefore assume: the picture is upright exactly as decoded; apply no rotation; take
width/height from the SPS crop; letterbox, never crop or stretch; handle a size change when a new CONFIG arrives.
What a **sender** on iPhone should do to interoperate: produce an upright picture in the orientation the user
expects, with a landscape-shaped coded size, because that is what Android receivers display as-is.

UNRESOLVED: when a phone is held in portrait, does an Android sender's picture appear upright or sideways on the
receiver? The code does no compensation, so it depends on each device's camera sensor orientation and has to be
observed on hardware. An iPhone receiver should still display unrotated to match.

## 12. Audio

### 12.1 Format

- 16 kHz, mono, 16-bit, **20 ms per chunk** = 320 samples = **640 bytes** of PCM per chunk
  (`AUDIO_SAMPLE_RATE = 16000`, `AUDIO_CHUNK_BYTES = 640`, `OPUS_CHANNEL_COUNT = 1`).
- Codec per direction, announced by AUDIO_CODEC (type 6, 1 byte) **before that sender's first AUDIO**: `1 = OPUS`,
  `2 = PCM`. The two directions of one call may differ. A receiver with no AUDIO_CODEC from a sender assumes PCM
  (group calls).
- **OPUS**: one Opus packet per AUDIO frame (the raw packet, no Ogg, no length prefix), produced by the Android
  `audio/opus` MediaCodec encoder at 20 000 bit/s from one 640-byte chunk. The TOC byte inside the packet is the
  authority on frame size. UNRESOLVED: the code does not force a 20 ms frame duration on the platform encoder, so
  "one chunk -> one 20 ms packet" is the observed design, not a guarantee; a Swift decoder must take the duration
  from the TOC byte.
- **PCM** (fallback if the device has no Opus encoder): the raw 640-byte chunk, signed 16-bit **little-endian**
  (Android `AudioRecord` native order; `rmsEnergy` reads `lo | hi<<8`). UNRESOLVED: no explicit byte-order contract
  exists in the code; little-endian is what every supported (ARM) device produces.
- Group calls: a node sends AUDIO only while its voice-activity detector says it is speaking (300 ms hangover);
  VAD (type 15) frames carry the state. 1:1 calls send continuously.

### 12.2 OpusHead reconstruction (receiver side)

The Android decoder is configured by synthesising these three blobs; a Swift/libopus decoder can use the same
parameters directly:

```
csd-0  OpusHead, 19 bytes, little-endian:
       "OpusHead" (8 ASCII) | version = 1 | channels = 1 | preSkip = 0 (u16 LE)
       | inputSampleRate = 16000 (u32 LE) | outputGain = 0 (u16 LE) | mappingFamily = 0
csd-1  8 bytes, native order: codec delay in ns = 0
csd-2  8 bytes, native order: seek pre-roll in ns = 0
```

Decoder output sample rate is whatever the platform decoder reports (the code reads it from the output format);
treat the stream as 16 kHz mono.

### 12.3 AUDIO_TS (38)

`payload = [captureMicros i64 BE][same bytes as AUDIO]`, same meaning and rules as 11.2 (budget 200 ms).

### 12.4 GO-mixed audio

With 4 or more participants the GO stops relaying raw per-sender audio to most links and sends each client a
**unicast** AUDIO (type 3, `src` = GO, `dst` = that client) whose payload is:

```
[count u8][count * i64 speakerNodeId][opus packet ...]
```

This is distinguished from ordinary per-sender audio (always BROADCAST) by `dst == self` and `src == my uplink`
(`dispatchLocal :5410`). An iPhone joining a call above 3 participants has to handle this form.

## 13. ATTACHMENT_META (41)

```
0   16   msgId      UUID bytes
16  1    kind       1 VOICE, 2 IMAGE, 3 DOCUMENT, 4 LOCATION, 5 CONTACT
17  4    bodySize   i32 (0 for inline kinds LOCATION and CONTACT)
21  2    detailLen  u16
23  n    detail     by kind:
         VOICE:             [durationMs i32]
         IMAGE, DOCUMENT:   [len u16][filename UTF-8][len u16][mimeType UTF-8]
         LOCATION:          [latE7 i32][lonE7 i32]
         CONTACT:           [len u16][name UTF-8][len u16][phone UTF-8]
```

Decode needs at least 23 bytes and `detailLen` bytes remaining; a short string or detail returns null (dropped).
The fetch flow: META is broadcast (and carried for 24 h); the receiver later sends ATTACHMENT_REQUEST (`[msgId]`,
unicast to the original sender); the sender answers ATTACHMENT_DATA (`[msgId][body]`, unicast to the requester).
Body max 256 KiB. No chunking: the body is one frame. Voice notes are AAC in MP4 (`VOICE_NOTE_CODEC_AAC_MP4`),
max 30 s.

## 14. Election and tree messages

- GO_HEARTBEAT: every 10 s from whoever is the GO. A client treats 3 missed intervals (30 s) as "GO lost". If two
  nodes both claim GO, the one with the higher node id (signed compare) stands down.
- ELECTION_STATUS: section 7, type 28. Inputs to a deterministic election; no negotiation round trip.
- LINK_REPORT every 10 s, LINK_PROBE every 10 s. TREE_ASSIGN is only generated at 4 or more participants; below that
  the tree is flat (everyone's parent is the GO) and none of 30..34 changes behaviour. An iPhone may ignore 30..34 and
  stay a leaf; it must still tolerate receiving them (they are broadcast).

## 15. What a minimal iOS node must implement

To join as a leaf of an Android-hosted group and exchange chat, presence and location:

1. Frame codec (section 3) and the receive checks in the given order.
2. Ed25519 identity, node id, HELLO (section 6) with `caps = 0`, and verification of incoming HELLO.
3. Signing and verification (section 4), with a 512-entry signature cache and the 120 s window.
4. Pubkey learning from HELLO and ROSTER (11).
5. Types 4, 11, 20..24, 25/26 (if carrying), 35, 41..43 as needed; ignore the rest silently.
6. For calls: 5, 6, 8, 9, 1, 2, 3 for 1:1; 12..19 for group; 12.4 for mixed audio.

## 16. Compatibility behaviour to keep

- Unknown **types** are not an error: they are verified, forwarded by relays, and ignored locally.
- Extra trailing bytes are ignored where noted (HELLO, SUBSCRIBE high list, MeshLocation, ELECTION_STATUS, SPEAKER).
- Wrong **version** is the only thing that kills a link for protocol reasons, apart from failed HELLO and a negative
  length.

## 17. Known quirks (as the code behaves today)

Q1. **Stale comments**: the class doc at `OfflineMediaTransport.kt:138` describes VAD as 3 bytes (it is 4) and the
    type-28 comment at `:504` describes ELECTION_STATUS as 2 bytes (it is 3). The code is what this document uses.

Q2. **Frames queued for an unknown pubkey are never delivered.** `verifyIncoming` records the signature in the seen
    cache (step 3) *before* looking up the pubkey (step 4). When the pubkey arrives, the queued frame is replayed
    through `routeFrame`, hits the seen cache and is rejected as a replay. The carried path (section 10.1)
    deliberately orders these the other way round; the live path does not. Practical effect: a frame from an
    *indirect* peer (one learned only through ROSTER) that arrives before the roster is lost.

Q3. **Carried non-SOS frames are not authenticated.** The inner `originId` of a STORE_FWD carrying chat, phrase or
    attachment metadata is trusted as written; any node that can send a validly signed STORE_FWD can make a chat
    message appear to come from any other node. SOS-family inners are verified (10.1).

Q4. **A node's own SOS is queued for carrying without its signature trailer.** `MeshSosManager.broadcastSos`
    (`:306`) stores the plain MeshLocation in the carry queue, while the "I heard someone else's SOS" path
    (`cacheForCarry`, `:482`) stores the signed wire payload. A receiver verifying a STORE_FWD built from the
    first form always rejects it (`no_signature_trailer`, or a bad signature if the payload happens to be 68 bytes
    or longer). Only copies carried by a *mule* that heard the live signed SOS can verify.

Q5. **TTL is a signed byte.** `0x80..0xFF` are dropped as "ttl <= 0", not treated as large values.

Q6. **HELLO name length is trusted over the payload.** If `nameLen` exceeds what is left, the decoder takes
    `min(nameLen, remaining)` bytes, which swallows the capability byte (caps then reads as 0). ROSTER is stricter
    (a short entry makes the whole roster malformed).

Q7. **Oversize and TTL-0 frames are skipped with `skipBytes`**, a best-effort loop that stops if the stream returns 0
    skipped bytes; on a stream that stalls mid-skip the next header read starts in the middle of the old payload.

Q8. **A `SocketTimeoutException` in the middle of a frame is swallowed** (`:4706`), but the bytes already consumed by
    `readFully` are lost, so the next read starts mid-frame. Only affects TCP (BLE streams do not time out like
    this). In practice the 5 s timeout fires between frames.

Q9. **Seen-signature cache has no time limit**, only a 512-entry cap. A signature is rejected as a replay for as long
    as it stays among the last 512; after that, the 120 s window is the only protection.

Q10. **The window uses wall-clock time.** A phone whose clock is more than 120 s off drops every signed frame from
    others and has its own dropped. Android phones normally sync from the network; an iPhone should use
    `Date()`.

Q11. **Unsigned media is spoofable.** Any member can inject types 1, 2, 3, 37..40 with another node's `srcId`.

Q12. **ATTACHMENT_META encode** allocates a 535-byte detail buffer; a filename plus MIME type of more than about
    531 bytes would overflow it on the sender (`BufferOverflowException`). Receivers are unaffected.

Q13. **IDR scan on queued timestamped frames**: the eviction heuristic scans an encoded FRAME_TS from the first
    payload byte, which is the 8-byte capture timestamp, so a timestamp that happens to contain `00 00 01` can look
    like a start code. Effect is limited to which video frame is evicted under backpressure.

Q14. **Retired type 36** is still "signed by default" and capped at 1092 bytes; it is not rejected.

## 18. UNRESOLVED questions

1. Portrait handling of Android-sent video (section 11.4): is the picture upright or sideways at the receiver for
   a portrait-held phone? Depends on each camera's sensor orientation; the code does not compensate.
2. Opus packet duration (section 12.1): is every AUDIO frame exactly one 20 ms Opus packet on all devices? The code
   does not force a frame size on the platform encoder.
3. PCM byte order (section 12.1): the code never states it; little-endian is inferred from `rmsEnergy` and ARM.
4. Q2: is the queued-until-pubkey retry meant to work for live frames?
5. Q3: is the unauthenticated inner of carried CHAT/PHRASE/ATTACHMENT_META intended?
6. Q4: is the originator's own carried SOS meant to carry a signature trailer?
7. CONFIG with several `CODEC_CONFIG` buffers: the code concatenates them in emission order and the decoder gets
   them as one `csd-0`. It has only been observed as one SPS+PPS blob; a device that emitted them separately is not
   covered by anything here.
8. 1:1 calls and a new CONFIG mid-call: `dispatchLocal` appends a CONFIG to a pending list but only the group path
   rebuilds a decoder on a resolution change. Whether a 1:1 call can ever change resolution is not shown by the
   code (the ladder is driven by group participant counts).

## 19. Group payload encryption (B4) — types 44 and up

Wire version stays 3 and the 23-byte header is unchanged. **Vectors: `docs/vectors/groupcrypto-v1.json`** (generated by `GroupCryptoVectorsTest`).

### 19.1 Encrypted payload

```
payload' = nonce(12, random) || ChaCha20-Poly1305(groupKey[epoch], payload)      // ciphertext || 16-byte tag
AAD      = ver(1) || srcId(8 BE) || dstId(8 BE) || normalizedType(1)
```

- The AAD is the header **without `ttl` and `length`** (relays decrement `ttl`; `length` is derived) and with the type
  **normalised**: 37→2, 38→3, 39→1, 40→2 (relays rename media frames per link). So a frame opens at any hop.
- **Encrypt, then sign**: the 68-byte signature trailer (section 4) covers the ciphertext. A relay verifies and forwards
  without a key. Unsigned media (1, 2, 3, 37–40) are encrypted but carry no trailer (`ENCRYPT_MEDIA = true`).
- Plaintext (never encrypted) types: **7 HELLO, 44 GROUP_KEY, 45 GW_ANNOUNCE, 46 TWIN_LINK**. Everything else is encrypted.
- Every payload cap grows by 28 (nonce + tag) for encrypted types; STORE_FWD grows by 28 twice (its carried inner is encrypted too,
  then the outer frame). Section 5 / `wire-v3.json` list the caps BEFORE this overhead.
- A phone with no group key sends and accepts plaintext (legacy). Once it holds a key it drops any frame of an encrypted type
  that does not decrypt. The receiver tries the current epoch, then each of the previous 3 epochs (newest first) for 10 minutes after the rekey that retired it, so carried store-and-forward frames sent before a rekey still open. A sender always encrypts with the current epoch.
- Carried frames (section 10) stay encrypted at rest and in the queue: the carried inner is the encrypted-then-signed payload
  and is decrypted only at the destination, after `verifyCarried`.

### 19.2 GROUP_KEY (44) — signed, dst = one member

Payload = sealed box to the member's Ed25519 **mesh** key: `ephX25519(32) || nonce(12) || ChaCha20-Poly1305(key = HKDF-SHA256(
ECDH(eph, X25519(meshPub)), salt = ephPub||recipientX25519, info "ocp-mesh-seal-v1"), AAD = ephPub)`. `X25519(meshPub)` is the
birational Edwards→Montgomery map (`X25519Bridge`). Sealed plaintext: `[groupIdLen u8][groupId UTF-8][epoch u32 BE][key 32]`.

`groupId` = the admin's nodeId as 16 lower-case hex digits. A GROUP_KEY is only accepted when the verified sender IS that admin;
a newer epoch of the same group replaces the key, a different group's key only while this phone is joining.

The admin (the phone that created the group, i.e. the host whose QR was scanned) creates epoch 1 with 32 SecureRandom bytes, sends
GROUP_KEY to every member as soon as its link resolves, and issues **epoch+1 to all remaining members whenever a member leaves**.

### 19.3 Invites

- Host QR (JSON) adds `"ep": <epoch>` and `"gk": <base64 key32>` (the group key rides only the QR).
- DNS-SD TXT adds `pk=<base64url Ed25519 mesh pubkey>` (every phone). The host answers an invitee with `inv` (and `inv2`, the
  continuation when the base64 exceeds one 255-byte TXT entry; concatenate `inv`+`inv2`): a sealed box (19.2 construction) to
  `pk` containing `hostPub(32) || sig(64) || ssidLen||ssid || passLen||pass || gidLen||gid || epoch u32 || key32`,
  `sig = Ed25519(hostMesh, "ocp-invite-v1" || inviteePub || body)`. The signature binds the invite to one invitee and to the host's key.
  No other TXT field carries credentials.

### 19.4 Frame types 44–50 (this release defines 44; 45–50 are reserved here)

| # | Name | Signed | Encrypted |
|---|---|---|---|
| 44 | GROUP_KEY | yes | no (sealed box) |
| 45 | GW_ANNOUNCE | yes | no |
| 46 | TWIN_LINK | yes | no |
| 47 | TWIN_ROSTER | yes | yes |
| 48 | PTT_CTRL | yes | yes |
| 49 | PTT_AUDIO | no (like 1–3) | yes |
| 50 | BRIDGED_MSG | yes | yes |

### 19.5 Gateway and twin groups (B5) — types 45, 46, 47, 50

All four are signed. 45 and 46 are plaintext; 47 and 50 are group-key encrypted. Gateway vectors: the codecs are covered by `GatewayModelTest` / `GatewayWireTest` (no byte vectors: nothing there depends on a cipher).

- **45 GW_ANNOUNCE** (every 3 s, broadcast, only from phones that opted in; one immediate announce with `optIn = 0` when stopping): 4 bytes
  `[flags u8: 1 optIn, 2 uplink, 4 metered, 8 charging][battery u8 0..100][rttMs u16 BE, 0xFFFF = unknown]`. Every phone ranks the fresh announces
  (older than 6.5 s are ignored; worst-case silent failover 6.5 s + one 3 s election step = 9.5 s): eligible = optIn && uplink; score = unmetered (+1 000 000), charging (+100 000), battery×500, RTT bonus (≤1 000);
  ties → lowest nodeId; the first is ACTIVE, the second STANDBY; the current active keeps its seat unless beaten by more than 5 000.
- **46 TWIN_LINK**: `[linkIdLen u8][linkId][groupA 8][groupB 8][pubA 32][pubB 32][sigA 64][sigB 64]`; both signatures are Ed25519 by the admins' MESH
  keys over `"ocp-twin-v1|<linkId>|<groupA>|<groupB>"` (group ids are the admin nodeIds as 16 hex digits; each group id must equal SHA-256(pub)[0..8] of the key that
  signed for it). The pubkeys are an addition to the bare `{linkId, groupA, groupB, sigAdminA, sigAdminB}` so a member can verify without a directory lookup.
- **47 TWIN_ROSTER**: `[linkIdLen][linkId][remoteGroup 8][epoch u32][remoteGroupKey 32][count u8]` then per member
  `[nodeId 8][meshPub 32][accountPub 32][certIssued u32][certSig 64][unameLen u8][uname]`. A member is believable only if SHA-256(meshPub)[0..8] = nodeId and the
  account key signed `"ocp-device-v1|<meshPubHex>|<ocp>|<issued>"`. The remote group's KEY is included because frames tunneled across a link stay encrypted under their
  origin group's key; only OUR admin may update it (it learned it face to face on the link tokens).
- **50 BRIDGED_MSG**: the payload is the online `msg` envelope's UTF-8 JSON, **unchanged byte for byte** (≤ 64 KiB). The gateway uploads it as received; the addressee verifies
  and opens it like any online message. A gateway never signs as the author. The envelope is the one of `ocp-compat-v1` (Block S): `ts` in milliseconds, ct sealed with HKDF salt empty and AAD `ocp-msg-v1|<id>|<from>|<to>|<kind>`; vectors in `docs/vectors/android-msg-v1.json` and `pwa-msg-v1.json`. No mesh frame layout changed.
- **Tunnel** (`mesh_frame {linkId, frame}`): only types {4, 20–24, 35, 41–43, 48, 49, 50} and only broadcast or remote-addressed frames; never video/audio (1, 2, 3, 37–40);
  the tunnel costs 1 TTL (a frame with ttl ≤ 1 is not tunneled); a loop guard remembers every tunneled payload for 2 minutes so frames never ping-pong.

### 19.6 Live push-to-talk (B6) — types 48, 49

- **48 PTT_CTRL** (signed, encrypted), 19 bytes: `[channel 8 BE][op u8: 1 req, 2 grant, 3 deny, 4 release][holder nodeId 8][seq u16]`. `channel` = the group id (admin nodeId).
  A member sends `req` / `release` (holder = itself) to the group owner (GO); the GO broadcasts `grant` / `release`, or unicasts `deny`. One speaker per channel,
  30 s maximum per turn (the GO ends it). For a bridged group the active gateway forwards control to the server as `{type:"ptt", channel:"<16 hex>", op}` and
  rebroadcasts the server's answer as a PTT_CTRL it sends itself; receivers accept a decision from the GO **or the active gateway**, and the server's decision wins.
- **49 PTT_AUDIO** (**unsigned** like 1–3, encrypted): `[seq u16 BE][Opus 20 ms @ 16 kHz mono, 16 kbps]`; the speaker is the frame's srcId. Listeners hold ~200 ms (10 frames)
  in a jitter buffer ordered by the wrapping 16-bit seq. PTT never uses `mesh_frame` tunneling; the server channel carries it: binary WS frame `[0x50][channel 8][seq 2][Opus]`.

### 19.7 Acknowledged mesh chat (A20) — types 51, 52

TYPE_CHAT (4) carries bare text and has no id, so duplicates could only be detected by (sender, signed second, body hash) and a
specific message could not be acknowledged. Two new types fix that. Type 4 is unchanged and still received.

| type | name | dst | payload (before group encryption and the signature trailer) |
|---|---|---|---|
| 51 | CHAT_MSG | BROADCAST (group thread) or one node (1:1) | `msgId` 16 bytes (random) ‖ UTF-8 text, text ≤ 4096 bytes |
| 52 | CHAT_ACK | the origin of the message | `msgId` 16 bytes |

Both are signed and group-encrypted like every type ≥ 4 (no change to `UNSIGNED_TYPES`). Rules:

- The receiver dedupes ONLY by `msgId` (the same text twice is two messages) and answers every copy, new or duplicate, with CHAT_ACK.
- The sender resends CHAT_MSG as a unicast to each owed peer that has not acked, after 2 s, 4 s, 8 s … capped at 60 s, until acked or 24 h;
  a peer that connects later gets everything it has not acked immediately. A group message is also queued in the carrier (inner type 51).
- A 1:1 message is *delivered* when its peer acks; a group message when the first peer acks (the ack count is shown).
- A peer that does not know 51/52 skips them as unknown types (it will not show messages from this release; send type 4 for old peers is NOT done, to avoid double display).

### 19.8 SOS episode id and update policy (A27)

TYPE_SOS payload (MeshLocation v2) may carry 8 extra bytes AFTER the v2 extension block: `sosId` (u64 BE, non-zero = the high 64 bits of the
sender's carrier msgId for this SOS episode). It is the same on every live, update-flagged and carried copy. Decoders that stop after the
extension (older builds) ignore it. Receivers keep a persisted set of `(sender, sosId)` they alerted on (6 h): the first sight is an alert
(sound + vibration), every later frame with that id is a silent in-place update, also after a restart. A frame for an episode already
CLEARED is ignored. Senders repeat un-flagged every 30 s only until every known peer acked; afterwards they send a flagged (bit3) update
only when the position moved > 25 m (not sooner than 60 s after the previous frame) or 120 s passed. Cancel broadcasts CLEAR and stops it all.
