# OCP BLE link, version 1

Status: draft for Phase A. Carries the existing OCP frame stream (23-byte frame header, types 1..43, unchanged)
over Bluetooth LE. This document only defines how two phones find each other, open a byte pipe and secure it.
It does not change any OCP frame. All multi-byte integers are big-endian.

Reference implementation (Android): `app/src/main/java/com/opencall/relay/link/SecureLink.kt` (handshake and
records) and `.../ble/BleLinkManager.kt` (GATT discovery and L2CAP). Test vectors:
`app/src/test/java/com/opencall/relay/link/SecureLinkTest.kt` prints every handshake and record byte as hex.

## 1. Roles

- **Host**: advertises, runs a GATT server and an L2CAP server channel, accepts links (default max 7).
- **Joiner**: scans, connects GATT, reads the host's PSM, opens the L2CAP channel. The joiner is the
  **initiator** of the secure handshake; the host is the **responder**.

A phone may be a Host or a Joiner, never both at once in this version.

## 2. Discovery and GATT

| Item | Value |
|---|---|
| Service UUID | `6f3c1a52-8b7e-4d21-9a63-0c5e7d9b2f41` |
| PSM characteristic (read) | `6f3c1a53-8b7e-4d21-9a63-0c5e7d9b2f41`: 2 bytes, big-endian L2CAP PSM |
| INFO characteristic (read) | `6f3c1a54-8b7e-4d21-9a63-0c5e7d9b2f41`: 15 bytes, below |

INFO, 15 bytes:

