package com.opencall.relay.online

import org.bouncycastle.crypto.digests.SHA512Digest
import org.bouncycastle.crypto.generators.PKCS5S2ParametersGenerator
import org.bouncycastle.crypto.params.KeyParameter
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.Normalizer

/**
 * B2 / A2.1: BIP-39 (English) exactly as the PWA's @scure/bip39 does it — 128-bit entropy -> 12 words, seed =
 * PBKDF2-HMAC-SHA512(NFKD(mnemonic), "mnemonic", 2048 iterations, 64 bytes). The wordlist (2048 words) is an asset
 * (bip39_english.txt, sha256 2f5eed53...dbda — the canonical file); pure functions take it as a parameter so unit
 * tests need no Android.
 */
object Bip39 {
    const val WORD_COUNT = 12

    fun loadWordlist(context: android.content.Context): List<String> =
        context.assets.open("bip39_english.txt").bufferedReader().readLines().map { it.trim() }.filter { it.isNotEmpty() }

    /** Lowercase, single spaces — the form every other function expects. */
    fun normalize(phrase: String): String = phrase.trim().lowercase().split(Regex("\\s+")).joinToString(" ")

    fun generateMnemonic(words: List<String>, random: SecureRandom = SecureRandom()): String {
        require(words.size == 2048) { "wordlist must have 2048 words" }
        val entropy = ByteArray(16).also { random.nextBytes(it) }
        return entropyToMnemonic(entropy, words)
    }

    fun entropyToMnemonic(entropy: ByteArray, words: List<String>): String {
        require(entropy.size == 16) { "128-bit entropy only" }
        val checksumBits = (sha256(entropy)[0].toInt() and 0xFF) shr 4        // ENT/32 = 4 bits
        var bits = java.math.BigInteger(1, entropy).shiftLeft(4).or(java.math.BigInteger.valueOf(checksumBits.toLong()))
        val out = ArrayList<String>(WORD_COUNT)
        repeat(WORD_COUNT) {
            out.add(0, words[bits.and(java.math.BigInteger.valueOf(0x7FF)).toInt()])
            bits = bits.shiftRight(11)
        }
        return out.joinToString(" ")
    }

    fun isValid(phrase: String, words: List<String>): Boolean {
        val parts = normalize(phrase).split(" ")
        if (parts.size != WORD_COUNT) return false
        var bits = java.math.BigInteger.ZERO
        for (w in parts) {
            val i = words.indexOf(w)
            if (i < 0) return false
            bits = bits.shiftLeft(11).or(java.math.BigInteger.valueOf(i.toLong()))
        }
        val checksum = bits.and(java.math.BigInteger.valueOf(0xF)).toInt()
        val entropyInt = bits.shiftRight(4)
        val raw = entropyInt.toByteArray()
        val entropy = ByteArray(16)
        // BigInteger.toByteArray may have a leading sign byte or be shorter than 16
        val src = if (raw.size > 16) raw.copyOfRange(raw.size - 16, raw.size) else raw
        System.arraycopy(src, 0, entropy, 16 - src.size, src.size)
        return ((sha256(entropy)[0].toInt() and 0xFF) shr 4) == checksum
    }

    fun toSeed(phrase: String): ByteArray {
        val pw = Normalizer.normalize(phrase, Normalizer.Form.NFKD).toByteArray(Charsets.UTF_8)
        val gen = PKCS5S2ParametersGenerator(SHA512Digest())
        gen.init(pw, "mnemonic".toByteArray(Charsets.UTF_8), 2048)
        return (gen.generateDerivedParameters(512) as KeyParameter).key
    }

    private fun sha256(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b)
}
