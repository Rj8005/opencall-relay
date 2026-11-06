# OCP session layer, version 1, and the role split

Status: investigation. Part 1 describes what the Android code does today. Parts 2 to 4 are a proposal. Nothing in
the code was changed to write this. Evidence is `file:line` as of the commit that adds this file. `OMT` means
`app/src/main/java/com/opencall/relay/offline/OfflineMediaTransport.kt`; other files are named in full.

Frame layouts, signing and limits are in `docs/ocp-wire-v3.md`; this document does not repeat them. It covers who
sends each frame, who acts on it, what state is kept, and the timers.

Wi-Fi/IP-specific items are marked **[WIFI]**.

---

## 0. The one structural fact

A device is either a group owner ("GO") or not, decided once when the transport is built: `isGroupOwner` is a
`val` constructor parameter (`OMT:192`), taken from the Wi-Fi Direct connection info
(`OfflineCallActivity.kt:6729-6731`). It is read about 50 times in `OMT`. The GO is three things at once:

1. the TCP **acceptor**: it listens on port 8889 (`startAsServer`, `OMT:3862`) while clients dial it
   (`startAsClient`, `OMT:3899`) **[WIFI]**;
2. the **router/relay hub**: it forwards by `dstId` and floods broadcasts (`routeFrame`, `OMT:4844`);
3. the **coordinator**: it owns the roster, the call's participant set, camera slots, speaker choice, the audio mix,
   the tree, and the election (sections 1.3 to 1.12).

A plain client has exactly one link, its uplink, and `uplinkNodeId()` is `parentNodeId` (`OMT:2819`).
`hasChildren()` (`OMT:2830`) generalises "I forward for others" to non-GO nodes: it is true when any direct link is
not the parent. Every `isGroupOwner || hasChildren()` gate (`OMT:4966`, `OMT:4984`, `OMT:5923`) exists so a relay in
the Wi-Fi tree can forward and mix for its subtree.

## 1. As implemented today

### 1.1 Link admission and HELLO

| | |
|---|---|
| Who | Acceptor side: `runAcceptLoop` (`OMT:3886`) accepts every socket **[WIFI]**; dialler side: `startAsClient` (10 tries, 500 ms apart, `OMT:418-419`, `:3903-3917`) **[WIFI]**. |
| Frames | HELLO (7), both directions, sent by `startPeerLink` immediately (`OMT:4021`). |
| Receiver acts | `handleHelloFrame` (`OMT:4058`): `verifyHello` (`MeshSigner.kt:478`), version check (`:4064`), duplicate-node-id check keeps the first link (`:4088`), sets the link's id/name/caps (`:4095-4102`), registers it in the routing table (`:4104`). |
| State | `RoutingTable` peers by node id (`RoutingTable.kt`, `peers`), verified pubkeys (`putVerifiedPubkey`), `knownNames` (`OMT:4105`), `PeerTrustStore` (persisted trust, TOFU vs QR-verified), `pubkeys.json` (`MeshSigner.kt:629`). |
| On GO after HELLO | `carrier.offerTo(peerId)` (`:4135`), `broadcastRoster()` (`:4138`), `sendGroupCallStateTo` (`:4141`), `nodeDialAddress[peerId]` **[WIFI]** (`:4146`), `maybeRebuildTree("join")` (`:4147`). On a client after HELLO: first outbound link becomes `parentNodeId` and `goNodeId` (`:4113-4125`). |
| Admission | **There is no link-count limit in the transport.** `handleNewConnection` (`OMT:3972-3989`) and `startPeerLink` (`:3993`) accept unconditionally. The only caps are the group-call participant cap (1.4) and what Wi-Fi Direct itself allows. A GO can refuse one peer after the fact with `declineIncomingPeer` (`:3659`), which is a plain disconnect. Frames from a link that has not completed HELLO are dropped (`:4699`). |
| Trust | Pubkey accepted only if `SHA-256(pub)[0..8] == nodeId`; a pubkey that contradicts a QR-verified record is refused (`MeshSigner.kt:593-612`). Names are display-only. |
| Timers | socket read timeout 5 s **[WIFI]** (`OMT:1102`); see 1.13 for loss handling. |

### 1.2 ROSTER (11)

Sender: the GO only, on every join and leave (`broadcastRoster`, `OMT:4549`; calls at `:4138`, `:3696`).
Payload: GO plus every direct link, each with its pubkey (`encodeRoster`, `:4592`, `RoutingTable.roster :474`).
Receiver: clients (`handleRosterFrame`, `:4620`) record each verified pubkey, update `knownNames`, diff against
`previousRosterIds` to mark lost contacts in the ledger (`:4575`), and call the UI. The GO ignores inbound rosters
(`:4621`). The roster is the only way an indirect peer's pubkey is learned (`:4584-4591`). State: `previousRosterIds`
(`:4572`).

### 1.3 1:1 calls: MODE (5), BUSY (9), HANGUP (8), AUDIO_CODEC (6)

Caller: `placeCall` (`OMT:2751`) takes the local call slot (`tryBeginCall`, `:2786`, fails if a group call or a
different 1:1 call is active), sends MODE to the callee, starts its own senders. Callee: `handleModeFrame`
(`:5564`) accepts implicitly if it can take the slot, else replies BUSY (`:5581`). Caller on BUSY: ends its local
call state (`handleBusyFrame`, `:5615-5619`). HANGUP ends both (`endCall :2772`, `handleHangupFrame :5622`).
Media frames from anyone except `activeCallPeerId` are dropped (`acceptMediaFrame`, `:5546`).
State: `activeCallPeerId`, `pendingOutgoingCallPeerId`, `resolvedMode`, `callActive`. The GO forwards the frames by
`dstId` and never decodes (`routeFrame`, `:4979-4997`). Nothing is arbitrated by the GO.

