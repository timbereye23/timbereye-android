// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.io.FileOutputStream
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * The device sign-in, kept on this phone only: its JSON encrypted with AES-256-GCM under a key that lives in the
 * Android Keystore (alias `com.timbereye.device-sign-in`, never exportable), written to [file] in
 * `noBackupFilesDir`, which is never backed up or transferred. A restored or copied file cannot be read on
 * another phone (the key does not travel). Readable without the screen unlocked, so uploads run in the
 * background. Nothing here is ever logged.
 *
 * File layout: one version byte (1), the 12-byte GCM nonce, the ciphertext with its tag.
 */
internal class KeystoreSecretStore(private val file: File, private val alias: String = "com.timbereye.device-sign-in") : SecretStore {
    @Synchronized
    override fun load(): ByteArray? {
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return null
        if (bytes.size < 1 + NONCE + 16 || bytes[0] != VERSION) return null
        return try {
            val key = existingKey() ?: return null
            val c = Cipher.getInstance(TRANSFORMATION)
            c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, 1, NONCE))
            c.doFinal(bytes, 1 + NONCE, bytes.size - 1 - NONCE)
        } catch (_: Exception) {
            // A key that was invalidated (or a file from elsewhere): nobody is signed in on this phone.
            null
        }
    }

    @Synchronized
    override fun save(data: ByteArray) {
        val c = Cipher.getInstance(TRANSFORMATION)
        c.init(Cipher.ENCRYPT_MODE, existingKey() ?: newKey())
        val nonce = c.iv
        check(nonce.size == NONCE) { "unexpected nonce size" }
        val sealed = c.doFinal(data)
        file.parentFile?.mkdirs()
        val temp = File(file.parentFile, "${file.name}.tmp-${UUID.randomUUID()}")
        FileOutputStream(temp).use { out ->
            out.write(byteArrayOf(VERSION))
            out.write(nonce)
            out.write(sealed)
            out.fd.sync()
        }
        if (!temp.renameTo(file)) {
            temp.delete()
            throw java.io.IOException("cannot write the sign-in")
        }
    }

    @Synchronized
    override fun delete() {
        file.delete()
        runCatching { keyStore().deleteEntry(alias) }
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }

    private fun existingKey(): SecretKey? = runCatching { (keyStore().getEntry(alias, null) as? KeyStore.SecretKeyEntry)?.secretKey }.getOrNull()

    private fun newKey(): SecretKey {
        val g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
        g.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return g.generateKey()
    }

    private companion object {
        const val PROVIDER = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val NONCE = 12
        const val VERSION: Byte = 1
    }
}
