package com.opencall.relay.vectors

import com.opencall.relay.online.AccountCrypto
import com.opencall.relay.online.DirectoryClient
import com.opencall.relay.online.OnlineMsg
import com.opencall.relay.online.SessionPolicy
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Base64

/**
 * A1: ocp-compat-v1 (Block S) message vectors. Writes docs/vectors/android-msg-v1.json (same schema as the PWA's
 * pwa-msg-v1.json: fixed seeds, injected ephemeral key and nonce, negative vectors) from the production code, then runs ONE
 * checker over both files: every message decrypts, its signature verifies, re-sealing with the injected ephemeral key and
 * nonce reproduces the ct byte for byte, and the negative vectors fail the way the file says.
 * Run: .\gradlew.bat testDebugUnitTest --tests "com.opencall.relay.vectors.MsgVectorsTest"
 */
class MsgVectorsTest {
    private fun b64(b: ByteArray) = Base64.getEncoder().encodeToString(b)
    private fun unb64(s: String) = Base64.getDecoder().decode(s)
    private fun unhex(h: String) = AccountCrypto.unhex(h)
    private fun hex(b: ByteArray) = AccountCrypto.hex(b)
    private fun filled(v: Int, n: Int) = ByteArray(n) { v.toByte() }

    private fun account(seedHex: String): AccountCrypto.AccountKey = AccountCrypto.AccountKey(unhex(seedHex))

    private fun person(seed: Int): Pair<LinkedHashMap<String, Any?>, AccountCrypto.AccountKey> {
        val acct = AccountCrypto.AccountKey(filled(seed, 32))
        val mk = AccountCrypto.msgKeyFor(acct)
        val mkB64 = b64(mk.publicKey)
        return linkedMapOf<String, Any?>(
            "ocp" to acct.ocp, "seedHex" to hex(acct.seed), "accountPub" to b64(acct.publicKey), "msgSeedHex" to hex(mk.seed),
            "msgKey" to mkB64, "msgKeySig" to acct.signB64(AccountCrypto.msgKeySigTextV2(acct.ocp, mkB64))
        ) to acct
    }

    private fun message(alice: AccountCrypto.AccountKey, bobOcp: String, bobMsgPub: ByteArray, kind: String, id: String, ts: Long,
                        eph: Int, nonce: Int, plaintext: String): LinkedHashMap<String, Any?> {
        val b = OnlineMsg.build(alice, bobOcp, OnlineMsg.Kind.of(kind)!!, plaintext.toByteArray(Charsets.UTF_8), bobMsgPub,
            tsMs = ts, id = id, ephSeed = filled(eph, 32), nonce = filled(nonce, 12))!!
        val ct = unb64(b.fields["ct"] as String)
        return linkedMapOf(
            "kind" to kind, "id" to id, "ts" to ts, "ephSeedHex" to hex(filled(eph, 32)), "nonceHex" to hex(filled(nonce, 12)),
            "plaintext" to plaintext, "aad" to String(AccountCrypto.msgAad(id, alice.ocp, bobOcp, kind), Charsets.UTF_8),
            "sigText" to AccountCrypto.msgSigText(id, alice.ocp, bobOcp, ts, kind, ct), "envelope" to b.fields
        )
    }

    @Test fun `android vectors are generated, then android and pwa files both verify`() {
        val (alice, aliceKey) = person(0xA1)
        val (bob, bobKey) = person(0xB2)
        val bobMsgPub = unb64(bob["msgKey"] as String)
        val m1 = message(aliceKey, bobKey.ocp, bobMsgPub, "text", "00112233445566778899aabbccddeeff", 1767225600000L, 0xC3, 0xD4,
            "{\"v\":1,\"t\":\"hello bob \u2713\"}")
        val m2 = message(aliceKey, bobKey.ocp, bobMsgPub, "voice", "ffeeddccbbaa99887766554433221100", 1767225601000L, 0xC5, 0xD6,
            "{\"v\":1,\"mime\":\"audio/ogg;codecs=opus\",\"dur\":2500,\"d\":\"b3B1cy1ieXRlcy1mb3ItdGhlLXZlY3Rvcg==\"}")
        val env1 = m1["envelope"] as LinkedHashMap<*, *>
        val tampered = LinkedHashMap(env1).also { val ct = unb64(it["ct"] as String); ct[ct.size - 1] = (ct[ct.size - 1].toInt() xor 1).toByte(); it["ct"] = b64(ct) }
        val wrongAad = LinkedHashMap(env1).also { it["kind"] = "voice" }
        val root = linkedMapOf<String, Any?>(
            "spec" to "ocp-compat-v1",
            "generatedBy" to "app/src/test/java/com/opencall/relay/vectors/MsgVectorsTest.kt",
            "alice" to alice, "bob" to bob,
            "directoryRecord" to linkedMapOf<String, Any?>("ocp" to bob["ocp"], "username" to "bob", "accountPub" to bob["accountPub"],
                "msgKey" to bob["msgKey"], "msgKeySig" to bob["msgKeySig"], "updatedAt" to 1767225600000L),
            "messages" to listOf(m1, m2),
            "negative" to listOf(
                linkedMapOf("name" to "tampered ct fails the signature", "envelope" to tampered, "expect" to linkedMapOf("sigValid" to false)),
                linkedMapOf("name" to "wrong AAD (kind changed) fails decrypt, signature check is separate", "envelope" to wrongAad, "expect" to linkedMapOf("decrypt" to null))
            )
        )
        VectorFiles.write("android-msg-v1.json", root)

        check(File(VectorFiles.dir(), "android-msg-v1.json"))
        val pwa = File(VectorFiles.dir(), "pwa-msg-v1.json")
        if (pwa.exists()) check(pwa) else println("NOTICE: docs/vectors/pwa-msg-v1.json not present — PWA vectors skipped")
    }

