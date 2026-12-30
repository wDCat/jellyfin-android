package org.jellyfin.mobile.network.webdav

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jellyfin.mobile.network.HostsParser
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class WebDavMount(
    val id: String,
    val name: String,
    val root: HttpUrl,
    val alias: String,
    val username: String,
    val encryptedPassword: String,
    val enabled: Boolean,
) {
    companion object {
        fun normalizeAlias(value: String): String? {
            val host = runCatching { HostsParser.normalizeHost(value.trim()) }.getOrNull() ?: return null
            return host.takeIf {
                it.length <= 253 && it.any(Char::isLetter) &&
                    it.split('.').all { label -> label.matches(Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")) }
            }
        }
    }
}

/** No credentials in shared preferences, backups, media URLs or fragment arguments. */
class WebDavMountStore(context: Context) {
    private val file = AtomicFile(File(context.noBackupFilesDir, "webdav-mounts.json"))
    private val key by lazy {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        store.getKey(KEY, null) as? SecretKey ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(KEY, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build(),
            )
            generateKey()
        }
    }

    private val snapshot = MutableStateFlow(read())
    val changes = snapshot.asStateFlow()
    val mounts get() = snapshot.value.values.toList()
    fun active(alias: String) = snapshot.value[alias]?.takeIf { it.enabled }

    private fun read(): Map<String, WebDavMount> {
        if (!file.baseFile.exists()) return emptyMap()
        val entries = JSONArray(file.readFully().decodeToString())
        return (0 until entries.length()).map { index ->
            with(entries.getJSONObject(index)) {
                WebDavMount(
                    getString("id"), getString("name"), getString("root").toHttpUrl(),
                    getString("alias"), getString("username"), getString("password"), getBoolean("enabled"),
                )
            }
        }.associateBy { it.alias }
    }

    @Synchronized
    fun save(mount: WebDavMount, password: String? = null) {
        require(snapshot.value[mount.alias]?.id?.let { it == mount.id } != false)
        val updated = if (password == null) mount else mount.copy(encryptedPassword = encrypt(mount.id, password))
        val list = mounts.toMutableList()
        val index = list.indexOfFirst { it.id == mount.id }
        if (index < 0) list.add(updated) else list[index] = updated
        persist(list)
    }

    @Synchronized
    fun delete(id: String) = persist(mounts.filterNot { it.id == id })

    private fun persist(list: List<WebDavMount>) {
        val array = JSONArray()
        list.forEach {
            array.put(
                JSONObject().put("id", it.id).put("name", it.name).put("root", it.root.toString())
                    .put("alias", it.alias).put("username", it.username)
                    .put("password", it.encryptedPassword).put("enabled", it.enabled),
            )
        }
        val stream = file.startWrite()
        try {
            stream.write(array.toString().encodeToByteArray())
            file.finishWrite(stream)
        } catch (error: java.io.IOException) {
            file.failWrite(stream)
            throw error
        }
        snapshot.value = list.associateBy { it.alias }
    }

    private fun encrypt(id: String, password: String): String {
        if (password.isEmpty()) return ""
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD(id.encodeToByteArray())
        return Base64.encodeToString(cipher.iv + cipher.doFinal(password.encodeToByteArray()), Base64.NO_WRAP)
    }

    fun password(mount: WebDavMount): String {
        if (mount.encryptedPassword.isEmpty()) return ""
        val bytes = Base64.decode(mount.encryptedPassword, Base64.NO_WRAP)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, 0, IV_SIZE))
        cipher.updateAAD(mount.id.encodeToByteArray())
        return cipher.doFinal(bytes, IV_SIZE, bytes.size - IV_SIZE).decodeToString()
    }

    private companion object {
        const val KEY = "webdav-passwords"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_SIZE = 12
    }
}
