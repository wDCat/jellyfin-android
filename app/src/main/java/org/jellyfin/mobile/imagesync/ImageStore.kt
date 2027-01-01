package org.jellyfin.mobile.imagesync

import android.content.Context
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.webkit.WebResourceResponse
import androidx.core.database.sqlite.transaction
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import org.jellyfin.mobile.app.AppPreferences
import org.jellyfin.mobile.data.dao.UserDao
import org.jellyfin.mobile.data.entity.ServerEntity
import org.jellyfin.mobile.data.entity.ServerUser
import org.json.JSONObject
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal val ServerUser.hex get() = user.userId.toString().replace("-", "")
internal val ServerUser.uniqueName get() = "art-${server.id}-${user.id}-$hex"

class ImageStores(context: Context, private val prefs: AppPreferences, private val users: UserDao) {
    private val root = File(context.noBackupFilesDir, "media_artwork")
    private val stores = ConcurrentHashMap<String, ImageStore>()

    internal fun account(): ServerUser? {
        val server = prefs.currentServerId ?: return null
        val user = prefs.currentUserId ?: return null
        return users.getServerUser(server, user)?.takeIf { !it.user.accessToken.isNullOrBlank() }
    }

    internal fun store(account: ServerUser) = stores.computeIfAbsent(account.uniqueName) {
        ImageStore(File(root, it))
    }

    internal fun intercept(server: ServerEntity, user: String?, url: Uri): WebResourceResponse? {
        if (user == "" || prefs.currentServerId != server.id || !root.exists()) return null
        val row = prefs.currentUserId ?: return null
        if (user != null && (!itemId.matches(user) || !File(root, "art-${server.id}-$row-$user").exists())) return null
        val key = artworkKey(url, Uri.parse(server.hostname).encodedPath.orEmpty().trimEnd('/') + "/") ?: return null
        return try {
            val account = account() ?: return null
            if (server.id != account.server.id || server.hostname != account.server.hostname) return null
            if (user != null && user != account.hex) return null
            if (!File(root, account.uniqueName).exists()) return null
            store(account).open(key)
        } catch (e: Exception) {
            Timber.w(e, "Failed to read synced artwork")
            null
        }
    }
}

internal data class SyncStats(val count: Long, val bytes: Long, val last: Long, val pending: String?)
internal data class Transfer(val row: Long, val key: String, val url: String)

internal class ImageStore(val dir: File) {
    // This lock covers the worker and destructive UI actions, never WebView reads.
    val exclusive = Mutex()
    private val db by lazy {
        dir.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(File(dir, "index.sqlite"), null).apply {
            enableWriteAheadLogging()
            execSQL("CREATE TABLE IF NOT EXISTS meta(name TEXT PRIMARY KEY, value TEXT NOT NULL)")
            execSQL("CREATE TABLE IF NOT EXISTS files(k TEXT PRIMARY KEY, id TEXT, path TEXT, mime TEXT, bytes INTEGER)")
            execSQL("CREATE INDEX IF NOT EXISTS by_item ON files(id)")
            execSQL("CREATE TABLE IF NOT EXISTS touched(id TEXT PRIMARY KEY)")
            execSQL("CREATE TABLE IF NOT EXISTS wanted(k TEXT PRIMARY KEY, url TEXT)")
        }
    }

    fun meta(name: String): String? = db.rawQuery("SELECT value FROM meta WHERE name=?", arrayOf(name)).use {
        if (it.moveToFirst()) it.getString(0) else null
    }

    private fun put(name: String, value: String) {
        db.execSQL("INSERT OR REPLACE INTO meta VALUES(?,?)", arrayOf(name, value))
    }

    fun stats() = db.rawQuery("SELECT count(*),sum(bytes) FROM files", null).use {
        it.moveToFirst()
        SyncStats(it.getLong(0), it.getLong(1), meta("last")?.toLong() ?: 0L, meta("pending"))
    }

    fun open(key: String): WebResourceResponse? =
        db.rawQuery("SELECT path,mime,bytes FROM files WHERE k=?", arrayOf(key)).use {
            if (!it.moveToFirst()) return null
            val file = File(dir, it.getString(0))
            if (file.length() != it.getLong(2)) return null
            WebResourceResponse(
                it.getString(1), null, 200, "OK", mapOf("Cache-Control" to "no-store"), file.inputStream(),
            )
        }

    fun removePartialFiles() {
        dir.listFiles { file -> file.extension == "part" }?.forEach { it.delete() }
    }

    fun begin(mode: String) = db.transaction {
        discardPlan()
        put("pending", mode)
    }

