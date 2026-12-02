package org.taku.surf

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.AtomicFile
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.net.URI
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal data class SurfWebApp(
    val id: String,
    val kind: String,
    val name: String,
    val startUrl: String,
    val scope: String?,
    val origin: String,
    val icon: String?,
) {
    fun contains(url: String): Boolean = kind == "pwa" && scope != null && inWebAppScope(url, scope)

    fun json(includeIcon: Boolean = true): JSONObject = JSONObject()
        .put("webAppId", id)
        .put("kind", kind)
        .put("name", name)
        .put("startUrl", startUrl)
        .put("scope", scope ?: JSONObject.NULL)
        .put("origin", origin)
        .apply { if (includeIcon) put("icon", icon ?: JSONObject.NULL) }
}

internal class SurfWebApps(context: Context) {
    private enum class SyncState(val value: String) {
        PLACE("placement_pending"), PLACED("placed"), REMOVE("removal_pending"),
    }

    private data class Record(val app: SurfWebApp, val state: SyncState) {
        fun json(includeIcon: Boolean = true) = app.json(includeIcon).put("syncState", state.value)
    }

    private data class Preview(val app: SurfWebApp, val manifestReason: String?, val iconReason: String?)
    private data class Candidate(
        val sessionId: String,
        val documentId: String,
        val owner: String?,
        val expiresAt: Long,
        val app: SurfWebApp,
    )

    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val candidates = LinkedHashMap<String, Candidate>()
    private val worker = Executors.newSingleThreadExecutor { task -> Thread(task, "SurfWebApps") }
    private val file = AtomicFile(File(appContext.filesDir, "surf-web-apps.json"))
    private val records by lazy { loadRecords() }
    private val reconciled = CompletableFuture<Unit>()

    init {
        worker.execute {
            try {
                runCatching { records.values.filter { it.state != SyncState.PLACED } }.getOrNull()?.forEach { record ->
                    runCatching { sync(record) }
                }
            } finally {
                reconciled.complete(Unit)
            }
        }
    }

    fun afterReconcile(callback: () -> Unit) {
        var finished = false
        val finish = Runnable {
            if (!finished) {
                finished = true
                callback()
            }
        }
        main.postDelayed(finish, RECONCILE_RECEIVER_TIMEOUT_MS)
        reconciled.thenRun {
            main.removeCallbacks(finish)
            main.post(finish)
        }
    }

    fun inspect(
        sessionId: String,
        documentId: String,
        url: String,
        title: String?,
        page: SurfPage,
        allocationId: String?,
        pageOwner: String?,
        guard: () -> Unit,
        callback: (Result<JSONObject>) -> Unit,
    ) {
        val origin = surfOrigin(url)
        if (origin == null || url.length > URL_LIMIT) {
            callback(Result.failure(SurfError("DOCUMENT_NOT_READY", "The page URL cannot be installed")))
            return
        }
        page.inspect(documentId, pageOwner, guard) metadata@ { payload ->
            val data = payload.getOrElse { error ->
                if (error is SurfError && error.code == "NO_WEBVIEW_FEATURE") {
                    JSONObject().put("manifestReason", "NO_WEBVIEW_FEATURE")
                } else {
                    callback(Result.failure(error))
                    return@metadata
                }
            }
            worker.execute {
                val resolved = runCatching { resolvePreview(data, url, title, origin) }
                main.post {
                    callback(runCatching {
                        guard()
                        val preview = resolved.getOrThrow()
                        val now = SystemClock.elapsedRealtime()
                        candidates.values.removeAll { it.expiresAt <= now }
                        if (candidates.size >= CANDIDATE_LIMIT) {
                            throw SurfError("RESULT_TOO_LARGE", "Too many installation previews are still active")
                        }
                        val id = UUID.randomUUID().toString()
                        candidates[id] = Candidate(sessionId, documentId, allocationId, now + CANDIDATE_TTL_MS, preview.app)
                        preview.app.json()
                            .put("candidateId", id)
                            .put("expiresInSeconds", CANDIDATE_TTL_MS / 1_000)
                            .put("manifestReason", preview.manifestReason ?: JSONObject.NULL)
                            .put("iconReason", preview.iconReason ?: JSONObject.NULL)
                    })
                }
            }
        }
    }

