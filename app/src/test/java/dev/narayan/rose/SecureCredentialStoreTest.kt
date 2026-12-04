package dev.narayan.rose

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.crypto.KeyGenerator

class SecureCredentialStoreTest {

    @Test
    fun encryptAndDecryptWithKey_roundTripsAndUsesRandomIv() {
        val keyGen = KeyGenerator.getInstance("AES")
        keyGen.init(256)
        val key = keyGen.generateKey()

        val secret = "my-ftp-passphrase-123!"
        val enc1 = SecureCredentialStore.encryptWithKey(secret, key)
        val enc2 = SecureCredentialStore.encryptWithKey(secret, key)

        assertTrue(enc1.startsWith("enc_v1:"))
        assertNotEquals(enc1, enc2)
        assertEquals(secret, SecureCredentialStore.decryptWithKey(enc1, key))
        assertEquals(secret, SecureCredentialStore.decryptWithKey(enc2, key))
    }
}