### 1.4 Group call: CALL_INVITE (12), CALL_ACCEPT (13), CALL_LEAVE (14), PARTICIPANTS (17)

| Step | Who / where |
|---|---|
| Start | Any member: `startGroupCall` (`OMT:2879`) picks a random 64-bit `callId`, takes the local call slot, **broadcasts** INVITE, starts a 45 s ringing timer (`scheduleRingingTimeout :2942`, constant `:1042`). The GO as initiator adds itself (`:2892`); a client only sets its own local view (`:2899`). |
| GO registers | `handleCallInviteFrame` (`:5647`): on the GO, `tryBeginGroupCall` (`:2865`), starts the mixer, adds the **inviter** as participant, starts its own ringing timer. Every receiver stores `pendingInvite` and tells the UI. Duplicate invite for the same `callId` is ignored (`:5657`). |
| Join | `acceptGroupCall` (`:2956`): GO adds itself; a client sends ACCEPT **to its uplink** (`:2974`). The GO's `handleCallAcceptFrame` (`:5678`) checks `callId` and calls `addGroupCallParticipant` (`:3066`). |
| Admission / BUSY | `addGroupCallParticipant`: atomic under `synchronized(gc.participants)`; already-in -> no-op; `size >= 8` -> FULL (`MAX_GROUP_PARTICIPANTS = 8`, `:959`, `:3085`); the GO unicasts BUSY `[1][current][8]` to the rejected joiner (`:3112-3118`); the joiner's `handleBusyFrame` ends its call attempt (`:5597-5613`). A successful add -> `evaluateGroupCallAfterChange` (`:3162`). |
| Leave | `leaveGroupCall` (`:2990`): client sends LEAVE to uplink; GO's `handleCallLeaveFrame` (`:5693`) -> `removeGroupCallParticipant` (`:3130`), which frees the camera slot, decoders, csd cache and clears the speaker if it was them. A mesh disconnect does the same (`:3695`). |
| Broadcast | After any change the GO broadcasts PARTICIPANTS (`broadcastParticipants`, `:3177`). A client receiving a list that lacks itself ends its call (`:5749`); once the call has reached 2 participants and drops below 2 everyone ends it (`established`, `:5758`); the GO ends it the same way (`:3162`). |
| Late join | When a HELLO resolves on the GO, it unicasts INVITE, PARTICIPANTS, SPEAKER, its own last CONFIG and a CAM(on) per live camera (`sendGroupCallStateTo`, `:3361`). |
| State | `GroupCallState` (`:383`): `participants`, `activeSpeakerId`, `pinnedId`, `established`, `camStates`; `joinSequence` (join ordinals, `:3092`); on every node, but only the GO's copy is authoritative (`:370-373`). |
| Ladder | Every node derives its encoder tier from the participant count it sees (`applyResolutionLadder`, `:6023`): tiers 640x360/20/700k above 8 and 320x240/15/300k above 20 (`LADDER_TIER*_MAX`, `:1092-1094`). Since the cap is 8, only tier 1 applies today. |

### 1.5 VAD (15) and SPEAKER (16) arbitration

Sender: every participant's audio thread runs an adaptive-noise-floor VAD (`OMT:6363-6403`). It sends VAD to its
uplink on a state change and every 300 ms (`VAD_HEARTBEAT_MS`, `:1052`; `sendVad`, `:6468`). The GO updates its own
state directly (`:6399`). Receivers: only a node with children acts (`handleVadFrame`, `:5706`, `:5713`), feeding
`GroupCallMixer.updateVad` (`GroupCallMixer.kt:60-66`), which ranks speaking, non-stale (1500 ms,
`GroupCallMixer.kt:43`) participants by energy, top 3 (`:38`). On a change the GO's `onRawActiveSpeakersChanged`
(`OMT:5938`) debounces: a *different* leader must lead continuously for 2 s (`ACTIVE_SPEAKER_DEBOUNCE_MS`, `:1059`),
a null tick does not reset the timer, a pin overrides (`requestPin :3010`, GO-and-initiator only, `canPin :3029`).
Then it applies locally and broadcasts SPEAKER (`:5984-5985`). A client's `handleSpeakerFrame` (`:5730`) only
updates highlight state (`applySpeakerChange :5986`), which also stamps `lastSpokeAtMs` used by the tile budget
(`:5999`). SPEAKER controls highlighting only; video is per-participant (`:5977-5985`).

### 1.6 CAM (18) and CAM_DENIED (19)

A client asks by sending CAM `[its id][on]` to its uplink (`setGroupCallCameraOn`, `:3268`, send at `:3301`) and
starts the camera only when the GO's CAM broadcast for itself arrives (`handleCamBroadcastFrame`, `:3341`). The GO
(`handleCamRequestFrame`, `:3316`) checks `payload node id == srcId` (`:3324`), call mode is video (`:3327`),
`camSlotAvailable` (`:3199`: already on, or live cameras < `maxLiveCameras`), then `applyCamState` (`:3212`) and
broadcasts CAM (`broadcastCam :3235`), otherwise unicasts CAM_DENIED (`:3330`). Turning off is never denied.
`maxLiveCameras` = the GO's own decoder probe minus 1, clamped 2..8 (`deriveMaxLiveCameras :809`,
`initTileBudget :6892`, field `:1977`); `tileBudget` is the same probe clamped 2..8 and is per device (`:808`).
State: `GroupCallState.camStates`, `groupCallCameraPending`.

### 1.7 SUBSCRIBE (10) and per-link video filtering

