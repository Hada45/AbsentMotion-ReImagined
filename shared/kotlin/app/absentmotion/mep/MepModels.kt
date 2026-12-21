package app.absentmotion.mep

import app.absentmotion.model.Scene
import org.json.JSONArray
import org.json.JSONObject

const val MEP_FORMAT_VERSION = 1
const val MEP_PART_ATTR = "mepPartId"
const val MEP_COMMIT_ATTR = "mepCommit"
const val MEP_BLOB_SCHEME = "mepblob://"

data class MepSpec(
    val width: Int,
    val height: Int,
    val fps: Int,
    val bgColor: Int = 0,
    val masterAudioHash: String? = null,
    val masterAudioName: String? = null,
    val locked: Boolean = true,
) {
    fun matches(width: Int, height: Int, fps: Int): Boolean =
        this.width == width && this.height == height && this.fps == fps

    fun toJson(): JSONObject = JSONObject().apply {
        put("width", width)
        put("height", height)
        put("fps", fps)
        put("bgColor", bgColor)
        if (masterAudioHash != null) put("masterAudioHash", masterAudioHash)
        if (masterAudioName != null) put("masterAudioName", masterAudioName)
        put("locked", locked)
    }

    companion object {
        fun fromJson(o: JSONObject): MepSpec = MepSpec(
            width = o.optInt("width", 1080).coerceAtLeast(16),
            height = o.optInt("height", 1080).coerceAtLeast(16),
            fps = o.optInt("fps", 30).coerceIn(1, 240),
            bgColor = o.optInt("bgColor", 0),
            masterAudioHash = o.optString("masterAudioHash", "").takeIf { it.isNotEmpty() },
            masterAudioName = o.optString("masterAudioName", "").takeIf { it.isNotEmpty() },
            locked = o.optBoolean("locked", true),
        )
    }
}

enum class MepPartStatus {
    Open,
    Claimed,
    Submitted,
    Revision,
    Approved;

    companion object {
        fun parse(raw: String?): MepPartStatus =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: Open
    }
}

enum class MepCommentPolicy {
    Everyone,
    HostOnly;

    companion object {
        fun parse(raw: String?): MepCommentPolicy =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: Everyone
    }
}

enum class MepRequestType {
    SwitchPart,
    AddPart,
    ReleasePart,
    SplitPart;

    companion object {
        fun parse(raw: String?): MepRequestType =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: SwitchPart
    }
}

enum class MepRequestStatus {
    Pending,
    Approved,
    Rejected;

    companion object {
        fun parse(raw: String?): MepRequestStatus =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: Pending
    }
}

data class MepPartRequest(
    val id: String,
    val type: MepRequestType,
    val requesterId: String,
    val requesterName: String,
    val fromPartId: String,
    val targetPartId: String? = null,
    val splitAtMs: Int? = null,
    val note: String = "",
    val status: MepRequestStatus = MepRequestStatus.Pending,
    val createdAt: Long,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("type", type.name)
        put("requesterId", requesterId)
        put("requesterName", requesterName)
        put("fromPartId", fromPartId)
        if (targetPartId != null) put("targetPartId", targetPartId)
        if (splitAtMs != null) put("splitAtMs", splitAtMs)
        if (note.isNotEmpty()) put("note", note)
        put("status", status.name)
        put("createdAt", createdAt)
    }

    companion object {
        fun fromJson(o: JSONObject): MepPartRequest = MepPartRequest(
            id = o.getString("id"),
            type = MepRequestType.parse(o.optString("type", "SwitchPart")),
            requesterId = o.optString("requesterId", ""),
            requesterName = o.optString("requesterName", "Editor"),
            fromPartId = o.optString("fromPartId", ""),
            targetPartId = o.optString("targetPartId", "").takeIf { it.isNotEmpty() },
            splitAtMs = if (o.has("splitAtMs") && !o.isNull("splitAtMs")) o.optInt("splitAtMs") else null,
            note = o.optString("note", ""),
            status = MepRequestStatus.parse(o.optString("status", "Pending")),
            createdAt = o.optLong("createdAt", 0L),
        )
    }
}

