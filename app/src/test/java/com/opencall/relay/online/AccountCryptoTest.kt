package com.opencall.relay.online

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** B2/A2.1: vectors below were produced by running the PWA's own code (ocp-identity.js, ocp-account.js,
 *  ocp-dir.js, index.html encryptIdentity) under node. */
class AccountCryptoTest {
    private val words: List<String> by lazy {
        var d: File? = File("").absoluteFile
        while (d != null && !File(d, "app/src/main/assets/bip39_english.txt").exists()) d = d.parentFile
        File(d, "app/src/main/assets/bip39_english.txt").readLines().map { it.trim() }.filter { it.isNotEmpty() }
    }
    private val phrase = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"

    @Test fun `wordlist is the canonical 2048 words`() {
        assertEquals(2048, words.size); assertEquals("abandon", words.first()); assertEquals("zoo", words.last())
    }

    @Test fun `bip39 seed matches the canonical test vector`() {
        assertEquals(
            "5eb00bbddcf069084889a8ab9155568165f5c453ccb85e70811aaed6f6da5fc19a5ac40b389cd370d086206dec8aa6c43daea6690f20ad3d8d48b2d2ce9e38e4",
            AccountCrypto.hex(Bip39.toSeed(phrase))
        )
    }

    @Test fun `account key matches the PWA derivation`() {
        val k = AccountCrypto.accountKeyFromMnemonic(phrase)
        assertEquals("930f332ee6881867acc55071091ed27a0eff5b2d858e9cc36b9f24563dcefb72", AccountCrypto.hex(k.seed))
        assertEquals("ocp:fcecb2465bd4cd67c1400e2c7a2e471957028f0caf953e38cca50f6d91ca604d", k.ocp)
    }

    @Test fun `mnemonic generation validates and round trips entropy`() {
        val m = Bip39.generateMnemonic(words)
        assertEquals(12, m.split(" ").size)
        assertTrue(Bip39.isValid(m, words))
        assertTrue(Bip39.isValid(phrase, words))
        assertFalse(Bip39.isValid(phrase.replace("about", "abandon"), words))   // bad checksum
        assertFalse(Bip39.isValid("abandon abandon", words))
        assertEquals(phrase, Bip39.entropyToMnemonic(ByteArray(16), words))
    }

    @Test fun `vault keys match the PWA deriveKeys`() {
        val k = AccountCrypto.deriveVaultKeys("@Alice ", "hunter2")
        assertEquals("alice", k.username)
        assertEquals("7cc1993978fb4b84b7f494e5a76a5d4c138e3995d24ad887169988d5a546dd09", k.authKeyHex)
        assertEquals("aj3Nq980i8LBy0fS9wanfU2ZdZwsywIhyhCaQ89dzrY=", k.wrapKeyB64)
    }

    @Test fun `a keystore blob written by the PWA decrypts, and ours decrypts back`() {
        val blob = """{"version":3,"salt":"BwcHBwcHBwcHBwcHBwcHBw==","nonce":"CQkJCQkJCQkJCQkJ","data":"ccihlwScA5Gl/vWpT+785Ikk3Inj6U28qdrurPAXDsmdn2f//q8HlAUSxh27wuni0UT43xDpGAGO595NC11HvWVi3Lgh3RhKjlMdCGcW38w7ILsHSwPQQzVEuqpdUocoDzXS3BpJZ+LHib2bVgOYvl00iyKqmti4353lLG0IjYx4xUeIxhPtZJIHONEJWTaqYrI5EB5/OA/ujI/oQ3wHQgkx1ayUgXMWxx3OyRDzwt3RXJtZZv1Wn701SNJneTJi3xQiRBBkhvr6veMeUsUVH8k="}"""
        val pt = AccountCrypto.decryptKeystore(blob, "aj3Nq980i8LBy0fS9wanfU2ZdZwsywIhyhCaQ89dzrY=")
        assertEquals("ocp:fcecb2465bd4cd67c1400e2c7a2e471957028f0caf953e38cca50f6d91ca604d", JSONObject(pt).getString("ocp_address"))
        // byte-for-byte: with the same salt/nonce our encryption equals the PWA's
        val ours = AccountCrypto.encryptKeystore(pt, "aj3Nq980i8LBy0fS9wanfU2ZdZwsywIhyhCaQ89dzrY=",
            salt = ByteArray(16) { 7 }, nonce = ByteArray(12) { 9 })
        assertEquals(JSONObject(blob).getString("data"), JSONObject(ours).getString("data"))
        val rt = AccountCrypto.decryptKeystore(AccountCrypto.encryptKeystore("hello", "pw"), "pw")
        assertEquals("hello", rt)
    }