Receiver-side budget: every device runs `evaluateTileBudget` (`OMT:7155`, called at most once a second from the
video path, `maybeEvaluateTileBudget :7100`, interval `:1033`). It ranks camera-on peers (pin, active speaker, most
recently spoke, join order) and takes the top `tileBudget`. With more than 4 participants
(`SIMULCAST_PARTICIPANT_THRESHOLD`, `:986`) it splits the wanted set into HIGH (pin + speaker) and LOW (rest)
(`splitHighLow`, `:832`). It sends the sets to its uplink only when they changed (`maybeSendVideoSubscription`,
`:7046`; one hop, never forwarded `:4932`). A decoder swap is at most one peer per tick and not within 3 s of the
last swap (`TILE_SWAP_HYSTERESIS_MS`, `:1035`).
Forwarder side: `handleSubscribeFrame` (`:5091`) stores `videoSubscription` / `videoSubscriptionLow` on the link
(`RoutingTable.kt:195-204`). `forwardBroadcast` (`:5140`) sends TYPE_FRAME only to links whose HIGH set contains the
`srcId` (null = everyone, `:5198-5203`); the LOW branch (`:5168-5185`) sends 39/40 only to `CAP_SIMULCAST` links,
FRAME_LOW only if the srcId is in that link's LOW set (null = nobody). CONFIG/CONFIG_LOW and audio are never
filtered. Encoder side: the low encoder runs only when the sender's own camera is on and participants > 4
(`shouldRunLowEncoder :6104`, `maybeToggleLowEncoder :7121`).

### 1.8 Audio forwarding and mixing

Default (below 4 participants): every sender broadcasts raw TYPE_AUDIO; the GO floods it (`forwardBroadcast`) and
every receiver decodes each sender separately and mixes locally (`dispatchLocal :5414-5457`).
At 4 or more participants (`GO_MIX_PARTICIPANT_THRESHOLD = 4`, `:979`), a node that has children and a call runs
`tickGoMix` every 20 ms (`:7820`, `GO_MIX_TICK_MS :1014`): it picks up to 3 speakers (seeded immediately on
crossing, then re-evaluated every 500 ms with a 1.5 s hold, `MIX_SPEAKER_*` `:1015-1016`, `seedMixSpeakers :959`),
uses PCM no older than 100 ms (`GROUP_AUDIO_STALE_MS :1124`), builds one full mix plus one mix-minus per speaker
(at most 4 Opus encodes) and unicasts them `[count][ids][opus]` (`buildGoMixPayload :8035`) to every link that is not
the parent and not a speaker (`:7886-7911`). Raw audio relay downward/sideways is suppressed only once the mix is
*live* (`goMixLive`, `isGoMixReplacingBroadcastAudio :5219`, `forwardBroadcast :5199`); a node always still relays
raw audio **up** to its parent. The mix flips off the moment eligibility is lost (`:7829-7843`). A client with a
GO-mixed frame (`dst == self`, `src == uplink`) decodes it with one persistent decoder (`:5410`).

### 1.9 KEYFRAME_REQUEST (29)

Sent unicast to a source by a receiver whose decoder was just (re)configured late (`configureGroupDecoder
requestKeyframeAfter`, `OMT:7292-7294`, tile swap `:7211`). The target's `dispatchLocal` calls `requestKeyFrame()`
(`:5525`, `:6190`). No state, no timer, no rate limit.

### 1.10 LINK_REPORT (30), LINK_PROBE (31/32), TREE_ASSIGN (33), UPLINK_STATUS (34) [WIFI]

- Tickers: every node sends LINK_REPORT and LINK_PROBE every 10 s (`startLinkTickers :4506`, `:999`); the GO sends
  neither (`:4455`, `:4479`).
- LINK_REPORT: `[rttToUplink][BLE neighbours + RSSI]` (`buildLinkReportPayload :4439`) -> GO stores
  `rttToUplinkByNode`, `bleRssiByNodePair`, `lastLinkReportAtMs` (`handleLinkReportFrame :4459`). RSSI comes from the
  BLE beacon scan, not from the link.
- LINK_PROBE to the uplink, answered by the uplink (`:4476-4500`); the round trip is the RTT.
- Tree: GO only, `maybeRebuildTree` (`:4273`) on join, leave or UPLINK_STATUS, with a 5 s cooldown (`:998`).
  `computeTree` (`:4206`): fewer than 4 other members -> everyone's parent is the GO. Otherwise, worst RTT first,
  each node picks the shallowest candidate with depth <= 2 (`TREE_MAX_DEPTH :996`), fan-out < 3
  (`TREE_FANOUT_CAP :995`) and a measurably better link (`linkQualifies :4251`: BLE RSSI > RSSI-to-GO + 10 dB, else
  lower RTT). Result broadcast as TREE_ASSIGN with each node's **IPv4 and port** (`buildTreeAssignPayload :4311`)
  **[WIFI]**; every node applies it if its `genId` is newer (`handleTreeAssignFrame :4330`, `applyTreeAssignment
  :4360`).
- Reparenting: a non-GO whose assigned parent differs from its actual one dials the new parent by IP
  (`reassignParentIfNeeded :4396`, `dialNewParent :4413`) **[WIFI]** make-before-break: the old link stays until the
  new link's HELLO resolves (`promotePendingParent :4158`), abandoned after 10 s (`:4429`). A node that gains
  children binds its own port-8889 listener (`ensureRelayServerStarted :4528`) **[WIFI]**.
- UPLINK_STATUS `[actualParent][mode 0/1]` is broadcast after a parent change or a failed dial (`:4175`, `:4427`);
  the GO only uses it as a trigger to rebuild (`handleUplinkStatusFrame :4193`).
- State: `treeParentOf`, `treeGenId`, `nodeDialAddress`, `treeAssignedAddress`, `assignedParentId`, `parentNodeId`,
  `pendingParentLink`, `goNodeId`.

### 1.11 GO_HEARTBEAT (27), ELECTION_STATUS (28), handover

