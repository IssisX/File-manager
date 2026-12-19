package com.issisx.filemanager

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection

/** User-authorized Drive API; no server, no client secret, no persistent OAuth token. */
class DriveOffload(
    initialToken: String,
    private val journal: OffloadJournal,
    private val tokenRefresher: (() -> String?)? = null,
    private val transport: DriveTransport = HttpsDriveTransport(),
    private val storageAllowed: () -> Boolean = { android.os.Environment.isExternalStorageManager() },
    private val chunkSizeBytes: Int = CHUNK,
    private val sleepMillis: (Long) -> Unit = { Thread.sleep(it) },
    private val maxRetries: Int = 4,
    expectedAccountId: String? = null
) {
    @Volatile private var currentToken: String = initialToken
    @Volatile private var boundAccountId: String? = expectedAccountId
    private val cancelled = AtomicBoolean(false)

    companion object {
        /**
         * Full Drive access, so the app's own folder list can show and search every folder in My Drive.
         * The narrower drive.file scope only showed app-made folders and needed Google's Play services
         * picker to reach any other folder; that picker could not be steered and often returned nothing.
         */
        const val SCOPE = "https://www.googleapis.com/auth/drive"
        const val OFFLOAD_ROOT_FOLDER = "File Manager Offloads"
        private const val STATUS_FOLDER_KEY = "\u0000fm-phone-status"
        private const val STATUS_PROP = "fm_kind"
        private const val STATUS_VALUE = "phone_status"
        private const val SCREEN_VALUE_PREFIX = "screen_picture_"
        private const val SCREEN_SET_VALUE = "screen_set"
        private const val FOLDER_MIME = "application/vnd.google-apps.folder"
        /** Up to 20,000 folders are read for name search before it says the search was partial. */
        private const val MAX_FOLDER_INDEX_PAGES = 20
        private const val API = "https://www.googleapis.com/drive/v3"
        private const val UPLOAD = "https://www.googleapis.com/upload/drive/v3/files"
        private const val FIELDS = "id,name,size,sha256Checksum,trashed,ownedByMe,parents,capabilities(canDownload)"
        private const val CHUNK = 4 * 1024 * 1024 // 4 MiB (multiple of Drive's 256 KiB chunk requirement)
        private const val STREAM_BUF = 64 * 1024
        private val ALLOWED_HOSTS = setOf("www.googleapis.com", "upload.googleapis.com")
        private val RANGE_REGEX = Regex("^bytes=0-([0-9]+)$", RegexOption.IGNORE_CASE)

        fun active() {
            if (Thread.currentThread().isInterrupted) throw InterruptedException("Cancelled")
        }

        fun hash(root: File, item: Recovery.Item): String = hash(root, item, { active() }, null)

        internal fun hash(
            root: File,
            item: Recovery.Item,
            checkActive: () -> Unit,
            onProgress: ((Long, Long) -> Unit)? = null
        ): String {
            val file = FileActions.validatedSource(root, item)
            val digest = MessageDigest.getInstance("SHA-256")
            var count = 0L
            var lastEmit = 0L
            file.inputStream().buffered().use { input ->
                val bytes = ByteArray(256 * 1024)
                while (true) {
                    checkActive()
                    val n = input.read(bytes)
                    if (n < 0) break
                    digest.update(bytes, 0, n)
                    count += n
                    if (onProgress != null && item.bytes > 0L) {
                        val now = System.nanoTime()
                        if (now - lastEmit >= 200_000_000L || count == item.bytes) {
                            onProgress(count, item.bytes)
                            lastEmit = now
                        }
                    }
                }
            }
            require(count == item.bytes) { "Local size changed" }
            FileActions.validatedSource(root, item)
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        fun matches(meta: JSONObject, id: String, bytes: Long, sha: String): Boolean =
            meta.optString("id") == id &&
                meta.has("trashed") && !meta.optBoolean("trashed", true) &&
                meta.optBoolean("ownedByMe", false) &&
                meta.optJSONObject("capabilities")?.optBoolean("canDownload", false) == true &&
                meta.optString("size").toLongOrNull() == bytes &&
                sha.matches(Regex("[0-9a-f]{64}")) &&
                meta.optString("sha256Checksum").equals(sha, true)

        /** Bounded 64-byte ASCII key for Drive appProperties (7 + 64 = 71 UTF-8 bytes <= 124-byte limit). */
        internal fun folderPropertyValue(pathKey: String): String =
            MessageDigest.getInstance("SHA-256")
                .digest(pathKey.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
    }

    enum class ErrorKind {
        AUTH_EXPIRED,
        PERMISSION_DENIED,
        QUOTA_EXCEEDED,
        RATE_LIMITED,
        TRANSIENT,
        CONFLICT,
        SESSION_EXPIRED,
        REMOTE_INVALID,
        INVALID_REQUEST
    }

    class DriveException(
        val kind: ErrorKind,
        val httpCode: Int,
        val reason: String,
        message: String,
        val retryAfterSeconds: Long? = null,
        val activationUrl: String? = null,
        val projectId: String? = null,
        val technicalDetail: String = "",
        cause: Throwable? = null
    ) : RuntimeException(message, cause) {
        val isRetryable: Boolean get() = kind == ErrorKind.RATE_LIMITED || kind == ErrorKind.TRANSIENT
        val stopsBatch: Boolean get() = kind == ErrorKind.AUTH_EXPIRED || kind == ErrorKind.PERMISSION_DENIED || kind == ErrorKind.QUOTA_EXCEEDED || kind == ErrorKind.RATE_LIMITED
        val isApiNotEnabled: Boolean get() = kind == ErrorKind.PERMISSION_DENIED && (reason == "accessNotConfigured" || reason == "SERVICE_DISABLED" || activationUrl != null)
    }

    data class DriveFolder(
        val id: String,
        val name: String,
        val parentId: String? = null,
        /** Where a search result sits, e.g. "My Drive" or the parent folder's name; null when unknown. */
        val location: String? = null,
        /** True when Drive reports the folder is shared: files put in it are visible to the people it is shared with. */
        val shared: Boolean = false,
        /** False for a folder someone else owns (for example one shared with this account). */
        val ownedByMe: Boolean = true
    ) {
        /** Files uploaded here can be seen by other people. */
        val visibleToOthers: Boolean get() = shared || !ownedByMe
    }

    /** Folder-name search results; [complete] is false when the account has more folders than were read. */
    data class FolderSearch(val folders: List<DriveFolder>, val complete: Boolean)

    data class TransferTarget(
        val item: Recovery.Item,
        val destinationFolderId: String = "",
        val destinationFolderName: String = "",
        val mirrorFolders: Boolean = false
    ) {
        fun destinationDisplayName(): String = when {
            destinationFolderId == OffloadJournal.UNKNOWN_DEST_ID -> "Unknown folder"
            destinationFolderName.isNotBlank() -> destinationFolderName
            destinationFolderId.isNotBlank() -> "Selected folder"
            mirrorFolders -> OFFLOAD_ROOT_FOLDER
            else -> "My Drive"
        }
    }

    data class Account(
        val id: String,
        val email: String,
        val quotaLimit: Long? = null,
        val quotaUsage: Long? = null
    ) {
        val quotaAvailable: Long?
            get() = if (quotaLimit != null && quotaUsage != null) (quotaLimit - quotaUsage).coerceAtLeast(0L) else null
    }

    data class Response(
        val code: Int,
        val body: String,
        val location: String?,
        val range: String?,
        val retryAfterSeconds: Long? = null
    )

    interface DriveTransport {
        fun execute(
            url: String,
            method: String,
            token: String,
            headers: Map<String, String> = emptyMap(),
            body: ByteArray? = null,
            streamLength: Long = -1L,
            streamWriter: (((ByteArray, Int, Int) -> Unit) -> Unit)? = null
        ): Response

        fun abortActive()
    }

    class HttpsDriveTransport(
        private val connectTimeoutMs: Int = 15_000,
        private val readTimeoutMs: Int = 60_000
    ) : DriveTransport {
        private val activeConnection = AtomicReference<HttpURLConnection?>(null)

        override fun abortActive() {
            activeConnection.getAndSet(null)?.disconnect()
        }

        override fun execute(
            url: String,
            method: String,
            token: String,
            headers: Map<String, String>,
            body: ByteArray?,
            streamLength: Long,
            streamWriter: (((ByteArray, Int, Int) -> Unit) -> Unit)?
        ): Response {
            val target = URL(url)
            require(
                target.protocol == "https" &&
                    target.host in ALLOWED_HOSTS &&
                    target.port in setOf(-1, 443) &&
                    target.userInfo == null
            ) { "Unexpected Drive endpoint" }
            val c = target.openConnection() as HttpsURLConnection
            activeConnection.set(c)
            try {
                c.instanceFollowRedirects = false
                c.connectTimeout = connectTimeoutMs
                c.readTimeout = readTimeoutMs
                c.requestMethod = method
                c.setRequestProperty("Authorization", "Bearer $token")
                headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
                if (streamWriter != null && streamLength >= 0L) {
                    c.doOutput = true
                    c.setFixedLengthStreamingMode(streamLength)
                    c.outputStream.use { out ->
                        streamWriter { buf, off, len -> out.write(buf, off, len) }
                    }
                } else if (body != null) {
                    c.doOutput = true
                    c.setFixedLengthStreamingMode(body.size)
                    c.outputStream.use { it.write(body) }
                }
                val status = c.responseCode
                val raw = try {
                    val stream = if (status in 200..299) c.inputStream else c.errorStream
                    stream?.use { Content.bounded(it, if (status in 200..299) 512 * 1024 else 64 * 1024) }
                } catch (_: IOException) {
                    null
                }
                val retryAfter = c.getHeaderField("Retry-After")?.trim()?.toLongOrNull()
                return Response(
                    code = status,
                    body = raw?.toString(Charsets.UTF_8).orEmpty(),
                    location = c.getHeaderField("Location"),
                    range = c.getHeaderField("Range"),
                    retryAfterSeconds = retryAfter
                )
            } finally {
                activeConnection.compareAndSet(c, null)
                c.disconnect()
            }
        }
    }

    data class BatchItemFailure(val path: String, val message: String)

    data class BatchResult(
        val total: Int,
        val attempted: Int,
        val verified: Int,
        val failed: Int,
        val paused: Int,
        val cancelled: Boolean,
        val blocker: String?,
        val failures: List<BatchItemFailure>
    )

    interface BatchListener {
        fun onItemStage(index: Int, total: Int, item: Recovery.Item, stage: String) {}
        fun onItemProgress(index: Int, total: Int, item: Recovery.Item, itemSent: Long, itemTotal: Long, batchSent: Long, batchTotal: Long) {}
    }

    fun updateToken(token: String) {
        if (token.isNotBlank()) currentToken = token
    }

    fun cancel() {
        cancelled.set(true)
        transport.abortActive()
    }

    private fun checkActive() {
        if (cancelled.get() || Thread.currentThread().isInterrupted) throw InterruptedException("Cancelled")
    }

    private fun parseDriveError(code: Int, body: String, retryAfterSeconds: Long?): DriveException {
        var reason = ""
        var apiMessage = ""
        var activationUrl: String? = null
        var projectId: String? = null
        if (body.isNotBlank()) {
            try {
                val err = JSONObject(body).optJSONObject("error")
                if (err != null) {
                    apiMessage = err.optString("message").trim()
                    val list = err.optJSONArray("errors")
                    if (list != null && list.length() > 0) {
                        reason = list.optJSONObject(0)?.optString("reason").orEmpty()
                    }
                    val details = err.optJSONArray("details")
                    if (details != null) {
                        for (i in 0 until details.length()) {
                            val d = details.optJSONObject(i) ?: continue
                            if (reason.isEmpty()) reason = d.optString("reason").orEmpty()
                            val consumer = d.optJSONObject("metadata")?.optString("consumer").orEmpty()
                            if (consumer.startsWith("projects/")) {
                                projectId = consumer.removePrefix("projects/").takeIf { it.isNotBlank() }
                            }
                            val links = d.optJSONArray("links")
                            if (links != null) {
                                for (j in 0 until links.length()) {
                                    val u = links.optJSONObject(j)?.optString("url").orEmpty()
                                    if (u.startsWith("https://console.developers.google.com/") || u.startsWith("https://console.cloud.google.com/")) {
                                        activationUrl = u
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (_: Exception) {
                // Non-JSON error body from proxy/gateway; classify by HTTP status.
            }
        }
        if (activationUrl == null && apiMessage.isNotEmpty()) {
            activationUrl = Regex("https://console\\.(?:developers|cloud)\\.google\\.com/[^\\s\"')]+")
                .find(apiMessage)?.value?.trimEnd('.', ',', ';')
        }
        if (projectId == null && activationUrl != null) {
            projectId = Regex("[?&]project=([A-Za-z0-9_-]+)").find(activationUrl)?.groupValues?.get(1)
        }
        if (projectId == null && apiMessage.isNotEmpty()) {
            projectId = Regex("project\\s+([0-9]{6,20})").find(apiMessage)?.groupValues?.get(1)
        }
        if (activationUrl == null && (reason == "accessNotConfigured" || reason == "SERVICE_DISABLED")) {
            activationUrl = if (projectId != null) {
                "https://console.developers.google.com/apis/api/drive.googleapis.com/overview?project=$projectId"
            } else {
                "https://console.cloud.google.com/apis/library/drive.googleapis.com"
            }
        }
        val kind = when {
            code == 401 || reason == "authError" -> ErrorKind.AUTH_EXPIRED
            code == 403 && reason in setOf("storageQuotaExceeded", "quotaExceeded", "teamDriveFileLimitExceeded") -> ErrorKind.QUOTA_EXCEEDED
            code == 429 || (code == 403 && reason in setOf("rateLimitExceeded", "userRateLimitExceeded", "sharingRateLimitExceeded")) -> ErrorKind.RATE_LIMITED
            code == 403 -> ErrorKind.PERMISSION_DENIED
            code == 409 -> ErrorKind.CONFLICT
            code == 404 || code == 410 -> ErrorKind.SESSION_EXPIRED
            code in setOf(408, 500, 502, 503, 504) -> ErrorKind.TRANSIENT
            else -> ErrorKind.INVALID_REQUEST
        }
        val detail = when (kind) {
            ErrorKind.AUTH_EXPIRED -> "Your Google Drive sign-in expired. Reconnect Google Drive to continue."
            ErrorKind.QUOTA_EXCEEDED -> "Google Drive is out of storage space. Your local files were kept."
            ErrorKind.RATE_LIMITED -> "Google Drive asked to slow down. Wait a moment and tap Resume."
            ErrorKind.PERMISSION_DENIED -> if (reason == "accessNotConfigured" || reason == "SERVICE_DISABLED") {
                "Google Drive is not enabled for this app's Google Cloud project yet. Enable Drive API once, then try again."
            } else {
                "Google Drive declined access. Reconnect Google Drive or check app access."
            }
            ErrorKind.TRANSIENT -> "Google Drive is temporarily unavailable. Tap Resume to try again."
            ErrorKind.CONFLICT -> "Google Drive reported a duplicate upload ID. Retrying automatically."
            ErrorKind.SESSION_EXPIRED -> "The upload session timed out. Tap Resume to continue."
            else -> "Google Drive could not complete this request. Try again."
        }
        val tech = buildString {
            append("HTTP ").append(code)
            if (reason.isNotEmpty()) append(" · ").append(reason)
            if (projectId != null) append(" · project ").append(projectId)
            if (apiMessage.isNotEmpty()) append("\n").append(apiMessage.take(240))
        }
        return DriveException(kind, code, reason, detail, retryAfterSeconds, activationUrl, projectId, tech)
    }

    private fun bindAccount(account: Account) {
        val expected = boundAccountId
        if (expected == null) {
            boundAccountId = account.id
        } else if (expected != account.id) {
            throw DriveException(
                ErrorKind.AUTH_EXPIRED,
                401,
                "accountMismatch",
                "Drive account mismatch; paused without sending data"
            )
        }
    }

    private fun verifyTokenAccount(token: String, expectedId: String): Boolean {
        return try {
            checkActive()
            val r = transport.execute(
                url = "$API/about?fields=user(permissionId,emailAddress)",
                method = "GET",
                token = token
            )
            if (r.code !in 200..299) return false
            val actualId = JSONObject(r.body).optJSONObject("user")?.optString("permissionId").orEmpty()
            actualId.isNotBlank() && actualId == expectedId
        } catch (e: InterruptedException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    private fun executeOnce(
        url: String,
        method: String = "GET",
        headers: Map<String, String> = emptyMap(),
        body: ByteArray? = null,
        streamLength: Long = -1L,
        streamWriter: (((ByteArray, Int, Int) -> Unit) -> Unit)? = null,
        beforeSend: (() -> Unit)? = null
    ): Response {
        checkActive()
        return try {
            val first = transport.execute(url, method, currentToken, headers, body, streamLength, streamWriter)
            if (first.code == 401 && tokenRefresher != null) {
                checkActive()
                val refreshed = tokenRefresher.invoke()
                if (!refreshed.isNullOrBlank() && refreshed != currentToken) {
                    val expected = boundAccountId
                    if (expected != null && !verifyTokenAccount(refreshed, expected)) {
                        throw DriveException(
                            ErrorKind.AUTH_EXPIRED,
                            401,
                            "accountMismatch",
                            "Refreshed Drive token did not match the approved account; paused without sending data"
                        )
                    }
                    currentToken = refreshed
                    checkActive()
                    beforeSend?.invoke() // the resend after a refresh counts as a new send
                    return transport.execute(url, method, currentToken, headers, body, streamLength, streamWriter)
                }
            }
            first
        } catch (e: IOException) {
            checkActive()
            throw DriveException(
                ErrorKind.TRANSIENT,
                0,
                "networkError",
                "Network error communicating with Google Drive: ${e.message ?: e.javaClass.simpleName}",
                cause = e
            )
        }
    }

    private fun backoffMs(attempt: Int, retryAfterSeconds: Long?): Long {
        if (retryAfterSeconds != null && retryAfterSeconds > 0L) {
            return (retryAfterSeconds.coerceAtMost(30L) * 1000L)
        }
        return (1000L shl attempt.coerceAtMost(4)).coerceAtMost(16_000L)
    }

    private fun requestWithRetry(
        url: String,
        method: String = "GET",
        headers: Map<String, String> = emptyMap(),
        body: ByteArray? = null,
        acceptCodes: Set<Int> = emptySet(),
        beforeSend: (() -> Unit)? = null,
        onRetry: ((Int, Long, String) -> Unit)? = null
    ): Response {
        var attempt = 0
        while (true) {
            checkActive()
            beforeSend?.invoke() // may throw to stop before this attempt (and each retry) is sent
            val error: DriveException = try {
                val r = executeOnce(url, method, headers, body, beforeSend = beforeSend)
                if (r.code in 200..299 || r.code in acceptCodes) return r
                parseDriveError(r.code, r.body, r.retryAfterSeconds)
            } catch (e: DriveException) {
                e
            }
            if (!error.isRetryable || attempt >= maxRetries) throw error
            val delay = backoffMs(attempt, error.retryAfterSeconds)
            attempt++
            onRetry?.invoke(attempt, delay, error.message ?: "Retrying")
            sleepMillis(delay)
        }
    }

    private fun ok(r: Response): JSONObject {
        if (r.code !in 200..299) throw parseDriveError(r.code, r.body, r.retryAfterSeconds)
        return JSONObject(r.body)
    }

    private fun id(value: String): String {
        require(value.matches(Regex("[A-Za-z0-9_-]{1,200}"))) { "Invalid Drive file ID" }
        return value
    }

    fun account(): Account {
        val json = ok(requestWithRetry("$API/about?fields=user(permissionId,emailAddress),storageQuota(limit,usage)"))
        val user = json.getJSONObject("user")
        val quota = json.optJSONObject("storageQuota")
        val account = Account(
            id = user.getString("permissionId"),
            email = user.getString("emailAddress"),
            quotaLimit = quota?.optString("limit")?.toLongOrNull(),
            quotaUsage = quota?.optString("usage")?.toLongOrNull()
        )
        require(account.id.isNotBlank() && account.email.isNotBlank()) { "Drive account identity unavailable" }
        bindAccount(account)
        return account
    }

    private fun metadata(remote: String): JSONObject? {
        val r = requestWithRetry("$API/files/${id(remote)}?fields=$FIELDS", acceptCodes = setOf(404))
        return if (r.code == 404) null else ok(r)
    }

    private fun newId(): String =
        id(ok(requestWithRetry("$API/files/generateIds?count=1&space=drive")).getJSONArray("ids").getString(0))

    private val folderCache = HashMap<String, String>()
    @Volatile private var cachedRootFolderId: String? = null

    private fun escapeDriveQueryLiteral(value: String): String =
        value.replace("\\", "\\\\").replace("'", "\\'")

    private fun findFolder(pathKey: String, parentId: String?, useCache: Boolean = true): String? {
        val propValue = folderPropertyValue(pathKey)
        if (useCache) folderCache[propValue]?.let { return it }
        val q = buildString {
            append("mimeType='").append(FOLDER_MIME).append("' and trashed=false")
            append(" and appProperties has { key='fm_path' and value='").append(propValue).append("' }")
            if (parentId != null) append(" and '").append(id(parentId)).append("' in parents")
            else append(" and 'root' in parents")
        }
        val encoded = URLEncoder.encode(q, "UTF-8")
        val found = ok(requestWithRetry("$API/files?q=$encoded&spaces=drive&fields=files(id)&pageSize=1"))
            .optJSONArray("files")
        if (found != null && found.length() > 0) {
            val existingId = id(found.getJSONObject(0).getString("id"))
            folderCache[propValue] = existingId
            return existingId
        }
        folderCache.remove(propValue)
        return null
    }

    private fun ensureFolder(name: String, pathKey: String, parentId: String?): String {
        findFolder(pathKey, parentId)?.let { return it }
        val propValue = folderPropertyValue(pathKey)
        // Drive accepts generated IDs for folders. Retry the same identity after an ambiguous response.
        val folderId = newId()
        val body = JSONObject()
            .put("id", folderId)
            .put("name", name)
            .put("mimeType", FOLDER_MIME)
            .put("appProperties", JSONObject().put("fm_path", propValue))
        if (parentId != null) body.put("parents", JSONArray().put(id(parentId)))
        val response = requestWithRetry(
            url = "$API/files?fields=id",
            method = "POST",
            headers = mapOf("Content-Type" to "application/json; charset=UTF-8"),
            body = body.toString().toByteArray(Charsets.UTF_8),
            acceptCodes = setOf(409)
        )
        val createdId = if (response.code == 409) {
            val existing = ok(requestWithRetry("$API/files/$folderId?fields=id,mimeType,trashed,appProperties,parents"))
            require(existing.optString("id") == folderId &&
                existing.optString("mimeType") == FOLDER_MIME &&
                existing.has("trashed") && !existing.optBoolean("trashed", true) &&
                existing.optJSONObject("appProperties")?.optString("fm_path") == propValue &&
                (parentId == null || existing.optJSONArray("parents")?.let { parents ->
                    (0 until parents.length()).any { parents.optString(it) == parentId }
                } == true)) { "Drive folder retry identity could not be verified" }
            folderId
        } else {
            id(ok(response).getString("id")).also { require(it == folderId) { "Unexpected Drive folder ID" } }
        }
        folderCache[propValue] = createdId
        return createdId
    }

    fun listFolders(parentId: String? = null): List<DriveFolder> {
        checkActive()
        val normalizedParent = parentId?.trim()?.takeIf { it.isNotEmpty() }?.let { id(it) }
        val parentClause = if (normalizedParent == null) "'root' in parents" else "'$normalizedParent' in parents"
        val q = "mimeType='$FOLDER_MIME' and trashed=false and $parentClause"
        val encoded = URLEncoder.encode(q, "UTF-8")
        val collected = ArrayList<DriveFolder>()
        val seenIds = HashSet<String>()
        val seenTokens = HashSet<String>()
        var pageToken: String? = null
        while (true) {
            checkActive()
            val tokenSuffix = if (pageToken != null) "&pageToken=${URLEncoder.encode(pageToken, "UTF-8")}" else ""
            val url = "$API/files?q=$encoded&spaces=drive&fields=nextPageToken,files(id,name,parents,shared,ownedByMe)&orderBy=name&pageSize=100$tokenSuffix"
            val json = ok(requestWithRetry(url))
            val arr = json.optJSONArray("files")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val folderId = obj.optString("id").trim()
                    val folderName = obj.optString("name").trim()
                    if (folderId.isEmpty() || folderName.isEmpty() || !seenIds.add(folderId)) continue
                    val pid = obj.optJSONArray("parents")?.optString(0)?.takeIf { it.isNotBlank() && it != "root" } ?: normalizedParent
                    collected.add(
                        DriveFolder(
                            id = folderId,
                            name = folderName,
                            parentId = pid,
                            shared = obj.optBoolean("shared", false),
                            ownedByMe = obj.optBoolean("ownedByMe", true)
                        )
                    )
                }
            }
            val next = json.optString("nextPageToken").trim()
            if (next.isEmpty() || !seenTokens.add(next)) break
            pageToken = next
        }
        return collected.sortedWith(compareBy<DriveFolder, String>(String.CASE_INSENSITIVE_ORDER) { it.name }.thenBy { it.id })
    }

    private class FolderIndex(val folders: List<DriveFolder>, val rootId: String, val complete: Boolean)

    @Volatile private var folderIndex: FolderIndex? = null

    /** Every folder the account can see (its own and ones shared with it), read once per client and reused. */
    private fun loadFolderIndex(): FolderIndex {
        folderIndex?.let { return it }
        val rootId = try {
            ok(requestWithRetry("$API/files/root?fields=id")).optString("id").trim()
        } catch (e: DriveException) {
            if (e.kind == ErrorKind.AUTH_EXPIRED) throw e
            ""
        }
        val q = URLEncoder.encode("mimeType='$FOLDER_MIME' and trashed=false", "UTF-8")
        val collected = ArrayList<DriveFolder>()
        val seenIds = HashSet<String>()
        var pageToken: String? = null
        var pages = 0
        var complete = false
        while (pages < MAX_FOLDER_INDEX_PAGES) {
            checkActive()
            val tokenSuffix = pageToken?.let { "&pageToken=${URLEncoder.encode(it, "UTF-8")}" }.orEmpty()
            val json = ok(requestWithRetry(
                "$API/files?q=$q&spaces=drive&fields=nextPageToken,files(id,name,parents,shared,ownedByMe)&pageSize=1000$tokenSuffix"
            ))
            pages++
            val arr = json.optJSONArray("files")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val folderId = obj.optString("id").trim()
                    val folderName = obj.optString("name").trim()
                    if (folderId.isEmpty() || folderName.isEmpty() || !seenIds.add(folderId)) continue
                    collected.add(
                        DriveFolder(
                            id = folderId,
                            name = folderName,
                            parentId = obj.optJSONArray("parents")?.optString(0)?.trim()?.takeIf { it.isNotEmpty() },
                            shared = obj.optBoolean("shared", false),
                            ownedByMe = obj.optBoolean("ownedByMe", true)
                        )
                    )
                }
            }
            val next = json.optString("nextPageToken").trim()
            if (next.isEmpty()) {
                complete = true
                break
            }
            if (next == pageToken) break
            pageToken = next
        }
        return FolderIndex(collected, rootId, complete).also { folderIndex = it }
    }

    /**
     * Folders whose name contains [rawTerm] anywhere in it (any part, any case), at most [limit].
     * Each is labelled with where it sits so same-named folders can be told apart, and carries
     * Drive's sharing flags so the upload window can say when other people will see uploads.
     * Google's own `name contains` query only matches the start of words, so the match is done here.
     */
    fun searchFolders(rawTerm: String, limit: Int = 60): FolderSearch {
        checkActive()
        val term = rawTerm.trim()
        if (term.isEmpty()) return FolderSearch(emptyList(), true)
        val index = loadFolderIndex()
        val byId = index.folders.associateBy { it.id }
        val matches = index.folders
            .filter { it.name.contains(term, ignoreCase = true) }
            .sortedWith(
                compareBy<DriveFolder> { it.visibleToOthers }
                    .thenBy { !it.name.startsWith(term, ignoreCase = true) }
                    .thenBy(String.CASE_INSENSITIVE_ORDER) { it.name }
                    .thenBy { it.id }
            )
            .take(limit)
            .map { f ->
                val pid = f.parentId
                val inRoot = pid == null || pid == "root" || pid == index.rootId
                val location = when {
                    pid != null && inRoot -> "My Drive"
                    pid != null -> byId[pid]?.name
                    !f.ownedByMe -> "Shared with you"
                    else -> null
                }
                f.copy(parentId = pid?.takeUnless { inRoot }, location = location)
            }
        return FolderSearch(matches, index.complete)
    }

    /** Forget the folder list read by [searchFolders], e.g. after creating a folder. */
    fun clearFolderIndex() {
        folderIndex = null
    }

    fun createFolder(rawName: String, parentId: String? = null): DriveFolder {
        checkActive()
        val cleanName = StorageToolkit.validateSingleName(rawName, "Folder name")
        val normalizedParent = parentId?.trim()?.takeIf { it.isNotEmpty() }?.let { id(it) }
        val existing = listFolders(normalizedParent)
        require(existing.none { it.name.equals(cleanName, ignoreCase = true) }) {
            "A folder named '$cleanName' already exists here"
        }
        val folderId = newId()
        val body = JSONObject()
            .put("id", folderId)
            .put("name", cleanName)
            .put("mimeType", FOLDER_MIME)
        if (normalizedParent != null) {
            body.put("parents", JSONArray().put(normalizedParent))
        }
        val response = requestWithRetry(
            url = "$API/files?fields=id,name,parents",
            method = "POST",
            headers = mapOf("Content-Type" to "application/json; charset=UTF-8"),
            body = body.toString().toByteArray(Charsets.UTF_8),
            acceptCodes = setOf(409)
        )
        val createdId = if (response.code == 409) {
            val check = ok(requestWithRetry("$API/files/$folderId?fields=id,name,mimeType,trashed,parents"))
            require(
                check.optString("id") == folderId &&
                    check.optString("mimeType") == FOLDER_MIME &&
                    check.has("trashed") && !check.optBoolean("trashed", true) &&
                    (normalizedParent == null || check.optJSONArray("parents")?.let { parents ->
                        (0 until parents.length()).any { parents.optString(it) == normalizedParent }
                    } == true)
            ) { "Could not verify created Drive folder" }
            folderId
        } else {
            id(ok(response).getString("id")).also { require(it == folderId) { "Unexpected Drive folder ID" } }
        }
        folderIndex = null
        return DriveFolder(id = createdId, name = cleanName, parentId = normalizedParent)
    }

    fun getFolder(folderId: String): DriveFolder {
        checkActive()
        val cleanId = id(folderId.trim())
        val r = requestWithRetry(
            "$API/files/$cleanId?fields=id,name,mimeType,trashed,parents,shared,ownedByMe",
            acceptCodes = setOf(404)
        )
        if (r.code == 404) {
            throw DriveException(
                ErrorKind.REMOTE_INVALID,
                404,
                "notFound",
                "That Google Drive folder is no longer available. Choose another folder."
            )
        }
        val meta = ok(r)
        val actualId = meta.optString("id").trim()
        val mime = meta.optString("mimeType").trim()
        val trashed = !meta.has("trashed") || meta.optBoolean("trashed", true)
        if (actualId != cleanId || trashed || mime != FOLDER_MIME) {
            throw IllegalArgumentException("Selected Drive item is not an active folder. Choose a folder.")
        }
        val name = meta.optString("name").trim().ifEmpty { "Selected folder" }
        val parentId = meta.optJSONArray("parents")?.optString(0)?.trim()?.takeIf { it.isNotEmpty() && it != "root" }
        return DriveFolder(
            id = cleanId,
            name = name,
            parentId = parentId,
            shared = meta.optBoolean("shared", false),
            ownedByMe = meta.optBoolean("ownedByMe", true)
        )
    }

    fun ensureDefaultOffloadRoot(): DriveFolder {
        val folderId = ensureFolder(OFFLOAD_ROOT_FOLDER, "", null)
        return DriveFolder(id = folderId, name = OFFLOAD_ROOT_FOLDER, parentId = null)
    }

    /**
     * Saves [text] as the one phone status file (My Drive › [PhoneStatus.FOLDER_NAME] › [PhoneStatus.FILE_NAME]),
     * replacing its contents in place so its link and ID stay the same. Only touches files this app created.
     * Returns the file's Drive ID.
     */
    fun writeStatusFile(text: String): String {
        require(PhoneStatus.isSafe(text)) { "Status text failed the privacy check" }
        val bytes = text.toByteArray(Charsets.UTF_8)
        // A key no real relative path can have, so it never matches an upload folder.
        val folderId = ensureFolder(PhoneStatus.FOLDER_NAME, STATUS_FOLDER_KEY, null)
        val q = "trashed=false and '${id(folderId)}' in parents and " +
            "appProperties has { key='$STATUS_PROP' and value='$STATUS_VALUE' }"
        val found = ok(requestWithRetry(
            "$API/files?q=${URLEncoder.encode(q, "UTF-8")}&spaces=drive&fields=files(id)&orderBy=modifiedTime%20desc&pageSize=1"
        )).optJSONArray("files")
        val existing = if (found != null && found.length() > 0) id(found.getJSONObject(0).getString("id")) else null
        if (existing != null) {
            // HttpURLConnection has no PATCH; Google APIs accept POST with a method override.
            val r = requestWithRetry(
                url = "$UPLOAD/$existing?uploadType=media&fields=id",
                method = "POST",
                headers = mapOf("X-HTTP-Method-Override" to "PATCH", "Content-Type" to "text/plain; charset=UTF-8"),
                body = bytes,
                acceptCodes = setOf(404)
            )
            if (r.code != 404) return id(ok(r).getString("id")).also { require(it == existing) { "Unexpected Drive file ID" } }
        }
        // Create with a generated ID so a retry after a lost response cannot make a second copy.
        val fileId = newId()
        val boundary = "fm_status_${fileId.takeLast(12)}"
        val meta = JSONObject()
            .put("id", fileId)
            .put("name", PhoneStatus.FILE_NAME)
            .put("mimeType", "text/plain")
            .put("parents", JSONArray().put(folderId))
            .put("appProperties", JSONObject().put(STATUS_PROP, STATUS_VALUE))
        val body = ("--$boundary\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n$meta\r\n" +
            "--$boundary\r\nContent-Type: text/plain; charset=UTF-8\r\n\r\n").toByteArray(Charsets.UTF_8) +
            bytes + "\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8)
        val r = requestWithRetry(
            url = "$UPLOAD?uploadType=multipart&fields=id",
            method = "POST",
            headers = mapOf("Content-Type" to "multipart/related; boundary=$boundary"),
            body = body,
            acceptCodes = setOf(409)
        )
        return if (r.code == 409) fileId else id(ok(r).getString("id")).also { require(it == fileId) { "Unexpected Drive file ID" } }
    }

    /**
     * Saves one screen picture into [slot] (1..[ScreenPictures.MAX_PICTURES]) of the phone status folder,
     * replacing that slot's earlier picture and name in place, so the folder never holds more than the maximum.
     * Only touches files this app created. Returns the file's Drive ID.
     */
    fun writeScreenPicture(slot: Int, name: String, jpeg: ByteArray, allowed: () -> Boolean = { true }): String {
        // Checked right before every request that carries the picture, retries included.
        val stillAllowed = { if (!allowed()) throw ScreenPicturesOffException() }
        require(slot in 1..ScreenPictures.MAX_PICTURES) { "Bad picture slot" }
        require(ScreenPictures.isSafeName(name)) { "Picture name failed the privacy check" }
        require(jpeg.isNotEmpty()) { "Empty picture" }
        val kind = "$SCREEN_VALUE_PREFIX$slot"
        val folderId = ensureFolder(PhoneStatus.FOLDER_NAME, STATUS_FOLDER_KEY, null)
        // Pictures show names: only send them into a folder nobody else can see. Unknown counts as shared.
        val folder = ok(requestWithRetry("$API/files/${id(folderId)}?fields=id,shared"))
        if (!folder.has("shared") || folder.optBoolean("shared", true)) throw SharedDestinationException()
        val q = "trashed=false and '${id(folderId)}' in parents and " +
            "appProperties has { key='$STATUS_PROP' and value='$kind' }"
        val found = ok(requestWithRetry(
            "$API/files?q=${URLEncoder.encode(q, "UTF-8")}&spaces=drive&fields=files(id,shared)&orderBy=modifiedTime%20desc&pageSize=1"
        )).optJSONArray("files")
        val hit = if (found != null && found.length() > 0) found.getJSONObject(0) else null
        // A replaced file keeps its sharing, so a shared slot is never reused.
        if (hit != null && (!hit.has("shared") || hit.optBoolean("shared", true))) throw SharedDestinationException()
        val existing = hit?.let { id(it.getString("id")) }
        if (existing != null) {
            val boundary = "fm_screen_${existing.takeLast(12)}"
            val r = requestWithRetry(
                url = "$UPLOAD/$existing?uploadType=multipart&fields=id",
                method = "POST",
                headers = mapOf("X-HTTP-Method-Override" to "PATCH", "Content-Type" to "multipart/related; boundary=$boundary"),
                body = multipart(boundary, JSONObject().put("name", name), "image/jpeg", jpeg),
                acceptCodes = setOf(404),
                beforeSend = stillAllowed
            )
            if (r.code != 404) return id(ok(r).getString("id")).also { require(it == existing) { "Unexpected Drive file ID" } }
        }
        val fileId = newId()
        val boundary = "fm_screen_${fileId.takeLast(12)}"
        val meta = JSONObject()
            .put("id", fileId)
            .put("name", name)
            .put("mimeType", "image/jpeg")
            .put("parents", JSONArray().put(folderId))
            .put("appProperties", JSONObject().put(STATUS_PROP, kind))
        val r = requestWithRetry(
            url = "$UPLOAD?uploadType=multipart&fields=id",
            method = "POST",
            headers = mapOf("Content-Type" to "multipart/related; boundary=$boundary"),
            body = multipart(boundary, meta, "image/jpeg", jpeg),
            acceptCodes = setOf(409),
            beforeSend = stillAllowed
        )
        return if (r.code == 409) fileId else id(ok(r).getString("id")).also { require(it == fileId) { "Unexpected Drive file ID" } }
    }

    /** [savedNames]: pictures Drive now holds with these bytes (sent or unchanged); skipped ones are not in it. */
    data class ScreenSetResult(val sent: Int, val unchanged: Int, val skippedShared: Int, val trashed: Int, val savedNames: Set<String>)

    /**
     * Saves an "every screen" set ([ScreenSet]) into the phone status folder: each picture replaces the
     * app-made file of the same name in place, a picture whose bytes match [unchangedNames] and already
     * exists is not sent again, and set files this set replaces but no longer has (a screen got shorter)
     * are moved to the trash. Only a [complete] set (every screen drawn) also trashes pictures of screens
     * it has none of; a partial set keeps those, so a screen that failed to draw keeps its last pictures.
     * Never sends into a shared folder; a shared file is left alone.
     * [allowed] is checked right before every request that sends a picture or trashes one, retries included.
     */
    fun writeScreenSet(
        pictures: List<Pair<String, ByteArray>>,
        sizes: Set<String>,
        unchangedNames: Set<String> = emptySet(),
        complete: Boolean = false,
        allowed: () -> Boolean = { true }
    ): ScreenSetResult {
        pictures.forEach { (name, bytes) ->
            require(ScreenSet.isSafeName(name) && ScreenSet.sizeOf(name) in sizes) { "Picture name failed the privacy check" }
            require(bytes.isNotEmpty()) { "Empty picture" }
        }
        val stillAllowed = { if (!allowed()) throw ScreenPicturesOffException() }
        stillAllowed()
        val folderId = ensureFolder(PhoneStatus.FOLDER_NAME, STATUS_FOLDER_KEY, null)
        val folder = ok(requestWithRetry("$API/files/${id(folderId)}?fields=id,shared"))
        if (!folder.has("shared") || folder.optBoolean("shared", true)) throw SharedDestinationException()

        // Every app-made set file in the folder (a few dozen at most).
        data class Existing(val id: String, val name: String, val shared: Boolean)
        val existing = ArrayList<Existing>()
        val q = "trashed=false and '${id(folderId)}' in parents and " +
            "appProperties has { key='$STATUS_PROP' and value='$SCREEN_SET_VALUE' }"
        var pageToken: String? = null
        val seenTokens = HashSet<String>()
        do {
            val token = pageToken?.let { "&pageToken=${URLEncoder.encode(it, "UTF-8")}" } ?: ""
            val page = ok(requestWithRetry(
                "$API/files?q=${URLEncoder.encode(q, "UTF-8")}&spaces=drive&fields=nextPageToken,files(id,name,shared)&pageSize=100$token"
            ))
            val files = page.optJSONArray("files")
            for (i in 0 until (files?.length() ?: 0)) {
                val f = files!!.getJSONObject(i)
                existing += Existing(id(f.getString("id")), f.optString("name"), !f.has("shared") || f.optBoolean("shared", true))
            }
            pageToken = page.optString("nextPageToken").takeIf { it.isNotBlank() && seenTokens.add(it) }
        } while (pageToken != null)
        val byName = existing.groupBy { it.name }

        var sent = 0
        var unchanged = 0
        var skippedShared = 0
        val savedNames = LinkedHashSet<String>()
        for ((name, bytes) in pictures) {
            val same = byName[name].orEmpty()
            if (same.any { it.shared }) {
                skippedShared++
                continue
            }
            val target = same.firstOrNull()
            if (target != null && name in unchangedNames) {
                unchanged++
                savedNames += name
                continue
            }
            if (target != null) {
                // HttpURLConnection has no PATCH; Google APIs accept POST with a method override.
                val r = requestWithRetry(
                    url = "$UPLOAD/${target.id}?uploadType=media&fields=id",
                    method = "POST",
                    headers = mapOf("X-HTTP-Method-Override" to "PATCH", "Content-Type" to "image/jpeg"),
                    body = bytes,
                    acceptCodes = setOf(404),
                    beforeSend = stillAllowed
                )
                if (r.code != 404) {
                    require(id(ok(r).getString("id")) == target.id) { "Unexpected Drive file ID" }
                    sent++
                    savedNames += name
                    continue
                }
            }
            val fileId = newId()
            val boundary = "fm_set_${fileId.takeLast(12)}"
            val meta = JSONObject()
                .put("id", fileId)
                .put("name", name)
                .put("mimeType", "image/jpeg")
                .put("parents", JSONArray().put(folderId))
                .put("appProperties", JSONObject().put(STATUS_PROP, SCREEN_SET_VALUE))
            val r = requestWithRetry(
                url = "$UPLOAD?uploadType=multipart&fields=id",
                method = "POST",
                headers = mapOf("Content-Type" to "multipart/related; boundary=$boundary"),
                body = multipart(boundary, meta, "image/jpeg", bytes),
                acceptCodes = setOf(409),
                beforeSend = stillAllowed
            )
            if (r.code != 409) require(id(ok(r).getString("id")) == fileId) { "Unexpected Drive file ID" }
            sent++
            savedNames += name
        }

        // Pictures of these sizes the new set no longer has: to the trash (restorable), never a shared one.
        // A partial set only tidies screens it drew (e.g. "3 of 3" when the screen now has 2 parts).
        val keep = pictures.mapTo(HashSet()) { it.first }
        val drawn = pictures.mapNotNullTo(HashSet()) { ScreenSet.screenKey(it.first) }
        var trashed = 0
        for (old in existing) {
            if (old.name in keep || old.shared || ScreenSet.sizeOf(old.name) !in sizes) continue
            if (!complete && ScreenSet.screenKey(old.name) !in drawn) continue
            // Switched off mid-save: saved pictures stay, as Settings promises; nothing more is trashed.
            val r = requestWithRetry(
                url = "$API/files/${old.id}?fields=id",
                method = "POST",
                headers = mapOf("X-HTTP-Method-Override" to "PATCH", "Content-Type" to "application/json; charset=UTF-8"),
                body = JSONObject().put("trashed", true).toString().toByteArray(Charsets.UTF_8),
                acceptCodes = setOf(404),
                beforeSend = stillAllowed
            )
            if (r.code != 404) {
                ok(r)
                trashed++
            }
        }
        return ScreenSetResult(sent, unchanged, skippedShared, trashed, savedNames)
    }

    /** The status folder or a picture slot is shared with someone; screen pictures are not sent there. */
    class SharedDestinationException : IllegalStateException("Drive status folder or picture is shared")

    /** Screen pictures were switched off before the picture was sent; nothing was sent. */
    class ScreenPicturesOffException : IllegalStateException("Screen pictures switched off")

    private fun multipart(boundary: String, meta: JSONObject, contentType: String, bytes: ByteArray): ByteArray =
        ("--$boundary\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n$meta\r\n" +
            "--$boundary\r\nContent-Type: $contentType\r\n\r\n").toByteArray(Charsets.UTF_8) +
            bytes + "\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8)

    private sealed class ExpectedPlacement {
        data object Unknown : ExpectedPlacement()
        data object MyDriveRoot : ExpectedPlacement()
        data class Folder(val folderId: String) : ExpectedPlacement()
        data object MissingFolder : ExpectedPlacement()
    }

    private fun hasParent(meta: JSONObject, expectedParentId: String): Boolean {
        val parents = meta.optJSONArray("parents") ?: return false
        for (i in 0 until parents.length()) {
            if (parents.optString(i) == expectedParentId) return true
        }
        return false
    }

    private fun resolveMyDriveRootId(): String? {
        cachedRootFolderId?.let { return it }
        val r = requestWithRetry("$API/files/root?fields=id", acceptCodes = setOf(403, 404))
        if (r.code !in 200..299) return null
        val rootId = JSONObject(r.body).optString("id").trim()
        if (rootId.isEmpty()) return null
        val validated = id(rootId)
        cachedRootFolderId = validated
        return validated
    }

    private fun isInMyDriveRoot(meta: JSONObject): Boolean {
        if (hasParent(meta, "root")) return true
        val rootId = resolveMyDriveRootId()
        if (rootId != null) return hasParent(meta, rootId)
        // Strict drive.file fallback when files/root is inaccessible: verify via server-side 'root' in parents query.
        val remoteId = meta.optString("id").trim()
        if (remoteId.isEmpty()) return false
        val remoteName = meta.optString("name")
        val q = buildString {
            append("'root' in parents and trashed=false")
            if (remoteName.isNotEmpty()) {
                append(" and name='").append(escapeDriveQueryLiteral(remoteName)).append("'")
            }
        }
        val encoded = URLEncoder.encode(q, "UTF-8")
        val seenTokens = HashSet<String>()
        var pageToken: String? = null
        while (true) {
            checkActive()
            val tokenSuffix = if (pageToken != null) "&pageToken=${URLEncoder.encode(pageToken, "UTF-8")}" else ""
            val url = "$API/files?q=$encoded&spaces=drive&fields=nextPageToken,files(id,parents)&pageSize=100$tokenSuffix"
            val json = ok(requestWithRetry(url))
            val arr = json.optJSONArray("files")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    if (obj.optString("id") == remoteId) {
                        val discoveredRoot = obj.optJSONArray("parents")?.optString(0)?.trim().orEmpty()
                        if (discoveredRoot.isNotEmpty() && discoveredRoot != "root") {
                            cachedRootFolderId = discoveredRoot
                        }
                        return true
                    }
                }
            }
            val next = json.optString("nextPageToken").trim()
            if (next.isEmpty() || !seenTokens.add(next)) break
            pageToken = next
        }
        return false
    }

    private fun matchesPlacement(meta: JSONObject, placement: ExpectedPlacement): Boolean = when (placement) {
        ExpectedPlacement.Unknown -> true
        ExpectedPlacement.MissingFolder -> false
        ExpectedPlacement.MyDriveRoot -> isInMyDriveRoot(meta)
        is ExpectedPlacement.Folder -> hasParent(meta, placement.folderId)
    }

    private fun matchesTarget(
        meta: JSONObject,
        remoteId: String,
        bytes: Long,
        sha: String,
        placement: ExpectedPlacement
    ): Boolean = matches(meta, remoteId, bytes, sha) && matchesPlacement(meta, placement)

    /** Look up expected target folder without creating missing folders on Drive. */
    private fun resolveExpectedPlacement(
        itemPath: String,
        destinationFolderId: String,
        mirrorFolders: Boolean
    ): ExpectedPlacement {
        val cleanDestId = destinationFolderId.trim()
        if (cleanDestId == OffloadJournal.UNKNOWN_DEST_ID) return ExpectedPlacement.Unknown
        if (!mirrorFolders) {
            return if (cleanDestId.isEmpty()) ExpectedPlacement.MyDriveRoot
            else ExpectedPlacement.Folder(id(cleanDestId))
        }
        var currentId = if (cleanDestId.isNotEmpty()) {
            id(cleanDestId)
        } else {
            findFolder("", null, useCache = false) ?: return ExpectedPlacement.MissingFolder
        }
        val parentRel = itemPath.substringBeforeLast('/', "")
        if (parentRel.isEmpty()) return ExpectedPlacement.Folder(currentId)
        var prefix = ""
        for (segment in parentRel.split('/').filter { it.isNotEmpty() }) {
            prefix = if (prefix.isEmpty()) segment else "$prefix/$segment"
            val pathKey = if (cleanDestId.isEmpty()) prefix else "$cleanDestId/$prefix"
            currentId = findFolder(pathKey, currentId, useCache = false) ?: return ExpectedPlacement.MissingFolder
        }
        return ExpectedPlacement.Folder(currentId)
    }

    private fun resolveDestinationFolder(
        itemPath: String,
        destinationFolderId: String,
        mirrorFolders: Boolean
    ): String? {
        val cleanDestId = destinationFolderId.trim()
        if (cleanDestId == OffloadJournal.UNKNOWN_DEST_ID) {
            throw DriveException(
                kind = ErrorKind.INVALID_REQUEST,
                httpCode = 400,
                reason = "unknownDestination",
                message = "The Drive folder for this earlier upload is unknown. Start a new upload to choose a folder."
            )
        }
        if (!mirrorFolders) {
            return cleanDestId.takeIf { it.isNotEmpty() }?.let { id(it) }
        }
        var currentId = if (cleanDestId.isNotEmpty()) {
            id(cleanDestId)
        } else {
            ensureFolder(OFFLOAD_ROOT_FOLDER, "", null)
        }
        val parentRel = itemPath.substringBeforeLast('/', "")
        if (parentRel.isEmpty()) return currentId
        var prefix = ""
        for (segment in parentRel.split('/').filter { it.isNotEmpty() }) {
            prefix = if (prefix.isEmpty()) segment else "$prefix/$segment"
            val pathKey = if (cleanDestId.isEmpty()) prefix else "$cleanDestId/$prefix"
            currentId = ensureFolder(segment, pathKey, currentId)
        }
        return currentId
    }

    private fun begin(item: Recovery.Item, remoteId: String, parentFolderId: String? = null): String {
        val meta = JSONObject()
            .put("id", remoteId)
            .put("name", item.file.name)
            .put("description", "File Manager offload. Original relative path: ${item.path}")
            .put("mimeType", "application/octet-stream")
        if (parentFolderId != null) {
            meta.put("parents", JSONArray().put(id(parentFolderId)))
        }
        val r = requestWithRetry(
            url = "$UPLOAD?uploadType=resumable&fields=$FIELDS",
            method = "POST",
            headers = mapOf(
                "Content-Type" to "application/json; charset=UTF-8",
                "X-Upload-Content-Type" to "application/octet-stream",
                "X-Upload-Content-Length" to item.bytes.toString()
            ),
            body = meta.toString().toByteArray(Charsets.UTF_8)
        )
        return r.location ?: error("Drive did not provide upload session")
    }

    private fun offset(r: Response, total: Long): Long {
        val range = r.range?.trim() ?: return 0L
        val last = RANGE_REGEX.matchEntire(range)?.groupValues?.get(1)?.toLongOrNull()
            ?: error("Invalid Drive upload range")
        require(last in 0 until total) { "Invalid Drive offset" }
        return last + 1
    }

    private fun probeSession(session: String, totalBytes: Long): Response =
        requestWithRetry(
            url = session,
            method = "PUT",
            headers = mapOf("Content-Range" to "bytes */$totalBytes"),
            body = byteArrayOf(),
            acceptCodes = setOf(308, 404, 410)
        )

    fun upload(
        root: File,
        item: Recovery.Item,
        account: Account,
        progress: (Long, Long) -> Unit,
        onStatus: ((String) -> Unit)? = null,
        mirrorFolders: Boolean = false,
        destinationFolderId: String = "",
        destinationFolderName: String = ""
    ): OffloadJournal.Entry {
        checkActive()
        bindAccount(account)
        val normDestId = destinationFolderId.trim()
        val normDestName = when {
            normDestId == OffloadJournal.UNKNOWN_DEST_ID -> ""
            destinationFolderName.trim().isNotEmpty() -> destinationFolderName.trim()
            normDestId.isNotEmpty() -> "Selected folder"
            mirrorFolders -> OFFLOAD_ROOT_FOLDER
            else -> "My Drive"
        }
        val sha = hash(root, item, { checkActive() }) { hashed, total ->
            val pct = if (total > 0L) ((hashed * 100L) / total).toInt().coerceIn(0, 100) else 100
            onStatus?.invoke("Checking ${item.file.name} ($pct%)")
        }
        val existing = journal.find(account.id, item, sha, normDestId, mirrorFolders)
        var entry = if (existing != null) {
            existing.copy(
                accountEmail = account.email,
                destFolderName = normDestName.ifEmpty { existing.destFolderName },
                status = if (existing.verified) OffloadJournal.Status.VERIFIED else OffloadJournal.Status.UPLOADING,
                lastError = "",
                attempts = existing.attempts + 1,
                updatedAt = System.currentTimeMillis()
            )
        } else {
            OffloadJournal.Entry(
                account = account.id,
                path = item.path,
                bytes = item.bytes,
                modified = item.modified,
                sha = sha,
                remote = newId(),
                session = "",
                verified = false,
                removed = false,
                status = OffloadJournal.Status.UPLOADING,
                bytesUploaded = 0L,
                lastError = "",
                attempts = 1,
                updatedAt = System.currentTimeMillis(),
                accountEmail = account.email,
                destFolderId = normDestId,
                destFolderName = normDestName,
                mirrorFolders = mirrorFolders
            )
        }
        if (entry.remote.isEmpty()) {
            entry = entry.copy(remote = newId())
        }
        journal.promoteWithSha(entry)

        var meta = metadata(entry.remote)
        var activePlacement: ExpectedPlacement = if (meta != null || entry.session.isNotEmpty()) {
            resolveExpectedPlacement(item.path, normDestId, mirrorFolders)
        } else {
            ExpectedPlacement.Unknown
        }
        if (meta != null && !matchesTarget(meta, entry.remote, item.bytes, sha, activePlacement)) {
            // Remote copy was trashed, corrupted, replaced, or moved out of the requested Drive folder; upload a fresh copy.
            entry = entry.copy(
                remote = newId(),
                session = "",
                verified = false,
                removed = false,
                status = OffloadJournal.Status.UPLOADING,
                bytesUploaded = 0L,
                lastError = ""
            )
            journal.save(entry)
            meta = null
        }

        if (meta == null) {
            var session = entry.session
            var position = 0L
            var completed = false

            if (session.isNotEmpty() && activePlacement == ExpectedPlacement.MissingFolder) {
                // Target mirrored folder no longer exists; discard stale session so begin() recreates the folder cleanly.
                session = ""
                position = 0L
                entry = entry.copy(session = "", bytesUploaded = 0L)
                journal.save(entry)
            }

            if (session.isNotEmpty()) {
                val probe = probeSession(session, item.bytes)
                when (probe.code) {
                    200, 201 -> {
                        completed = true
                        position = item.bytes
                    }
                    308 -> {
                        position = offset(probe, item.bytes)
                        entry = entry.copy(bytesUploaded = position)
                        journal.save(entry)
                        progress(position, item.bytes)
                    }
                    404, 410 -> {
                        // Session may have expired or already finalized on Drive; check metadata and placement before restarting.
                        meta = metadata(entry.remote)
                        if (meta != null && matchesTarget(meta, entry.remote, item.bytes, sha, activePlacement)) {
                            completed = true
                            position = item.bytes
                        } else {
                            if (meta != null) entry = entry.copy(remote = newId())
                            session = ""
                            position = 0L
                            entry = entry.copy(session = "", bytesUploaded = 0L)
                            journal.save(entry)
                            meta = null
                        }
                    }
                    else -> throw parseDriveError(probe.code, probe.body, probe.retryAfterSeconds)
                }
            }

            if (!completed) {
                var restarts = 0
                uploadLoop@ while (!completed) {
                    checkActive()
                    if (session.isEmpty()) {
                        val parentFolderId = resolveDestinationFolder(item.path, normDestId, mirrorFolders)
                        activePlacement = if (parentFolderId != null) {
                            ExpectedPlacement.Folder(parentFolderId)
                        } else {
                            ExpectedPlacement.MyDriveRoot
                        }
                        session = try {
                            begin(item, entry.remote, parentFolderId)
                        } catch (e: DriveException) {
                            if (e.kind == ErrorKind.CONFLICT) {
                                val existingMeta = metadata(entry.remote)
                                if (existingMeta != null && matchesTarget(existingMeta, entry.remote, item.bytes, sha, activePlacement)) {
                                    meta = existingMeta
                                    completed = true
                                    break@uploadLoop
                                }
                                entry = entry.copy(remote = newId(), session = "", bytesUploaded = 0L)
                                journal.save(entry)
                                begin(item, entry.remote, parentFolderId)
                            } else {
                                throw e
                            }
                        }
                        entry = entry.copy(session = session, bytesUploaded = position)
                        journal.save(entry)
                    }

                    val file = FileActions.validatedSource(root, item)
                    RandomAccessFile(file, "r").use { input ->
                        input.seek(position)
                        if (item.bytes == 0L) {
                            val response = requestWithRetry(
                                url = session,
                                method = "PUT",
                                headers = mapOf("Content-Type" to "application/octet-stream"),
                                body = byteArrayOf()
                            ) { attempt, delay, _ ->
                                onStatus?.invoke("Retrying empty file (${attempt}/${maxRetries}) in ${delay / 1000}s…")
                            }
                            require(response.code in 200..299) { "Drive empty upload HTTP ${response.code}" }
                            progress(0L, 0L)
                            completed = true
                        } else {
                            var chunkRetries = 0
                            while (position < item.bytes) {
                                checkActive()
                                val chunkLen = minOf(chunkSizeBytes.toLong(), item.bytes - position)
                                val end = position + chunkLen - 1L
                                val startPos = position
                                val headers = mapOf(
                                    "Content-Type" to "application/octet-stream",
                                    "Content-Range" to "bytes $startPos-$end/${item.bytes}"
                                )

                                val response: Response? = try {
                                    executeOnce(
                                        url = session,
                                        method = "PUT",
                                        headers = headers,
                                        streamLength = chunkLen,
                                        streamWriter = { write ->
                                            val buf = ByteArray(STREAM_BUF)
                                            var remaining = chunkLen
                                            var sent = 0L
                                            var lastEmit = 0L
                                            input.seek(startPos)
                                            while (remaining > 0L) {
                                                checkActive()
                                                val toRead = minOf(buf.size.toLong(), remaining).toInt()
                                                val n = input.read(buf, 0, toRead)
                                                if (n < 0) throw IOException("Local file truncated during upload")
                                                write(buf, 0, n)
                                                remaining -= n
                                                sent += n
                                                val now = System.nanoTime()
                                                if (now - lastEmit >= 150_000_000L || remaining == 0L) {
                                                    progress(startPos + sent, item.bytes)
                                                    lastEmit = now
                                                }
                                            }
                                        }
                                    )
                                } catch (e: DriveException) {
                                    if (!e.isRetryable || chunkRetries >= maxRetries) throw e
                                    val delay = backoffMs(chunkRetries, e.retryAfterSeconds)
                                    chunkRetries++
                                    onStatus?.invoke("Retrying after network error ($chunkRetries/$maxRetries) in ${delay / 1000}s…")
                                    sleepMillis(delay)
                                    val probe = probeSession(session, item.bytes)
                                    when (probe.code) {
                                        200, 201 -> {
                                            position = item.bytes
                                            completed = true
                                            break
                                        }
                                        308 -> {
                                            position = offset(probe, item.bytes)
                                            entry = entry.copy(bytesUploaded = position)
                                            journal.save(entry)
                                            progress(position, item.bytes)
                                            continue
                                        }
                                        404, 410 -> {
                                            require(restarts++ < 1) { "Drive upload session expired repeatedly; retry to resume" }
                                            session = ""
                                            position = 0L
                                            entry = entry.copy(session = "", bytesUploaded = 0L)
                                            journal.save(entry)
                                            break
                                        }
                                        else -> throw parseDriveError(probe.code, probe.body, probe.retryAfterSeconds)
                                    }
                                }

                                if (response == null) continue
                                when (response.code) {
                                    200, 201 -> {
                                        require(end + 1 == item.bytes) { "Premature upload completion" }
                                        position = item.bytes
                                        completed = true
                                        chunkRetries = 0
                                        entry = entry.copy(bytesUploaded = position)
                                        journal.save(entry)
                                        progress(position, item.bytes)
                                    }
                                    308 -> {
                                        val next = offset(response, item.bytes)
                                        if (next > position && next <= end + 1) {
                                            position = next
                                            chunkRetries = 0
                                            entry = entry.copy(bytesUploaded = position)
                                            journal.save(entry)
                                            progress(position, item.bytes)
                                        } else if (chunkRetries < maxRetries) {
                                            val delay = backoffMs(chunkRetries, response.retryAfterSeconds)
                                            chunkRetries++
                                            onStatus?.invoke("Resuming chunk ($chunkRetries/$maxRetries) in ${delay / 1000}s…")
                                            sleepMillis(delay)
                                        } else {
                                            error("Drive upload made no confirmed progress; retry to resume")
                                        }
                                    }
                                    404, 410 -> {
                                        val checkMeta = metadata(entry.remote)
                                        if (checkMeta != null && matchesTarget(checkMeta, entry.remote, item.bytes, sha, activePlacement)) {
                                            meta = checkMeta
                                            position = item.bytes
                                            completed = true
                                            break
                                        }
                                        require(restarts++ < 1) { "Drive upload session expired; retry to resume" }
                                        session = ""
                                        position = 0L
                                        entry = entry.copy(session = "", bytesUploaded = 0L)
                                        journal.save(entry)
                                        break
                                    }
                                    else -> {
                                        val err = parseDriveError(response.code, response.body, response.retryAfterSeconds)
                                        if (!err.isRetryable || chunkRetries >= maxRetries) throw err
                                        val delay = backoffMs(chunkRetries, err.retryAfterSeconds)
                                        chunkRetries++
                                        onStatus?.invoke("Drive ${response.code}, retrying ($chunkRetries/$maxRetries) in ${delay / 1000}s…")
                                        sleepMillis(delay)
                                        val probe = probeSession(session, item.bytes)
                                        when (probe.code) {
                                            200, 201 -> {
                                                position = item.bytes
                                                completed = true
                                                break
                                            }
                                            308 -> {
                                                position = offset(probe, item.bytes)
                                                entry = entry.copy(bytesUploaded = position)
                                                journal.save(entry)
                                                progress(position, item.bytes)
                                            }
                                            404, 410 -> {
                                                require(restarts++ < 1) { "Drive upload session expired; retry to resume" }
                                                session = ""
                                                position = 0L
                                                entry = entry.copy(session = "", bytesUploaded = 0L)
                                                journal.save(entry)
                                                break
                                            }
                                            else -> throw parseDriveError(probe.code, probe.body, probe.retryAfterSeconds)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                require(completed) { "Drive has not confirmed completion" }
            }
            if (meta == null) meta = metadata(entry.remote)
        } else {
            progress(item.bytes, item.bytes)
        }

        require(meta != null && matchesTarget(meta, entry.remote, item.bytes, sha, activePlacement)) {
            "Drive SHA-256, size, folder placement, or download access not verified; original retained"
        }
        val postSha = hash(root, item, { checkActive() }) { hashed, total ->
            val pct = if (total > 0L) ((hashed * 100L) / total).toInt().coerceIn(0, 100) else 100
            onStatus?.invoke("Verifying ${item.file.name} ($pct%)")
        }
        require(postSha == sha) {
            "Local content changed during transfer; original retained"
        }
        entry = entry.copy(
            verified = true,
            session = "",
            removed = false,
            status = OffloadJournal.Status.VERIFIED,
            bytesUploaded = item.bytes,
            lastError = "",
            updatedAt = System.currentTimeMillis()
        )
        journal.save(entry)
        return entry
    }

    /** Enqueue and transfer a batch with durable state, cancellation support, and per-file error isolation. */
    fun uploadBatch(
        root: File,
        account: Account,
        items: List<Recovery.Item>,
        listener: BatchListener = object : BatchListener {},
        mirrorFolders: Boolean = false,
        destinationFolderId: String = "",
        destinationFolderName: String = ""
    ): BatchResult = uploadTargets(
        root = root,
        account = account,
        targets = items.map {
            TransferTarget(
                item = it,
                destinationFolderId = destinationFolderId,
                destinationFolderName = destinationFolderName,
                mirrorFolders = mirrorFolders
            )
        },
        listener = listener
    )

    /** Enqueue and transfer targets where each item carries its own destination folder and subfolder preference. */
    fun uploadTargets(
        root: File,
        account: Account,
        targets: List<TransferTarget>,
        listener: BatchListener = object : BatchListener {},
        onQueued: (List<OffloadJournal.Entry>) -> Unit = {}
    ): BatchResult {
        bindAccount(account)
        val unique = targets.distinctBy {
            Triple(it.item.path, it.destinationFolderId.trim(), it.mirrorFolders)
        }
        val queued = journal.enqueueTargets(account, unique)
        onQueued(queued) // enqueueTargets returns only after its SQLite transaction commits.
        val totalBytes = unique.sumOf { it.item.bytes }
        var completedBytes = 0L
        var attempted = 0
        var verified = 0
        var failed = 0
        var paused = 0
        var wasCancelled = false
        var blocker: String? = null
        val failures = ArrayList<BatchItemFailure>()

        for ((index, target) in unique.withIndex()) {
            val item = target.item
            if (cancelled.get() || Thread.currentThread().isInterrupted || !storageAllowed()) {
                wasCancelled = true
                break
            }
            attempted++
            listener.onItemStage(index, unique.size, item, "Checking ${item.file.name}")
            try {
                upload(
                    root = root,
                    item = item,
                    account = account,
                    progress = { sent, total ->
                        listener.onItemProgress(index, unique.size, item, sent, total, completedBytes + sent, totalBytes)
                    },
                    onStatus = { msg -> listener.onItemStage(index, unique.size, item, msg) },
                    mirrorFolders = target.mirrorFolders,
                    destinationFolderId = target.destinationFolderId,
                    destinationFolderName = target.destinationFolderName
                )
                verified++
                completedBytes += item.bytes
            } catch (_: InterruptedException) {
                wasCancelled = true
                paused++
                val wasInterrupted = Thread.interrupted()
                try {
                    val latest = journal.findByFile(account.id, item, target.destinationFolderId, target.mirrorFolders) ?: queued[index]
                    if (!latest.verified && !latest.removed) {
                        journal.save(
                            latest.copy(
                                status = OffloadJournal.Status.PAUSED,
                                lastError = "Paused; tap Resume to continue",
                                updatedAt = System.currentTimeMillis()
                            )
                        )
                    }
                } finally {
                    if (wasInterrupted) Thread.currentThread().interrupt()
                }
                break
            } catch (e: Exception) {
                val msg = (e.message ?: e.javaClass.simpleName).take(240)
                val latest = journal.findByFile(account.id, item, target.destinationFolderId, target.mirrorFolders) ?: queued[index]
                if (e is DriveException && e.reason == "accountMismatch") {
                    wasCancelled = true
                    paused++
                    blocker = msg
                    if (!latest.verified && !latest.removed) {
                        journal.save(
                            latest.copy(
                                status = OffloadJournal.Status.PAUSED,
                                lastError = msg,
                                updatedAt = System.currentTimeMillis()
                            )
                        )
                    }
                    break
                }
                failed++
                failures.add(BatchItemFailure(item.path, msg))
                if (!latest.verified && !latest.removed) {
                    journal.save(
                        latest.copy(
                            status = OffloadJournal.Status.FAILED,
                            lastError = msg,
                            updatedAt = System.currentTimeMillis()
                        )
                    )
                }
                if (e is DriveException && e.stopsBatch) {
                    blocker = msg
                    break
                }
            }
        }
        return BatchResult(
            total = unique.size,
            attempted = attempted,
            verified = verified,
            failed = failed,
            paused = paused,
            cancelled = wasCancelled,
            blocker = blocker,
            failures = failures
        )
    }

    /** Fetch server metadata again and rehash local contents before an explicitly authorized delete. */
    fun removeVerified(root: File, account: Account, item: Recovery.Item, entry: OffloadJournal.Entry): FileActions.Change {
        checkActive()
        bindAccount(account)
        require(
            entry.verified &&
                !entry.removed &&
                entry.account == account.id &&
                entry.path == item.path &&
                entry.bytes == item.bytes &&
                entry.modified == item.modified
        ) { "No matching verified receipt" }
        require(hash(root, item, { checkActive() }) == entry.sha) { "Local content changed; original retained" }
        val meta = metadata(entry.remote)
        if (meta == null || !matches(meta, entry.remote, entry.bytes, entry.sha)) {
            val reason = when {
                meta == null -> "Drive copy missing; original retained"
                meta.optBoolean("trashed", false) -> "Drive copy was trashed; original retained"
                !meta.optBoolean("ownedByMe", false) -> "Drive copy ownership check failed; original retained"
                meta.optJSONObject("capabilities")?.optBoolean("canDownload", false) != true -> "Drive copy is not downloadable; original retained"
                else -> "Drive copy size or SHA-256 mismatch; original retained"
            }
            journal.save(
                entry.copy(
                    verified = false,
                    status = OffloadJournal.Status.FAILED,
                    lastError = reason,
                    updatedAt = System.currentTimeMillis()
                )
            )
            throw DriveException(ErrorKind.REMOTE_INVALID, 200, "remoteInvalid", reason)
        }
        check(storageAllowed()) { "Local permission revoked" }
        return FileActions.delete(root, item)
    }
}
