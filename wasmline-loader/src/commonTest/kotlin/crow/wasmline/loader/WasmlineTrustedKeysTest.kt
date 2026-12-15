package crow.wasmline.loader

import crow.wasmline.loader.internal.crypto.Ed25519
import okio.ByteString.Companion.toByteString
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull

/**
 * Verifies exact, wildcard, and algorithm-specific trusted key lookup.
 *
 * Date: 2026-08-28
 * Author: crowforkotlin
 */
class WasmlineTrustedKeysTest {

    private fun ed25519Key(fill: Byte): ByteArray = ByteArray(32) { fill }

    @Test
    fun `exact match returns correct key`() {
        val key1 = ed25519Key(1)
        val key2 = ed25519Key(2)

        val keys = WasmlineTrustedKeySet.Builder()
            .add("Ed25519", keyId = "release", publicKey = key1)
            .add("Ed25519", keyId = "debug", publicKey = key2)
            .build()

        assertContentEquals(key1, keys.getPublicKey("Ed25519", "release"))
        assertContentEquals(key2, keys.getPublicKey("Ed25519", "debug"))
    }

    @Test
    fun `wildcard keyId matches any keyId for algorithm`() {
        val wildcardKey = ed25519Key(7)

        val keys = WasmlineTrustedKeySet.Builder()
            .add("Ed25519", keyId = null, publicKey = wildcardKey)
            .build()

        assertContentEquals(wildcardKey, keys.getPublicKey("Ed25519", "any-key-id"))
        assertContentEquals(wildcardKey, keys.getPublicKey("Ed25519", null))
    }

    @Test
    fun `exact match takes priority over wildcard`() {
        val exactKey = ed25519Key(1)
        val wildcardKey = ed25519Key(7)

        val keys = WasmlineTrustedKeySet.Builder()
            .add("Ed25519", keyId = null, publicKey = wildcardKey)
            .add("Ed25519", keyId = "release", publicKey = exactKey)
            .build()

        assertContentEquals(exactKey, keys.getPublicKey("Ed25519", "release"))
        assertContentEquals(wildcardKey, keys.getPublicKey("Ed25519", "other"))
    }

    @Test
    fun `unknown algorithm returns null`() {
        val keys = WasmlineTrustedKeySet.Builder()
            .add("Ed25519", keyId = null, publicKey = ed25519Key(1))
            .build()

        assertNull(keys.getPublicKey("UnknownSignatureAlgorithm", null))
    }

    @Test
    fun `unknown keyId without wildcard returns null`() {
        val keys = WasmlineTrustedKeySet.Builder()
            .add("Ed25519", keyId = "release", publicKey = ed25519Key(1))
            .build()

        assertNull(keys.getPublicKey("Ed25519", "unknown"))
    }

    @Test
    fun `addHex decodes hex string correctly`() {
        val hexKey = "01".repeat(32)
        val expectedBytes = ed25519Key(1)

        val keys = WasmlineTrustedKeySet.Builder()
            .addHex("Ed25519", keyId = null, publicKeyHex = hexKey)
            .build()

        assertContentEquals(expectedBytes, keys.getPublicKey("Ed25519", null))
    }

    @Test
    fun `rejects Ed25519 public key with invalid length`() {
        assertFailsWith<IllegalArgumentException> {
            WasmlineTrustedKeySet.Builder().add("Ed25519", keyId = null, publicKey = byteArrayOf())
        }
        assertFailsWith<IllegalArgumentException> {
            WasmlineTrustedKeySet.Builder().add("Ed25519", keyId = null, publicKey = ByteArray(31))
        }
        assertFailsWith<IllegalArgumentException> {
            WasmlineTrustedKeySet.Builder().add("Ed25519", keyId = null, publicKey = ByteArray(33))
        }
    }

    @Test
    fun `ed25519 verify returns false for invalid public key length`() {
        val message = "hello".encodeToByteArray().toByteString()
        val signature = ByteArray(64).toByteString()

        assertFalse(Ed25519.verify(message, signature, ByteArray(0).toByteString()))
        assertFalse(Ed25519.verify(message, signature, ByteArray(31).toByteString()))
        assertFalse(Ed25519.verify(message, signature, ByteArray(33).toByteString()))
    }

    @Test
    fun `empty key set returns null for all lookups`() {
        val keys = WasmlineTrustedKeySet.Builder().build()

        assertNull(keys.getPublicKey("Ed25519", null))
        assertNull(keys.getPublicKey("Ed25519", "any"))
    }

    @Test
    fun `fun interface SAM conversion works`() {
        val customKey = ed25519Key(10)
        val keys = WasmlineTrustedKeys { algorithm, keyId ->
            if (algorithm == "Ed25519" && keyId == "test") customKey else null
        }

        assertContentEquals(customKey, keys.getPublicKey("Ed25519", "test"))
        assertNull(keys.getPublicKey("Ed25519", "other"))
    }
}