    fun install(
        candidateId: String,
        allocationId: String?,
        isCurrent: (sessionId: String, documentId: String, origin: String) -> Boolean,
        guard: () -> Unit,
        callback: (Result<JSONObject>) -> Unit,
    ) {
        val candidate = candidates[candidateId]?.takeIf { it.owner == allocationId }
        if (candidate == null) {
            callback(Result.failure(expired()))
            return
        }
        val validate = {
            guard()
            if (SystemClock.elapsedRealtime() >= candidate.expiresAt) throw expired()
            if (!isCurrent(candidate.sessionId, candidate.documentId, candidate.app.origin)) {
                throw SurfError("STALE_DOCUMENT", "The installation candidate belongs to a previous document")
            }
        }
        runCatching(validate).onFailure { callback(Result.failure(it)); return }
        enqueue({
            val pending = Record(candidate.app, SyncState.PLACE)
            checkOnMain(validate)
            saveRecord(pending.app.id, pending)
            val receipt = sync(pending)
            pending.copy(state = SyncState.PLACED).json()
                .put("page", receipt.getInt("page"))
                .put("index", receipt.getInt("index"))
                .put("key", receipt.getString("key"))
        }) { answer ->
            callback(runCatching { guard(); answer.getOrThrow() })
        }
    }

    fun list(callback: (Result<JSONObject>) -> Unit) = enqueue({
        JSONObject().put("webApps", JSONArray().apply {
            records.values.sortedBy { it.app.id }.forEach { put(it.json(includeIcon = false)) }
        })
    }, callback)

    fun remove(webAppId: String, callback: (Result<JSONObject>) -> Unit) = enqueue({
        val record = records[webAppId] ?: throw notFound()
        val pending = record.copy(state = SyncState.REMOVE)
        saveRecord(webAppId, pending)
        sync(pending)
        JSONObject().put("webAppId", webAppId).put("removed", true)
    }, callback)

    fun lookup(webAppId: String, callback: (Result<SurfWebApp>) -> Unit) = enqueue({
        records[webAppId]?.takeIf { it.state != SyncState.REMOVE }?.app ?: throw notFound()
    }, callback)

    private fun resolvePreview(data: JSONObject, page: String, title: String?, origin: String): Preview {
        val start = data.url("startUrl", origin)
        val scope = data.url("scope", origin)
        val identity = data.url("identity", origin)
        val name = (data.opt("name") as? String)?.trim()?.take(512)?.takeIf { it.isNotEmpty() }
        val manifest = data.url("manifestUrl", origin)
        if (origin.startsWith("https://") && name != null && manifest != null && start != null &&
            scope != null && identity != null && inWebAppScope(start, scope) && URI(identity).rawFragment == null &&
            URI(scope).let { it.rawQuery == null && it.rawFragment == null }
        ) {
            val icon = if (data.url("iconUrl", origin) != null) thumbnail(data.opt("icon") as? String) else null
            val app = SurfWebApp(appId("pwa", identity), "pwa", name, start, scope, origin, icon)
            val iconReason = if (icon == null) data.reason("iconReason", "ICON_UNDECODABLE") else null
            return Preview(app, null, iconReason)
        }
        val shortTitle = title?.trim()?.take(512)?.takeIf { it.isNotEmpty() } ?: URI(origin).host
        val app = SurfWebApp(appId("shortcut", page), "shortcut", shortTitle, page, null, origin, null)
        return Preview(app, data.reason("manifestReason", "MANIFEST_INVALID"), "ICON_NOT_FOUND")
    }

