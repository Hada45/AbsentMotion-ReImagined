package app.absentmotion.mep

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

data class CloudRoomSnapshot(
    val roomCode: String,
    val roomSecret: String,
    val manifest: MepProject,
    val commits: List<MepCommit>,
    val peers: List<MepPeerPresence>,
)

object MepCloudSync {
    const val DEFAULT_BASE_URL = "https://absentmotion-mep.open-motion-website.workers.dev"
    private const val CHUNK_SIZE = 512 * 1024 // 512 KiB chunks
    private const val CONNECT_TIMEOUT_MS = 12_000
    private const val READ_TIMEOUT_MS = 30_000

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected.asStateFlow()

    private val wsJobs = ConcurrentHashMap<String, Job>()
    private val activeSockets = ConcurrentHashMap<String, MepRawWebSocket>()
    private val activeRepos = ConcurrentHashMap<String, MepRepo>()
    private val roomCodeByRepo = ConcurrentHashMap<String, String>()
    private val inFlightCommits = ConcurrentHashMap.newKeySet<String>()

    fun baseUrl(): String =
        System.getProperty("am.mep.cloudUrl")?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() } ?: DEFAULT_BASE_URL

    fun extractRoomCode(input: String): String {
        val raw = input.trim()
        if (raw.startsWith("AM-MEP1-")) {
            val encoded = raw.removePrefix("AM-MEP1-")
            val parsed = runCatching {
                val decoded = Base64.getUrlDecoder().decode(encoded)
                JSONObject(String(decoded, Charsets.UTF_8)).optString("c", "")
            }.getOrDefault("")
            if (parsed.isNotBlank()) return MepRepo.normalizeRoomCode(parsed)
        }
        return MepRepo.normalizeRoomCode(raw)
    }

    suspend fun publishRoom(
        repo: MepRepo,
        project: MepProject,
        onProgress: ((String, Float?) -> Unit)? = null,
    ): Result<MepProject> = withContext(Dispatchers.IO) {
        runCatching {
            val secret = project.roomSecret.ifEmpty { MepRepo.generateRoomSecret() }
            val ready = if (project.roomSecret.isEmpty()) {
                repo.updateP2pTicket(project.repoId, project.roomTicket, project.hostAddrJson).copy(roomSecret = secret)
            } else project
            val store = repo.blobStore(ready.repoId)
            val masterId = ready.masterProjectId

            // 1. Collect all local commits & blobs to upload
            val allCommits = ready.parts.flatMap { repo.commitsForPart(ready.repoId, it.id) }.distinctBy { it.hash }
            val blobHashes = LinkedHashSet<String>()
            ready.spec.masterAudioHash?.takeIf { it.isNotEmpty() }?.let { blobHashes += it }
            for (c in allCommits) {
                blobHashes += c.sceneHash
                for (b in c.blobs) blobHashes += b.hash
            }

            // 2. Register room metadata first so blobs endpoint authorizes X-Mep-Secret
            onProgress?.invoke("Publishing room...", null)
            MepSession.setSyncActivity(masterId, "Publishing...", null)
            val payload = JSONObject().apply {
                put("roomSecret", secret)
                put("manifest", ready.toJson())
                put("commits", JSONArray().apply { allCommits.forEach { put(it.toJson()) } })
            }
            val res = httpJson("POST", "${baseUrl()}/v1/rooms/${enc(ready.roomCode)}", secret, payload.toString())
            if (!res.optBoolean("ok", false)) {
                error(res.optString("error", "Cloud publish failed"))
            }

            // 3. Upload missing blobs with deduplication
            val existingFiles = blobHashes.mapNotNull { h -> store.fileOf(h)?.let { h to it } }
            val totalBytes = existingFiles.sumOf { it.second.length().coerceAtLeast(1L) }.coerceAtLeast(1L)
            var uploadedBytes = 0L
            for ((idx, pair) in existingFiles.withIndex()) {
                val (hash, file) = pair
                uploadBlobWithProgress(ready.roomCode, secret, hash, file) { frac ->
                    val overall = ((uploadedBytes + (file.length() * frac).toLong()).toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
                    val pct = (overall * 100).toInt()
                    val lbl = "Uploading ${idx + 1}/${existingFiles.size} ($pct%)"
                    onProgress?.invoke(lbl, overall)
                    MepSession.setSyncActivity(masterId, "Upload $pct%", overall)
                }
                uploadedBytes += file.length()
            }

            MepSession.clearSyncActivity(masterId)
            ensureConnected(repo, ready)
            ready
        }.onFailure {
            MepSession.clearSyncActivity(project.masterProjectId)
        }
    }

    suspend fun lookupRoom(input: String): Result<CloudRoomSnapshot> = withContext(Dispatchers.IO) {
        runCatching {
            val code = extractRoomCode(input)
            if (code.length < 4) error("Invalid room code")
            val res = httpJson("GET", "${baseUrl()}/v1/rooms/${enc(code)}", null, null)
            if (!res.optBoolean("ok", false)) {
                error(res.optString("error", "Room not found on cloud"))
            }
            val manifestObj = res.getJSONObject("manifest")
            val secret = res.optString("roomSecret", manifestObj.optString("roomSecret", ""))
            val manifest = MepProject.fromJson(manifestObj).copy(roomSecret = secret)
            val commitsArr = res.optJSONArray("commits") ?: JSONArray()
            val commits = buildList {
                for (i in 0 until commitsArr.length()) {
                    runCatching { MepCommit.fromJson(commitsArr.getJSONObject(i)) }.getOrNull()?.let { add(it) }
                }
            }
            val peersArr = res.optJSONArray("peers") ?: JSONArray()
            val peers = buildList {
                for (i in 0 until peersArr.length()) {
                    val o = peersArr.optJSONObject(i) ?: continue
                    val act = runCatching { MepPeerActivity.valueOf(o.optString("activity", "Online")) }.getOrDefault(MepPeerActivity.Online)
                    add(
                        MepPeerPresence(
                            peerId = o.optString("peerId", ""),
                            displayName = o.optString("displayName", "Editor"),
                            isHost = o.optBoolean("isHost", false),
                            activity = act,
                            activePartId = o.optString("activePartId", "").takeIf { it.isNotEmpty() },
                            lastSeenMs = o.optLong("ts", System.currentTimeMillis()),
                        ),
                    )
                }
            }
            CloudRoomSnapshot(code, secret, manifest, commits, peers)
        }
    }

    suspend fun pushCommitWithProgress(
        repo: MepRepo,
        project: MepProject,
        commit: MepCommit,
        onProgress: ((String, Float?) -> Unit)? = null,
    ): Result<Boolean> = withContext(Dispatchers.IO) {
        val masterId = project.masterProjectId
        runCatching {
            val secret = project.roomSecret
            if (secret.isEmpty()) error("Missing room secret")
            val store = repo.blobStore(project.repoId)

            // Ensure room exists on cloud first (auto-migrates older P2P-only rooms!)
            val check = runCatching { httpJson("GET", "${baseUrl()}/v1/rooms/${enc(project.roomCode)}", null, null) }.getOrNull()
            if (check?.optBoolean("ok", false) != true) {
                onProgress?.invoke("Registering room...", null)
                MepSession.setSyncActivity(masterId, "Connecting...", null)
                val pub = publishRoom(repo, project, onProgress)
                if (pub.isFailure) throw pub.exceptionOrNull()!!
            }

            val hashes = (listOf(commit.sceneHash) + commit.blobs.map { it.hash }).distinct()
            val files = hashes.mapNotNull { h -> store.fileOf(h)?.let { h to it } }
            val totalBytes = files.sumOf { it.second.length().coerceAtLeast(1L) }.coerceAtLeast(1L)
            var doneBytes = 0L

            for ((i, pair) in files.withIndex()) {
                val (hash, file) = pair
                uploadBlobWithProgress(project.roomCode, secret, hash, file) { frac ->
                    val overall = ((doneBytes + (file.length() * frac).toLong()).toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
                    val pct = (overall * 100).toInt()
                    val msg = if (files.size > 1) "Uploading ${i + 1}/${files.size} ($pct%)" else "Uploading ($pct%)"
                    onProgress?.invoke(msg, overall)
                    MepSession.setSyncActivity(masterId, "Upload $pct%", overall)
                }
                doneBytes += file.length()
            }

            onProgress?.invoke("Syncing commit...", 0.98f)
            MepSession.setSyncActivity(masterId, "Syncing...", 0.98f)
            val res = httpJson("POST", "${baseUrl()}/v1/rooms/${enc(project.roomCode)}/commits", secret, commit.toJson().toString())
            if (!res.optBoolean("ok", false)) {
                error(res.optString("error", "Commit upload failed"))
            }
            ensureConnected(repo, project)
            true
        }.also {
            MepSession.clearSyncActivity(masterId)
        }
    }

    fun resumeRoomAsync(repo: MepRepo, project: MepProject) {
        if (project.roomSecret.isEmpty() || project.roomCode.isEmpty()) return
        activeRepos[project.repoId] = repo
        roomCodeByRepo[project.repoId] = project.roomCode
        scope.launch {
            syncRoomFull(repo, project)
            ensureConnected(repo, repo.load(project.repoId) ?: project)
        }
    }

    suspend fun syncRoomFull(repo: MepRepo, project: MepProject) = withContext(Dispatchers.IO) {
        val masterId = project.masterProjectId
        val snap = lookupRoom(project.roomCode).getOrNull()
        if (snap == null) {
            // Room not on Cloudflare yet — auto-publish so both old and new rooms seamlessly sync via cloud!
            publishRoom(repo, project)
            return@withContext
        }
        // Merge remote manifest & peers
        repo.mergeRemoteManifest(project.repoId, snap.manifest)
        val localId = repo.localIdentity().editorId
        for (peer in snap.peers) {
            if (peer.peerId.isNotEmpty() && peer.peerId != localId) {
                MepPresenceHub.updatePeer(project.repoId, peer, notifyOnline = false)
            }
        }
        val latest = repo.load(project.repoId) ?: project

        // 1. Download remote commits missing locally — EXCEPT dimmed other-user parts (wait for manual "Sinkronkan" tap!)
        val store = repo.blobStore(latest.repoId)
        val remoteHashes = snap.commits.map { it.hash }.toSet()
        for (commit in snap.commits) {
            val localCommit = repo.loadCommit(latest.repoId, commit.hash)
            val needed = (listOf(commit.sceneHash) + commit.blobs.map { it.hash }).distinct()
            val missing = needed.filterNot { store.exists(it) }
            val dimmedOther = MepSession.isPartDimmed(masterId, commit.partId) && latest.part(commit.partId)?.assigneeId != localId
            if (dimmedOther) {
                if (localCommit == null) {
                    repo.recordRemoteCommit(latest.repoId, commit)
                }
                if (missing.isNotEmpty() || localCommit == null) {
                    val info = repo.computePendingSyncInfo(latest.repoId, commit.partId, commitOverride = commit)
                    if (info != null) MepSession.markPartUnsynced(masterId, info)
                    else MepSession.markPartUnsynced(masterId, commit.partId, commit.hash)
                }
                continue
            }
            if (localCommit == null || missing.isNotEmpty()) {
                val partLabel = latest.part(commit.partId)?.label ?: commit.partId
                MepSession.setSyncActivity(masterId, "Sync $partLabel", null)
                val ok = downloadCommitBlobs(repo, latest, commit) { pct ->
                    MepSession.setSyncActivity(masterId, "Sync $partLabel ($pct%)", pct / 100f)
                }
                if (ok) {
                    val alreadyRecorded = localCommit != null
                    if (!alreadyRecorded) {
                        repo.recordRemoteCommit(latest.repoId, commit)
                    }
                    MepSession.clearPartUnsynced(masterId, commit.partId)
                    MepSession.notifyRemoteCommit(
                        MepRemoteCommitEvent(
                            repoId = latest.repoId,
                            partId = commit.partId,
                            commitHash = commit.hash,
                            authorName = commit.authorName,
                            message = commit.message,
                        ),
                    )
                }
            }
        }
        MepSession.clearSyncActivity(masterId)

        // 2. Push any local commits that are NOT on cloud yet (e.g. committed offline or before cloud migration!)
        val localCommits = latest.parts.flatMap { repo.commitsForPart(latest.repoId, it.id) }.distinctBy { it.hash }
        val unpushed = localCommits.filter { it.hash !in remoteHashes }
        for (c in unpushed) {
            pushCommitWithProgress(repo, latest, c)
        }
    }

    fun ensureConnected(repo: MepRepo, project: MepProject) {
        if (project.roomSecret.isEmpty() || project.roomCode.isEmpty()) return
        activeRepos[project.repoId] = repo
        roomCodeByRepo[project.repoId] = project.roomCode
        val existing = wsJobs[project.repoId]
        if (existing?.isActive == true) return
        wsJobs[project.repoId] = scope.launch {
            var backoffMs = 2_000L
            while (isActive) {
                val latest = repo.load(project.repoId) ?: break
                val id = repo.localIdentity()
                val activePartId = MepSession.focusedPartIds[latest.masterProjectId]
                val wsUrl = buildString {
                    val httpBase = baseUrl()
                    append(httpBase.replaceFirst("https://", "wss://").replaceFirst("http://", "ws://"))
                    append("/v1/rooms/").append(enc(latest.roomCode)).append("/ws")
                    append("?secret=").append(enc(latest.roomSecret))
                    append("&peerId=").append(enc(id.editorId))
                    append("&name=").append(enc(id.displayName))
                    append("&isHost=").append(id.editorId == latest.hostId)
                    if (activePartId != null) append("&partId=").append(enc(activePartId))
                }
                val ws = runCatching { MepRawWebSocket.connect(wsUrl) }.getOrNull()
                if (ws == null) {
                    _connected.value = activeSockets.isNotEmpty()
                    delay(backoffMs)
                    backoffMs = (backoffMs * 2).coerceAtMost(10_000L)
                    continue
                }
                backoffMs = 2_000L
                activeSockets[project.repoId] = ws
                _connected.value = true

                // Re-sync after reconnect in case events occurred while disconnected
                launch { runCatching { syncRoomFull(repo, latest) } }

                val pingJob = launch {
                    while (isActive && ws.isOpen()) {
                        delay(25_000L)
                        val cur = repo.load(project.repoId) ?: break
                        val curId = repo.localIdentity()
                        val curPart = MepSession.focusedPartIds[cur.masterProjectId]
                        val ok = ws.sendText(
                            JSONObject().apply {
                                put("type", "presence")
                                put("peerId", curId.editorId)
                                put("displayName", curId.displayName)
                                put("isHost", curId.editorId == cur.hostId)
                                put("activity", if (curPart != null) MepPeerActivity.Editing.name else MepPeerActivity.Online.name)
                                if (curPart != null) put("activePartId", curPart)
                            }.toString(),
                        )
                        if (!ok) break
                    }
                }

                try {
                    while (isActive && ws.isOpen()) {
                        val text = ws.readTextFrame() ?: break
                        if (text == "pong") continue
                        runCatching {
                            val ev = JSONObject(text)
                            handleCloudEvent(repo, project.repoId, ev)
                        }
                    }
                } finally {
                    pingJob.cancel()
                    ws.close()
                    activeSockets.remove(project.repoId, ws)
                    _connected.value = activeSockets.isNotEmpty()
                }
                delay(backoffMs)
            }
        }
    }

    fun sendPresence(project: MepProject, identity: MepIdentity, activePartId: String?) {
        val ws = activeSockets[project.repoId] ?: return
        scope.launch {
            ws.sendText(
                JSONObject().apply {
                    put("type", "presence")
                    put("peerId", identity.editorId)
                    put("displayName", identity.displayName)
                    put("isHost", identity.editorId == project.hostId)
                    put("activity", if (activePartId != null) MepPeerActivity.Editing.name else MepPeerActivity.Online.name)
                    if (activePartId != null) put("activePartId", activePartId)
                }.toString(),
            )
        }
    }

    fun sendChat(repo: MepRepo?, project: MepProject, msg: MepChatMessage) {
        if (project.roomSecret.isEmpty()) return
        scope.launch {
            runCatching {
                val res = httpJson("POST", "${baseUrl()}/v1/rooms/${enc(project.roomCode)}/chat", project.roomSecret, msg.toJson().toString())
                if (!res.optBoolean("ok", false) && repo != null) {
                    publishRoom(repo, project)
                    httpJson("POST", "${baseUrl()}/v1/rooms/${enc(project.roomCode)}/chat", project.roomSecret, msg.toJson().toString())
                }
            }
        }
    }

    fun sendComment(repo: MepRepo?, project: MepProject, action: String, note: MepReviewNote) {
        if (project.roomSecret.isEmpty()) return
        scope.launch {
            runCatching {
                val body = JSONObject().put("action", action).put("note", note.toJson()).toString()
                val res = httpJson("POST", "${baseUrl()}/v1/rooms/${enc(project.roomCode)}/comments", project.roomSecret, body)
                if (!res.optBoolean("ok", false) && repo != null) {
                    publishRoom(repo, project)
                    httpJson("POST", "${baseUrl()}/v1/rooms/${enc(project.roomCode)}/comments", project.roomSecret, body)
                }
            }
        }
    }

    fun sendPartClaim(
        repo: MepRepo?,
        project: MepProject,
        partId: String,
        editorId: String,
        editorName: String,
        isInitialJoin: Boolean = false,
        forceByHost: Boolean = false,
    ) = sendPartsClaim(repo, project, listOf(partId), editorId, editorName, isInitialJoin = isInitialJoin, forceByHost = forceByHost)

    fun sendPartsClaim(
        repo: MepRepo?,
        project: MepProject,
        partIds: List<String>,
        editorId: String,
        editorName: String,
        isInitialJoin: Boolean = false,
        forceByHost: Boolean = false,
    ) {
        if (project.roomSecret.isEmpty() || partIds.isEmpty()) return
        scope.launch {
            runCatching {
                val arr = org.json.JSONArray().apply { partIds.forEach { put(it) } }
                val body = JSONObject()
                    .put("partId", partIds.first())
                    .put("partIds", arr)
                    .put("editorId", editorId)
                    .put("editorName", editorName)
                    .put("isInitialJoin", isInitialJoin)
                    .put("forceByHost", forceByHost)
                    .toString()
                val res = httpJson("POST", "${baseUrl()}/v1/rooms/${enc(project.roomCode)}/claim", project.roomSecret, body)
                if (!res.optBoolean("ok", false) && repo != null) {
                    publishRoom(repo, project)
                    httpJson("POST", "${baseUrl()}/v1/rooms/${enc(project.roomCode)}/claim", project.roomSecret, body)
                }
            }
        }
    }

    /**
     * Downloads ONLY the latest commit blobs for [partId] on demand (triggered when the user taps
     * the "Sinkronkan" button on a dimmed other-user part in the timeline).
     */
    suspend fun syncPartOnDemand(
        repo: MepRepo,
        project: MepProject,
        partId: String,
        onProgress: ((Float) -> Unit)? = null,
    ): Result<MepCommit> = withContext(Dispatchers.IO) {
        val masterId = project.masterProjectId
        MepSession.setPartSyncProgress(masterId, partId, 0.02f)
        try {
            var latest = repo.load(project.repoId) ?: project
            var part = latest.part(partId) ?: error("Part tidak ditemukan")
            var commit = part.headCommit?.let { repo.loadCommit(latest.repoId, it) }
            if (commit == null) {
                val snap = lookupRoom(latest.roomCode).getOrNull()
                if (snap != null) {
                    repo.mergeRemoteManifest(latest.repoId, snap.manifest)
                    latest = repo.load(latest.repoId) ?: latest
                    part = latest.part(partId) ?: part
                    commit = snap.commits.lastOrNull { it.partId == partId && (part.headCommit == null || it.hash == part.headCommit) }
                        ?: snap.commits.lastOrNull { it.partId == partId }
                }
            }
            val targetCommit = commit ?: error("Belum ada commit untuk ${part.label}")
            val ok = downloadCommitBlobs(repo, latest, targetCommit) { pct ->
                val frac = (pct / 100f).coerceIn(0.05f, 0.98f)
                MepSession.setPartSyncProgress(masterId, partId, frac)
                onProgress?.invoke(frac)
            }
            if (!ok) error("Gagal mengunduh file media untuk ${part.label}")
            if (repo.loadCommit(latest.repoId, targetCommit.hash) == null) {
                repo.recordRemoteCommit(latest.repoId, targetCommit)
            }
            Result.success(targetCommit)
        } catch (t: Throwable) {
            Result.failure(t)
        } finally {
            MepSession.clearPartSyncProgress(masterId, partId)
        }
    }

    fun sendManifest(repo: MepRepo?, project: MepProject) {
        if (project.roomSecret.isEmpty()) return
        scope.launch {
            runCatching {
                val body = JSONObject().put("manifest", project.toJson()).toString()
                val res = httpJson("PUT", "${baseUrl()}/v1/rooms/${enc(project.roomCode)}/manifest", project.roomSecret, body)
                if (!res.optBoolean("ok", false) && repo != null) {
                    publishRoom(repo, project)
                }
            }
        }
    }

    fun sendRequest(repo: MepRepo?, project: MepProject, req: MepPartRequest) {
        if (project.roomSecret.isEmpty()) return
        scope.launch {
            runCatching {
                val res = httpJson("POST", "${baseUrl()}/v1/rooms/${enc(project.roomCode)}/requests", project.roomSecret, req.toJson().toString())
                if (!res.optBoolean("ok", false) && repo != null) {
                    publishRoom(repo, project)
                    httpJson("POST", "${baseUrl()}/v1/rooms/${enc(project.roomCode)}/requests", project.roomSecret, req.toJson().toString())
                }
            }
        }
    }

    fun sendCommentPolicy(repo: MepRepo?, project: MepProject, partId: String, editorId: String, policy: MepCommentPolicy) {
        if (project.roomSecret.isEmpty()) return
        scope.launch {
            runCatching {
                val body = JSONObject()
                    .put("partId", partId)
                    .put("editorId", editorId)
                    .put("policy", policy.name)
                    .toString()
                val res = httpJson("POST", "${baseUrl()}/v1/rooms/${enc(project.roomCode)}/comment-policy", project.roomSecret, body)
                if (!res.optBoolean("ok", false) && repo != null) {
                    publishRoom(repo, project)
                    httpJson("POST", "${baseUrl()}/v1/rooms/${enc(project.roomCode)}/comment-policy", project.roomSecret, body)
                }
            }
        }
    }

    suspend fun downloadBlobWithProgress(
        roomCode: String,
        roomSecret: String,
        sha256: String,
        destFile: File,
        onProgress: ((Float) -> Unit)? = null,
    ): Boolean = withContext(Dispatchers.IO) {
        if (!MepBlobStore.isValidHash(sha256)) return@withContext false
        destFile.parentFile?.mkdirs()
        val tmp = File(destFile.parentFile, "${destFile.name}.dl")
        runCatching {
            val conn = (URL("${baseUrl()}/v1/rooms/${enc(roomCode)}/blobs/${sha256.lowercase()}").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                setRequestProperty("X-Mep-Secret", roomSecret)
            }
            try {
                if (conn.responseCode !in 200..299) return@runCatching false
                val total = conn.contentLengthLong.coerceAtLeast(1L)
                val md = MessageDigest.getInstance("SHA-256")
                var readTotal = 0L
                val buf = ByteArray(64 * 1024)
                conn.inputStream.use { inp ->
                    FileOutputStream(tmp).use { out ->
                        while (true) {
                            val n = inp.read(buf)
                            if (n <= 0) break
                            md.update(buf, 0, n)
                            out.write(buf, 0, n)
                            readTotal += n
                            onProgress?.invoke((readTotal.toFloat() / total.toFloat()).coerceIn(0f, 1f))
                        }
                    }
                }
                val actual = md.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
                if (!actual.equals(sha256, ignoreCase = true)) {
                    tmp.delete()
                    return@runCatching false
                }
                if (!tmp.renameTo(destFile)) {
                    tmp.copyTo(destFile, overwrite = true)
                    tmp.delete()
                }
                true
            } finally {
                conn.disconnect()
            }
        }.getOrElse {
            tmp.delete()
            false
        }
    }

    private fun uploadBlobWithProgress(
        roomCode: String,
        roomSecret: String,
        sha256: String,
        file: File,
        onProgress: ((Float) -> Unit)? = null,
    ) {
        if (!file.isFile) return
        // Deduplication check via HEAD
        val exists = runCatching {
            val conn = (URL("${baseUrl()}/v1/rooms/${enc(roomCode)}/blobs/${sha256.lowercase()}").openConnection() as HttpURLConnection).apply {
                requestMethod = "HEAD"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                setRequestProperty("X-Mep-Secret", roomSecret)
            }
            try {
                conn.responseCode == 200
            } finally {
                conn.disconnect()
            }
        }.getOrDefault(false)
        if (exists) {
            onProgress?.invoke(1f)
            return
        }

        val totalSize = file.length()
        val totalChunks = ((totalSize + CHUNK_SIZE - 1) / CHUNK_SIZE).toInt().coerceAtLeast(1)
        val buf = ByteArray(CHUNK_SIZE)
        FileInputStream(file).use { fis ->
            for (idx in 0 until totalChunks) {
                var filled = 0
                while (filled < CHUNK_SIZE) {
                    val n = fis.read(buf, filled, CHUNK_SIZE - filled)
                    if (n <= 0) break
                    filled += n
                }
                val chunkBytes = if (filled == buf.size) buf else buf.copyOf(filled)
                val url = "${baseUrl()}/v1/rooms/${enc(roomCode)}/blobs/${sha256.lowercase()}/chunks/$idx?total=$totalChunks&size=$totalSize"
                var lastErr: Throwable? = null
                for (attempt in 1..3) {
                    val r = runCatching {
                        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                            requestMethod = "PUT"
                            doOutput = true
                            connectTimeout = CONNECT_TIMEOUT_MS
                            readTimeout = READ_TIMEOUT_MS
                            setRequestProperty("X-Mep-Secret", roomSecret)
                            setRequestProperty("Content-Type", "application/octet-stream")
                            setFixedLengthStreamingMode(chunkBytes.size)
                        }
                        try {
                            conn.outputStream.use { it.write(chunkBytes) }
                            val code = conn.responseCode
                            val text = readStreamText(if (code in 200..299) conn.inputStream else conn.errorStream)
                            if (code !in 200..299) {
                                val errMsg = runCatching { JSONObject(text).optString("error", text) }.getOrDefault(text)
                                error("HTTP $code: $errMsg")
                            }
                        } finally {
                            conn.disconnect()
                        }
                    }
                    if (r.isSuccess) {
                        lastErr = null
                        break
                    }
                    lastErr = r.exceptionOrNull()
                    if (lastErr?.message?.contains("HTTP 413") == true) throw lastErr
                    if (attempt < 3) Thread.sleep(400L * attempt)
                }
                if (lastErr != null) throw lastErr
                onProgress?.invoke((idx + 1).toFloat() / totalChunks.toFloat())
            }
        }
    }

    private suspend fun downloadCommitBlobs(
        repo: MepRepo,
        project: MepProject,
        commit: MepCommit,
        onPercent: ((Int) -> Unit)? = null,
    ): Boolean {
        val store = repo.blobStore(project.repoId)
        val blobsDir = File(repo.repoFolder(project.repoId), "blobs").apply { mkdirs() }
        val needed = (listOf(commit.sceneHash) + commit.blobs.map { it.hash }).distinct()
        val missing = needed.filterNot { store.exists(it) }
        if (missing.isEmpty()) return true
        var allOk = true
        for ((i, hash) in missing.withIndex()) {
            val dest = File(blobsDir, hash)
            val ok = downloadBlobWithProgress(project.roomCode, project.roomSecret, hash, dest) { frac ->
                val pct = (((i + frac) / missing.size) * 100f).toInt().coerceIn(0, 100)
                onPercent?.invoke(pct)
            }
            if (!ok) allOk = false
        }
        return allOk
    }

    private fun handleCloudEvent(repo: MepRepo, repoId: String, payload: JSONObject) {
        val type = payload.optString("type", "")
        val localId = repo.localIdentity().editorId
        when (type) {
            "peers" -> {
                val arr = payload.optJSONArray("peers") ?: return
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val peerId = o.optString("peerId", "")
                    if (peerId.isEmpty() || peerId == localId) continue
                    val act = runCatching { MepPeerActivity.valueOf(o.optString("activity", "Online")) }.getOrDefault(MepPeerActivity.Online)
                    MepPresenceHub.updatePeer(
                        repoId,
                        MepPeerPresence(
                            peerId = peerId,
                            displayName = o.optString("displayName", "Editor"),
                            isHost = o.optBoolean("isHost", false),
                            activity = act,
                            activePartId = o.optString("activePartId", "").takeIf { it.isNotEmpty() },
                            lastSeenMs = System.currentTimeMillis(),
                        ),
                        notifyOnline = false,
                    )
                }
            }
            "presence" -> {
                val peerId = payload.optString("peerId", "")
                if (peerId.isEmpty() || peerId == localId) return
                val act = runCatching { MepPeerActivity.valueOf(payload.optString("activity", "Online")) }.getOrDefault(MepPeerActivity.Online)
                MepPresenceHub.updatePeer(
                    repoId,
                    MepPeerPresence(
                        peerId = peerId,
                        displayName = payload.optString("displayName", "Editor"),
                        isHost = payload.optBoolean("isHost", false),
                        activity = act,
                        activePartId = payload.optString("activePartId", "").takeIf { it.isNotEmpty() },
                        lastSeenMs = System.currentTimeMillis(),
                    ),
                    notifyOnline = true,
                )
            }
            "peer_offline" -> {
                val peerId = payload.optString("peerId", "")
                if (peerId.isNotEmpty() && peerId != localId) {
                    MepPresenceHub.markPeerOffline(repoId, peerId)
                }
            }
            "chat" -> {
                val msg = runCatching { MepChatMessage.fromJson(payload.getJSONObject("message")) }.getOrNull() ?: return
                if (msg.authorId == localId) return
                repo.applyRemoteChat(repoId, msg)
            }
            "comment" -> {
                val action = payload.optString("action", "add")
                val note = runCatching { MepReviewNote.fromJson(payload.getJSONObject("note")) }.getOrNull() ?: return
                if (note.authorId == localId && action == "add") return
                repo.applyRemoteComment(repoId, action, note)
            }
            "part_claim" -> {
                val partId = payload.optString("partId", "")
                val editorId = payload.optString("editorId", "")
                val editorName = payload.optString("editorName", "Editor")
                if (partId.isEmpty() || editorId == localId) return
                repo.applyRemotePartClaim(repoId, partId, editorId, editorName)
            }
            "manifest_update" -> {
                val incoming = runCatching { MepProject.fromJson(payload.getJSONObject("manifest")) }.getOrNull() ?: return
                repo.mergeRemoteManifest(repoId, incoming)
            }
            "commit" -> {
                val commit = runCatching { MepCommit.fromJson(payload.getJSONObject("commit")) }.getOrNull() ?: return
                if (commit.authorId == localId) return
                val project = repo.load(repoId) ?: return
                val masterId = project.masterProjectId
                val dimmedOther = MepSession.isPartDimmed(masterId, commit.partId) && project.part(commit.partId)?.assigneeId != localId
                if (dimmedOther) {
                    // Do NOT auto-download or auto-apply commits on dimmed other-user parts!
                    // Record metadata only & display centered "Sinkronkan" card with MB + layer count on timeline.
                    repo.recordRemoteCommit(repoId, commit)
                    val info = repo.computePendingSyncInfo(repoId, commit.partId, commitOverride = commit)
                    if (info != null) MepSession.markPartUnsynced(masterId, info)
                    else MepSession.markPartUnsynced(masterId, commit.partId, commit.hash)
                    return
                }
                if (!inFlightCommits.add(commit.hash)) return
                scope.launch {
                    val partLabel = project.part(commit.partId)?.label ?: commit.partId
                    try {
                        MepSession.setSyncActivity(masterId, "Sync $partLabel", null)
                        val ok = downloadCommitBlobs(repo, project, commit) { pct ->
                            MepSession.setSyncActivity(masterId, "Sync $partLabel ($pct%)", pct / 100f)
                        }
                        if (ok) {
                            repo.recordRemoteCommit(repoId, commit)
                            MepSession.clearPartUnsynced(masterId, commit.partId)
                            MepSession.notifyRemoteCommit(
                                MepRemoteCommitEvent(
                                    repoId = repoId,
                                    partId = commit.partId,
                                    commitHash = commit.hash,
                                    authorName = commit.authorName,
                                    message = commit.message,
                                ),
                            )
                        }
                    } finally {
                        MepSession.clearSyncActivity(masterId)
                        inFlightCommits.remove(commit.hash)
                    }
                }
            }
        }
    }

    private fun httpJson(method: String, url: String, secret: String?, bodyJson: String?): JSONObject {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("Accept", "application/json")
            if (!secret.isNullOrEmpty()) setRequestProperty("X-Mep-Secret", secret)
            if (bodyJson != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
        }
        return try {
            if (bodyJson != null) {
                conn.outputStream.use { it.write(bodyJson.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val text = readStreamText(if (code in 200..299) conn.inputStream else conn.errorStream)
            runCatching { JSONObject(text) }.getOrElse {
                JSONObject().put("ok", false).put("error", "HTTP $code: $text")
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun readStreamText(stream: InputStream?): String {
        if (stream == null) return ""
        return stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")
}

/**
 * Minimal RFC 6455 TLS/Plain WebSocket client using standard JDK sockets so it works
 * identically on Android (minSdk 33) and Desktop JVM without extra dependencies.
 */
private class MepRawWebSocket(
    private val socket: Socket,
    private val input: DataInputStream,
    private val output: OutputStream,
) {
    private val writeLock = Any()
    private val rng = SecureRandom()

    @Volatile
    private var closed = false

    fun isOpen(): Boolean = !closed && !socket.isClosed && socket.isConnected

    fun sendText(text: String): Boolean = sendFrame(0x1, text.toByteArray(Charsets.UTF_8))

    private fun sendFrame(opcode: Int, payload: ByteArray): Boolean = synchronized(writeLock) {
        if (closed) return false
        return runCatching {
            val header = ByteArrayOutputStream(14)
            header.write(0x80 or (opcode and 0x0F))
            val len = payload.size
            when {
                len < 126 -> header.write(0x80 or len)
                len <= 65535 -> {
                    header.write(0x80 or 126)
                    header.write((len ushr 8) and 0xFF)
                    header.write(len and 0xFF)
                }
                else -> {
                    header.write(0x80 or 127)
                    val l = len.toLong()
                    for (shift in 56 downTo 0 step 8) header.write(((l ushr shift) and 0xFF).toInt())
                }
            }
            val mask = ByteArray(4)
            rng.nextBytes(mask)
            header.write(mask)
            val masked = ByteArray(len)
            for (i in 0 until len) masked[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
            output.write(header.toByteArray())
            output.write(masked)
            output.flush()
            true
        }.getOrElse {
            close()
            false
        }
    }

    fun readTextFrame(): String? {
        val frag = ByteArrayOutputStream()
        var collecting = false
        while (!closed) {
            val b0 = try {
                input.readUnsignedByte()
            } catch (_: Throwable) {
                return null
            }
            val b1 = try {
                input.readUnsignedByte()
            } catch (_: Throwable) {
                return null
            }
            val fin = (b0 and 0x80) != 0
            val opcode = b0 and 0x0F
            val masked = (b1 and 0x80) != 0
            var len = (b1 and 0x7F).toLong()
            if (len == 126L) {
                len = input.readUnsignedShort().toLong()
            } else if (len == 127L) {
                len = input.readLong()
            }
            if (len < 0 || len > 16L * 1024L * 1024L) return null
            val maskKey = if (masked) ByteArray(4).also { input.readFully(it) } else null
            val data = ByteArray(len.toInt())
            if (len > 0) input.readFully(data)
            if (maskKey != null) {
                for (i in data.indices) data[i] = (data[i].toInt() xor maskKey[i and 3].toInt()).toByte()
            }
            when (opcode) {
                0x8 -> { // Close
                    close()
                    return null
                }
                0x9 -> { // Ping -> Pong
                    sendFrame(0xA, data)
                }
                0xA -> { // Pong
                }
                0x1 -> { // Text
                    if (fin && !collecting) return String(data, Charsets.UTF_8)
                    frag.reset()
                    frag.write(data)
                    collecting = true
                    if (fin) return String(frag.toByteArray(), Charsets.UTF_8)
                }
                0x0 -> { // Continuation
                    if (collecting) {
                        frag.write(data)
                        if (fin) {
                            collecting = false
                            return String(frag.toByteArray(), Charsets.UTF_8)
                        }
                    }
                }
            }
        }
        return null
    }

    fun close() {
        if (closed) return
        closed = true
        runCatching { socket.close() }
    }

    companion object {
        fun connect(wsUrl: String): MepRawWebSocket {
            val uri = URI(wsUrl)
            val secure = uri.scheme.equals("wss", ignoreCase = true)
            val host = uri.host ?: error("Missing host")
            val port = if (uri.port > 0) uri.port else if (secure) 443 else 80
            val path = buildString {
                append(uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/")
                uri.rawQuery?.takeIf { it.isNotEmpty() }?.let { append('?').append(it) }
            }
            val sock: Socket = if (secure) {
                (SSLSocketFactory.getDefault().createSocket(host, port) as SSLSocket).apply {
                    soTimeout = 0
                    startHandshake()
                }
            } else {
                Socket(host, port).apply { soTimeout = 0 }
            }
            val keyBytes = ByteArray(16).also { SecureRandom().nextBytes(it) }
            val secKey = Base64.getEncoder().encodeToString(keyBytes)
            val req = buildString {
                append("GET ").append(path).append(" HTTP/1.1\r\n")
                append("Host: ").append(host).append("\r\n")
                append("Upgrade: websocket\r\n")
                append("Connection: Upgrade\r\n")
                append("Sec-WebSocket-Key: ").append(secKey).append("\r\n")
                append("Sec-WebSocket-Version: 13\r\n")
                append("User-Agent: AbsentMotion-MEP/1.0\r\n")
                append("\r\n")
            }
            val out = sock.getOutputStream()
            out.write(req.toByteArray(Charsets.US_ASCII))
            out.flush()

            val bis = BufferedInputStream(sock.getInputStream(), 16 * 1024)
            val headerBytes = ByteArrayOutputStream()
            var state = 0
            while (true) {
                val ch = bis.read()
                if (ch < 0) {
                    sock.close()
                    error("WebSocket EOF during handshake")
                }
                headerBytes.write(ch)
                state = when {
                    state == 0 && ch == '\r'.code -> 1
                    state == 1 && ch == '\n'.code -> 2
                    state == 2 && ch == '\r'.code -> 3
                    state == 3 && ch == '\n'.code -> 4
                    ch == '\r'.code -> 1
                    else -> 0
                }
                if (state == 4) break
                if (headerBytes.size() > 16384) {
                    sock.close()
                    error("WebSocket handshake header too large")
                }
            }
            val statusLine = String(headerBytes.toByteArray(), Charsets.ISO_8859_1).lineSequence().firstOrNull().orEmpty()
            if (!statusLine.contains(" 101 ")) {
                sock.close()
                error("WebSocket upgrade failed: $statusLine")
            }
            return MepRawWebSocket(sock, DataInputStream(bis), out)
        }
    }
}