`MeshElection.kt`: the GO broadcasts GO_HEARTBEAT every 10 s (`:80`, `:146-157`); every node broadcasts
ELECTION_STATUS (battery, visible peers, charging) every 10 s (`:160-170`). A non-GO that hears no heartbeat for 30 s
(3 x 10 s, `:83-84`; watchdog every 5 s) fires `onGoLost` (`:172-190`). `runElection` (`:223`) scores every known
node `battery/10*1000 + peers*10 + (charging ? 400 : 0)` (`scoreFor :93`) and picks the highest, ties to the lowest
signed node id; every survivor computes the same winner from its own table (`:226-239`). Split-brain: a GO that
hears another GO's heartbeat stands down if its node id is the **higher** one (`:193-203`).
What the app does with the result is **[WIFI]** and in `OfflineCallActivity` (`:8053-8100`): the winner tears down
the transport and creates a new Wi-Fi Direct group, then auto-invites everyone (`becomeNewGoAfterElection`,
`autoInviteDuringElection`); the others tear down their transport, start discovery and wait to be invited, after a
stagger of `rank x 2 s` (`handleElectionResult :8067`). A **new** `OfflineMediaTransport` is built for the new group,
so the call state (`groupCall`, camera and speaker state) is discarded; the carry queue and the position ledger are
process-wide singletons and survive (`:8091-8093`).

### 1.12 SOS (20), SOS_ACK (24), FIND (21/22), POSITION (23)

Payload: MeshLocation (wire spec section 9). Senders: `MeshSosManager` (`broadcastSos :292`, repeat 30 s
`SOS_REPEAT_INTERVAL_MS :117`; POSITION 30 s `startPositionBroadcasts :495`, 60 s in beacon mode; FIND_REQ/RESP
`sendFindRequest :581`, `handleFindRequestFrame :592`, rate limit 10 s `:119`). Receivers: every node dedupes on
`(srcId, type, msgSeq)` for 5 minutes, 128 entries (`checkAndRecordDuplicate :226`, `:120-121`), in `routeFrame`
before forwarding (`OMT:4894`); an SOS is also cached for carrying (`cacheForCarry`, `OMT:4922`); each receiver
sends SOS_ACK to the sender (`MeshSosManager.kt:395`). Flooding is the broadcast flood of 1.14, but through the
relay-suppression path: SOS/SOS_ACK/FIND_REQ and a PHRASE with code 6 are *urgent* and forwarded at once
(`isUrgentRelayFrame :891`); everything else on the allowlist (`:854`) is deferred by
`800 ms x (1.05 - score) x (0.5 + rand)` where score is battery/100 (+0.4 when charging), unless the settings gates
say never (`relayDelayMs :903`), and is cancelled if `RELAY_K_SUPPRESS = 2` duplicates are heard first
(`scheduleAllowlistedForward :4779`, `:860`); a GO that knows the sender's BLE neighbours are a subset of its own
does not forward at all (`neighborsCoveredBy :4749`). Duplicate cache: 512 entries, 10 min (`:861-862`). All
deferrals are cancelled on any link loss (`cancelAllPendingRelayDeferrals :4835`). SOS drives alarms only if live or
verified-recent (`MeshSosManager.handleSosFrame :331`).

### 1.13 STORE_FWD (25), SF_ACK (26), PHRASE (35), attachments (41-43)

- Carry queue: `MeshCarrier` (200 messages, 1.5 MB, `MeshCarrier.kt:82-91`); `offerTo(peer)` on every newly
  resolved link (`OMT:4135`) sends every message that peer has not acknowledged; SF_ACK removes a unicast
  message, a broadcast stays until expiry; a receiver of a broadcast becomes a mule too with `hopCount + 1`, limit 8
  (`handleStoreFwdFrame :397`). Dedupe by `msgId` 30 min, 512 entries (`MeshCarrier.kt:92-93`).
- PHRASE: `sendPhrase` (`OMT:2488`) sends live and also queues for carry, pre-seeded with the current roster as
  already-delivered (`:2496-2515`). Receiver `handlePhraseFrame :2528`.
- Chat: same pattern for broadcast (`enqueueChatSend :2441`); direct chat is live only.
- Attachments: META is broadcast live and carried 24 h; REQUEST and DATA are unicast, never carried
  (`sendAttachment :2604`, `requestAttachment :2672`, handlers `:2686-2740`). Only the original sender can answer.

### 1.14 Routing, TTL and signature policy (the "router")

`routeFrame` (`OMT:4844`): verify (`:4861`), age drop (`:4878`), SOS/carrier dedupe (`:4894-4907`), SUBSCRIBE
handling (`:4932`), then `dst == self` -> dispatch; `dst == BROADCAST` -> dispatch and, if GO or has children,
forward to all other links with `ttl-1` (`forwardBroadcast :5140`); other `dst` -> `forwardUnicast :5258`
(`nextHopFor :5233`: direct neighbour, else the child whose subtree owns it, else the parent) or drop. The router
verifies everything and forwards the **original** payload with the original trailer. TTL: 6 broadcast, 8 unicast
(`:1061`, `:1068`). Per-link outbound queues have three lanes: control (never dropped, 128), audio (never dropped,
10 chunks), video (8 frames, oldest non-IDR evicted above 5; `PeerLink`, `RoutingTable.kt:330-380`;
policy `LinkPolicy.kt`).

### 1.15 Link loss and reconnect

- Any write failure or read error: `handlePeerDisconnected` (`OMT:3672`). Removes the link, ends a 1:1 call with that
  peer, and on the GO removes them from the group call (`:3695`), rebroadcasts the roster (`:3696`) and rebuilds the
  tree (`:3697`).
