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

data class MepPendingPartSync(
    val partId: String,
    val commitHash: String,
    val authorName: String = "",
    val message: String = "",
    val layerCount: Int = 0,
    val deltaLayers: Int = 0,
    val downloadBytes: Long = 0L,
    val totalMediaBytes: Long = 0L,
)

object MepSession {
    val projects = mutableStateMapOf<String, MepProject>()
    val focusedPartIds = mutableStateMapOf<String, String>()
    val loopActivePart = mutableStateMapOf<String, Boolean>()
    val syncActivities = mutableStateMapOf<String, MepSyncActivity>()
    val localEditorIds = mutableStateMapOf<String, String>()
    /** Dimmed other-user parts that have a newer remote commit waiting for manual "Sinkronkan" tap. */
    val unsyncedDimmedParts = mutableStateMapOf<String, Map<String, MepPendingPartSync>>()
    /** Active on-demand download progress (0f..1f) per partId on the timeline. */
    val syncingPartProgress = mutableStateMapOf<String, Map<String, Float>>()
    /** Parts whose flat layers are currently collapsed in the timeline. */
    val collapsedParts = mutableStateMapOf<String, Set<String>>()
    /** When a part is collapsed, keep layers touching ±500ms of our active/owned part boundary visible for transitions. */
    val transitionEdgeOnCollapse = mutableStateMapOf<String, Boolean>()
    var layerCommentTarget by mutableStateOf<MepLayerCommentTarget?>(null)
    private val _remoteCommits = MutableSharedFlow<MepRemoteCommitEvent>(extraBufferCapacity = 32)
    val remoteCommits: SharedFlow<MepRemoteCommitEvent> = _remoteCommits.asSharedFlow()

    fun markPartUnsynced(masterProjectId: String, info: MepPendingPartSync) {
        val next = unsyncedDimmedParts[masterProjectId].orEmpty().toMutableMap()
        next[info.partId] = info
        unsyncedDimmedParts[masterProjectId] = next
    }

    fun markPartUnsynced(masterProjectId: String, partId: String, commitHash: String) {
        val existing = unsyncedDimmedParts[masterProjectId]?.get(partId)
        if (existing != null && existing.commitHash == commitHash) return
        markPartUnsynced(masterProjectId, MepPendingPartSync(partId = partId, commitHash = commitHash))
    }

    fun clearPartUnsynced(masterProjectId: String, partId: String) {
        val cur = unsyncedDimmedParts[masterProjectId] ?: return
        if (partId !in cur) return
        val next = cur.toMutableMap().apply { remove(partId) }
        if (next.isEmpty()) unsyncedDimmedParts.remove(masterProjectId) else unsyncedDimmedParts[masterProjectId] = next
    }

    fun isPartCollapsed(masterProjectId: String, partId: String): Boolean =
        partId in collapsedParts[masterProjectId].orEmpty()

    fun togglePartCollapsed(masterProjectId: String, partId: String): Boolean {
        val cur = collapsedParts[masterProjectId].orEmpty()
        val nowCollapsed = partId !in cur
        val next = if (nowCollapsed) cur + partId else cur - partId
        if (next.isEmpty()) collapsedParts.remove(masterProjectId) else collapsedParts[masterProjectId] = next
        return nowCollapsed
    }

    fun setPartCollapsed(masterProjectId: String, partId: String, collapsed: Boolean) {
        val cur = collapsedParts[masterProjectId].orEmpty()
        val next = if (collapsed) cur + partId else cur - partId
        if (next.isEmpty()) collapsedParts.remove(masterProjectId) else collapsedParts[masterProjectId] = next
    }

    fun collapseOtherParts(masterProjectId: String, collapse: Boolean) {
        val project = projects[masterProjectId] ?: return
        if (!collapse) {
            collapsedParts.remove(masterProjectId)
            return
        }
        val otherIds = project.parts.filter { isPartDimmed(masterProjectId, it.id) }.map { it.id }.toSet()
        if (otherIds.isEmpty()) collapsedParts.remove(masterProjectId) else collapsedParts[masterProjectId] = otherIds
    }

    fun isTransitionEdgeOnCollapse(masterProjectId: String): Boolean =
        transitionEdgeOnCollapse[masterProjectId] ?: true

    fun toggleTransitionEdgeOnCollapse(masterProjectId: String): Boolean {
        val next = !isTransitionEdgeOnCollapse(masterProjectId)
        transitionEdgeOnCollapse[masterProjectId] = next
        return next
    }