| Offset | Size | Field |
|---|---|---|
| 0 | 1 | `linkVer` = 1 |
| 1 | 8 | `nodeId` (the host's OCP node id) |
| 9 | 1 | `wireVer` (OCP frame version the host speaks; 3 today) |
| 10 | 1 | `caps` (OCP HELLO capability byte) |
| 11 | 1 | `flags`: bit0 hostCapable, bit1 groupOpen, bit2 hosting, bit3 full |
| 12 | 1 | `slotsFree` |
| 13 | 2 | reserved, zero |

Advertisement: connectable, the service UUID in the primary advertising data, and (Android hosts) the OCP beacon
manufacturer data (company id `0xFFFF`) in the scan response. A joiner filters scans on the service UUID only.
A joiner connects to the strongest candidate whose INFO has the `hosting` flag set and `full` clear.

The GATT connection stays open for as long as the L2CAP channel is in use. Both characteristics are read-only
and unencrypted; they contain nothing secret.

## 3. L2CAP channel

The host listens on an **insecure** (no pairing) LE connection-oriented channel and publishes its PSM in the PSM
characteristic. The joiner opens an insecure channel to that PSM. Confidentiality and authentication come from
section 4, not from BLE pairing. Android needs API 29 for this; below that the link is unsupported.

## 4. Secure handshake v1

Identities are the OCP mesh identities: an Ed25519 key pair (pure Ed25519, RFC 8032, 32-byte raw public key) and
`nodeId = first 8 bytes of SHA-256(edPub)`, as in `MeshSigner.deriveNodeId`. "|" below means concatenation;
labels are ASCII with no terminator. `nodeId*` is 8 bytes big-endian. Signatures are Ed25519 over the 32-byte
SHA-256 digest given (the digest is the message).

Timeout: the whole handshake must finish within 5 seconds, or the link is closed.

```
HS1  initiator -> responder   141 bytes
  "OCPB"(4) | ver=1 (1) | ephI (32) | nodeIdI (8) | edPubI (32) | sigI (64)
  sigI = Ed25519( SHA-256( "OCP-BLE-HS1" | ver | ephI | nodeIdI ) )

HS2  responder -> initiator   141 bytes
  "OCPB"(4) | ver=1 (1) | ephR (32) | nodeIdR (8) | edPubR (32) | sigR (64)
  sigR = Ed25519( SHA-256( "OCP-BLE-HS2" | ephI | ephR | nodeIdR | nodeIdI ) )

HS3  initiator -> responder   64 bytes
  sigI2 = Ed25519( SHA-256( "OCP-BLE-HS3" | ephI | ephR | nodeIdI | nodeIdR ) )
```

`ephI` and `ephR` are fresh X25519 public keys (RFC 7748), one per handshake.

Each side checks: magic is `OCPB`; `ver` is 1; `nodeId == SHA-256(edPub)[0..8]`; the signature verifies against
the sender's `edPub`. Any failure aborts the handshake and closes the link. After a successful handshake each
side knows the peer's `nodeId` and `edPub`; the mesh trust store may additionally pin them.

### Keys

```
shared  = X25519(ephPriv_local, ephPub_remote)            // 32 bytes; abort if all zero
th      = SHA-256( HS1 | HS2 )                            // the full 141-byte messages
okm     = HKDF-SHA256( ikm = shared, salt = th, info = "OCP-BLE-LINK-v1 keys", L = 64 )
k_i2r   = okm[0..32]    // initiator -> responder
k_r2i   = okm[32..64]   // responder -> initiator
```

## 5. Records

After HS3, each direction is a sequence of records:

```
[ 2 bytes: ciphertextLen, big-endian ][ ciphertext || 16-byte tag ]
```

- Cipher: ChaCha20-Poly1305 (RFC 8439), key `k_i2r` or `k_r2i` per direction.
- Nonce (12 bytes): 4 zero bytes, then an 8-byte big-endian counter. Each direction has its own counter,
  starting at 0, incremented after every record.
- AAD: the 5 ASCII bytes `OCPB1`.
- Plaintext per record: 1 to 4096 bytes. `ciphertextLen` is therefore 17 to 4112. A larger write is split into
  several records. The plaintext stream is the raw OCP frame stream (23-byte header, payload, repeated);
  record boundaries have no meaning to the layer above.

Limits and errors: a record whose length is out of range, whose tag fails, or that would overflow the counter
closes the link immediately; nothing is retried. A clean close of the L2CAP channel between records is a normal
end of stream; a close in the middle of a record is an error.

## 6. Error handling summary

| Situation | Action |
|---|---|
| Handshake exceeds 5 s | close, report timeout |
| Bad magic, version, nodeId binding or signature | close, report which message failed |
| Bad record tag, length or counter overflow | close, no retry |
| GATT disconnect while L2CAP is up | keep the L2CAP link (it is independent once open); log it |
| L2CAP closed | tear down GATT, report the reason, let the caller reconnect with backoff |

## 7. iOS notes (for the Swift implementation)

- **Joiner (central)**: `CBCentralManager.scanForPeripherals(withServices: [serviceUUID])`, connect, read the PSM
  and INFO characteristics, then `CBPeripheral.openL2CAPChannel(PSM)` (iOS 11+). The channel exposes
  `inputStream` and `outputStream`. iOS does not let a central request connection priority or choose a PHY.
- **Host (peripheral)**: `CBPeripheralManager.publishL2CAPChannel(withEncryption: false)` returns the PSM to
  put in the PSM characteristic. iOS can advertise a service UUID and a local name but **cannot advertise
  manufacturer data**, so an iPhone host is found by service UUID only. Advertising in the background is limited
  to the service UUID in the overflow area.
- **Crypto (CryptoKit)**: `Curve25519.KeyAgreement` for the ephemeral keys (raw 32-byte representations),
  `Curve25519.Signing` for Ed25519 (raw 32-byte public and private seed, deterministic signatures), `SHA256`,
  `HKDF<SHA256>` (`deriveKey(inputKeyMaterial:salt:info:outputByteCount: 64)`), and `ChaChaPoly` with an explicit
  12-byte nonce: `seal(_:using:nonce:authenticating:)` and use `ciphertext + tag` as the record body
  (do not send the combined representation, which prepends the nonce).
- Encode integers explicitly as big-endian; Swift's `Int64` is signed like the Kotlin `Long` node ids, and
  `BROADCAST = -1`.
- Use the test vectors printed by `SecureLinkTest` as golden values: fixed identity seeds
  `01..20` and `80..9f`, ephemeral seeds `40..5f` and `c0..df`, and the first two records after HS3.
