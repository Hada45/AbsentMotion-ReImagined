package app.absentmotion.mep

import app.absentmotion.library.ProjectStore
import app.absentmotion.model.Layer
import app.absentmotion.model.MediaDeclaration
import app.absentmotion.model.Scene
import app.absentmotion.model.XmlNode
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
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

data class RemoteRoomPreview(
    val project: MepProject,
    val roomSecret: String,
    val roomTicket: String,
    val hostNodeId: String,
    val hostAddrJson: String,
)

object MepP2pSync : MepTransport {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _connected = MutableStateFlow(false)
    override val connected: StateFlow<Boolean> = _connected.asStateFlow()

    private val _nodeId = MutableStateFlow<String?>(null)
    val nodeId: StateFlow<String?> = _nodeId.asStateFlow()

    private val _localAddrJson = MutableStateFlow<String?>(null)
    val localAddrJson: StateFlow<String?> = _localAddrJson.asStateFlow()

    private val secretToRepo = ConcurrentHashMap<String, String>()
    private val activeRepos = ConcurrentHashMap<String, MepRepo>()
    private val peerAddrs = ConcurrentHashMap<String, String>()
    private val nodeToPeer = ConcurrentHashMap<String, Pair<String, String>>()
    private val heartbeats = ConcurrentHashMap<String, Job>()
    private var pollJob: Job? = null

    @Synchronized
    fun ensureStarted(repo: MepRepo): Boolean {
        if (!MepP2pNative.available) return false
        if (_connected.value && _nodeId.value != null) return true
        val p2pDir = File(repo.baseDir, "p2p").apply { mkdirs() }
        val res = runCatching { JSONObject(MepP2pNative.nativeStartNode(p2pDir.absolutePath)) }.getOrNull()
        if (res?.optBoolean("ok", false) != true) return false
        _nodeId.value = res.optString("nodeId", "").takeIf { it.isNotEmpty() }
        _localAddrJson.value = res.optJSONObject("addr")?.toString()
        _connected.value = true
        if (pollJob?.isActive != true) {
            pollJob = scope.launch { pollLoop() }
        }
        return true
    }

    suspend fun hostPublishRoom(repo: MepRepo, project: MepProject): MepProject = withContext(Dispatchers.IO) {
        if (!ensureStarted(repo)) return@withContext project
        val secret = project.roomSecret.ifEmpty { MepRepo.generateRoomSecret() }
        MepP2pNative.nativeRegisterLocalRepo(project.repoId, repo.repoFolder(project.repoId).absolutePath, secret)
        val res = runCatching {
            JSONObject(MepP2pNative.nativeCreateRoomTicket(project.repoId, project.roomCode, secret))
        }.getOrNull()
        val ticket = res?.takeIf { it.optBoolean("ok", false) }?.optString("ticket", "").orEmpty()
        val updated = if (ticket.isNotEmpty()) {
            repo.updateP2pTicket(project.repoId, ticket, _localAddrJson.value.orEmpty())
        } else project
        trackActiveRoom(repo, updated)
        updated
    }

    fun resumeRoomAsync(repo: MepRepo, project: MepProject) {
        scope.launch {
            if (!ensureStarted(repo)) return@launch
            if (project.roomSecret.isEmpty()) return@launch
            MepP2pNative.nativeRegisterLocalRepo(project.repoId, repo.repoFolder(project.repoId).absolutePath, project.roomSecret)
            val id = repo.localIdentity()
            if (id.editorId == project.hostId) {
                val res = runCatching {
                    JSONObject(MepP2pNative.nativeCreateRoomTicket(project.repoId, project.roomCode, project.roomSecret))
                }.getOrNull()
                val ticket = res?.takeIf { it.optBoolean("ok", false) }?.optString("ticket", "").orEmpty()
                val updated = if (ticket.isNotEmpty()) repo.updateP2pTicket(project.repoId, ticket, _localAddrJson.value.orEmpty()) else project
                trackActiveRoom(repo, updated)
            } else if (project.roomTicket.startsWith("AM-MEP1-")) {
                val res = runCatching { JSONObject(MepP2pNative.nativeJoinRoom(project.roomTicket)) }.getOrNull()
                if (res?.optBoolean("ok", false) == true) {
                    val hostAddr = res.optJSONObject("hostAddr")?.toString().orEmpty()
                    val hostNodeId = res.optString("hostNodeId", "")
                    if (hostNodeId.isNotEmpty() && hostAddr.isNotEmpty()) peerAddrs[hostNodeId] = hostAddr
                    val manifestStr = res.optString("manifestJson", "")
                    val incoming = runCatching { MepProject.fromJson(JSONObject(manifestStr)) }.getOrNull()
                    if (incoming != null) {
                        repo.mergeRemoteManifest(project.repoId, incoming)
                    }
                }
                trackActiveRoom(repo, repo.load(project.repoId) ?: project)
            }
        }
    }