- A **client** that loses its parent clears `parentNodeId` and calls `attemptClientReconnect` (`:3734`): up to 5
  tries, 2 s apart (`RECONNECT_RETRIES`, `RECONNECT_RETRY_DELAY_MS`, `:424-425`), **[WIFI]** only while the Wi-Fi
  Direct group is still formed (`isGroupFormed`), to the GO's IP. Then `handleMeshSessionLost` (`:3645`) tears down
  the whole session. A *non-retryable* reason (wrong version, failed HELLO) skips the retries (`:3713-3715`).
- Video backpressure: a link whose video lane stays above 60 % for `backpressureMs` (10 s on TCP) marks that peer
  "unreachable" in the UI only; the socket is untouched (`handleSustainedBackpressure :2026`).
- A client never retries a *different* host; the election (1.11) is the only host-loss path.

## 2. Proposed role split

The goal is that none of these roles depend on how the links were obtained (TCP accept, BLE L2CAP, ...), and that a
node can hold several. Everything here is a re-cut of existing behaviour; no new frame types.

### 2.1 ACCEPTOR (transport only)

- Responsibility: obtain byte streams, enforce a **link count limit**, present each as a `LinkStreams`
  (`link/LinkStreams.kt`) with a `LinkClass`; run the secure handshake where the link class needs it (BLE);
  report link up/down. It knows nothing about frames beyond handing the stream to the router. Today:
  `runAcceptLoop`, `startAsServer`, `startAsClient`, `handleNewConnection`, `adoptPeerStreams` (`OMT:3886`,
  `:3862`, `:3899`, `:3972`, `:3942`) and `BleLinkManager` for BLE.
- Consumes: nothing on the wire. Produces: `LinkUp(streams, outbound)`, `LinkDown(reason)`.
- State: set of links with class, outbound flag, count and capacity; `LinkPolicy` per link.
- New rule needed: capacity. Today it is implicit (Wi-Fi Direct and the 8-participant call cap). A Bluetooth host
  has a hard maximum (7 in `BleLinkManager`), so the Acceptor reports `full` and `slotsFree` itself.

### 2.2 ROUTER

- Responsibility: per-link read loop and the checks of wire spec 3.1; HELLO handling and identity; signature
  policy (verify all signed types, 120 s window, 512-entry seen cache, queue pending pubkeys); forwarding by `dstId`
  (`nextHopFor`); broadcast flood with `ttl-1`, never back to the arrival link; the SOS-family and STORE_FWD
  duplicate checks; relay suppression for the allowlist; per-link subscription filter and CAP-based rewriting
  (37/38, 39/40); per-link priority queues and backpressure.
- Consumes: every frame. Dispatches to the local Member/Coordinator by type. Handles itself: HELLO (7), SUBSCRIBE
  (10), and the plumbing of 25/26 if it carries.
- Produces: forwarded frames; HELLO on every new link; nothing else.
- State: routing table (`nodeId -> link`, plus `nextHop` for indirect ids), verified pubkeys, seen-signature cache,
  pending-pubkey queue, SOS dedupe cache, carrier dedupe cache, relay dedupe cache and deferrals, per-link
  `videoSubscription`, `videoSubscriptionLow`, `supportsFrameAge`, `supportsSimulcast`, queues.
- A node is a Router whenever it has more than one link or is the GO. A leaf with one link still runs the receive
  half (verify, dispatch) but never forwards (`hasChildren()` false).

### 2.3 COORDINATOR (the "host" brain)

- Responsibility: the session's single authority. Roster (and pubkey distribution); call admission and the
  participant cap; CALL_INVITE registration; PARTICIPANTS; VAD ranking and the 2 s speaker debounce, SPEAKER; camera
  slots (CAM, CAM_DENIED); audio mixing; ladder tier (derived, not sent); late-join replay; GO_HEARTBEAT; election
  inputs and (new) handover; tree computation (Wi-Fi only).
- Consumes: HELLO results (from the Router), CALL_INVITE, CALL_ACCEPT, CALL_LEAVE, VAD, CAM, LINK_REPORT,
  UPLINK_STATUS, ELECTION_STATUS, GO_HEARTBEAT (split-brain), and link-down events.
- Produces: ROSTER, PARTICIPANTS, SPEAKER, CAM (broadcast), CAM_DENIED, BUSY (call-full), CALL_INVITE replay,
  mixed AUDIO, GO_HEARTBEAT, TREE_ASSIGN, plus SOS_ACK is *not* Coordinator (it is Member).
- State: `GroupCallState` (participants in join order, speaker, pin, established, cam states); join ordinals;
  max live cameras; mixer VAD table; mix speakers and hysteresis; ringing timer; election score table; tree maps.
- Rule today: exactly one Coordinator per mesh. Keeping that rule is the smallest correct design for Bluetooth
  too. The Coordinator is always a Router as well.

### 2.4 MEMBER

- Responsibility: everything a participant does: own identity and HELLO; sending chat, phrase, attachments, SOS,
  FIND, POSITION; receiving them; replying to FIND_REQ and acknowledging SOS; carrying (STORE_FWD) as a mule; call
  setup as a participant (MODE, BUSY, HANGUP, ACCEPT, LEAVE, VAD heartbeat, CAM request); media encode/decode;
  SUBSCRIBE computation from its tile budget; KEYFRAME_REQUEST; applying PARTICIPANTS, SPEAKER and CAM announcements;
  LINK_REPORT/PROBE as a leaf; ELECTION_STATUS broadcast and the host-loss watchdog.
- Consumes/produces: all participant-side frames in section 1.
- State: own call state mirror, decoders per source, tile budget state, own carry queue, own ledger.

### 2.5 Which role holds which frame