    @Test fun `wrong passphrase fails`() {
        val blob = AccountCrypto.encryptKeystore("secret", "right")
        try { AccountCrypto.decryptKeystore(blob, "wrong"); throw AssertionError("should fail") } catch (_: Exception) {}
    }

    @Test fun `msg key derivation and signature match the PWA`() {
        val acct = AccountCrypto.accountKeyFromMnemonic(phrase)
        val mk = AccountCrypto.msgKeyFor(acct)
        assertEquals("5dede8a76fdf9112f934ff0628297627176e01efb94a127754a6905491a10194", AccountCrypto.hex(mk.seed))
        assertEquals("b4a88458d6ca1ae45c13ccb8b03b7a76d39e81243030c2090d1f6688a0360d64", mk.publicHex)
        val text = AccountCrypto.msgKeySigText(mk.publicHex, acct.ocp, 1760000000)
        assertEquals(
            "56B2n//ixsZ8SNdXMY6i0kvC3slbQsYu0/+IqeBxlJmYJLAJBN35S5yZDQ+hrClKh6hQLPxsjUFRajPcR8X0CA==",
            acct.signB64(text)
        )
        assertTrue(AccountCrypto.verifyEd25519(acct.publicKey, text, acct.sign(text)))
    }

    @Test fun `http auth text hashes the body`() {
        assertEquals(
            "POST\n/dir/claim\n1760000000000\n04c4be721c109ac0f746bb00d3906ebf1b396457615f213ffee6e3cb6019bf64",
            AccountCrypto.httpSigText("POST", "/dir/claim", 1760000000000L, "{\"username\":\"alice\"}")
        )
    }

    @Test fun `sealed box opens only for the recipient and is randomized`() {
        val me = AccountCrypto.msgKeyFor(AccountCrypto.accountKeyFromMnemonic(phrase))
        val other = AccountCrypto.msgKeyFor(AccountCrypto.accountKeyFromMnemonic(Bip39.generateMnemonic(words)))
        val aad = AccountCrypto.msgAad("00".repeat(16), "ocp:" + "aa".repeat(32), "ocp:" + "bb".repeat(32), "text")
        val a = AccountCrypto.seal("hi there".toByteArray(), me.publicKey, aad)
        val b = AccountCrypto.seal("hi there".toByteArray(), me.publicKey, aad)
        assertFalse(a.contentEquals(b))
        assertArrayEquals("hi there".toByteArray(), AccountCrypto.open(a, me, aad))
        try { AccountCrypto.open(a, other, aad); throw AssertionError("must not open") } catch (_: java.security.GeneralSecurityException) {}
        try { AccountCrypto.open(a, me, AccountCrypto.msgAad("00".repeat(16), "ocp:" + "aa".repeat(32), "ocp:" + "bb".repeat(32), "voice")); throw AssertionError("wrong AAD must not open") } catch (_: java.security.GeneralSecurityException) {}
    }

    @Test fun `username rules`() {
        assertTrue(AccountCrypto.isValidUsername("alice_01"))
        assertFalse(AccountCrypto.isValidUsername("Al"))
        assertFalse(AccountCrypto.isValidUsername("has space"))
        assertFalse(AccountCrypto.isValidUsername("a".repeat(21)))
    }
}