    /** The one checker, run against both files. */
    private fun check(f: File) {
        val j = JSONObject(f.readText(Charsets.UTF_8))
        assertEquals(f.name, "ocp-compat-v1", j.getString("spec"))
        val alice = j.getJSONObject("alice"); val bob = j.getJSONObject("bob")
        val aliceKey = account(alice.getString("seedHex")); val bobKey = account(bob.getString("seedHex"))
        val bobMk = AccountCrypto.msgKeyFor(bobKey)

        for ((p, k) in listOf(alice to aliceKey, bob to bobKey)) {
            assertEquals(f.name, p.getString("ocp"), k.ocp)
            assertEquals(f.name, p.getString("accountPub"), b64(k.publicKey))
            assertEquals(f.name, p.getString("msgSeedHex"), hex(AccountCrypto.msgKeyFor(k).seed))
            assertEquals(f.name, p.getString("msgKey"), b64(AccountCrypto.msgKeyFor(k).publicKey))
            assertEquals(f.name, p.getString("msgKeySig"), k.signB64(AccountCrypto.msgKeySigTextV2(k.ocp, p.getString("msgKey"))))
        }
        // S9: the directory record verifies (ocp derives from accountPub, msgKeySig checks out)
        val rec = DirectoryClient.parse(j.getJSONObject("directoryRecord"))
        assertNotNull(f.name, rec); assertTrue(f.name, rec!!.msgKeyVerified); assertEquals(f.name, hex(unb64(bob.getString("msgKey"))), rec.msgKeyHex)
        assertEquals(f.name, "bob", rec.username)

        val msgs = j.getJSONArray("messages")
        for (i in 0 until msgs.length()) {
            val m = msgs.getJSONObject(i); val env = m.getJSONObject("envelope")
            val id = env.getString("id"); val kind = env.getString("kind")
            val ct = unb64(env.getString("ct"))
            assertEquals(f.name, m.getString("aad"), String(AccountCrypto.msgAad(id, env.getString("from"), env.getString("to"), kind), Charsets.UTF_8))
            assertEquals(f.name, m.getString("sigText"), AccountCrypto.msgSigText(id, env.getString("from"), env.getString("to"), env.getLong("ts"), kind, ct))
            assertTrue("$kind sig (${f.name})", AccountCrypto.verifyEd25519(aliceKey.publicKey, m.getString("sigText"), unb64(env.getString("sig"))))
            val pt = AccountCrypto.open(ct, bobMk, m.getString("aad").toByteArray(Charsets.UTF_8))
            assertEquals(f.name, m.getString("plaintext"), String(pt, Charsets.UTF_8))
            // re-sealing with the injected ephemeral key + nonce reproduces the PWA/Android bytes
            val again = AccountCrypto.seal(pt, bobMk.publicKey, m.getString("aad").toByteArray(Charsets.UTF_8),
                ephSeed = unhex(m.getString("ephSeedHex")), nonce = unhex(m.getString("nonceHex")))
            assertArrayEquals("$kind ct (${f.name})", ct, again)
            // and OnlineMsg.open accepts the whole envelope
            val (opened, rej) = OnlineMsg.open(env, bobKey, bobMk)
            assertNull(f.name, rej); assertEquals(f.name, m.getString("plaintext"), String(opened!!.plaintext, Charsets.UTF_8))
            assertEquals(f.name, env.getLong("ts"), opened.ts)
        }
        val neg = j.getJSONArray("negative")
        for (i in 0 until neg.length()) {
            val n = neg.getJSONObject(i); val env = n.getJSONObject("envelope"); val expect = n.getJSONObject("expect")
            val ct = unb64(env.getString("ct"))
            if (expect.has("sigValid")) {
                val text = AccountCrypto.msgSigText(env.getString("id"), env.getString("from"), env.getString("to"), env.getLong("ts"), env.getString("kind"), ct)
                assertEquals(n.getString("name"), expect.getBoolean("sigValid"), AccountCrypto.verifyEd25519(aliceKey.publicKey, text, unb64(env.getString("sig"))))
            }
            if (expect.has("decrypt")) {
                val aad = AccountCrypto.msgAad(env.getString("id"), env.getString("from"), env.getString("to"), env.getString("kind"))
                val r = try { AccountCrypto.open(ct, bobMk, aad) } catch (_: Exception) { null }
                assertNull(n.getString("name"), r)       // expect.decrypt == null
            }
        }
    }