| Type | Producer role | Acting role |
|---|---|---|
| 1,2,3,37-40 | Member | Member (decode); Router (forward, filter) |
| 4,35,41 | Member | Member; Router (relay path) |
| 42,43 | Member | Member |
| 5,6,8,9 (1:1) | Member | Member; Router forwards |
| 7 | Member (per link) | Router |
| 10 | Member | Router (one hop) |
| 11,17,16,19, mixed 3 | Coordinator | Member / Router forwards |
| 12 | Member | Coordinator registers, Members show |
| 13,14,15 | Member | Coordinator |
| 18 | Member (request), Coordinator (announce) | Coordinator / Member |
| 20-24 | Member | Member; Router (dedupe, flood) |
| 25,26 | Member | Member; Router (dedupe) |
| 27 | Coordinator | Member (watchdog), Coordinator (split-brain) |
| 28 | Member | Member (election table) |
| 29 | Member | Member |
| 30,31,32 | Member | Coordinator (30), uplink Router (31/32) |
| 33,34 | Coordinator (33), Member (34) | Member (33), Coordinator (34) |

## 3. Host capability levels

A Swift host (or a Bluetooth host on Android) can ship in levels. Levels are additive and a joiner must degrade
cleanly when the host is lower (it simply never receives the frame).

### L1: router + roster + admission + chat + SOS/position

Must support:
- Acceptor with a link cap; `INFO.slotsFree` / `full` signalling (BLE).
- Router: envelope checks, TTL, HELLO (send/verify, caps), full signature policy, unicast and broadcast forwarding,
  dedupe for 20-23 and 25, duplicate-link rule.
- Coordinator (minimal): ROSTER with pubkeys on every join and leave; late-join roster (it is just the next ROSTER).
- Member: types 4, 35, 41-43 (as a receiver and sender), 20-24, 25/26 (at least ack), 27, 28.
- Behaviour: HELLO reply, ROSTER rebroadcast, flood of 4/20-23/35/41, unicast of 21/22/24/42/43/26,
  SF offers on new links, relay suppression (may be omitted: forward immediately, wire-compatible).
- Not required: any call frame (5-19, 29-34), media (1-3, 37-40).

### L2: + call state + audio mix

Adds:
- 1:1: MODE/BUSY/HANGUP/AUDIO_CODEC forwarding is router-only; the host need not be a party.
- Coordinator: CALL_INVITE registration, CALL_ACCEPT/LEAVE, PARTICIPANTS, the 8-participant cap with BUSY
  `[1][n][8]`, `established` and 45 s ringing rules, late-join replay (INVITE, PARTICIPANTS, SPEAKER), VAD intake
  (4-byte payload) with the top-3 ranking, 1500 ms staleness, 2 s speaker debounce, SPEAKER broadcast, pin (optional).
- Audio: flood raw AUDIO (3/38) below 4 participants; at 4 or more either keep flooding (valid, only more
  bandwidth and per-receiver decode) or implement the mix: 20 ms tick, 3 speakers, one full mix and one mix-minus
  per speaker, `[count][ids][opus]` unicast, 500 ms/1.5 s hysteresis, 100 ms staleness.
- Required of every host from L2 up: 27 (heartbeat every 10 s) if it is the Coordinator.

### L3: + video forwarding with subscriptions

Adds:
- CAM arbitration and CAM_DENIED, `maxLiveCameras`.
- Forward 1/2/37 (and 39/40 if it advertises `CAP_SIMULCAST`); store per-link HIGH/LOW SUBSCRIBE sets; apply the
  rules of 1.7 (HIGH null = everyone, LOW null = nobody, CONFIG never filtered).
