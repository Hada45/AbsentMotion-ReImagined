package app.absentmotion.mep

import app.absentmotion.library.ProjectStore
import app.absentmotion.model.Layer
import app.absentmotion.model.MediaDeclaration
import app.absentmotion.model.Scene
import app.absentmotion.model.XmlNode
import app.absentmotion.model.fontNames
import app.absentmotion.model.formatFloats
import app.absentmotion.model.mapMediaUris
import app.absentmotion.model.mediaUris
import app.absentmotion.model.trimmedTo
import app.absentmotion.model.withCopiedLayerIds
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.URI
import java.security.SecureRandom
import java.util.Locale
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class MepRepo(private val rootDir: File, private val now: () -> Long = System::currentTimeMillis) {
    constructor(store: ProjectStore) : this(File(store.rootDir, "mep"))

    private val reposDir = File(rootDir, "repos").apply { mkdirs() }
    private val indexFile = File(rootDir, "index.json")
    private val identityFile = File(rootDir, "identity.json")

    @Synchronized
    fun localIdentity(): MepIdentity {
        if (identityFile.isFile) {
            runCatching { return MepIdentity.fromJson(JSONObject(identityFile.readText(Charsets.UTF_8))) }
        }
        val created = MepIdentity(
            editorId = "ed-" + UUID.randomUUID().toString().replace("-", "").take(12),
            displayName = "Editor",
        )
        writeAtomically(identityFile, created.toJson().toString(2))
        return created
    }

    @Synchronized
    fun setDisplayName(name: String): MepIdentity {
        val clean = name.trim().take(32).ifEmpty { "Editor" }
        val updated = localIdentity().copy(displayName = clean)
        writeAtomically(identityFile, updated.toJson().toString(2))
        return updated
    }

    fun blobStore(repoId: String): MepBlobStore = MepBlobStore(File(repoDir(repoId), "blobs"))

    @Synchronized
    fun findByMasterProject(masterProjectId: String): MepProject? {
        val idx = readIndex()
        val repoId = idx.optString(masterProjectId, "").takeIf { it.isNotEmpty() } ?: return null
        return load(repoId)?.also { MepSession.bind(it, localIdentity().editorId) }
    }

    internal val baseDir: File get() = rootDir

    fun repoFolder(repoId: String): File = repoDir(repoId)

    @Synchronized
    fun findByRoomCode(roomCode: String): MepProject? {
        val raw = roomCode.trim()
        if (raw.isEmpty()) return null
        val normalized = normalizeRoomCode(raw)
        return listProjects().firstOrNull {
            it.roomTicket == raw || normalizeRoomCode(it.roomCode) == normalized
        }?.also { MepSession.bind(it, localIdentity().editorId) }
    }

    @Synchronized
    fun load(repoId: String): MepProject? {
        if (!safeId(repoId)) return null
        val file = manifestFile(repoId)
        if (!file.isFile) return null
        val parsed = runCatching { MepProject.fromJson(JSONObject(file.readText(Charsets.UTF_8))) }.getOrNull() ?: return null
        if (parsed.roomSecret.isEmpty()) {
            val fixed = parsed.copy(roomSecret = generateRoomSecret())
            saveProject(fixed)
            return fixed
        }
        return parsed
    }

    @Synchronized
    fun listProjects(): List<MepProject> = reposDir.listFiles { f -> f.isDirectory }.orEmpty()
        .mapNotNull { load(it.name) }
        .sortedByDescending { it.updatedAt }

    @Synchronized
    fun createFromProject(
        masterProjectId: String,
        scene: Scene,
        hostName: String? = null,
        partRanges: List<Pair<Int, Int>>? = null,
        customRoomCode: String? = null,
        partLabels: List<String>? = null,
        published: Boolean = true,
        maxPartsPerEditor: Int = 2,
    ): MepProject {
        findByMasterProject(masterProjectId)?.let { return it }
        val id = localIdentity().let { if (!hostName.isNullOrBlank()) setDisplayName(hostName) else it }
        val repoId = "mep-" + UUID.randomUUID().toString().replace("-", "").take(12)
        val ts = now()
        val total = scene.totalTime.coerceAtLeast(16_000)
        val audioLayer = scene.layers.firstOrNull { it.kind == "audio" }
        val audioName = audioLayer?.label?.takeIf { it.isNotBlank() }
        val spec = MepSpec(
            width = scene.width,
            height = scene.height,
            fps = scene.fps,
            bgColor = scene.bgColor,
            masterAudioName = audioName,
            locked = true,
        )
        val ranges = when {
            partRanges != null -> partRanges
            !published -> emptyList()
            scene.bookmarks.isNotEmpty() -> rangesFromBookmarks(scene.bookmarks, total)
            else -> equalRanges(total, 4)
        }
        val parts = ranges.mapIndexed { i, (start, end) ->
            val num = i + 1
            MepPartSlot(
                id = String.format(Locale.ROOT, "part-%02d", num),
                label = partLabels?.getOrNull(i)?.trim()?.takeIf { it.isNotEmpty() } ?: "Part $num",
                startMs = start.coerceAtLeast(0),
                endMs = end.coerceAtLeast(start + 500),
                updatedAt = ts,
            )
        }
        val project = MepProject(
            repoId = repoId,
            masterProjectId = masterProjectId,
            title = scene.title.ifBlank { "MEP Project" },
            roomCode = customRoomCode?.trim()?.uppercase(Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: generateRoomCode(),
            roomSecret = generateRoomSecret(),
            hostId = id.editorId,
            hostName = id.displayName,
            spec = spec,
            parts = parts,
            maxPartsPerEditor = maxPartsPerEditor.coerceAtLeast(0),
            published = published,
            createdAt = ts,
            updatedAt = ts,
        )
        saveProject(project)
        val idx = readIndex()
        idx.put(masterProjectId, repoId)
        writeAtomically(indexFile, idx.toString(2))
        MepPresenceHub.updatePeer(
            repoId,
            MepPeerPresence(
                peerId = id.editorId,
                displayName = id.displayName,
                isHost = true,
                activity = MepPeerActivity.Online,
                lastSeenMs = ts,
            ),
            notifyOnline = false,
        )
        MepPresenceHub.pushNotification(
            repoId,
            if (published) "MEP Room Created" else "MEP Setup Started",
            if (published) "${project.title} (${parts.size} parts) • ${project.roomCode}" else "Add song/video & cut parts on timeline",
            now = ts,
        )
        return project
    }

    @Synchronized
    fun cutPartAt(repoId: String, timeMs: Int, timelineTotalMs: Int): MepProject {
        val current = requireProject(repoId)
        val ts = now()
        val cut = timeMs.coerceAtLeast(250)
        val totalEnd = maxOf(
            timelineTotalMs,
            current.parts.maxOfOrNull { it.endMs } ?: 0,
            cut + 4_000,
        )
        val existingCuts = current.parts.map { it.startMs }.filter { it > 0 }.toMutableSet()
        existingCuts += cut
        val points = (listOf(0) + existingCuts.filter { it in 250 until (totalEnd - 200) }.sorted() + listOf(totalEnd)).distinct()
        val newParts = points.zipWithNext().mapIndexed { i, (s, e) ->
            val old = current.parts.getOrNull(i)
            val id = String.format(Locale.ROOT, "part-%02d", i + 1)
            MepPartSlot(
                id = id,
                label = old?.label ?: "Part ${i + 1}",
                startMs = s,
                endMs = e.coerceAtLeast(s + 250),
                assigneeId = old?.assigneeId,
                assigneeName = old?.assigneeName,
                status = old?.status ?: MepPartStatus.Open,
                headCommit = old?.headCommit,
                approvedCommit = old?.approvedCommit,
                revisionCount = old?.revisionCount ?: 0,
                updatedAt = ts,
            )
        }
        val updated = current.copy(parts = newParts, updatedAt = ts)
        saveProject(updated)
        return updated
    }

    @Synchronized
    fun partsFromTimeline(repoId: String, scene: Scene): MepProject {
        val current = requireProject(repoId)
        val ts = now()
        val audioClips = scene.layers.filter { it.kind == "audio" && it.endTime > it.startTime }.sortedBy { it.startTime }
        val videoClips = scene.layers.filter { it.kind != "audio" && it.node[MEP_PART_ATTR] == null && it.endTime > it.startTime }.sortedBy { it.startTime }
        val sourceClips = when {
            audioClips.size >= 2 -> audioClips
            videoClips.size >= 2 -> videoClips
            else -> emptyList()
        }
        val total = maxOf(
            scene.totalTime,
            scene.layers.maxOfOrNull { it.endTime } ?: 0,
            10_000,
        )
        val ranges = when {
            sourceClips.isNotEmpty() -> {
                val merged = ArrayList<Pair<Int, Int>>()
                for (clip in sourceClips) {
                    val s = clip.startTime.coerceAtLeast(0)
                    val e = clip.endTime.coerceAtLeast(s + 250)
                    if (merged.none { kotlin.math.abs(it.first - s) < 200 && kotlin.math.abs(it.second - e) < 200 }) {
                        merged += s to e
                    }
                }
                merged.sortedBy { it.first }
            }
            scene.bookmarks.isNotEmpty() -> rangesFromBookmarks(scene.bookmarks, total)
            else -> listOf(0 to total)
        }
        val newParts = ranges.mapIndexed { i, (s, e) ->
            MepPartSlot(
                id = String.format(Locale.ROOT, "part-%02d", i + 1),
                label = "Part ${i + 1}",
                startMs = s,
                endMs = e.coerceAtLeast(s + 250),
                updatedAt = ts,
            )
        }
        val audioName = audioClips.firstOrNull()?.label?.takeIf { it.isNotBlank() } ?: current.spec.masterAudioName
        val updated = current.copy(
            parts = newParts,
            spec = current.spec.copy(masterAudioName = audioName),
            updatedAt = ts,
        )
        saveProject(updated)
        return updated
    }

    @Synchronized
    fun removeCutNear(repoId: String, timeMs: Int, toleranceMs: Int = 600): MepProject? {
        val current = requireProject(repoId)
        val sorted = current.parts.sortedBy { it.startMs }
        if (sorted.size < 2) return null
        var bestIdx = -1
        var bestDist = Int.MAX_VALUE
        for (i in 1 until sorted.size) {
            val d = kotlin.math.abs(sorted[i].startMs - timeMs)
            if (d <= toleranceMs && d < bestDist) {
                bestDist = d
                bestIdx = i
            }
        }
        if (bestIdx < 0) return null
        val ts = now()
        val merged = sorted[bestIdx - 1].copy(endMs = sorted[bestIdx].endMs, updatedAt = ts)
        val rebuilt = (sorted.take(bestIdx - 1) + merged + sorted.drop(bestIdx + 1)).mapIndexed { idx, slot ->
            val num = idx + 1
            val defaultOld = slot.label.startsWith("Part ")
            slot.copy(
                id = String.format(Locale.ROOT, "part-%02d", num),
                label = if (defaultOld) "Part $num" else slot.label,
            )
        }
        val updated = current.copy(parts = rebuilt, updatedAt = ts)
        saveProject(updated)
        return updated
    }

    @Synchronized
    fun undoLastCut(repoId: String): MepProject {
        val current = requireProject(repoId)
        val ts = now()
        if (current.parts.size <= 1) {
            val cleared = current.copy(parts = emptyList(), updatedAt = ts)
            saveProject(cleared)
            return cleared
        }
        val sorted = current.parts.sortedBy { it.startMs }
        val mergedLast = sorted[sorted.lastIndex - 1].copy(endMs = sorted.last().endMs, updatedAt = ts)
        val next = sorted.dropLast(2) + mergedLast
        val updated = current.copy(parts = next, updatedAt = ts)
        saveProject(updated)
        return updated
    }

    @Synchronized
    fun setPublished(repoId: String, published: Boolean, scene: Scene? = null): MepProject {
        val current = requireProject(repoId)
        val ts = now()
        val audioLayer = scene?.layers?.firstOrNull { it.kind == "audio" }
        val audioName = audioLayer?.label?.takeIf { it.isNotBlank() } ?: current.spec.masterAudioName
        var audioHash = current.spec.masterAudioHash
        if (published && audioLayer != null) {
            val uri = audioLayer.node["src"] ?: audioLayer.node.mediaUris().firstOrNull()
            val file = uri?.let(::defaultResolveUriFile)?.takeIf { it.isFile }
            if (file != null) {
                audioHash = blobStore(repoId).putFile(file).first
            }
        }
        val finalParts = if (published && current.parts.isEmpty()) {
            val total = maxOf(
                scene?.totalTime ?: 0,
                scene?.layers?.maxOfOrNull { it.endTime } ?: 0,
                10_000,
            )
            listOf(MepPartSlot(id = "part-01", label = "Part 1", startMs = 0, endMs = total, updatedAt = ts))
        } else current.parts
        val updated = current.copy(
            parts = finalParts,
            spec = current.spec.copy(masterAudioName = audioName, masterAudioHash = audioHash),
            published = published,
            updatedAt = ts,
        )
        saveProject(updated)
        if (published) {
            MepPresenceHub.pushNotification(
                repoId,
                "Room Published (${updated.parts.size} parts)",
                "Share code: ${updated.roomCode}",
                now = ts,
            )
        }
        return updated
    }

    @Synchronized
    fun updateP2pTicket(repoId: String, ticket: String, hostAddrJson: String = ""): MepProject {
        val current = requireProject(repoId)
        val updated = current.copy(
            roomTicket = ticket,
            hostAddrJson = hostAddrJson.ifEmpty { current.hostAddrJson },
            updatedAt = now(),
        )
        saveProject(updated)
        return updated
    }

    @Synchronized
    fun saveJoinedRemoteProject(
        remoteManifest: MepProject,
        localMasterProjectId: String,
        roomSecret: String,
        roomTicket: String,
        hostAddrJson: String,
    ): MepProject {
        val stored = remoteManifest.copy(
            masterProjectId = localMasterProjectId,
            roomSecret = roomSecret.ifEmpty { remoteManifest.roomSecret },
            roomTicket = roomTicket,
            hostAddrJson = hostAddrJson,
            published = true,
            updatedAt = now(),
        )
        saveProject(stored)
        val idx = readIndex()
        idx.put(localMasterProjectId, stored.repoId)
        writeAtomically(indexFile, idx.toString(2))
        return stored
    }

    @Synchronized
    fun applyRemoteChat(repoId: String, msg: MepChatMessage): MepProject? {
        val current = load(repoId) ?: return null
        if (current.chat.any { it.id == msg.id }) return current
        val updated = current.copy(chat = (current.chat + msg).sortedBy { it.createdAt }.takeLast(200), updatedAt = now())
        saveProject(updated)
        MepPresenceHub.pushNotification(repoId, "${msg.authorName} (Chat)", msg.text, partId = msg.mentionPartId, now = msg.createdAt)
        return updated
    }

    @Synchronized
    fun applyRemoteComment(repoId: String, action: String, note: MepReviewNote): MepProject? {
        val current = load(repoId) ?: return null
        val nextNotes = when (action) {
            "delete" -> current.notes.filterNot { it.id == note.id }
            "resolve" -> current.notes.map { if (it.id == note.id) it.copy(resolved = note.resolved) else it }
            else -> if (current.notes.any { it.id == note.id }) current.notes else listOf(note) + current.notes
        }
        val updated = current.copy(notes = nextNotes, updatedAt = now())
        saveProject(updated)
        if (action == "add") {
            val label = current.part(note.partId)?.label ?: note.partId
            MepPresenceHub.pushNotification(repoId, "${note.authorName} commented on $label", note.text, partId = note.partId, now = note.createdAt)
        }
        return updated
    }

    @Synchronized
    fun applyRemotePartClaim(repoId: String, partId: String, editorId: String, editorName: String): MepProject? {
        val current = load(repoId) ?: return null
        val ts = now()
        val updated = current.copy(
            parts = current.parts.map {
                if (it.id != partId) it
                else it.copy(
                    assigneeId = editorId,
                    assigneeName = editorName,
                    status = if (it.status == MepPartStatus.Open) MepPartStatus.Claimed else it.status,
                    updatedAt = ts,
                )
            },
            updatedAt = ts,
        )
        saveProject(updated)
        val label = current.part(partId)?.label ?: partId
        MepPresenceHub.pushNotification(repoId, "$editorName joined $label", "Claimed over P2P", partId = partId, now = ts)
        return updated
    }

    @Synchronized
    fun recordRemoteCommit(repoId: String, commit: MepCommit): MepProject? {
        val current = load(repoId) ?: return null
        writeCommit(repoId, commit)
        writeRef(repoId, commit.partId, commit.hash)
        val ts = now()
        val updated = current.copy(
            parts = current.parts.map {
                if (it.id != commit.partId) it
                else it.copy(
                    assigneeId = it.assigneeId ?: commit.authorId,
                    assigneeName = it.assigneeName ?: commit.authorName,
                    status = MepPartStatus.Submitted,
                    headCommit = commit.hash,
                    revisionCount = maxOf(it.revisionCount + 1, 1),
                    updatedAt = ts,
                )
            },
            updatedAt = ts,
        )
        saveProject(updated)
        val label = current.part(commit.partId)?.label ?: commit.partId
        MepPresenceHub.pushNotification(repoId, "${commit.authorName} pushed $label", "\"${commit.message}\"", partId = commit.partId, now = ts)
        return updated
    }

    @Synchronized
    fun mergeRemoteManifest(repoId: String, incoming: MepProject): MepProject? {
        val current = load(repoId) ?: return null
        val mergedNotes = (current.notes + incoming.notes).distinctBy { it.id }.sortedByDescending { it.createdAt }
        val mergedChat = (current.chat + incoming.chat).distinctBy { it.id }.sortedBy { it.createdAt }.takeLast(200)
        val mergedRequests = (incoming.requests + current.requests).distinctBy { it.id }.sortedByDescending { it.createdAt }.take(100)
        val updated = current.copy(
            title = incoming.title,
            spec = incoming.spec,
            parts = incoming.parts,
            notes = mergedNotes,
            chat = mergedChat,
            requests = mergedRequests,
            maxPartsPerEditor = incoming.maxPartsPerEditor,
            published = incoming.published,
            updatedAt = now(),
        )
        saveProject(updated)
        return updated
    }

    @Synchronized
    fun setPartDurationSec(repoId: String, partId: String, durationSec: Int): MepProject {
        val current = requireProject(repoId)
        val cleanDurMs = durationSec.coerceIn(1, 300) * 1000
        val sorted = current.parts.sortedBy { it.startMs }
        val idx = sorted.indexOfFirst { it.id == partId }
        if (idx < 0) return current
        val ts = now()
        val rebuilt = ArrayList<MepPartSlot>(sorted.size)
        var cursor = sorted[0].startMs
        for (i in sorted.indices) {
            val slot = sorted[i]
            val dur = if (i == idx) cleanDurMs else slot.durationMs.coerceAtLeast(1000)
            val start = if (i == 0) slot.startMs else cursor
            val end = start + dur
            rebuilt += slot.copy(startMs = start, endMs = end, updatedAt = if (i >= idx) ts else slot.updatedAt)
            cursor = end
        }
        val updated = current.copy(parts = rebuilt, updatedAt = ts)
        saveProject(updated)
        return updated
    }

    @Synchronized
    fun deleteRepo(repoId: String) {
        val existing = load(repoId)
        if (existing != null) {
            val idx = readIndex()
            idx.remove(existing.masterProjectId)
            writeAtomically(indexFile, idx.toString(2))
        }
        repoDir(repoId).deleteRecursively()
        MepPresenceHub.clear(repoId)
    }

    @Synchronized
    fun setSpecLocked(repoId: String, locked: Boolean): MepProject {
        val current = requireProject(repoId)
        val updated = current.copy(spec = current.spec.copy(locked = locked), updatedAt = now())
        saveProject(updated)
        return updated
    }

    @Synchronized
    fun addPart(repoId: String, label: String, startMs: Int, endMs: Int): MepProject {
        val current = requireProject(repoId)
        val ts = now()
        val nextNum = generateSequence(current.parts.size + 1) { it + 1 }
            .first { n -> current.parts.none { it.id == String.format(Locale.ROOT, "part-%02d", n) } }
        val cleanStart = startMs.coerceAtLeast(0)
        val cleanEnd = endMs.coerceAtLeast(cleanStart + 500)
        val slot = MepPartSlot(
            id = String.format(Locale.ROOT, "part-%02d", nextNum),
            label = label.trim().ifEmpty { "Part $nextNum" },
            startMs = cleanStart,
            endMs = cleanEnd,
            updatedAt = ts,
        )
        val updated = current.copy(parts = (current.parts + slot).sortedBy { it.startMs }, updatedAt = ts)
        saveProject(updated)
        return updated
    }

    @Synchronized
    fun splitPartAt(repoId: String, timeMs: Int): MepProject {
        val current = requireProject(repoId)
        val ts = now()
        val hit = current.parts.firstOrNull { timeMs > it.startMs + 250 && timeMs < it.endMs - 250 }
        if (hit == null) {
            val lastEnd = current.parts.maxOfOrNull { it.endMs } ?: 0
            val start = minOf(timeMs.coerceAtLeast(0), lastEnd)
            val end = maxOf(timeMs + 4000, lastEnd + 4000)
            return addPart(repoId, "Part ${current.parts.size + 1}", start, end)
        }
        val nextNum = generateSequence(current.parts.size + 1) { it + 1 }
            .first { n -> current.parts.none { it.id == String.format(Locale.ROOT, "part-%02d", n) } }
        val left = hit.copy(endMs = timeMs, updatedAt = ts)
        val right = MepPartSlot(
            id = String.format(Locale.ROOT, "part-%02d", nextNum),
            label = "Part $nextNum",
            startMs = timeMs,
            endMs = hit.endMs,
            updatedAt = ts,
        )
        val updated = current.copy(
            parts = (current.parts.map { if (it.id == hit.id) left else it } + right).sortedBy { it.startMs },
            updatedAt = ts,
        )
        saveProject(updated)
        return updated
    }

    @Synchronized
    fun updatePart(
        repoId: String,
        partId: String,
        label: String? = null,
        startMs: Int? = null,
        endMs: Int? = null,
        status: MepPartStatus? = null,
        assigneeId: String? = null,
        assigneeName: String? = null,
    ): MepProject {
        val current = requireProject(repoId)
        val ts = now()
        val updated = current.copy(
            parts = current.parts.map { part ->
                if (part.id != partId) part
                else {
                    val s = (startMs ?: part.startMs).coerceAtLeast(0)
                    val e = (endMs ?: part.endMs).coerceAtLeast(s + 500)
                    part.copy(
                        label = label?.trim()?.takeIf { it.isNotEmpty() } ?: part.label,
                        startMs = s,
                        endMs = e,
                        status = status ?: part.status,
                        assigneeId = assigneeId ?: part.assigneeId,
                        assigneeName = assigneeName ?: part.assigneeName,
                        updatedAt = ts,
                    )
                }
            }.sortedBy { it.startMs },
            updatedAt = ts,
        )
        saveProject(updated)
        return updated
    }

    @Synchronized
    fun removePart(repoId: String, partId: String): MepProject {
        val current = requireProject(repoId)
        val updated = current.copy(
            parts = current.parts.filterNot { it.id == partId },
            notes = current.notes.filterNot { it.partId == partId },
            updatedAt = now(),
        )
        saveProject(updated)
        return updated
    }

    @Synchronized
    fun setMaxPartsPerEditor(repoId: String, maxParts: Int): MepProject {
        val current = requireProject(repoId)
        val updated = current.copy(maxPartsPerEditor = maxParts.coerceAtLeast(0), updatedAt = now())
        saveProject(updated)
        return updated
    }

    @Synchronized
    fun claimPart(
        repoId: String,
        partId: String,
        editorId: String,
        editorName: String,
        forceByHost: Boolean = false,
        isInitialJoin: Boolean = false,
    ): MepProject = claimParts(repoId, listOf(partId), editorId, editorName, forceByHost = forceByHost, isInitialJoin = isInitialJoin)

    @Synchronized
    fun claimParts(
        repoId: String,
        partIds: List<String>,
        editorId: String,
        editorName: String,
        forceByHost: Boolean = false,
        isInitialJoin: Boolean = false,
    ): MepProject {
        val current = requireProject(repoId)
        val uniqueIds = partIds.distinct().filter { it.isNotEmpty() }
        require(uniqueIds.isNotEmpty()) { "Pilih minimal 1 part." }
        val targets = uniqueIds.map { id -> current.part(id) ?: error("Unknown MEP part: $id") }
        val isHost = forceByHost || editorId == current.hostId
        if (!isHost) {
            for (part in targets) {
                if (part.assigneeId != null && part.assigneeId != editorId) {
                    throw IllegalStateException("${part.label} sudah diambil oleh ${part.assigneeName ?: "editor lain"}.")
                }
            }
            val alreadyOwned = current.partsForEditor(editorId)
            val alreadyIds = alreadyOwned.map { it.id }.toSet()
            val newIds = uniqueIds.filterNot { it in alreadyIds }
            if (!isInitialJoin && alreadyOwned.isNotEmpty() && newIds.isNotEmpty()) {
                throw IllegalStateException("Kamu sudah memegang ${alreadyOwned.first().label}. Minta izin Host untuk pindah atau tambah part.")
            }
            if (current.maxPartsPerEditor > 0 && alreadyOwned.size + newIds.size > current.maxPartsPerEditor) {
                throw IllegalStateException("Maksimal ${current.maxPartsPerEditor} part per editor di room ini.")
            }
        }
        val ts = now()
        val cleanName = editorName.trim().ifEmpty { "Editor" }
        val targetSet = uniqueIds.toSet()
        val updated = current.copy(
            parts = current.parts.map {
                if (it.id !in targetSet) it
                else it.copy(
                    assigneeId = editorId,
                    assigneeName = cleanName,
                    status = if (it.status == MepPartStatus.Open) MepPartStatus.Claimed else it.status,
                    updatedAt = ts,
                )
            },
            updatedAt = ts,
        )
        saveProject(updated)
        MepPresenceHub.updatePeer(
            repoId,
            MepPeerPresence(
                peerId = editorId,
                displayName = cleanName,
                isHost = editorId == current.hostId,
                activity = MepPeerActivity.Editing,
                activePartId = uniqueIds.first(),
                lastSeenMs = ts,
            ),
            notifyOnline = false,
        )
        val labels = targets.joinToString(", ") { it.label }
        MepPresenceHub.pushNotification(
            repoId,
            "$cleanName mengambil $labels",
            targets.first().let { formatTimeRange(it.startMs, it.endMs) },
            partId = uniqueIds.first(),
            now = ts,
        )
        return updated
    }

    /**
     * Host-only direct assignment: assign/add an editor to [partId], optionally moving them from
     * [moveFromPartId] or swapping with the current owner of [partId], and optionally resetting
     * committed data on [partId] for a clean drop-out replacement.
     */
    @Synchronized
    fun assignPartByHost(
        repoId: String,
        partId: String,
        editorId: String,
        editorName: String,
        moveFromPartId: String? = null,
        swapWithExisting: Boolean = false,
        resetPartData: Boolean = false,
    ): MepProject {
        val current = requireProject(repoId)
        val target = current.part(partId) ?: error("Unknown MEP part: $partId")
        val fromPart = moveFromPartId?.takeIf { it != partId }?.let { current.part(it) }
        val prevAssigneeId = target.assigneeId
        val prevAssigneeName = target.assigneeName
        val cleanName = editorName.trim().ifEmpty { "Editor" }
        val ts = now()
        val updated = current.copy(
            parts = current.parts.map { p ->
                when (p.id) {
                    partId -> p.copy(
                        assigneeId = editorId,
                        assigneeName = cleanName,
                        status = if (resetPartData || p.status == MepPartStatus.Open) MepPartStatus.Claimed else p.status,
                        headCommit = if (resetPartData) null else p.headCommit,
                        approvedCommit = if (resetPartData) null else p.approvedCommit,
                        revisionCount = if (resetPartData) 0 else p.revisionCount,
                        updatedAt = ts,
                    )
                    fromPart?.id -> {
                        if (swapWithExisting && !prevAssigneeId.isNullOrEmpty() && prevAssigneeId != editorId) {
                            p.copy(
                                assigneeId = prevAssigneeId,
                                assigneeName = prevAssigneeName ?: "Editor",
                                status = if (p.status == MepPartStatus.Open) MepPartStatus.Claimed else p.status,
                                updatedAt = ts,
                            )
                        } else {
                            p.copy(
                                assigneeId = null,
                                assigneeName = null,
                                status = if (p.headCommit != null) MepPartStatus.Submitted else MepPartStatus.Open,
                                updatedAt = ts,
                            )
                        }
                    }
                    else -> p
                }
            },
            updatedAt = ts,
        )
        saveProject(updated)
        val detail = when {
            fromPart != null && swapWithExisting && prevAssigneeName != null ->
                "Host menukar ${fromPart.label} ↔ ${target.label} ($cleanName ↔ $prevAssigneeName)"
            fromPart != null ->
                "Host memindahkan $cleanName dari ${fromPart.label} ke ${target.label}"
            resetPartData ->
                "Host mengganti editor ${target.label} ke $cleanName (reset kosong)"
            else ->
                "Host menetapkan $cleanName ke ${target.label}"
        }
        MepPresenceHub.pushNotification(repoId, "Part Diatur Host", detail, partId = partId, now = ts)
        return updated
    }

    @Synchronized
    fun releasePartAssignee(repoId: String, partId: String): MepProject {
        val current = requireProject(repoId)
        val part = current.part(partId) ?: error("Unknown MEP part: $partId")
        val ts = now()
        val updated = current.copy(
            parts = current.parts.map {
                if (it.id != partId) it
                else it.copy(
                    assigneeId = null,
                    assigneeName = null,
                    status = if (it.headCommit != null) MepPartStatus.Submitted else MepPartStatus.Open,
                    updatedAt = ts,
                )
            },
            updatedAt = ts,
        )
        saveProject(updated)
        MepPresenceHub.pushNotification(repoId, "${part.label} dilepas", "Sekarang terbuka untuk editor lain", partId = partId, now = ts)
        return updated
    }

    @Synchronized
    fun splitPartIntoSubParts(repoId: String, partId: String, splitAtMs: Int? = null): MepProject {
        val current = requireProject(repoId)
        val idx = current.parts.indexOfFirst { it.id == partId }
        if (idx < 0) error("Unknown MEP part: $partId")
        val target = current.parts[idx]
        if (target.durationMs < 1000) error("${target.label} terlalu pendek untuk di-split (<1 detik)")
        val chosenSplit = splitAtMs?.takeIf { it > target.startMs + 400 && it < target.endMs - 400 }
            ?: (target.startMs + target.durationMs / 2)

        val baseLabel = target.label.trim().replace(Regex("[A-Z]$"), "").trim()
        val existingLetters = current.parts.mapNotNull { p ->
            val t = p.label.trim()
            if (t.startsWith(baseLabel) && t.length == baseLabel.length + 1 && t.last() in 'A'..'Z') t.last() else null
        }.toSet()
        val hasLetter = target.label.trim().let { it.length > baseLabel.length && it.last() in 'A'..'Z' }
        val firstLabel = if (hasLetter) target.label.trim() else "${baseLabel}A"
        val usedLetters = existingLetters + firstLabel.last()
        val nextLetter = ('A'..'Z').firstOrNull { it !in usedLetters } ?: 'Z'
        val secondLabel = "$baseLabel$nextLetter"

        val baseId = target.id.replace(Regex("[a-z]$"), "")
        val firstId = if (hasLetter) target.id else "${baseId}a"
        var secondId = "${baseId}${nextLetter.lowercaseChar()}"
        var suffix = 2
        while (current.parts.any { it.id == secondId } || secondId == firstId) {
            secondId = "${baseId}${nextLetter.lowercaseChar()}$suffix"
            suffix++
        }

        val ts = now()
        val partA = target.copy(
            id = firstId,
            label = firstLabel,
            endMs = chosenSplit,
            updatedAt = ts,
        )
        val partB = MepPartSlot(
            id = secondId,
            label = secondLabel,
            startMs = chosenSplit,
            endMs = target.endMs,
            assigneeId = null,
            assigneeName = null,
            status = MepPartStatus.Open,
            commentPolicy = target.commentPolicy,
            deadlineAt = target.deadlineAt,
            updatedAt = ts,
        )
        val rebuilt = ArrayList<MepPartSlot>(current.parts.size + 1).apply {
            addAll(current.parts.take(idx))
            add(partA)
            add(partB)
            addAll(current.parts.drop(idx + 1))
        }
        val remappedNotes = if (firstId != target.id) {
            current.notes.map { if (it.partId == target.id) it.copy(partId = firstId) else it }
        } else current.notes
        val updated = current.copy(parts = rebuilt, notes = remappedNotes, updatedAt = ts)
        saveProject(updated)
        MepPresenceHub.pushNotification(
            repoId,
            "${target.label} dibagi menjadi $firstLabel & $secondLabel",
            "$secondLabel terbuka untuk editor lain",
            partId = secondId,
            now = ts,
        )
        return updated
    }

    @Synchronized
    fun submitPartRequest(
        repoId: String,
        type: MepRequestType,
        requesterId: String,
        requesterName: String,
        fromPartId: String,
        targetPartId: String? = null,
        splitAtMs: Int? = null,
        note: String = "",
    ): Pair<MepProject, MepPartRequest> {
        val current = requireProject(repoId)
        val ts = now()
        val req = MepPartRequest(
            id = "req-" + UUID.randomUUID().toString().replace("-", "").take(10),
            type = type,
            requesterId = requesterId,
            requesterName = requesterName.ifBlank { "Editor" },
            fromPartId = fromPartId,
            targetPartId = targetPartId,
            splitAtMs = splitAtMs,
            note = note.trim(),
            status = MepRequestStatus.Pending,
            createdAt = ts,
        )
        val updated = current.copy(requests = (listOf(req) + current.requests).take(100), updatedAt = ts)
        saveProject(updated)
        val fromLabel = current.part(fromPartId)?.label ?: fromPartId
        val targetLabel = targetPartId?.let { current.part(it)?.label ?: it }
        val desc = when (type) {
            MepRequestType.SwitchPart -> "Minta pindah $fromLabel → ${targetLabel ?: "?"}"
            MepRequestType.AddPart -> "Minta tambah part ${targetLabel ?: "?"}"
            MepRequestType.ReleasePart -> "Minta lepas $fromLabel"
            MepRequestType.SplitPart -> "Minta bagi $fromLabel (A/B)"
        }
        MepPresenceHub.pushNotification(repoId, "${req.requesterName}: $desc", note.ifBlank { "Menunggu persetujuan Host" }, partId = fromPartId, now = ts)
        return updated to req
    }

    @Synchronized
    fun resolvePartRequest(repoId: String, requestId: String, approve: Boolean): MepProject {
        var current = requireProject(repoId)
        val req = current.requests.firstOrNull { it.id == requestId } ?: return current
        val ts = now()
        if (approve) {
            when (req.type) {
                MepRequestType.SwitchPart -> {
                    val targetId = req.targetPartId
                    if (targetId != null && current.part(targetId) != null) {
                        current = releasePartAssignee(repoId, req.fromPartId)
                        current = claimPart(repoId, targetId, req.requesterId, req.requesterName, forceByHost = true)
                    }
                }
                MepRequestType.AddPart -> {
                    val targetId = req.targetPartId
                    if (targetId != null && current.part(targetId) != null) {
                        current = claimPart(repoId, targetId, req.requesterId, req.requesterName, forceByHost = true)
                    }
                }
                MepRequestType.ReleasePart -> {
                    current = releasePartAssignee(repoId, req.fromPartId)
                }
                MepRequestType.SplitPart -> {
                    if (current.part(req.fromPartId) != null) {
                        current = splitPartIntoSubParts(repoId, req.fromPartId, req.splitAtMs)
                    }
                }
            }
        }
        val latest = requireProject(repoId)
        val finalProject = latest.copy(
            requests = latest.requests.map {
                if (it.id == requestId) it.copy(status = if (approve) MepRequestStatus.Approved else MepRequestStatus.Rejected) else it
            },
            updatedAt = ts,
        )
        saveProject(finalProject)
        MepPresenceHub.pushNotification(
            repoId,
            if (approve) "Permintaan ${req.requesterName} disetujui" else "Permintaan ${req.requesterName} ditolak",
            req.type.name,
            partId = req.targetPartId ?: req.fromPartId,
            now = ts,
        )
        return finalProject
    }

    @Synchronized
    fun setPartCommentPolicy(repoId: String, partId: String, actorId: String, policy: MepCommentPolicy): MepProject {
        val current = requireProject(repoId)
        val part = current.part(partId) ?: error("Unknown MEP part: $partId")
        if (actorId != current.hostId && actorId != part.assigneeId) {
            throw IllegalStateException("Hanya pemilik part atau Host yang dapat mengatur izin komentar.")
        }
        val ts = now()
        val updated = current.copy(
            parts = current.parts.map { if (it.id == partId) it.copy(commentPolicy = policy, updatedAt = ts) else it },
            updatedAt = ts,
        )
        saveProject(updated)
        return updated
    }

    @Synchronized
    fun setPartDeadline(repoId: String, partId: String, deadlineAt: Long?): MepProject {
        val current = requireProject(repoId)
        val ts = now()
        val updated = current.copy(
            parts = current.parts.map { if (it.id == partId) it.copy(deadlineAt = deadlineAt, updatedAt = ts) else it },
            updatedAt = ts,
        )
        saveProject(updated)
        return updated
    }

    @Synchronized
    fun approvePart(repoId: String, partId: String): MepProject {
        val current = requireProject(repoId)
        val part = current.part(partId) ?: error("Unknown MEP part: $partId")
        val commit = part.headCommit ?: error("Part $partId has no commits yet")
        val ts = now()
        val updated = current.copy(
            parts = current.parts.map {
                if (it.id != partId) it
                else it.copy(status = MepPartStatus.Approved, approvedCommit = commit, updatedAt = ts)
            },
            updatedAt = ts,
        )
        saveProject(updated)
        MepPresenceHub.pushNotification(
            repoId,
            "${part.label} Approved",
            "Locked at commit ${commit.take(8)}",
            partId = partId,
            now = ts,
        )
        return updated
    }

    @Synchronized
    fun requestRevision(repoId: String, partId: String, timeMs: Int, noteText: String): MepProject {
        val current = requireProject(repoId)
        val id = localIdentity()
        val withStatus = updatePart(repoId, partId, status = MepPartStatus.Revision)
        val withNote = if (noteText.isBlank()) withStatus else addReviewNote(repoId, partId, timeMs, id.editorId, id.displayName, noteText)
        val part = withNote.part(partId)
        MepPresenceHub.pushNotification(
            repoId,
            "Revision requested on ${part?.label ?: partId}",
            noteText.ifBlank { "Please check timeline feedback" },
            partId = partId,
            now = now(),
        )
        return withNote
    }

    @Synchronized
    fun addReviewNote(
        repoId: String,
        partId: String,
        timeMs: Int,
        authorId: String,
        authorName: String,
        text: String,
        pinnedTime: Boolean = true,
        layerId: Long? = null,
        layerLabel: String? = null,
    ): MepProject {
        val current = requireProject(repoId)
        if (!current.canCommentOn(partId, authorId)) {
            throw IllegalStateException("Komentar pada part ini hanya diizinkan untuk Host.")
        }
        val cleanText = text.trim()
        if (cleanText.isEmpty()) return current
        val ts = now()
        val note = MepReviewNote(
            id = "note-" + UUID.randomUUID().toString().replace("-", "").take(10),
            partId = partId,
            timeMs = timeMs.coerceAtLeast(0),
            authorId = authorId,
            authorName = authorName.ifBlank { "Editor" },
            text = cleanText,
            createdAt = ts,
            pinnedTime = pinnedTime,
            layerId = layerId,
            layerLabel = layerLabel?.trim()?.takeIf { it.isNotEmpty() },
        )
        val updated = current.copy(notes = listOf(note) + current.notes, updatedAt = ts)
        saveProject(updated)
        val partLabel = current.part(partId)?.label ?: partId
        val where = if (!note.layerLabel.isNullOrEmpty()) "${note.layerLabel} ($partLabel)" else partLabel
        MepPresenceHub.pushNotification(
            repoId,
            "${note.authorName} commented on $where",
            if (pinnedTime) "@${formatTimeMs(note.timeMs)} • $cleanText" else cleanText,
            partId = partId,
            now = ts,
        )
        return updated
    }

    @Synchronized
    fun resolveReviewNote(repoId: String, noteId: String, resolved: Boolean): MepProject {
        val current = requireProject(repoId)
        val updated = current.copy(
            notes = current.notes.map { if (it.id == noteId) it.copy(resolved = resolved) else it },
            updatedAt = now(),
        )
        saveProject(updated)
        return updated
    }

    @Synchronized
    fun deleteReviewNote(repoId: String, noteId: String): MepProject {
        val current = requireProject(repoId)
        val updated = current.copy(
            notes = current.notes.filterNot { it.id == noteId },
            updatedAt = now(),
        )
        saveProject(updated)
        return updated
    }

    @Synchronized
    fun sendChatMessage(
        repoId: String,
        authorId: String,
        authorName: String,
        text: String,
        mentionPartId: String? = null,
    ): MepProject {
        val current = requireProject(repoId)
        val cleanText = text.trim()
        if (cleanText.isEmpty()) return current
        val ts = now()
        val msg = MepChatMessage(
            id = "msg-" + UUID.randomUUID().toString().replace("-", "").take(10),
            authorId = authorId,
            authorName = authorName.ifBlank { "Editor" },
            isHost = authorId == current.hostId,
            text = cleanText,
            mentionPartId = mentionPartId,
            createdAt = ts,
        )
        val updated = current.copy(
            chat = (current.chat + msg).takeLast(200),
            updatedAt = ts,
        )
        saveProject(updated)
        MepPresenceHub.pushNotification(
            repoId,
            "${msg.authorName} (Chat)",
            cleanText,
            partId = mentionPartId,
            now = ts,
        )
        return updated
    }

    fun ensurePartContainer(masterScene: Scene, part: MepPartSlot, spec: MepSpec): Pair<Scene, Long> {
        val existing = masterScene.layers.firstOrNull { it.kind == "embedScene" && it.node[MEP_PART_ATTR] == part.id }
        if (existing != null) {
            val aligned = existing.copy(
                node = existing.node
                    .with("label", part.label)
                    .with("startTime", "${part.startMs}")
                    .with("endTime", "${part.endMs}"),
            )
            val next = if (aligned.node == existing.node) masterScene else masterScene.update(existing.id) { aligned }
            return next to existing.id
        }
        val layerId = masterScene.freeLayerId()
        val inner = buildPartInnerScene(part, spec, emptyList())
        val embed = buildPartEmbedLayer(layerId, part, spec, inner)
        val next = masterScene.add(embed).withBookmarks(listOf(part.startMs))
        return next to layerId
    }

    fun extractPartScene(masterScene: Scene, part: MepPartSlot, spec: MepSpec): Scene {
        val legacyContainer = masterScene.layers.firstOrNull { it.kind == "embedScene" && it.node[MEP_PART_ATTR] == part.id }
        val nested = legacyContainer?.nested
        if (nested != null) {
            val normalizedAttrs = LinkedHashMap(nested.node.attrs).apply {
                put("title", part.label)
                put("width", "${spec.width}")
                put("height", "${spec.height}")
                put("exportWidth", "${spec.width}")
                put("exportHeight", "${spec.height}")
                put("fps", "${spec.fps}")
                put("totalTime", "${part.durationMs.coerceAtLeast(1000)}")
            }
            var out = Scene(nested.node.copy(attrs = normalizedAttrs))
            val uris = out.node.mediaUris()
            for (record in masterScene.media) {
                if (record.uri in uris) out = out.withMedia(record)
            }
            return out
        }
        val overlapping = masterScene.layers
            .filter { layer ->
                if (layer.kind == "audio") return@filter false
                val tag = layer.node[MEP_PART_ATTR]
                if (tag != null) tag == part.id
                else layer.endTime > part.startMs && layer.startTime < part.endMs
            }
            .map { layer ->
                val relStart = (layer.startTime - part.startMs).coerceAtLeast(0)
                val relEnd = (layer.endTime - part.startMs).coerceIn(relStart + 1, part.durationMs.coerceAtLeast(1000))
                layer.node
                    .with(MEP_PART_ATTR, null)
                    .with(MEP_COMMIT_ATTR, null)
                    .with("startTime", "$relStart")
                    .with("endTime", "$relEnd")
            }
        var out = Scene(buildPartInnerScene(part, spec, overlapping))
        val uris = out.node.mediaUris()
        for (record in masterScene.media) {
            if (record.uri in uris) out = out.withMedia(record)
        }
        return out
    }

    @Synchronized
    fun commitPart(
        repoId: String,
        partId: String,
        partScene: Scene,
        authorId: String,
        authorName: String,
        message: String,
        resolveFile: (String) -> File? = ::defaultResolveUriFile,
        fontsDir: File? = null,
    ): MepCommit {
        val project = requireProject(repoId)
        val part = project.part(partId) ?: error("Unknown MEP part: $partId")
        if (project.spec.locked && !project.spec.matches(partScene.width, partScene.height, partScene.fps)) {
            throw MepSpecMismatchException(project.spec, partScene.width, partScene.height, partScene.fps)
        }
        val store = blobStore(repoId)
        val uriMap = LinkedHashMap<String, String>()
        val blobs = ArrayList<MepBlobRef>()
        val seenBlobs = HashSet<String>()

        for (uri in partScene.node.mediaUris()) {
            if (uri.startsWith(MEP_BLOB_SCHEME)) {
                val hash = uri.removePrefix(MEP_BLOB_SCHEME).substringBefore('/')
                val name = uri.removePrefix(MEP_BLOB_SCHEME).substringAfter('/', "media.bin")
                val size = store.fileOf(hash)?.length() ?: 0L
                if (MepBlobStore.isValidHash(hash) && seenBlobs.add(hash)) {
                    blobs += MepBlobRef(hash, uri, safeFileName(name), size, "media")
                }
                continue
            }
            val file = resolveFile(uri)?.takeIf { it.isFile } ?: continue
            val (hash, size) = store.putFile(file)
            val safeName = safeFileName(file.name)
            val portable = "$MEP_BLOB_SCHEME$hash/$safeName"
            uriMap[uri] = portable
            if (seenBlobs.add(hash)) {
                blobs += MepBlobRef(hash, uri, safeName, size, "media")
            }
        }

        if (fontsDir != null && fontsDir.isDirectory) {
            for (fontName in partScene.fontNames()) {
                if (fontName.isBlank()) continue
                val fontFile = fontsDir.listFiles { f ->
                    f.isFile && (f.name.equals(fontName, ignoreCase = true) || f.nameWithoutExtension.equals(fontName, ignoreCase = true))
                }?.firstOrNull() ?: continue
                val (hash, size) = store.putFile(fontFile)
                if (seenBlobs.add(hash)) {
                    blobs += MepBlobRef(hash, fontFile.toURI().toString(), safeFileName(fontFile.name), size, "font")
                }
            }
        }

        val portableNode = partScene.node
            .with("modifiedTime", null)
            .mapMediaUris { uri -> uriMap[uri] ?: uri }
        val portableXml = Scene(portableNode).toXml()
        val (sceneHash, _) = store.putText(portableXml)
        val ts = now()
        val cleanMsg = message.trim().ifEmpty { "Revision #${part.revisionCount + 1}" }
        val commitSeed = "${part.headCommit.orEmpty()}|$partId|$authorId|$sceneHash|$cleanMsg|$ts"
        val commitHash = MepBlobStore.sha256Hex(commitSeed)

        val commit = MepCommit(
            hash = commitHash,
            parentHash = part.headCommit,
            partId = partId,
            authorId = authorId,
            authorName = authorName.trim().ifEmpty { "Editor" },
            message = cleanMsg,
            createdAt = ts,
            sceneHash = sceneHash,
            layerCount = partScene.layers.size,
            blobs = blobs,
        )
        writeCommit(repoId, commit)
        writeRef(repoId, partId, commitHash)

        val nextStatus = MepPartStatus.Submitted
        val updated = project.copy(
            parts = project.parts.map {
                if (it.id != partId) it
                else it.copy(
                    assigneeId = it.assigneeId ?: authorId,
                    assigneeName = it.assigneeName ?: authorName.trim().ifEmpty { "Editor" },
                    status = nextStatus,
                    headCommit = commitHash,
                    revisionCount = it.revisionCount + 1,
                    updatedAt = ts,
                )
            },
            updatedAt = ts,
        )
        saveProject(updated)

        MepPresenceHub.pushNotification(
            repoId,
            "${commit.authorName} committed ${part.label}",
            "\"${commit.message}\" (${commit.layerCount} layers)",
            partId = partId,
            now = ts,
        )
        return commit
    }

    fun loadCommit(repoId: String, commitHash: String): MepCommit? {
        if (!MepBlobStore.isValidHash(commitHash)) return null
        val f = File(commitsDir(repoId), "$commitHash.json")
        if (!f.isFile) return null
        return runCatching { MepCommit.fromJson(JSONObject(f.readText(Charsets.UTF_8))) }.getOrNull()
    }

    fun commitsForPart(repoId: String, partId: String): List<MepCommit> {
        val project = load(repoId) ?: return emptyList()
        val head = project.part(partId)?.headCommit ?: readRef(repoId, partId)
        val chain = ArrayList<MepCommit>()
        val seen = HashSet<String>()
        var cursor = head
        while (cursor != null && seen.add(cursor)) {
            val c = loadCommit(repoId, cursor) ?: break
            chain += c
            cursor = c.parentHash
        }
        val extras = commitsDir(repoId).listFiles { f -> f.extension == "json" }.orEmpty()
            .mapNotNull { runCatching { MepCommit.fromJson(JSONObject(it.readText(Charsets.UTF_8))) }.getOrNull() }
            .filter { it.partId == partId && it.hash !in seen }
            .sortedByDescending { it.createdAt }
        return chain + extras
    }

    fun diffCommit(repoId: String, commit: MepCommit): MepDiffSummary {
        val prev = commit.parentHash?.let { loadCommit(repoId, it) }
        val delta = commit.layerCount - (prev?.layerCount ?: 0)
        return MepDiffSummary(
            addedLayers = delta.coerceAtLeast(0),
            removedLayers = (-delta).coerceAtLeast(0),
            totalLayers = commit.layerCount,
            mediaCount = commit.blobs.size,
            mediaBytes = commit.totalBlobBytes,
        )
    }

    @Synchronized
    fun rollbackPart(repoId: String, partId: String, commitHash: String): MepProject {
        val project = requireProject(repoId)
        val target = loadCommit(repoId, commitHash) ?: error("Commit not found: $commitHash")
        require(target.partId == partId) { "Commit $commitHash does not belong to $partId" }
        writeRef(repoId, partId, commitHash)
        val ts = now()
        val updated = project.copy(
            parts = project.parts.map {
                if (it.id != partId) it
                else it.copy(
                    headCommit = commitHash,
                    status = if (it.approvedCommit == commitHash) MepPartStatus.Approved else MepPartStatus.Submitted,
                    updatedAt = ts,
                )
            },
            updatedAt = ts,
        )
        saveProject(updated)
        val label = project.part(partId)?.label ?: partId
        MepPresenceHub.pushNotification(
            repoId,
            "Rolled back $label",
            "Restored commit ${commitHash.take(8)} (\"${target.message}\")",
            partId = partId,
            now = ts,
        )
        return updated
    }

    fun outdatedPartIds(
        repoId: String,
        masterScene: Scene,
        excludePartId: String? = null,
        onlyApproved: Boolean = false,
    ): Set<String> {
        val project = load(repoId) ?: return emptySet()
        val store = blobStore(repoId)
        val result = LinkedHashSet<String>()
        for (part in project.parts) {
            if (part.id == excludePartId) continue
            val chosenHash = if (onlyApproved) part.approvedCommit else (part.headCommit ?: part.approvedCommit)
            if (chosenHash == null) continue
            val commit = loadCommit(repoId, chosenHash) ?: continue
            if (!store.exists(commit.sceneHash)) continue
            val partLayers = masterScene.layers.filter { it.node[MEP_PART_ATTR] == part.id }
            val upToDate = if (commit.layerCount == 0) {
                partLayers.isEmpty()
            } else {
                partLayers.isNotEmpty() && partLayers.all { it.node[MEP_COMMIT_ATTR] == chosenHash }
            }
            if (!upToDate) {
                result += part.id
            }
        }
        return result
    }

    /**
     * Computes pre-sync preview metadata for a dimmed/unsynced part: exact remaining download size
     * (skipping blobs already cached locally by SHA-256), layer count, new layer delta, author & message.
     */
    fun computePendingSyncInfo(
        repoId: String,
        partId: String,
        masterScene: Scene? = null,
        commitOverride: MepCommit? = null,
    ): MepPendingPartSync? {
        val project = load(repoId) ?: return null
        val part = project.part(partId) ?: return null
        val commit = commitOverride ?: part.headCommit?.let { loadCommit(repoId, it) }
        val hash = commit?.hash ?: part.headCommit ?: return null
        val store = blobStore(repoId)
        val appliedCount = masterScene?.layers?.count { it.node[MEP_PART_ATTR] == partId } ?: 0
        if (commit == null) {
            return MepPendingPartSync(
                partId = partId,
                commitHash = hash,
                authorName = part.assigneeName.orEmpty(),
                message = "v${part.revisionCount.coerceAtLeast(1)}",
                layerCount = 0,
                deltaLayers = 0,
                downloadBytes = 0L,
                totalMediaBytes = 0L,
            )
        }
        val missingBlobBytes = commit.blobs
            .distinctBy { it.hash }
            .filterNot { store.exists(it.hash) }
            .sumOf { it.sizeBytes.coerceAtLeast(0L) }
        val sceneOverhead = if (store.exists(commit.sceneHash)) 0L else 4096L
        val totalMediaBytes = commit.blobs.distinctBy { it.hash }.sumOf { it.sizeBytes.coerceAtLeast(0L) }
        val delta = if (appliedCount == 0) commit.layerCount else (commit.layerCount - appliedCount).coerceAtLeast(0)
        return MepPendingPartSync(
            partId = partId,
            commitHash = commit.hash,
            authorName = commit.authorName,
            message = commit.message,
            layerCount = commit.layerCount,
            deltaLayers = delta,
            downloadBytes = missingBlobBytes + sceneOverhead,
            totalMediaBytes = totalMediaBytes,
        )
    }

    fun materializeCommitBlobs(
        repoId: String,
        targetMediaDir: File,
        onlyApproved: Boolean = false,
        partIds: Set<String>? = null,
        fontsDir: File? = null,
    ): Int {
        val project = load(repoId) ?: return 0
        val store = blobStore(repoId)
        val mepMediaDir = File(targetMediaDir, "mep").apply { mkdirs() }
        var copied = 0
        for (part in project.parts) {
            if (partIds != null && part.id !in partIds) continue
            val chosenHash = if (onlyApproved) part.approvedCommit else (part.headCommit ?: part.approvedCommit)
            val commit = chosenHash?.let { loadCommit(repoId, it) } ?: continue
            for (blob in commit.blobs) {
                val src = store.fileOf(blob.hash) ?: continue
                if (blob.kind == "font" && fontsDir != null) {
                    fontsDir.mkdirs()
                    val destFont = File(fontsDir, safeFileName(blob.fileName))
                    if (!destFont.isFile) {
                        src.copyTo(destFont, overwrite = false)
                        copied++
                    }
                    continue
                }
                val destName = "${blob.hash.take(16)}_${safeFileName(blob.fileName)}"
                val dest = File(mepMediaDir, destName)
                if (!dest.isFile || dest.length() != src.length()) {
                    src.copyTo(dest, overwrite = true)
                    copied++
                }
            }
        }
        return copied
    }

    @Synchronized
    fun autoMergeIntoMaster(
        repoId: String,
        masterScene: Scene,
        targetMediaDir: File,
        onlyApproved: Boolean = false,
        fontsDir: File? = null,
        partIds: Set<String>? = null,
    ): MepMergeReport {
        val project = requireProject(repoId)
        val store = blobStore(repoId)
        val mepMediaDir = File(targetMediaDir, "mep").apply { mkdirs() }
        var current = masterScene
        var merged = 0
        var skipped = 0
        var copiedBlobs = 0
        val partStarts = ArrayList<Int>()

        for (part in project.parts) {
            partStarts += part.startMs
            if (partIds != null && part.id !in partIds) continue
            val chosenHash = if (onlyApproved) part.approvedCommit else (part.headCommit ?: part.approvedCommit)
            if (chosenHash == null) {
                skipped++
                continue
            }
            val commit = loadCommit(repoId, chosenHash)
            val xml = commit?.let { store.readText(it.sceneHash) }
            if (commit == null || xml == null) {
                skipped++
                continue
            }

            val materialized = HashMap<String, String>()
            for (blob in commit.blobs) {
                val src = store.fileOf(blob.hash) ?: continue
                if (blob.kind == "font" && fontsDir != null) {
                    fontsDir.mkdirs()
                    val destFont = File(fontsDir, safeFileName(blob.fileName))
                    if (!destFont.isFile) {
                        src.copyTo(destFont, overwrite = false)
                        copiedBlobs++
                    }
                    continue
                }
                val destName = "${blob.hash.take(16)}_${safeFileName(blob.fileName)}"
                val dest = File(mepMediaDir, destName)
                if (!dest.isFile || dest.length() != src.length()) {
                    src.copyTo(dest, overwrite = true)
                    copiedBlobs++
                }
                materialized[blob.portableUri] = dest.toURI().toString()
            }

            val parsedPart = Scene.parse(xml)
            val remappedPartNode = parsedPart.node.mapMediaUris { uri ->
                materialized[uri] ?: resolvePortableUri(uri, store, mepMediaDir)?.also { copiedBlobs++ } ?: uri
            }
            val remappedPart = Scene(remappedPartNode)
            for (record in remappedPart.media) {
                current = current.withMedia(record)
            }

            // Preserve visual hidden state if user previously muted this part's visuals
            val existingPartLayers = current.layers.filter { it.node[MEP_PART_ATTR] == part.id }
            val wasVisuallyHidden = existingPartLayers.isNotEmpty() && existingPartLayers.all { it.hidden }

            // Remove previous merged layers (both flat tagged layers and any legacy embedScene container) for this part
            for (old in existingPartLayers) {
                current = current.remove(old.id)
            }

            // Merge part layers directly as flat native layers (NOT wrapped in an embedScene group!),
            // remapping IDs & parent references cleanly and shifting timestamps into master timeline range.
            val sourceLayerNodes = remappedPart.node.children.filter { it.name in Scene.LAYER_TAGS }
            var nextId = current.freeLayerId()
            val idMap = HashMap<Long, Long>(sourceLayerNodes.size)
            for (child in sourceLayerNodes) {
                val oldId = child["id"]?.toLongOrNull()
                if (oldId != null && oldId > 0L) {
                    idMap[oldId] = nextId++
                }
            }
            for (child in sourceLayerNodes) {
                val oldId = child["id"]?.toLongOrNull()
                val newId = if (oldId != null && oldId > 0L) idMap[oldId] ?: nextId++ else nextId++
                val oldParent = child["parent"]?.toLongOrNull()?.takeIf { it > 0L }
                val mappedParent = oldParent?.let { idMap[it] }
                val rawStart = child["startTime"]?.toIntOrNull() ?: 0
                val rawEnd = child["endTime"]?.toIntOrNull() ?: part.durationMs.coerceAtLeast(1000)
                val absStart = (part.startMs + rawStart).coerceAtLeast(0)
                val absEnd = (part.startMs + rawEnd).coerceAtLeast(absStart + 1)
                var stamped = child
                    .with("id", "$newId")
                    .with("startTime", "$absStart")
                    .with("endTime", "$absEnd")
                    .with(MEP_PART_ATTR, part.id)
                    .with(MEP_COMMIT_ATTR, chosenHash)
                if (mappedParent != null) {
                    stamped = stamped.with("parent", "$mappedParent")
                } else if (oldParent != null) {
                    stamped = stamped.with("parent", null)
                }
                if (wasVisuallyHidden) {
                    stamped = stamped.with("hidden", "true")
                }
                current = current.add(Layer(stamped))
            }
            merged++
        }

        if (partStarts.isNotEmpty()) {
            current = current.withBookmarks(partStarts)
        }
        val maxPartEnd = project.parts.maxOfOrNull { it.endMs } ?: 0
        if (maxPartEnd > current.totalTime) {
            current = Scene(current.node.with("totalTime", "$maxPartEnd"))
        }

        if (partIds == null) {
            MepPresenceHub.pushNotification(
                repoId,
                "Auto-Merge Completed",
                "Merged $merged part(s) into Master Timeline",
                now = now(),
            )
        }
        return MepMergeReport(mergedParts = merged, skippedParts = skipped, copiedBlobs = copiedBlobs, updatedScene = current)
    }

    fun exportPartPackage(repoId: String, partId: String, commitHash: String? = null, outFile: File): File {
        val project = requireProject(repoId)
        val part = project.part(partId) ?: error("Unknown MEP part: $partId")
        val chosenHash = commitHash ?: part.headCommit ?: error("Part $partId has no commit to export")
        val commit = loadCommit(repoId, chosenHash) ?: error("Commit not found: $chosenHash")
        val store = blobStore(repoId)
        val sceneXml = store.readText(commit.sceneHash) ?: error("Scene blob missing: ${commit.sceneHash}")

        outFile.parentFile?.mkdirs()
        val pkgJson = JSONObject().apply {
            put("version", MEP_FORMAT_VERSION)
            put("repoId", project.repoId)
            put("roomCode", project.roomCode)
            put("title", project.title)
            put("spec", project.spec.toJson())
            put("part", part.toJson())
            put("commit", commit.toJson())
        }

        ZipOutputStream(BufferedOutputStream(FileOutputStream(outFile))).use { zip ->
            zip.putNextEntry(ZipEntry("part_package.json"))
            zip.write(pkgJson.toString(2).toByteArray(Charsets.UTF_8))
            zip.closeEntry()

            zip.putNextEntry(ZipEntry("scene.xml"))
            zip.write(sceneXml.toByteArray(Charsets.UTF_8))
            zip.closeEntry()

            val written = HashSet<String>()
            for (blob in commit.blobs) {
                if (!written.add(blob.hash)) continue
                val src = store.fileOf(blob.hash) ?: continue
                zip.putNextEntry(ZipEntry("blobs/${blob.hash}"))
                src.inputStream().buffered().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
        return outFile
    }

    @Synchronized
    fun importPartPackage(
        repoId: String,
        partFile: File,
        targetPartId: String? = null,
        allowSpecOverride: Boolean = false,
    ): Pair<MepProject, MepCommit> {
        val project = requireProject(repoId)
        val store = blobStore(repoId)
        var pkgJson: JSONObject? = null
        var sceneXml: String? = null
        val importedBlobHashes = HashSet<String>()

        ZipInputStream(BufferedInputStream(FileInputStream(partFile))).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val name = entry.name.replace('\\', '/')
                if (entry.isDirectory || name.contains("..")) {
                    zip.closeEntry()
                    continue
                }
                when {
                    name == "part_package.json" -> pkgJson = JSONObject(zip.readBytes().toString(Charsets.UTF_8))
                    name == "scene.xml" -> sceneXml = zip.readBytes().toString(Charsets.UTF_8)
                    name.startsWith("blobs/") -> {
                        val expectedHash = name.removePrefix("blobs/")
                        if (MepBlobStore.isValidHash(expectedHash)) {
                            val (actualHash, _) = store.putStream(zip)
                            if (actualHash.equals(expectedHash, ignoreCase = true)) {
                                importedBlobHashes += actualHash
                            }
                        }
                    }
                }
                zip.closeEntry()
            }
        }

        val meta = pkgJson ?: error("Invalid .abspart package: missing part_package.json")
        val xml = sceneXml ?: error("Invalid .abspart package: missing scene.xml")
        val incomingSpec = MepSpec.fromJson(meta.getJSONObject("spec"))
        if (project.spec.locked && !allowSpecOverride && !project.spec.matches(incomingSpec.width, incomingSpec.height, incomingSpec.fps)) {
            throw MepSpecMismatchException(project.spec, incomingSpec.width, incomingSpec.height, incomingSpec.fps)
        }

        val incomingPart = MepPartSlot.fromJson(meta.getJSONObject("part"))
        val incomingCommit = MepCommit.fromJson(meta.getJSONObject("commit"))
        val resolvedPartId = targetPartId ?: project.part(incomingPart.id)?.id ?: project.parts.firstOrNull()?.id
            ?: error("No target part slot in MEP project")

        val (sceneHash, _) = store.putText(xml)
        val targetSlot = project.part(resolvedPartId) ?: error("Unknown target part: $resolvedPartId")
        val ts = now()
        val storedCommit = incomingCommit.copy(
            partId = resolvedPartId,
            parentHash = targetSlot.headCommit,
            sceneHash = sceneHash,
            createdAt = ts,
            hash = MepBlobStore.sha256Hex("${targetSlot.headCommit.orEmpty()}|$resolvedPartId|${incomingCommit.authorId}|$sceneHash|${incomingCommit.message}|$ts"),
        )
        writeCommit(repoId, storedCommit)
        writeRef(repoId, resolvedPartId, storedCommit.hash)

        val updated = project.copy(
            parts = project.parts.map {
                if (it.id != resolvedPartId) it
                else it.copy(
                    assigneeId = incomingCommit.authorId.takeIf { id -> id.isNotBlank() } ?: it.assigneeId,
                    assigneeName = incomingCommit.authorName.takeIf { n -> n.isNotBlank() } ?: it.assigneeName,
                    status = MepPartStatus.Submitted,
                    headCommit = storedCommit.hash,
                    revisionCount = it.revisionCount + 1,
                    updatedAt = ts,
                )
            },
            updatedAt = ts,
        )
        saveProject(updated)

        MepPresenceHub.pushNotification(
            repoId,
            "Imported ${targetSlot.label} from ${storedCommit.authorName}",
            "\"${storedCommit.message}\" (${importedBlobHashes.size} media blob(s))",
            partId = resolvedPartId,
            now = ts,
        )
        return updated to storedCommit
    }

    private fun resolvePortableUri(uri: String, store: MepBlobStore, destDir: File): String? {
        if (!uri.startsWith(MEP_BLOB_SCHEME)) return null
        val rest = uri.removePrefix(MEP_BLOB_SCHEME)
        val hash = rest.substringBefore('/')
        val name = safeFileName(rest.substringAfter('/', "media.bin"))
        val src = store.fileOf(hash) ?: return null
        val dest = File(destDir, "${hash.take(16)}_$name")
        if (!dest.isFile || dest.length() != src.length()) src.copyTo(dest, overwrite = true)
        return dest.toURI().toString()
    }

    private fun buildPartInnerScene(part: MepPartSlot, spec: MepSpec, children: List<XmlNode>): XmlNode = XmlNode(
        "scene",
        linkedMapOf(
            "title" to part.label,
            "width" to "${spec.width}",
            "height" to "${spec.height}",
            "exportWidth" to "${spec.width}",
            "exportHeight" to "${spec.height}",
            "bgcolor" to "#00000000",
            "totalTime" to "${part.durationMs.coerceAtLeast(1000)}",
            "fps" to "${spec.fps}",
            "retime" to "off",
        ),
        children,
    )

    private fun buildPartEmbedLayer(
        layerId: Long,
        part: MepPartSlot,
        spec: MepSpec,
        innerScene: XmlNode,
        commitHash: String? = null,
    ): Layer = Layer(
        XmlNode(
            "embedScene",
            linkedMapOf(
                "id" to "$layerId",
                "label" to part.label,
                "startTime" to "${part.startMs}",
                "endTime" to "${part.endMs}",
                MEP_PART_ATTR to part.id,
            ).apply {
                if (!commitHash.isNullOrEmpty()) put(MEP_COMMIT_ATTR, commitHash)
            },
            listOf(
                XmlNode(
                    "transform",
                    children = listOf(
                        XmlNode("location", mapOf("value" to formatFloats(floatArrayOf(spec.width / 2f, spec.height / 2f, 0f)))),
                    ),
                ),
                innerScene,
            ),
        ),
    )

    private fun requireProject(repoId: String): MepProject = load(repoId) ?: error("MEP repository not found: $repoId")

    private fun repoDir(repoId: String): File = File(reposDir, repoId).apply { mkdirs() }
    private fun manifestFile(repoId: String): File = File(repoDir(repoId), "manifest.json")
    private fun commitsDir(repoId: String): File = File(repoDir(repoId), "commits").apply { mkdirs() }
    private fun refsDir(repoId: String): File = File(repoDir(repoId), "refs").apply { mkdirs() }

    private fun saveProject(project: MepProject) {
        writeAtomically(manifestFile(project.repoId), project.toJson().toString(2))
        MepSession.bind(project, localIdentity().editorId)
    }

    private fun writeCommit(repoId: String, commit: MepCommit) {
        writeAtomically(File(commitsDir(repoId), "${commit.hash}.json"), commit.toJson().toString(2))
    }

    private fun writeRef(repoId: String, partId: String, commitHash: String) {
        if (!safeId(partId)) return
        writeAtomically(File(refsDir(repoId), partId), commitHash)
    }

    private fun readRef(repoId: String, partId: String): String? {
        if (!safeId(partId)) return null
        return File(refsDir(repoId), partId).takeIf { it.isFile }?.readText(Charsets.UTF_8)?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun readIndex(): JSONObject {
        if (!indexFile.isFile) return JSONObject()
        return runCatching { JSONObject(indexFile.readText(Charsets.UTF_8)) }.getOrDefault(JSONObject())
    }

    private fun writeAtomically(target: File, text: String) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.${UUID.randomUUID()}.tmp")
        try {
            tmp.writeText(text, Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        } catch (t: Throwable) {
            tmp.delete()
            throw t
        }
    }

    companion object {
        private val SafeIdRegex = Regex("^[a-zA-Z0-9_-]{1,64}$")
        private val RoomAlphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        private val RandomGen = SecureRandom()

        fun safeId(id: String): Boolean = SafeIdRegex.matches(id)

        fun safeFileName(raw: String): String =
            raw.substringAfterLast('/').substringAfterLast('\\')
                .replace(Regex("[^a-zA-Z0-9._-]"), "_")
                .take(80)
                .ifEmpty { "asset.bin" }

        fun hasCutNear(project: MepProject, timeMs: Int, toleranceMs: Int = 600): Boolean =
            project.parts.any { it.startMs > 0 && kotlin.math.abs(it.startMs - timeMs) <= toleranceMs }

        fun generateRoomCode(): String {
            fun block() = buildString(4) { repeat(4) { append(RoomAlphabet[RandomGen.nextInt(RoomAlphabet.length)]) } }
            return "AM-MEP-${block()}-${block()}"
        }

        fun generateRoomSecret(): String {
            val bytes = ByteArray(16)
            RandomGen.nextBytes(bytes)
            return bytes.joinToString("") { String.format(Locale.ROOT, "%02x", it.toInt() and 0xFF) }
        }

        fun normalizeRoomCode(raw: String): String =
            raw.trim().uppercase(Locale.ROOT).replace(Regex("[^A-Z0-9-]"), "")

        fun rangesFromDurationsSec(durationsSec: List<Int>): List<Pair<Int, Int>> {
            var cursor = 0
            return durationsSec.map { sec ->
                val dur = sec.coerceIn(1, 300) * 1000
                val pair = cursor to (cursor + dur)
                cursor += dur
                pair
            }
        }

        fun formatTimeMs(ms: Int): String {
            val clamped = ms.coerceAtLeast(0)
            val totalSec = clamped / 1000
            val min = totalSec / 60
            val sec = totalSec % 60
            val tenths = (clamped % 1000) / 100
            return String.format(Locale.ROOT, "%d:%02d.%d", min, sec, tenths)
        }

        fun formatTimeRange(startMs: Int, endMs: Int): String = "${formatTimeMs(startMs)} – ${formatTimeMs(endMs)}"

        /**
         * Slices [masterScene] to `[startMs, endMs]` (0-based) for exporting a single MEP part
         * while preserving synced Master Audio (`inTime` trimmed cleanly via [Layer.trimmedTo]).
         */
        fun sliceSceneForExport(
            masterScene: Scene,
            startMs: Int,
            endMs: Int,
            title: String = masterScene.title,
        ): Scene {
            val s = startMs.coerceAtLeast(0)
            val e = endMs.coerceAtLeast(s + 250)
            val dur = (e - s).coerceAtLeast(250)
            val kept = ArrayList<XmlNode>()
            for (child in masterScene.node.children) {
                if (child.name == "media" || child.name == "bookmark") continue
                val layer = masterScene.layers.firstOrNull { it.node === child }
                if (layer == null) {
                    kept += child
                    continue
                }
                if (layer.endTime <= s || layer.startTime >= e) continue
                val clampStart = maxOf(layer.startTime, s)
                val clampEnd = minOf(layer.endTime, e)
                val trimmed = if (clampStart != layer.startTime || clampEnd != layer.endTime) {
                    layer.trimmedTo(clampStart, clampEnd)
                } else layer
                val relStart = (trimmed.startTime - s).coerceAtLeast(0)
                val relEnd = (trimmed.endTime - s).coerceIn(relStart + 1, dur)
                kept += trimmed.node
                    .with("startTime", "$relStart")
                    .with("endTime", "$relEnd")
            }
            val attrs = LinkedHashMap(masterScene.node.attrs).apply {
                put("title", title)
                put("totalTime", "$dur")
            }
            val mediaChildren = masterScene.node.children.filter { it.name == "media" }
            return Scene(XmlNode(masterScene.node.name, attrs, mediaChildren + kept))
        }

        /**
         * Removes committed layers belonging to [part] from [masterScene] (used by Host drop-out reset).
         */
        fun clearPartLayers(masterScene: Scene, part: MepPartSlot): Scene {
            var next = masterScene
            val targets = masterScene.layers.filter { layer ->
                if (layer.kind == "audio") false
                else if (layer.node[MEP_PART_ATTR] == part.id) true
                else if (layer.node[MEP_PART_ATTR] == null) {
                    val mid = (layer.startTime + layer.endTime) / 2
                    mid in part.startMs until part.endMs
                } else false
            }
            for (l in targets) {
                next = next.remove(l.id)
            }
            return next
        }

        /** Toggles visual visibility (hidden="true") for all merged layers of [partId] to keep mobile preview 60fps. */
        fun setPartVisualHidden(masterScene: Scene, partId: String, hidden: Boolean): Scene {
            var next = masterScene
            for (layer in masterScene.layers) {
                if (layer.node[MEP_PART_ATTR] == partId && layer.hidden != hidden) {
                    next = next.update(layer.id) { it.withHidden(hidden) }
                }
            }
            return next
        }

        fun isPartVisuallyHidden(masterScene: Scene, partId: String): Boolean {
            val partLayers = masterScene.layers.filter { it.node[MEP_PART_ATTR] == partId }
            return partLayers.isNotEmpty() && partLayers.all { it.hidden }
        }

        fun formatByteSize(bytes: Long): String = when {
            bytes <= 0L -> "~4 KB"
            bytes < 1024L -> "${bytes} B"
            bytes < 1024L * 1024L -> "${(bytes / 1024L).coerceAtLeast(1)} KB"
            else -> String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0))
        }

        fun defaultResolveUriFile(uri: String): File? = when {
            uri.startsWith("file:") -> runCatching { File(URI(uri)) }.getOrNull()
            else -> File(uri).takeIf { it.isFile }
        }

        private fun equalRanges(totalMs: Int, count: Int): List<Pair<Int, Int>> {
            val n = count.coerceAtLeast(1)
            val step = (totalMs / n).coerceAtLeast(1000)
            return (0 until n).map { i ->
                val s = i * step
                val e = if (i == n - 1) maxOf(totalMs, s + 1000) else (i + 1) * step
                s to e
            }
        }

        private fun rangesFromBookmarks(bookmarks: List<Int>, totalMs: Int): List<Pair<Int, Int>> {
            val points = (listOf(0) + bookmarks.filter { it in 500 until (totalMs - 250) } + listOf(totalMs))
                .distinct()
                .sorted()
            if (points.size < 2) return equalRanges(totalMs, 4)
            return points.zipWithNext().filter { (s, e) -> e - s >= 250 }
        }
    }
}