    suspend fun lookupRemoteRoom(repo: MepRepo, input: String): Result<RemoteRoomPreview> = withContext(Dispatchers.IO) {
        val raw = input.trim()
        if (raw.isEmpty()) return@withContext Result.failure(IllegalArgumentException("Enter Room Code"))
        if (!raw.startsWith("AM-MEP1-")) {
            val local = repo.findByRoomCode(raw)
            return@withContext if (local != null) {
                Result.success(RemoteRoomPreview(local, local.roomSecret, local.roomTicket, "", local.hostAddrJson))
            } else {
                Result.failure(IllegalStateException("Room not found locally. Paste a full P2P Room Ticket (AM-MEP1-...) to connect across devices."))
            }
        }
        if (!ensureStarted(repo)) {
            return@withContext Result.failure(IllegalStateException("P2P engine unavailable on this device"))
        }
        val res = runCatching { JSONObject(MepP2pNative.nativeJoinRoom(raw)) }.getOrNull()
            ?: return@withContext Result.failure(IllegalStateException("Invalid P2P response"))
        if (!res.optBoolean("ok", false)) {
            return@withContext Result.failure(IllegalStateException(res.optString("error", "Could not reach Host")))
        }
        val manifestStr = res.optString("manifestJson", "")
        val parsed = runCatching { MepProject.fromJson(JSONObject(manifestStr)) }.getOrNull()
            ?: return@withContext Result.failure(IllegalStateException("Corrupt room manifest"))
        val hostNodeId = res.optString("hostNodeId", "")
        val hostAddrJson = res.optJSONObject("hostAddr")?.toString().orEmpty()
        val roomSecret = res.optString("roomSecret", parsed.roomSecret)
        if (hostNodeId.isNotEmpty() && hostAddrJson.isNotEmpty()) peerAddrs[hostNodeId] = hostAddrJson
        Result.success(
            RemoteRoomPreview(
                project = parsed.copy(roomSecret = roomSecret, roomTicket = raw, hostAddrJson = hostAddrJson),
                roomSecret = roomSecret,
                roomTicket = raw,
                hostNodeId = hostNodeId,
                hostAddrJson = hostAddrJson,
            ),
        )
    }