data class MepPartSlot(
    val id: String,
    val label: String,
    val startMs: Int,
    val endMs: Int,
    val assigneeId: String? = null,
    val assigneeName: String? = null,
    val status: MepPartStatus = MepPartStatus.Open,
    val headCommit: String? = null,
    val approvedCommit: String? = null,
    val revisionCount: Int = 0,
    val commentPolicy: MepCommentPolicy = MepCommentPolicy.Everyone,
    val deadlineAt: Long? = null,
    val updatedAt: Long = 0L,
) {
    val durationMs: Int get() = (endMs - startMs).coerceAtLeast(0)

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("label", label)
        put("startMs", startMs)
        put("endMs", endMs)
        if (assigneeId != null) put("assigneeId", assigneeId)
        if (assigneeName != null) put("assigneeName", assigneeName)
        put("status", status.name)
        if (headCommit != null) put("headCommit", headCommit)
        if (approvedCommit != null) put("approvedCommit", approvedCommit)
        put("revisionCount", revisionCount)
        if (commentPolicy != MepCommentPolicy.Everyone) put("commentPolicy", commentPolicy.name)
        if (deadlineAt != null) put("deadlineAt", deadlineAt)
        put("updatedAt", updatedAt)
    }

    companion object {
        fun fromJson(o: JSONObject): MepPartSlot = MepPartSlot(
            id = o.getString("id"),
            label = o.optString("label", o.getString("id")),
            startMs = o.optInt("startMs", 0).coerceAtLeast(0),
            endMs = o.optInt("endMs", 1000).coerceAtLeast(1),
            assigneeId = o.optString("assigneeId", "").takeIf { it.isNotEmpty() },
            assigneeName = o.optString("assigneeName", "").takeIf { it.isNotEmpty() },
            status = MepPartStatus.parse(o.optString("status", "Open")),
            headCommit = o.optString("headCommit", "").takeIf { it.isNotEmpty() },
            approvedCommit = o.optString("approvedCommit", "").takeIf { it.isNotEmpty() },
            revisionCount = o.optInt("revisionCount", 0).coerceAtLeast(0),
            commentPolicy = MepCommentPolicy.parse(o.optString("commentPolicy", "Everyone")),
            deadlineAt = if (o.has("deadlineAt") && !o.isNull("deadlineAt")) o.optLong("deadlineAt").takeIf { it > 0L } else null,
            updatedAt = o.optLong("updatedAt", 0L),
        )
    }
}

data class MepReviewNote(
    val id: String,
    val partId: String,
    val timeMs: Int,
    val authorId: String,
    val authorName: String,
    val text: String,
    val createdAt: Long,
    val resolved: Boolean = false,
    val pinnedTime: Boolean = true,
    val layerId: Long? = null,
    val layerLabel: String? = null,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("partId", partId)
        put("timeMs", timeMs)
        put("authorId", authorId)
        put("authorName", authorName)
        put("text", text)
        put("createdAt", createdAt)
        put("resolved", resolved)
        put("pinnedTime", pinnedTime)
        if (layerId != null) put("layerId", layerId)
        if (!layerLabel.isNullOrEmpty()) put("layerLabel", layerLabel)
    }

    companion object {
        fun fromJson(o: JSONObject): MepReviewNote = MepReviewNote(
            id = o.getString("id"),
            partId = o.getString("partId"),
            timeMs = o.optInt("timeMs", 0).coerceAtLeast(0),
            authorId = o.optString("authorId", ""),
            authorName = o.optString("authorName", ""),
            text = o.optString("text", ""),
            createdAt = o.optLong("createdAt", 0L),
            resolved = o.optBoolean("resolved", false),
            pinnedTime = o.optBoolean("pinnedTime", true),
            layerId = if (o.has("layerId") && !o.isNull("layerId")) o.optLong("layerId") else null,
            layerLabel = o.optString("layerLabel", "").takeIf { it.isNotEmpty() },
        )
    }
}

data class MepChatMessage(
    val id: String,
    val authorId: String,
    val authorName: String,
    val isHost: Boolean = false,
    val text: String,
    val mentionPartId: String? = null,
    val createdAt: Long,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("authorId", authorId)
        put("authorName", authorName)
        put("isHost", isHost)
        put("text", text)
        if (mentionPartId != null) put("mentionPartId", mentionPartId)
        put("createdAt", createdAt)
    }

    companion object {
        fun fromJson(o: JSONObject): MepChatMessage = MepChatMessage(
            id = o.getString("id"),
            authorId = o.optString("authorId", ""),
            authorName = o.optString("authorName", "Editor"),
            isHost = o.optBoolean("isHost", false),
            text = o.optString("text", ""),
            mentionPartId = o.optString("mentionPartId", "").takeIf { it.isNotEmpty() },
            createdAt = o.optLong("createdAt", 0L),
        )
    }
}