    /**
     * Controls whether [layer] appears as a timeline row when its MEP part is collapsed.
     * Master Audio and local untagged layers are always shown; collapsed parts hide their rows
     * except optionally layers touching the ±500ms transition boundary of the user's part(s).
     */
    fun shouldShowLayerInTimeline(masterProjectId: String, layer: Layer): Boolean {
        if (layer.kind == "audio") return true
        val partId = layer.node[MEP_PART_ATTR] ?: return true
        if (!isPartCollapsed(masterProjectId, partId)) return true
        if (isTransitionEdgeOnCollapse(masterProjectId)) {
            val refs = ownedParts(masterProjectId).ifEmpty { listOfNotNull(activePart(masterProjectId)) }
            val tol = 500
            for (ref in refs) {
                val nearStart = layer.endTime >= ref.startMs - tol && layer.startTime <= ref.startMs + tol
                val nearEnd = layer.endTime >= ref.endMs - tol && layer.startTime <= ref.endMs + tol
                if (nearStart || nearEnd) return true
            }
        }
        return false
    }

    fun setPartSyncProgress(masterProjectId: String, partId: String, progress: Float) {
        val next = syncingPartProgress[masterProjectId].orEmpty().toMutableMap()
        next[partId] = progress.coerceIn(0f, 1f)
        syncingPartProgress[masterProjectId] = next
    }

    fun clearPartSyncProgress(masterProjectId: String, partId: String) {
        val cur = syncingPartProgress[masterProjectId] ?: return
        if (partId !in cur) return
        val next = cur.toMutableMap().apply { remove(partId) }
        if (next.isEmpty()) syncingPartProgress.remove(masterProjectId) else syncingPartProgress[masterProjectId] = next
    }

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
        // Guests stay locked to their assigned part(s) (if they own 2+, keep their active selection if still owned).
        if (!editorId.isNullOrEmpty() && editorId != project.hostId) {
            val owned = project.partsForEditor(editorId)
            val currentFocus = focusedPartIds[project.masterProjectId]
            when {
                owned.isEmpty() -> focusedPartIds.remove(project.masterProjectId)
                currentFocus != null && owned.any { it.id == currentFocus } -> Unit
                else -> focusedPartIds[project.masterProjectId] = owned.first().id
            }
        }
    }

    fun isHost(masterProjectId: String): Boolean {
        val project = projects[masterProjectId] ?: return true
        val editorId = localEditorIds[masterProjectId] ?: return true
        return editorId == project.hostId
    }

    fun isGuest(masterProjectId: String): Boolean = !isHost(masterProjectId)

    fun ownedParts(masterProjectId: String): List<MepPartSlot> {
        val project = projects[masterProjectId] ?: return emptyList()
        val editorId = localEditorIds[masterProjectId] ?: return emptyList()
        return project.partsForEditor(editorId)
    }

    fun isPartDimmed(masterProjectId: String, partId: String): Boolean {
        val project = projects[masterProjectId] ?: return false
        val editorId = localEditorIds[masterProjectId]
        val isHostLocal = editorId.isNullOrEmpty() || editorId == project.hostId
        if (!isHostLocal) {
            // Guests see all of their own assigned parts bright, and every other editor's part dimmed.
            return project.part(partId)?.assigneeId != editorId
        }
        val focused = focusedPartIds[masterProjectId] ?: return false
        return focused != partId
    }

    fun cycleOwnedPart(masterProjectId: String, delta: Int): MepPartSlot? {
        val owned = ownedParts(masterProjectId)
        if (owned.size < 2) return owned.firstOrNull()
        val curId = focusedPartIds[masterProjectId]
        val curIdx = owned.indexOfFirst { it.id == curId }.takeIf { it >= 0 } ?: 0
        val nextIdx = ((curIdx + delta) % owned.size + owned.size) % owned.size
        val next = owned[nextIdx]
        focusedPartIds[masterProjectId] = next.id
        return next
    }

    /**
     * Protects Master Audio tracks and other editors' synced embedScene parts from accidental
     * deletion or movement by Guests. Allows editing across all parts assigned to the Guest.
     */
    fun isLayerProtectedForGuest(masterProjectId: String, layer: Layer): Boolean {
        val project = projects[masterProjectId] ?: return false
        if (!isGuest(masterProjectId)) return false
        if (layer.kind == "audio") return true
        val owned = ownedParts(masterProjectId)
        val ownedIds = owned.map { it.id }.toSet()
        val partAttr = layer.node[MEP_PART_ATTR]
        if (partAttr != null && partAttr !in ownedIds) return true
        if (owned.isNotEmpty()) {
            val tol = 500
            val insideAnyOwned = owned.any { p ->
                layer.endTime > p.startMs - tol && layer.startTime < p.endMs + tol
            }
            if (!insideAnyOwned) return true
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
            // Guests can switch focus ONLY among their own assigned parts (never All Parts or someone else's part)
            val owned = project.partsForEditor(editorId)
            val target = owned.firstOrNull { it.id == partId } ?: owned.firstOrNull()
            if (target != null) {
                focusedPartIds[masterProjectId] = target.id
            } else {
                focusedPartIds.remove(masterProjectId)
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
        unsyncedDimmedParts.remove(masterProjectId)
        syncingPartProgress.remove(masterProjectId)
        collapsedParts.remove(masterProjectId)
        transitionEdgeOnCollapse.remove(masterProjectId)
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
