package app.absentmotion.mep

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.absentmotion.model.Layer
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

data class MepRemoteCommitEvent(
    val repoId: String,
    val partId: String,
    val commitHash: String,
    val authorName: String,
    val message: String,
)

data class MepSyncActivity(
    val active: Boolean = false,
    val label: String = "",
    val progress: Float? = null,
)

data class MepLayerCommentTarget(
    val masterProjectId: String,
    val layerId: Long,
    val layerLabel: String,
    val partId: String,
    val timeMs: Int,
)

object MepSession {
    val projects = mutableStateMapOf<String, MepProject>()
    val focusedPartIds = mutableStateMapOf<String, String>()
    val loopActivePart = mutableStateMapOf<String, Boolean>()
    val syncActivities = mutableStateMapOf<String, MepSyncActivity>()
    val localEditorIds = mutableStateMapOf<String, String>()
    var layerCommentTarget by mutableStateOf<MepLayerCommentTarget?>(null)
    private val _remoteCommits = MutableSharedFlow<MepRemoteCommitEvent>(extraBufferCapacity = 32)
    val remoteCommits: SharedFlow<MepRemoteCommitEvent> = _remoteCommits.asSharedFlow()

    fun notifyRemoteCommit(event: MepRemoteCommitEvent) {
        _remoteCommits.tryEmit(event)
    }

    fun setSyncActivity(masterProjectId: String, label: String, progress: Float? = null) {
        syncActivities[masterProjectId] = MepSyncActivity(active = true, label = label, progress = progress)
    }

    fun clearSyncActivity(masterProjectId: String) {
        syncActivities.remove(masterProjectId)
    }

    fun bind(project: MepProject, localEditorId: String? = null) {
        projects[project.masterProjectId] = project
        if (!localEditorId.isNullOrEmpty()) {
            localEditorIds[project.masterProjectId] = localEditorId
        }
        val editorId = localEditorId ?: localEditorIds[project.masterProjectId]
        // Guests are automatically locked to their assigned part (no free focus switching!)
        if (!editorId.isNullOrEmpty() && editorId != project.hostId) {
            val owned = project.partForEditor(editorId)
            if (owned != null) {
                focusedPartIds[project.masterProjectId] = owned.id
            } else {
                focusedPartIds.remove(project.masterProjectId)
            }
        }
    }

    fun isHost(masterProjectId: String): Boolean {
        val project = projects[masterProjectId] ?: return true
        val editorId = localEditorIds[masterProjectId] ?: return true
        return editorId == project.hostId
    }

    fun isGuest(masterProjectId: String): Boolean = !isHost(masterProjectId)

    /**
     * Protects Master Audio tracks and other editors' synced embedScene parts from accidental
     * deletion or movement by Guests.
     */
    fun isLayerProtectedForGuest(masterProjectId: String, layer: Layer): Boolean {
        val project = projects[masterProjectId] ?: return false
        if (!isGuest(masterProjectId)) return false
        if (layer.kind == "audio") return true
        val partAttr = layer.node[MEP_PART_ATTR]
        if (layer.kind == "embedScene" && partAttr != null) {
            val myPartId = focusedPartIds[masterProjectId]
            if (myPartId == null || partAttr != myPartId) return true
        }
        val active = activePart(masterProjectId)
        if (active != null) {
            val tol = 500
            if (layer.endTime <= active.startMs - tol || layer.startTime >= active.endMs + tol) {
                return true
            }
        }
        return false
    }

    fun openLayerComments(masterProjectId: String, layer: Layer, timeMs: Int) {
        val project = projects[masterProjectId] ?: return
        val partId = layer.node[MEP_PART_ATTR]
            ?: activePart(masterProjectId)?.id
            ?: project.partAt(timeMs)?.id
            ?: project.parts.firstOrNull()?.id
            ?: return
        layerCommentTarget = MepLayerCommentTarget(
            masterProjectId = masterProjectId,
            layerId = layer.id,
            layerLabel = layer.label.ifBlank { layer.kind },
            partId = partId,
            timeMs = timeMs,
        )
    }

    fun focusPart(masterProjectId: String, partId: String?) {
        val project = projects[masterProjectId]
        val editorId = localEditorIds[masterProjectId]
        if (project != null && !editorId.isNullOrEmpty() && editorId != project.hostId) {
            // Guests stay locked to their assigned part
            val owned = project.partForEditor(editorId)
            if (owned != null) {
                focusedPartIds[masterProjectId] = owned.id
            }
            return
        }
        if (partId == null) focusedPartIds.remove(masterProjectId)
        else focusedPartIds[masterProjectId] = partId
    }