    private fun <T> enqueue(operation: () -> T, callback: (Result<T>) -> Unit) {
        worker.execute {
            val answer = runCatching(operation)
            main.post { callback(answer) }
        }
    }

    private fun checkOnMain(validate: () -> Unit) {
        val result = CompletableFuture<Result<Unit>>()
        main.post { result.complete(runCatching(validate)) }
        val checked = try { result.get(2, TimeUnit.SECONDS) } catch (_: Exception) {
            throw SurfError("TIMEOUT", "The browser could not verify the installation candidate")
        }
        checked.getOrThrow()
    }

    private fun loadRecords(): MutableMap<String, Record> {
        val loaded = LinkedHashMap<String, Record>()
        val bytes = try { file.readFully() } catch (_: FileNotFoundException) { return loaded }
        try {
            val array = JSONArray(bytes.toString(Charsets.UTF_8))
            for (index in 0 until array.length()) {
                val record = parseRecord(array.getJSONObject(index))
                loaded[record.app.id] = record
            }
            return loaded
        } catch (_: Exception) {
            throw SurfError("STORAGE_UNAVAILABLE", "Surf could not read the installation records")
        }
    }

    private fun parseRecord(json: JSONObject): Record {
        val app = SurfWebApp(
            json.getString("webAppId"), json.getString("kind"), json.getString("name"),
            json.getString("startUrl"), json.opt("scope") as? String, json.getString("origin"),
            json.opt("icon") as? String,
        )
        val state = SyncState.values().first { it.value == json.getString("syncState") }
        return Record(app, state)
    }

    private fun saveRecord(id: String, record: Record?) {
        val bytes = JSONArray().apply {
            records.forEach { (key, value) -> if (key != id) put(value.json()) }
            record?.let { put(it.json()) }
        }.toString().toByteArray(Charsets.UTF_8)
        try {
            val stream = file.startWrite()
            try {
                stream.write(bytes)
                file.finishWrite(stream)
            } catch (error: Exception) {
                file.failWrite(stream)
                throw error
            }
        } catch (_: Exception) {
            throw SurfError("STORAGE_UNAVAILABLE", "Surf could not save the installation change")
        }
        if (record == null) records.remove(id) else records[id] = record
    }

    private fun sync(record: Record): JSONObject {
        val app = record.app
        val args = JSONObject().put("webAppId", app.id)
        if (record.state == SyncState.PLACE) {
            args.put("label", app.name)
            app.icon?.let { args.put("icon", it) }
            val receipt = homeCall("webapps/place", args)
            if (receipt.optString("webAppId") != app.id || receipt.optString("key") != "pwa:${app.id}" ||
                receipt.optInt("page", -1) < 0 || receipt.optInt("index", -1) < 0
            ) throw homeUnavailable()
            saveRecord(app.id, record.copy(state = SyncState.PLACED))
            return receipt
        }
        check(record.state == SyncState.REMOVE)
        val receipt = homeCall("webapps/unplace", args)
        if (receipt.optString("webAppId") != app.id || receipt.opt("removed") !is Boolean) throw homeUnavailable()
        saveRecord(app.id, null)
        return receipt
    }

    private fun homeCall(method: String, args: JSONObject): JSONObject {
        return runCatching {
            val pm = appContext.packageManager
            val provider = pm.resolveContentProvider(HOME_AUTHORITY, 0)
            if (provider?.packageName != HOME_PACKAGE ||
                pm.checkSignatures(appContext.packageName, HOME_PACKAGE) != PackageManager.SIGNATURE_MATCH
            ) throw homeUnavailable()
            val raw = appContext.contentResolver.call(HOME, method, args.toString(), null)?.getString("result")
                ?: throw homeUnavailable()
            val reply = JSONObject(raw)
            if (reply.opt("ok") != true) throw homeUnavailable()
            reply.getJSONObject("result")
        }.getOrElse { throw homeUnavailable() }
    }