data class MepBlobRef(
    val hash: String,
    val originalUri: String,
    val fileName: String,
    val sizeBytes: Long,
    val kind: String = "media",
) {
    val portableUri: String get() = "$MEP_BLOB_SCHEME$hash/$fileName"

    fun toJson(): JSONObject = JSONObject().apply {
        put("hash", hash)
        put("originalUri", originalUri)
        put("fileName", fileName)
        put("sizeBytes", sizeBytes)
        put("kind", kind)
    }

    companion object {
        fun fromJson(o: JSONObject): MepBlobRef = MepBlobRef(
            hash = o.getString("hash"),
            originalUri = o.optString("originalUri", ""),
            fileName = o.optString("fileName", "blob.bin"),
            sizeBytes = o.optLong("sizeBytes", 0L).coerceAtLeast(0L),
            kind = o.optString("kind", "media"),
        )
    }
}

data class MepCommit(
    val hash: String,
    val parentHash: String?,
    val partId: String,
    val authorId: String,
    val authorName: String,
    val message: String,
    val createdAt: Long,
    val sceneHash: String,
    val layerCount: Int,
    val blobs: List<MepBlobRef>,
) {
    val totalBlobBytes: Long get() = blobs.sumOf { it.sizeBytes }

    fun toJson(): JSONObject = JSONObject().apply {
        put("hash", hash)
        if (parentHash != null) put("parentHash", parentHash)
        put("partId", partId)
        put("authorId", authorId)
        put("authorName", authorName)
        put("message", message)
        put("createdAt", createdAt)
        put("sceneHash", sceneHash)
        put("layerCount", layerCount)
        put("blobs", JSONArray().apply { blobs.forEach { put(it.toJson()) } })
    }

    companion object {
        fun fromJson(o: JSONObject): MepCommit {
            val arr = o.optJSONArray("blobs") ?: JSONArray()
            val blobs = ArrayList<MepBlobRef>(arr.length())
            for (i in 0 until arr.length()) blobs += MepBlobRef.fromJson(arr.getJSONObject(i))
            return MepCommit(
                hash = o.getString("hash"),
                parentHash = o.optString("parentHash", "").takeIf { it.isNotEmpty() },
                partId = o.getString("partId"),
                authorId = o.optString("authorId", ""),
                authorName = o.optString("authorName", ""),
                message = o.optString("message", ""),
                createdAt = o.optLong("createdAt", 0L),
                sceneHash = o.getString("sceneHash"),
                layerCount = o.optInt("layerCount", 0).coerceAtLeast(0),
                blobs = blobs,
            )
        }
    }
}