    suspend fun joinRemoteRoom(
        repo: MepRepo,
        store: ProjectStore,
        preview: RemoteRoomPreview,
        partId: String,
        editorName: String,
    ): String = withContext(Dispatchers.IO) {
        val idInfo = repo.setDisplayName(editorName)
        val existing = repo.load(preview.project.repoId)
        val masterProjectId = if (existing != null && store.load(existing.masterProjectId) != null) {
            existing.masterProjectId
        } else {
            val spec = preview.project.spec
            val totalMs = preview.project.parts.maxOfOrNull { it.endMs } ?: 16_000
            var base = Scene.create(preview.project.title, spec.width, spec.height, spec.fps, spec.bgColor)
            base = Scene(base.node.with("totalTime", "$totalMs"))
                .withBookmarks(preview.project.parts.map { it.startMs })
            val newId = store.create(base)
            if (!spec.masterAudioHash.isNullOrEmpty() && preview.hostAddrJson.isNotEmpty() && MepP2pNative.available) {
                val blobs = repo.blobStore(preview.project.repoId)
                val destBlob = File(repo.repoFolder(preview.project.repoId), "blobs/${spec.masterAudioHash}")
                val fetched = if (blobs.exists(spec.masterAudioHash)) true else {
                    val fRes = runCatching {
                        JSONObject(
                            MepP2pNative.nativeFetchBlob(
                                preview.hostAddrJson,
                                preview.roomSecret,
                                preview.project.repoId,
                                spec.masterAudioHash,
                                destBlob.absolutePath,
                            ),
                        )
                    }.getOrNull()
                    fRes?.optBoolean("ok", false) == true
                }
                if (fetched && destBlob.isFile) {
                    val audioFileName = MepRepo.safeFileName(spec.masterAudioName ?: "master_audio.mp3")
                    val mediaOut = File(store.mediaDir(newId), "mep/$audioFileName").apply { parentFile?.mkdirs() }
                    destBlob.copyTo(mediaOut, overwrite = true)
                    val audioUri = mediaOut.toURI().toString()
                    val audioLayer = Layer(
                        XmlNode(
                            "audio",
                            linkedMapOf(
                                "id" to "${base.freeLayerId()}",
                                "label" to (spec.masterAudioName ?: "Master Audio"),
                                "startTime" to "0",
                                "endTime" to "$totalMs",
                                "src" to audioUri,
                            ),
                        ),
                    )
                    val withAudio = base
                        .withMedia(MediaDeclaration(XmlNode("media", mapOf("uri" to audioUri))))
                        .add(audioLayer)
                    store.save(newId, withAudio)
                }
            }
            newId
        }

        val saved = repo.saveJoinedRemoteProject(
            remoteManifest = preview.project,
            localMasterProjectId = masterProjectId,
            roomSecret = preview.roomSecret,
            roomTicket = preview.roomTicket,
            hostAddrJson = preview.hostAddrJson,
        )
        val claimed = repo.claimPart(saved.repoId, partId, idInfo.editorId, idInfo.displayName)
        MepSession.focusPart(masterProjectId, partId)

        if (ensureStarted(repo)) {
            MepP2pNative.nativeRegisterLocalRepo(claimed.repoId, repo.repoFolder(claimed.repoId).absolutePath, claimed.roomSecret)
            trackActiveRoom(repo, claimed)
            broadcastPartClaim(claimed, partId, idInfo.editorId, idInfo.displayName)
            broadcastPresenceNow(claimed, idInfo, partId)
        }
        masterProjectId
    }

    override suspend fun joinRoom(repoId: String, roomCode: String, localPeer: MepPeerPresence) {}

    override suspend fun leaveRoom(repoId: String) {
        heartbeats.remove(repoId)?.cancel()
    }

    override suspend fun broadcastPresence(repoId: String, presence: MepPeerPresence) {
        val repo = activeRepos[repoId] ?: return
        val project = repo.load(repoId) ?: return
        broadcastEnvelope(
            project,
            JSONObject().apply {
                put("type", "presence")
                put("peerId", presence.peerId)
                put("displayName", presence.displayName)
                put("isHost", presence.isHost)
                put("activity", presence.activity.name)
                if (presence.activePartId != null) put("activePartId", presence.activePartId)
                _localAddrJson.value?.let { put("addrJson", it) }
                put("ts", System.currentTimeMillis())
            },
        )
    }

    override suspend fun announceCommit(repoId: String, commit: MepCommit) {
        val repo = activeRepos[repoId] ?: return
        val project = repo.load(repoId) ?: return
        broadcastCommit(project, commit)
    }

    fun broadcastPresenceNow(project: MepProject, identity: MepIdentity, activePartId: String?) {
        scope.launch {
            broadcastEnvelope(
                project,
                JSONObject().apply {
                    put("type", "presence")
                    put("peerId", identity.editorId)
                    put("displayName", identity.displayName)
                    put("isHost", identity.editorId == project.hostId)
                    put("activity", if (activePartId != null) MepPeerActivity.Editing.name else MepPeerActivity.Online.name)
                    if (activePartId != null) put("activePartId", activePartId)
                    _localAddrJson.value?.let { put("addrJson", it) }
                    put("ts", System.currentTimeMillis())
                },
            )
        }
    }

    fun broadcastChat(project: MepProject, msg: MepChatMessage) {
        scope.launch {
            broadcastEnvelope(
                project,
                JSONObject().apply {
                    put("type", "chat")
                    put("message", msg.toJson())
                },
            )
        }
    }

    fun broadcastComment(project: MepProject, action: String, note: MepReviewNote) {
        scope.launch {
            broadcastEnvelope(
                project,
                JSONObject().apply {
                    put("type", "comment")
                    put("action", action)
                    put("note", note.toJson())
                },
            )
        }
    }

    fun broadcastPartClaim(project: MepProject, partId: String, editorId: String, editorName: String) {
        scope.launch {
            broadcastEnvelope(
                project,
                JSONObject().apply {
                    put("type", "part_claim")
                    put("partId", partId)
                    put("editorId", editorId)
                    put("editorName", editorName)
                },
            )
        }
    }