    companion object {
        private const val URL_LIMIT = 4096
        private const val CANDIDATE_TTL_MS = 60_000L
        private const val RECONCILE_RECEIVER_TIMEOUT_MS = 8_000L
        private const val CANDIDATE_LIMIT = 64
        private const val ICON_LIMIT = 512 * 1024
        private const val THUMBNAIL_SIZE = 112
        private const val THUMBNAIL_LIMIT = 64 * 1024
        private const val HOME_PACKAGE = "org.agentos.agent"
        private const val HOME_AUTHORITY = "org.agentos.agent.home-layout"
        private val HOME = Uri.parse("content://$HOME_AUTHORITY")
        private val REASON = Regex("[A-Z_]{1,48}")

        private fun JSONObject.url(key: String, origin: String): String? = (opt(key) as? String)
            ?.takeIf { it.length <= URL_LIMIT && httpSurfUrl(it) == it && surfOrigin(it) == origin && webAppPath(it) != null }

        private fun JSONObject.reason(key: String, fallback: String): String = (opt(key) as? String)
            ?.takeIf(REASON::matches) ?: fallback

        private fun appId(kind: String, identity: String): String = MessageDigest.getInstance("SHA-256")
            .digest("$kind\n$identity".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xff) }

        private fun expired() = SurfError("CANDIDATE_EXPIRED", "The installation candidate is absent or expired")
        private fun notFound() = SurfError("WEBAPP_NOT_FOUND", "The installed website was not found")
        private fun homeUnavailable() = SurfError("HOME_UNAVAILABLE", "Taku Home did not acknowledge the installation change")

        private fun thumbnail(encoded: String?): String? {
            if (encoded == null || encoded.length > ((ICON_LIMIT + 2) / 3) * 4) return null
            val bytes = try { Base64.decode(encoded, Base64.NO_WRAP) } catch (_: IllegalArgumentException) { return null }
            if (bytes.isEmpty() || bytes.size > ICON_LIMIT) return null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            val edge = maxOf(bounds.outHeight, bounds.outWidth)
            if (bounds.outHeight < 1 || bounds.outWidth < 1 || edge > 8192) return null
            val sample = Integer.highestOneBit(maxOf(1, edge / THUMBNAIL_SIZE))
            val decoded = BitmapFactory.decodeByteArray(
                bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample },
            ) ?: return null
            val decodedEdge = maxOf(decoded.width, decoded.height)
            val scaled = if (decodedEdge <= THUMBNAIL_SIZE) decoded else Bitmap.createScaledBitmap(
                decoded,
                maxOf(1, decoded.width * THUMBNAIL_SIZE / decodedEdge),
                maxOf(1, decoded.height * THUMBNAIL_SIZE / decodedEdge),
                true,
            )
            try {
                val encodedThumb = ByteArrayOutputStream()
                if (!scaled.compress(Bitmap.CompressFormat.PNG, 100, encodedThumb) || encodedThumb.size() > THUMBNAIL_LIMIT) {
                    return null
                }
                return Base64.encodeToString(encodedThumb.toByteArray(), Base64.NO_WRAP)
            } finally {
                if (scaled !== decoded) scaled.recycle()
                decoded.recycle()
            }
        }
    }
}

private fun inWebAppScope(url: String, scope: String): Boolean {
    val origin = surfOrigin(url) ?: return false
    if (surfOrigin(scope) != origin) return false
    val urlPath = webAppPath(url) ?: return false
    val scopePath = webAppPath(scope) ?: return false
    return urlPath.startsWith(scopePath)
}

private val dotSegment = Regex("(?:\\.|%2[eE]){1,2}")

private fun webAppPath(url: String): String? {
    val path = URI(url).rawPath.ifEmpty { "/" }
    return path.takeUnless { it.split('/').any(dotSegment::matches) }
}