    fun isLoopingPart(masterProjectId: String): Boolean = loopActivePart[masterProjectId] ?: true

    fun toggleLoopPart(masterProjectId: String): Boolean {
        val next = !isLoopingPart(masterProjectId)
        loopActivePart[masterProjectId] = next
        return next
    }

    fun activePart(masterProjectId: String): MepPartSlot? {
        val project = projects[masterProjectId] ?: return null
        val partId = focusedPartIds[masterProjectId] ?: return null
        return project.part(partId)
    }

    fun unbind(masterProjectId: String) {
        projects.remove(masterProjectId)
        focusedPartIds.remove(masterProjectId)
        loopActivePart.remove(masterProjectId)
    }
}

interface MepTransport {
    val connected: StateFlow<Boolean>
    suspend fun joinRoom(repoId: String, roomCode: String, localPeer: MepPeerPresence)
    suspend fun leaveRoom(repoId: String)
    suspend fun broadcastPresence(repoId: String, presence: MepPeerPresence)
    suspend fun announceCommit(repoId: String, commit: MepCommit)
}

object MepPresenceHub {
    private val peerFlows = ConcurrentHashMap<String, MutableStateFlow<List<MepPeerPresence>>>()
    private val notifFlows = ConcurrentHashMap<String, MutableStateFlow<List<MepNotification>>>()
    private val maxNotifications = 50

    fun peersFlow(repoId: String): StateFlow<List<MepPeerPresence>> =
        peerFlows.computeIfAbsent(repoId) { MutableStateFlow(emptyList()) }.asStateFlow()

    fun notificationsFlow(repoId: String): StateFlow<List<MepNotification>> =
        notifFlows.computeIfAbsent(repoId) { MutableStateFlow(emptyList()) }.asStateFlow()

    fun updatePeer(repoId: String, peer: MepPeerPresence, notifyOnline: Boolean = true) {
        val flow = peerFlows.computeIfAbsent(repoId) { MutableStateFlow(emptyList()) }
        var cameOnline = false
        flow.update { current ->
            val prev = current.firstOrNull { it.peerId == peer.peerId }
            cameOnline = notifyOnline && (prev == null || prev.activity == MepPeerActivity.Offline) && peer.activity != MepPeerActivity.Offline
            val next = current.filterNot { it.peerId == peer.peerId } + peer
            next.sortedWith(
                compareBy<MepPeerPresence> { it.activity == MepPeerActivity.Offline }
                    .thenByDescending { it.isHost }
                    .thenBy { it.displayName.lowercase() },
            )
        }
        if (cameOnline) {
            val status = if (peer.activePartId != null) "${peer.displayName} is online (${peer.activePartId})" else "${peer.displayName} is online"
            pushNotification(repoId, status, "Connected to MEP room", peer.activePartId)
        }
    }

    fun markPeerOffline(repoId: String, peerId: String, now: Long = System.currentTimeMillis()) {
        val flow = peerFlows[repoId] ?: return
        flow.update { current ->
            current.map { if (it.peerId == peerId) it.copy(activity = MepPeerActivity.Offline, lastSeenMs = now) else it }
        }
    }

    fun onlinePeers(repoId: String): List<MepPeerPresence> =
        peerFlows[repoId]?.value.orEmpty().filter { it.activity != MepPeerActivity.Offline }

    fun pushNotification(
        repoId: String,
        title: String,
        detail: String,
        partId: String? = null,
        now: Long = System.currentTimeMillis(),
    ): MepNotification {
        val item = MepNotification(
            id = UUID.randomUUID().toString(),
            title = title,
            detail = detail,
            partId = partId,
            timestamp = now,
            unread = true,
        )
        val flow = notifFlows.computeIfAbsent(repoId) { MutableStateFlow(emptyList()) }
        flow.update { current -> (listOf(item) + current).take(maxNotifications) }
        return item
    }

    fun markAllRead(repoId: String) {
        notifFlows[repoId]?.update { list -> list.map { if (it.unread) it.copy(unread = false) else it } }
    }

    fun unreadCount(repoId: String): Int = notifFlows[repoId]?.value.orEmpty().count { it.unread }

    fun clear(repoId: String) {
        peerFlows.remove(repoId)
        notifFlows.remove(repoId)
    }
}