    fun broadcastCommit(project: MepProject, commit: MepCommit) {
        scope.launch {
            broadcastEnvelope(
                project,
                JSONObject().apply {
                    put("type", "commit")
                    put("commit", commit.toJson())
                    _localAddrJson.value?.let { put("senderAddrJson", it) }
                },
            )
        }
    }

    fun broadcastManifest(project: MepProject) {
        scope.launch {
            broadcastEnvelope(
                project,
                JSONObject().apply {
                    put("type", "manifest_update")
                    put("manifest", project.toJson())
                },
            )
        }
    }

    private fun trackActiveRoom(repo: MepRepo, project: MepProject) {
        if (project.roomSecret.isEmpty()) return
        secretToRepo[project.roomSecret] = project.repoId
        activeRepos[project.repoId] = repo
        heartbeats.remove(project.repoId)?.cancel()
        heartbeats[project.repoId] = scope.launch {
            while (isActive) {
                val latest = repo.load(project.repoId) ?: break
                val id = repo.localIdentity()
                val activePartId = MepSession.focusedPartIds[latest.masterProjectId]
                broadcastPresenceNow(latest, id, activePartId)
                delay(8_000L)
            }
        }
    }

    private fun broadcastEnvelope(project: MepProject, body: JSONObject) {
        if (!MepP2pNative.available || project.roomSecret.isEmpty()) return
        MepP2pNative.nativeBroadcast(project.roomSecret, body.toString())
    }

    private suspend fun pollLoop() {
        while (scope.isActive && _connected.value) {
            val raw = runCatching { MepP2pNative.nativePollEvent(500) }.getOrNull() ?: continue
            runCatching { handleNativeEvent(JSONObject(raw)) }
        }
    }

    private fun handleNativeEvent(ev: JSONObject) {
        val kind = ev.optString("kind", "")
        val secret = ev.optString("roomSecret", "")
        val repoId = secretToRepo[secret] ?: return
        val repo = activeRepos[repoId] ?: return

        when (kind) {
            "neighbor_down" -> {
                val nodeId = ev.optString("nodeId", "")
                val info = nodeToPeer[nodeId]
                if (info != null && info.first == repoId) {
                    MepPresenceHub.markPeerOffline(repoId, info.second)
                }
            }
            "gossip" -> {
                val fromNode = ev.optString("fromNodeId", "")
                val payload = runCatching { JSONObject(ev.optString("payload", "")) }.getOrNull() ?: return
                handleGossipPayload(repo, repoId, fromNode, payload)
            }
        }
    }

    private fun handleGossipPayload(repo: MepRepo, repoId: String, fromNode: String, payload: JSONObject) {
        val type = payload.optString("type", "")
        val localId = repo.localIdentity().editorId
        when (type) {
            "presence" -> {
                val peerId = payload.optString("peerId", "")
                if (peerId.isEmpty() || peerId == localId) return
                val addrJson = payload.optString("addrJson", "")
                if (fromNode.isNotEmpty() && addrJson.isNotEmpty()) peerAddrs[fromNode] = addrJson
                if (fromNode.isNotEmpty()) nodeToPeer[fromNode] = repoId to peerId
                val act = runCatching { MepPeerActivity.valueOf(payload.optString("activity", "Online")) }
                    .getOrDefault(MepPeerActivity.Online)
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
                val senderAddr = payload.optString("senderAddrJson", "").ifEmpty { peerAddrs[fromNode].orEmpty() }
                val project = repo.load(repoId) ?: return
                scope.launch {
                    val store = repo.blobStore(repoId)
                    val blobsDir = File(repo.repoFolder(repoId), "blobs").apply { mkdirs() }
                    val needed = (listOf(commit.sceneHash) + commit.blobs.map { it.hash }).distinct()
                    var allOk = true
                    for (hash in needed) {
                        if (store.exists(hash)) continue
                        val addr = senderAddr.ifEmpty { project.hostAddrJson }
                        if (addr.isEmpty()) {
                            allOk = false
                            continue
                        }
                        val dest = File(blobsDir, hash)
                        val r = runCatching {
                            JSONObject(MepP2pNative.nativeFetchBlob(addr, project.roomSecret, repoId, hash, dest.absolutePath))
                        }.getOrNull()
                        if (r?.optBoolean("ok", false) != true) allOk = false
                    }
                    if (allOk) {
                        repo.recordRemoteCommit(repoId, commit)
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
                }
            }
        }
    }
}