- Per-link video queue policy (drop oldest, keep IDR), KEYFRAME_REQUEST pass-through, CONFIG replay for late joiners
  (needs a cached CONFIG per source; today the GO only replays its *own*, `OMT:3372`, and other sources' CONFIG
  is the clients' job through `groupCsdCache` and KEYFRAME_REQUEST, `OMT:7211`).
- Timestamp-wrapping 37/38 and 39/40 conversion per link caps (`OMT:5187-5204`).
- Optional beyond L3 (Wi-Fi only): 30-34 and the relay tree.

A level-N host must advertise its level somewhere the joiner can read before committing; today there is no field for
it (INFO `caps` is 0, `BleLinkManager.kt:345`). See unresolved item 10.

## 4. Bluetooth star

Topology: one Coordinator/Router ("host") with up to `N` BLE links (N <= 7, `BleLinkManager.startHosting`), every
other node a leaf with exactly one link, no tree. This is exactly the current flat shape: every node's parent is
the GO and `hasChildren()` is false on leaves.

### 4.1 What stays the same

Everything in the wire spec; HELLO over the secure link (the BLE handshake and HELLO are two separate identity
exchanges, both required); ROSTER; call admission; VAD/SPEAKER; CAM; the flood and dedupe; STORE_FWD; PHRASE;
attachments; election inputs. The Router sees only `LinkStreams` (`adoptPeerStreams`, `OMT:3942`).

### 4.2 What changes versus Wi-Fi

| Area | Wi-Fi today | Bluetooth star |
|---|---|---|
| Tree | `computeTree` for >= 4 others, IPs in TREE_ASSIGN, redial by IP | **Disabled.** The host never calls `maybeRebuildTree`; all parents are the host. An iPhone ignores 30-34. A Bluetooth relay tree would need a different parent address (a BLE node id and a way to dial it), which does not exist. |
| Per-link policy | `LinkPolicy.TCP`: audio 10 chunks, video 8 frames, control 128, read timeout 5 s, backpressure 10 s, all video | `LinkPolicy.BLE_L2CAP` (provisional): audio 20, video 4, control 128, read timeout 15 s, backpressure 5 s, **LOW_ONLY** video (`LinkPolicy.kt`). The link test tool is meant to replace these guesses. |
| Video | HIGH and LOW | `blockedByVideoPolicy` (`RoutingTable.kt:312-318`) drops 1, 2, 37 toward a BLE link and passes 39/40. With the default SUBSCRIBE rules a BLE joiner must therefore advertise `CAP_SIMULCAST` and subscribe LOW, otherwise it gets no video. HIGH video from a Wi-Fi sender reaches a BLE joiner only as nothing. |
| Link loss | client redials the GO's IP 5 x 2 s, only while the Wi-Fi group exists | The joiner reconnect is the BLE join loop (backoff 1/2/4/10 s, `BleLinkManager.joinLoop`), but **after a successful link the loop does not run again** (`docs/ble-link-test-protocol.md` section 4). Needs: on link down, restart the join loop to the same host. |
| Host loss | 30 s of silence -> election -> new Wi-Fi Direct group -> invites | Election inputs work unchanged. The *action* (create group, invite) must become: winner starts hosting (advertise + L2CAP server), others start scanning for the winner's service after `rank x 2 s`. The service UUID has no way to name a specific host except by reading `INFO.nodeId`. |
| Handover state | the whole transport is rebuilt; call state lost; carry queue and ledger kept (`OfflineCallActivity.kt:8091-8093`) | Same is acceptable for I2. A call surviving a handover would need the Coordinator state to be rebuilt from the members' mirrors; no code does that. |
| Admission | none at link level | the Acceptor refuses beyond N and updates INFO flags (`full`, `slotsFree`); the Coordinator's 8-participant cap is separate and larger than 7. |
| Mixing threshold | participant count >= 4 | Same, but remember a BLE host's goodput budget; at 7 links a mix is attractive earlier. Leave the constant alone for now. |
| Keep-alive | `SO_KEEPALIVE`, 5 s timeout; no frame-level ping | No socket timeout equivalent: `SecureLink` streams block. A silent BLE link is detected only by write failure, an L2CAP close, or the 15 s policy value (which `PeerLink` does not use today, see unresolved 6). GO_HEARTBEAT (10 s) is the only liveness signal. |

### 4.3 Link loss, host loss, handover in a Bluetooth star

1. **Leaf link lost**: host side `handlePeerDisconnected` as today (roster, call, tree skipped). Leaf side must
   re-run the join loop. A join that finds the host `full` waits and retries.
2. **Host lost** (all leaves lose their only link at the same moment): each leaf sees L2CAP close, stops, and its
   GO_HEARTBEAT watchdog is irrelevant because the transport is already down; go straight to election using the last
   ELECTION_STATUS table. This differs from Wi-Fi, where the group can outlive the GO's socket.
3. **Handover**: deterministic winner as today; winner `startHosting`, others `startJoining` with the stagger.
   Leaves re-HELLO, so every pubkey is relearned from the next ROSTER. Carry queues survive.

### 4.4 The exact places in OfflineMediaTransport that would change, and the smallest set

Smallest viable change (a Bluetooth host built on the existing class, flat star, no tree):

| # | Place | Change |
|---|---|---|
| 1 | `OMT:192` `isGroupOwner` constructor param and `OMT:3510` `if (isGroupOwner) startAsServer() else startAsClient()` | Make "start accepting" optional: for a Bluetooth host skip `startAsServer` (no TCP port) and feed links through `adoptPeerStreams` (`:3942`) only. `isGroupOwner` itself stays true for a host. |
| 2 | `OMT:4146` `link.remoteAddress?.let { nodeDialAddress[...] }` and `OMT:4147` `maybeRebuildTree("join")`; also `:3697`, `:4193-4198` | Skip tree work when no link has an IP, or add a `treeEnabled` flag defaulting to the current behaviour. `remoteAddress` is already null for BLE streams (`:3948`), so `:4146` is already a no-op; only the calls to `maybeRebuildTree` would build a flat tree and broadcast a TREE_ASSIGN with zero IPs, which is harmless but wasted. |
| 3 | `OMT:3707-3719` `if (!isGroupOwner && hadId == parentNodeId) ... attemptClientReconnect` and `OMT:3734-3768` | A Bluetooth leaf cannot redial an IP. Replace the reconnect action with a callback to the BLE join loop; keep the retry/escalation structure. |
| 4 | `OMT:3899-3920` `startAsClient` and `OMT:3922-3954` | Add the BLE outbound path: the joiner calls `adoptPeerStreams(streams, outbound = true)`; `markAsPendingParent` is not set, so the first resolved outbound link becomes the parent (`:4113-4125`). Already works; no change except documenting it. |
| 5 | `OMT:1586` `isCurrentlyGo = { isGroupOwner }` and `OfflineCallActivity.kt:8053-8100` | Election **action** hooks (`onElectionResult`) must start BLE hosting/scanning instead of Wi-Fi Direct. The `MeshElection` class itself is transport-agnostic. |
| 6 | `OMT:2026-2043` backpressure handling and `RoutingTable.kt:330-380` `PeerLink.enqueue` | The BLE policy is provisional; no code change, only constants in `LinkPolicy.kt` after measurement. Possibly add: a sustained-backpressure link on BLE should eventually close, not just be flagged. |
| 7 | `OMT:4750-4795` `neighborsCoveredBy` | Relies on BLE beacon presence; for a star where all links are BLE, `bleRssiByNodePair` is empty so this returns false. Fine. |
| 8 | HELLO caps (`OMT:4037`) | Advertise a host level (see 3 and unresolved 10). Wire-compatible: a new bit. |

Not needed for the smallest set: any change to `routeFrame`, `forwardBroadcast`, `forwardUnicast`, the group-call
handlers, VAD/SPEAKER/CAM, or the mixer.

## 5. UNRESOLVED

1. **Link-level admission is unbounded.** The comment at `OMT:3103-3105` says the app enforces the same ceiling at
   "mesh-level admission - see handleNewConnection", but `handleNewConnection` (`OMT:3972-3989`) and
   `startPeerLink` (`:3993-4022`) contain no count check. Is a link cap intended in the transport, or only the call
   cap?
2. **Split-brain direction.** The doc comment on `onSplitBrainDetected` (`MeshElection.kt`, parameter doc) says the
   *lower* node id stands down; the code (`MeshElection.kt:198`, `localNodeId > header.srcId`) makes the **higher**
   id stand down, and the caller's own comment agrees with the code (`OfflineCallActivity.kt:8078-8083`).
   Which is intended? This spec follows the code.
3. **Call state across a handover.** The old transport (and its `groupCall`) is dropped
   (`OfflineCallActivity.kt:8095-8105`). Is losing an active call during a host change the intended behaviour?
4. **Who is the GO in local-Wi-Fi mode?** `isGroupOwner` is passed from Wi-Fi Direct's info
   (`OfflineCallActivity.kt:6729-6731`); `LocalWifiTransport.kt:32` mentions generalising it, but I did not find
   where a local-Wi-Fi session decides which phone is the Coordinator.
5. **`visiblePeerCountForElection()`** (`OMT:1587`) is the election's "centrality" input; its definition (which
   links count, BLE-only sightings or not) was not traced here.