    // ── S10 / S11 / S3 / S1 ──────────────────────────────────────────────────

    @Test fun `S10 auth header has the exact shape and its signature verifies`() {
        val a = AccountCrypto.AccountKey(filled(0xA1, 32))
        val body = "{\"x\":1}"
        val h = AccountCrypto.authHeader(a, "POST", "/dir/msgkey", body, nowMs = 1767225600000L)
        val m = Regex("^OCP-Sig ocp=(ocp:[0-9a-f]{64}),ts=(\\d+),sig=([A-Za-z0-9+/]+={0,2})$").matchEntire(h)!!
        assertEquals(a.ocp, m.groupValues[1]); assertEquals("1767225600000", m.groupValues[2])
        val text = "POST\n/dir/msgkey\n1767225600000\n" + AccountCrypto.sha256Hex(body.toByteArray())
        assertEquals(text, AccountCrypto.httpSigText("POST", "/dir/msgkey", 1767225600000L, body))
        assertTrue(AccountCrypto.verifyEd25519(a.publicKey, text, unb64(m.groupValues[3])))
        // a query string is part of the signed path; an empty body hashes the empty string
        assertEquals("GET\n/twin/links?group=ab\n5\n" + AccountCrypto.sha256Hex(ByteArray(0)), AccountCrypto.httpSigText("GET", "/twin/links?group=ab", 5, ""))
    }

    @Test fun `S11 register proof is base64 of the signature over register ocp challenge`() {
        val a = AccountCrypto.AccountKey(filled(0xA1, 32))
        val challenge = "0123456789abcdef0123456789abcdef"
        val reg = JSONObject(SessionPolicy.registerJson(a, "alice", challenge))
        assertEquals("register", reg.getString("type")); assertEquals(a.ocp, reg.getString("from"))
        val proof = reg.getString("proof")
        assertEquals(88, proof.length)                                   // 64-byte signature, standard base64 with padding
        assertTrue(AccountCrypto.verifyEd25519(a.publicKey, "register:${a.ocp}:$challenge", unb64(proof)))
        assertFalse(AccountCrypto.verifyEd25519(a.publicKey, "register:${a.ocp}:ffffffffffffffffffffffffffffffff", unb64(proof)))
    }

    @Test fun `S1 timestamps are milliseconds and the server floor is met`() {
        val a = AccountCrypto.AccountKey(filled(0xA1, 32)); val b = AccountCrypto.msgKeyFor(AccountCrypto.AccountKey(filled(0xB2, 32)))
        val built = OnlineMsg.build(a, "ocp:" + "ab".repeat(32), OnlineMsg.Kind.TEXT, "x".toByteArray(), b.publicKey)!!
        assertTrue((built.fields["ts"] as Long) >= 100_000_000_000L)
        assertEquals(1_760_000_000L, OnlineMsg.tsToSec(1_760_000_000_000L)); assertEquals(1_760_000_000L, OnlineMsg.tsToSec(1_760_000_000L))
    }

    @Test fun `the HKDF salt is empty - a different salt does not open the PWA message`() {
        val f = File(VectorFiles.dir(), "pwa-msg-v1.json"); if (!f.exists()) return
        val j = JSONObject(f.readText()); val bobMk = AccountCrypto.msgKeyFor(account(j.getJSONObject("bob").getString("seedHex")))
        val m = j.getJSONArray("messages").getJSONObject(0)
        // old Android salt (ephPub || recipientPub) must NOT work any more
        val ct = unb64(m.getJSONObject("envelope").getString("ct"))
        val ephPub = ct.copyOfRange(0, 32)
        val agree = org.bouncycastle.crypto.agreement.X25519Agreement().apply { init(bobMk.priv) }
        val shared = ByteArray(32); agree.calculateAgreement(org.bouncycastle.crypto.params.X25519PublicKeyParameters(ephPub, 0), shared, 0)
        val gen = org.bouncycastle.crypto.generators.HKDFBytesGenerator(org.bouncycastle.crypto.digests.SHA256Digest())
            .apply { init(org.bouncycastle.crypto.params.HKDFParameters(shared, ephPub + bobMk.publicKey, "ocp-msg-v1".toByteArray())) }
        val oldKey = ByteArray(32).also { gen.generateBytes(it, 0, 32) }
        val c = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        c.init(javax.crypto.Cipher.DECRYPT_MODE, javax.crypto.spec.SecretKeySpec(oldKey, "AES"), javax.crypto.spec.GCMParameterSpec(128, ct.copyOfRange(32, 44)))
        c.updateAAD(m.getString("aad").toByteArray())
        assertNull(try { c.doFinal(ct, 44, ct.size - 44) } catch (_: Exception) { null })
    }
}
