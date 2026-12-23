package com.opencall.relay.online

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** A5: restoring from the 12 words or from the vault backup yields the same ocp / accountPub / msgKey as the account
 *  that was created, and every failed restore returns [AccountService.Restored.Err] — the only value that stops
 *  AccountService before OnlineAccount.save, so a failed restore can never overwrite an existing identity. */
class AccountRestoreTest {
    private val words: List<String> by lazy {
        var d: File? = File("").absoluteFile
        while (d != null && !File(d, "app/src/main/assets/bip39_english.txt").exists()) d = d.parentFile
        File(d, "app/src/main/assets/bip39_english.txt").readLines().map { it.trim() }.filter { it.isNotEmpty() }
    }
    private val phrase = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"

    private fun ok(r: AccountService.Restored) = r as AccountService.Restored.Ok

    @Test fun `restore from 12 words gives the original ocp, accountPub and msgKey`() {
        val original = AccountCrypto.accountKeyFromMnemonic(phrase)
        val r = ok(AccountService.restoreFromWords(phrase, words))
        assertEquals(phrase, r.phrase)
        assertEquals("ocp:fcecb2465bd4cd67c1400e2c7a2e471957028f0caf953e38cca50f6d91ca604d", r.key.ocp)
        assertEquals(original.ocp, r.key.ocp)
        assertArrayEquals(original.publicKey, r.key.publicKey)
        assertArrayEquals(AccountCrypto.msgKeyFor(original).publicKey, AccountCrypto.msgKeyFor(r.key).publicKey)
    }

    @Test fun `words are normalised - case and spacing do not change the identity`() {
        val r = ok(AccountService.restoreFromWords("  " + phrase.uppercase().replace(" ", "   ") + " ", words))
        assertEquals(AccountCrypto.accountKeyFromMnemonic(phrase).ocp, r.key.ocp)
    }

    @Test fun `restore from a vault backup gives the same identity as the words`() {
        val created = Bip39.generateMnemonic(words)
        val acct = AccountCrypto.accountKeyFromMnemonic(created)
        val keys = AccountCrypto.deriveVaultKeys("alice", "correct horse", iterations = 1000)
        val blob = AccountCrypto.encryptKeystore(AccountCrypto.identityJson(created, acct).toString(), keys.wrapKeyB64)

        val fromBackup = ok(AccountService.restoreFromBackup(blob, keys.wrapKeyB64, acct.ocp))
        val fromWords = ok(AccountService.restoreFromWords(created, words))
        assertEquals(acct.ocp, fromBackup.key.ocp)
        assertEquals(fromWords.key.ocp, fromBackup.key.ocp)
        assertArrayEquals(acct.publicKey, fromBackup.key.publicKey)
        assertArrayEquals(AccountCrypto.msgKeyFor(acct).publicKey, AccountCrypto.msgKeyFor(fromBackup.key).publicKey)
        // a server that sent no ocp is accepted too (the blob is self-checking)
        ok(AccountService.restoreFromBackup(blob, keys.wrapKeyB64, null))
    }

    @Test fun `failed restores from words never succeed`() {
        listOf(
            "", "abandon abandon",
            phrase.replace("about", "abandon"),                       // bad checksum
            phrase.replace("about", "notaword"),                      // not in the list
            "$phrase abandon"                                         // 13 words
        ).forEach {
            val r = AccountService.restoreFromWords(it, words)
            assertTrue("\"$it\"", r is AccountService.Restored.Err)
        }
        assertEquals("invalid_phrase", (AccountService.restoreFromWords("abandon", words) as AccountService.Restored.Err).code)
    }

    @Test fun `failed restores from a backup never succeed`() {
        val acct = AccountCrypto.accountKeyFromMnemonic(phrase)
        val keys = AccountCrypto.deriveVaultKeys("alice", "correct horse", iterations = 1000)
        val wrong = AccountCrypto.deriveVaultKeys("alice", "wrong password", iterations = 1000)
        val blob = AccountCrypto.encryptKeystore(AccountCrypto.identityJson(phrase, acct).toString(), keys.wrapKeyB64)
        val other = AccountCrypto.accountKeyFromMnemonic("zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo wrong")

        val cases = mapOf(
            "wrong password" to AccountService.restoreFromBackup(blob, wrong.wrapKeyB64, acct.ocp),
            "garbage blob" to AccountService.restoreFromBackup("not json", keys.wrapKeyB64, acct.ocp),
            "empty blob" to AccountService.restoreFromBackup("", keys.wrapKeyB64, acct.ocp),
            "server says a different ocp" to AccountService.restoreFromBackup(blob, keys.wrapKeyB64, other.ocp),
        )
        cases.forEach { (name, r) ->
            assertTrue(name, r is AccountService.Restored.Err)
            assertEquals(name, "bad_blob", (r as AccountService.Restored.Err).code)
        }
    }
}