6. **BLE read timeout is not used.** `LinkPolicy.BLE_L2CAP.readTimeoutMs = 15_000` exists, but the receive loop
   only applies a timeout through the TCP socket (`OMT:3976`); `adoptPeerStreams` does not apply it
   (`:3944`). So for BLE the value has no effect today.
7. **ACCEPT/LEAVE destination.** Clients address them to `uplinkNodeId()` (`OMT:2974`, `:2999`), which is the GO
   today but would be a relay's id in a tree; the handlers are GO-only (`:5679`, `:5694`), so a relay receiving one
   forwards it as unicast only if `dst` is the GO. Whether `uplinkNodeId()` was ever meant to differ from the GO for
   these is not stated.
8. **CONFIG replay for non-GO sources.** The GO replays only *its own* last CONFIG to a late joiner
   (`OMT:3372`). A late joiner gets other sources' CONFIG only when the source re-sends it or after KEYFRAME_REQUEST;
   whether a host must cache and replay other sources' CONFIG is not specified by the code.
9. **Mix boundary.** `tickGoMix` requires `hasChildren() && participants >= 4` (`OMT:7822`). A leaf with no children
   never mixes. A host with only one link and 4 participants (impossible in a star; possible with relays) is
   unspecified.
10. **No host-level advertisement.** `INFO.caps` is 0 (`BleLinkManager.kt:345`) and HELLO caps carry only bits for
    frame age and simulcast (`OMT:736-740`). There is nowhere for a host to say "L1 only". Proposal needed.
11. **Cut-off of unknown frames on a Bluetooth link.** `blockedByVideoPolicy` (`RoutingTable.kt:312-318`) silently
    drops types 1, 2, 37 toward a BLE link; whether SUBSCRIBE semantics were meant to account for that (a BLE
    joiner subscribing HIGH would get nothing) is not stated.
12. **`hasChildren()` on the GO** is true as soon as it has any link (`OMT:2830`); a GO with one client therefore
    forwards broadcasts (`:4966`). This is the intended star behaviour, but it is not stated anywhere as a rule.
13. **Frames queued for an unknown pubkey are never delivered** (wire spec Q2). In a star this affects only frames
    from indirect peers that arrive before their ROSTER entry; whether the retry should work is unresolved.
14. **Heartbeat holder after election.** GO_HEARTBEAT is sent while `isCurrentlyGo()` (= `isGroupOwner`, a
    constructor value). After an election the transport is rebuilt, so the flag is right; there is no code path in
    which a running transport changes role.

## 6. The five riskiest refactor points

1. **`isGroupOwner` as an immutable constructor flag with about 50 read sites** (`OMT:192`). Splitting Acceptor,
   Router and Coordinator means turning each of those into the right role check. A wrong replacement silently
   changes who accepts CAM requests, ACCEPT/LEAVE, VAD, rosters (`OMT:3287`, `:5514`, `:5679`, `:5694`, `:5731`,
   `:5744`).
2. **`runReadLoop`/`routeFrame` ordering** (`OMT:4659`, `:4844`). Verification, age drop, dedupe, SUBSCRIBE handling
   and forwarding happen in a fixed order with side effects (signature cache insert before pubkey lookup; dedupe
   after verify). Moving code between roles changes which frames are lost or double-counted (wire spec Q2).
3. **Call state is a mirrored authority.** `GroupCallState` exists on every node but only the GO's copy is
   authoritative, and `established`/ringing logic is evaluated separately on the initiator and the GO
   (`OMT:2942`, `:5671`, `:5758`). Extracting a Coordinator that owns it risks duplicated or lost end-of-call
   decisions and breaks late-join replay (`:3361`).
4. **Audio mixing coupling** (`OMT:5199`, `:5219`, `:5433-5453`, `:7820-7911`). `goMixLive` gates raw-relay
   suppression in `forwardBroadcast`, local playback in `dispatchLocal`, and the decoder skip for non-speakers. The
   Router (forwarding), Member (decode/play) and Coordinator (mix) all touch it; separating them without a shared
   flag will double-play or drop the host's own audio.
5. **Reconnect and election are wired to Wi-Fi Direct through the Activity.** `attemptClientReconnect`
   (`OMT:3734`), `handleGoLost`/`handleElectionResult`/`becomeNewGoAfterElection` (`OfflineCallActivity.kt:8053-8105`)
   call `WifiDirectManager`, tear the transport down and rebuild it. Replacing them with Bluetooth hosting/joining
   changes the lifetime of the transport object, the carry queue hand-off, and the order in which HELLO and ROSTER
   repopulate pubkeys.