    fun stage(items: List<JSONObject>, requests: ArtworkRequests) = db.transaction {
        for (item in items) {
            val id = item.getString("Id").lowercase()
            require(itemId.matches(id))
            execSQL("INSERT OR IGNORE INTO touched VALUES(?)", arrayOf(id))
            val images = item.getJSONArray("Images")
            for (i in 0 until images.length()) {
                for (url in requests.variants(id, item.getString("Kind"), images.getJSONObject(i))) {
                    val key = requireNotNull(artworkKey(Uri.parse("/$url"), "/"))
                    execSQL("INSERT OR IGNORE INTO wanted VALUES(?,?)", arrayOf(key, url))
                }
            }
        }
    }

    // Mark the list complete only after receiving its last page. Until then a
    // partial response must never be interpreted as a list of deletions.
    fun seal(scope: String, version: Long) = db.transaction {
        put("nextScope", scope)
        put("nextVersion", version.toString())
    }

    fun next(after: Long, verify: Boolean): List<Transfer> {
        val filter = if (verify) "" else "AND NOT EXISTS(SELECT 1 FROM files WHERE files.k=wanted.k)"
        return db.rawQuery(
            "SELECT rowid,k,url FROM wanted WHERE rowid>? $filter ORDER BY rowid LIMIT 100",
            arrayOf(after.toString()),
        ).use { rows ->
            buildList {
                while (rows.moveToNext()) add(Transfer(rows.getLong(0), rows.getString(1), rows.getString(2)))
            }
        }
    }

    fun count(verify: Boolean): Int {
        val filter = if (verify) "" else "WHERE NOT EXISTS(SELECT 1 FROM files WHERE files.k=wanted.k)"
        return DatabaseUtils.longForQuery(db, "SELECT count(*) FROM wanted $filter", null).toInt()
    }

    fun intact(key: String): Boolean =
        db.rawQuery("SELECT path,bytes FROM files WHERE k=?", arrayOf(key)).use {
            if (!it.moveToFirst()) return false
            val file = File(dir, it.getString(0))
            file.length() == it.getLong(1) && isImage(file)
        }

    fun save(key: String, tmp: File, mime: String) {
        val old = db.rawQuery("SELECT path FROM files WHERE k=?", arrayOf(key)).use {
            if (it.moveToFirst()) it.getString(0) else null
        }
        val name = UUID.randomUUID().toString()
        val path = "${name.take(2)}/$name"
        val file = File(dir, path)
        file.parentFile?.mkdirs()
        if (!tmp.renameTo(file)) throw IOException("Failed to move image")
        try {
            db.execSQL(
                "INSERT OR REPLACE INTO files VALUES(?,?,?,?,?)",
                arrayOf<Any>(key, key.substringBefore('/'), path, mime, file.length()),
            )
        } catch (e: Exception) {
            file.delete()
            throw e
        }
        if (old != null) File(dir, old).delete()
    }

    suspend fun prune(full: Boolean) {
        val affected = if (full) "" else "id IN (SELECT id FROM touched) AND"
        val condition = "$affected k NOT IN (SELECT k FROM wanted)"
        while (true) {
            currentCoroutineContext().ensureActive()
            val obsolete = db.rawQuery("SELECT k,path FROM files WHERE $condition LIMIT 500", null).use { rows ->
                buildList { while (rows.moveToNext()) add(rows.getString(0) to rows.getString(1)) }
            }
            if (obsolete.isEmpty()) return
            obsolete.forEach { (_, path) -> remove(File(dir, path)) }
            db.transaction {
                obsolete.forEach { (key, _) -> delete("files", "k=?", arrayOf(key)) }
            }
        }
    }

    fun finish() = db.transaction {
        put("scope", checkNotNull(meta("nextScope")))
        put("version", checkNotNull(meta("nextVersion")))
        put("last", System.currentTimeMillis().toString())
        discardPlan()
    }

    fun discardPlan() {
        db.execSQL("DELETE FROM touched")
        db.execSQL("DELETE FROM wanted")
        db.execSQL("DELETE FROM meta WHERE name IN ('pending','nextVersion','nextScope')")
    }

    private fun remove(file: File) {
        if (file.exists() && !file.delete()) throw IOException("Failed to delete artwork")
    }

    fun clear() {
        dir.listFiles()?.filter { it.isDirectory || it.extension == "part" }?.forEach {
            if (!it.deleteRecursively()) throw IOException("Failed to clear artwork")
        }
        db.transaction {
            discardPlan()
            execSQL("DELETE FROM files")
            execSQL("DELETE FROM meta")
        }
        db.execSQL("VACUUM")
    }
}

internal fun isImage(file: File): Boolean {
    val options = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
    android.graphics.BitmapFactory.decodeFile(file.path, options)
    return options.outWidth > 0 && options.outHeight > 0
}