data class MepProject(
    val repoId: String,
    val masterProjectId: String,
    val title: String,
    val roomCode: String,
    val roomSecret: String = "",
    val roomTicket: String = "",
    val hostAddrJson: String = "",
    val hostId: String,
    val hostName: String,
    val spec: MepSpec,
    val parts: List<MepPartSlot>,
    val notes: List<MepReviewNote> = emptyList(),
    val chat: List<MepChatMessage> = emptyList(),
    val requests: List<MepPartRequest> = emptyList(),
    val maxPartsPerEditor: Int = 2,
    val published: Boolean = true,
    val createdAt: Long,
    val updatedAt: Long,
) {
    fun part(partId: String): MepPartSlot? = parts.firstOrNull { it.id == partId }

    fun partForEditor(editorId: String): MepPartSlot? = parts.firstOrNull { it.assigneeId == editorId }

    fun partsForEditor(editorId: String): List<MepPartSlot> = parts.filter { it.assigneeId == editorId }

    fun partAt(timeMs: Int): MepPartSlot? =
        parts.firstOrNull { timeMs in it.startMs until it.endMs } ?: parts.lastOrNull { timeMs >= it.startMs } ?: parts.firstOrNull()

    fun canCommentOn(partId: String, editorId: String): Boolean {
        val p = part(partId) ?: return true
        if (p.commentPolicy == MepCommentPolicy.Everyone) return true
        return editorId == hostId || (p.assigneeId != null && p.assigneeId == editorId)
    }

    val pendingRequests: List<MepPartRequest> get() = requests.filter { it.status == MepRequestStatus.Pending }
    val approvedCount: Int get() = parts.count { it.status == MepPartStatus.Approved }
    val shareCode: String get() = roomTicket.ifBlank { roomCode }

    fun toJson(): JSONObject = JSONObject().apply {
        put("version", MEP_FORMAT_VERSION)
        put("repoId", repoId)
        put("masterProjectId", masterProjectId)
        put("title", title)
        put("roomCode", roomCode)
        if (roomSecret.isNotEmpty()) put("roomSecret", roomSecret)
        if (roomTicket.isNotEmpty()) put("roomTicket", roomTicket)
        if (hostAddrJson.isNotEmpty()) put("hostAddrJson", hostAddrJson)
        put("hostId", hostId)
        put("hostName", hostName)
        put("spec", spec.toJson())
        put("parts", JSONArray().apply { parts.forEach { put(it.toJson()) } })
        put("notes", JSONArray().apply { notes.forEach { put(it.toJson()) } })
        put("chat", JSONArray().apply { chat.forEach { put(it.toJson()) } })
        if (requests.isNotEmpty()) put("requests", JSONArray().apply { requests.forEach { put(it.toJson()) } })
        put("maxPartsPerEditor", maxPartsPerEditor)
        put("published", published)
        put("createdAt", createdAt)
        put("updatedAt", updatedAt)
    }

    companion object {
        fun fromJson(o: JSONObject): MepProject {
            val partsArr = o.optJSONArray("parts") ?: JSONArray()
            val parts = ArrayList<MepPartSlot>(partsArr.length())
            for (i in 0 until partsArr.length()) parts += MepPartSlot.fromJson(partsArr.getJSONObject(i))
            val notesArr = o.optJSONArray("notes") ?: JSONArray()
            val notes = ArrayList<MepReviewNote>(notesArr.length())
            for (i in 0 until notesArr.length()) notes += MepReviewNote.fromJson(notesArr.getJSONObject(i))
            val chatArr = o.optJSONArray("chat") ?: JSONArray()
            val chat = ArrayList<MepChatMessage>(chatArr.length())
            for (i in 0 until chatArr.length()) chat += MepChatMessage.fromJson(chatArr.getJSONObject(i))
            val reqArr = o.optJSONArray("requests") ?: JSONArray()
            val requests = ArrayList<MepPartRequest>(reqArr.length())
            for (i in 0 until reqArr.length()) requests += MepPartRequest.fromJson(reqArr.getJSONObject(i))
            return MepProject(
                repoId = o.getString("repoId"),
                masterProjectId = o.getString("masterProjectId"),
                title = o.optString("title", "MEP"),
                roomCode = o.optString("roomCode", ""),
                roomSecret = o.optString("roomSecret", ""),
                roomTicket = o.optString("roomTicket", ""),
                hostAddrJson = o.optString("hostAddrJson", ""),
                hostId = o.optString("hostId", ""),
                hostName = o.optString("hostName", "Host"),
                spec = MepSpec.fromJson(o.getJSONObject("spec")),
                parts = parts.sortedBy { it.startMs },
                notes = notes.sortedByDescending { it.createdAt },
                chat = chat.sortedBy { it.createdAt },
                requests = requests.sortedByDescending { it.createdAt },
                maxPartsPerEditor = o.optInt("maxPartsPerEditor", 2).coerceAtLeast(0),
                published = o.optBoolean("published", true),
                createdAt = o.optLong("createdAt", 0L),
                updatedAt = o.optLong("updatedAt", 0L),
            )
        }
    }
}

enum class MepPeerActivity {
    Online,
    Editing,
    Syncing,
    Offline,
}

data class MepPeerPresence(
    val peerId: String,
    val displayName: String,
    val isHost: Boolean = false,
    val activity: MepPeerActivity = MepPeerActivity.Online,
    val activePartId: String? = null,
    val lastSeenMs: Long = 0L,
)

data class MepNotification(
    val id: String,
    val title: String,
    val detail: String,
    val partId: String? = null,
    val timestamp: Long,
    val unread: Boolean = true,
)

data class MepIdentity(
    val editorId: String,
    val displayName: String,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("editorId", editorId)
        put("displayName", displayName)
    }

    companion object {
        fun fromJson(o: JSONObject): MepIdentity = MepIdentity(
            editorId = o.getString("editorId"),
            displayName = o.optString("displayName", "Editor"),
        )
    }
}

class MepSpecMismatchException(
    val expected: MepSpec,
    val actualWidth: Int,
    val actualHeight: Int,
    val actualFps: Int,
) : IllegalStateException(
    "MEP spec mismatch: expected ${expected.width}x${expected.height} @ ${expected.fps}fps, got ${actualWidth}x${actualHeight} @ ${actualFps}fps",
)

data class MepMergeReport(
    val mergedParts: Int,
    val skippedParts: Int,
    val copiedBlobs: Int,
    val updatedScene: Scene,
)

data class MepDiffSummary(
    val addedLayers: Int,
    val removedLayers: Int,
    val totalLayers: Int,
    val mediaCount: Int,
    val mediaBytes: Long,
)
