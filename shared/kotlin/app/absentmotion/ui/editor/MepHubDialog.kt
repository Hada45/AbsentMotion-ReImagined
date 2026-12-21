package app.absentmotion.ui.editor

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.absentmotion.R
import app.absentmotion.editor.EditorState
import app.absentmotion.export.ExportResult
import app.absentmotion.export.formatBytes
import app.absentmotion.mep.MEP_PART_ATTR
import app.absentmotion.mep.MepChatMessage
import app.absentmotion.mep.MepCloudSync
import app.absentmotion.mep.MepCommentPolicy
import app.absentmotion.mep.MepCommit
import app.absentmotion.mep.MepNotification
import app.absentmotion.mep.MepP2pSync
import app.absentmotion.mep.MepPartRequest
import app.absentmotion.mep.MepPartSlot
import app.absentmotion.mep.MepPartStatus
import app.absentmotion.mep.MepPeerActivity
import app.absentmotion.mep.MepPeerPresence
import app.absentmotion.mep.MepPresenceHub
import app.absentmotion.mep.MepProject
import app.absentmotion.mep.MepRepo
import app.absentmotion.mep.MepRequestStatus
import app.absentmotion.mep.MepRequestType
import app.absentmotion.mep.MepReviewNote
import app.absentmotion.mep.MepSession
import app.absentmotion.mep.MepSpecMismatchException
import app.absentmotion.platform.LocalContext
import app.absentmotion.platform.Toast
import app.absentmotion.platform.rememberDocumentPicker
import app.absentmotion.platform.shareExport
import app.absentmotion.platform.stagedExportDir
import app.absentmotion.platform.stagedExportUri
import app.absentmotion.ui.AppDialog
import app.absentmotion.ui.home.DialogPill
import app.absentmotion.ui.theme.Am
import app.absentmotion.ui.theme.withUiFont
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val StatusOpen = Color(0xFF7B8794)
private val StatusClaimed = Color(0xFF38BDF8)
private val StatusSubmitted = Color(0xFFF59E0B)
private val StatusRevision = Color(0xFFEF4444)
private val StatusApproved = Color(0xFF22C55E)

@Composable
internal fun MepHubDialog(state: EditorState, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    @Suppress("DEPRECATION")
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
    val repo = remember(state.store) { MepRepo(state.store) }
    var identity by remember { mutableStateOf(repo.localIdentity()) }
    var nameInput by remember { mutableStateOf(identity.displayName) }
    var projectState by remember(state.projectId) { mutableStateOf(repo.findByMasterProject(state.projectId)) }
    val liveSessionProject = MepSession.projects[state.projectId]
    val project = liveSessionProject ?: projectState
    fun setProject(next: MepProject?) {
        projectState = next
        if (next != null) MepSession.bind(next)
    }
    var qrOpen by remember { mutableStateOf(false) }
    val p2pConnected by MepP2pSync.connected.collectAsState()
    val cloudConnected by app.absentmotion.mep.MepCloudSync.connected.collectAsState()
    val syncActivity = MepSession.syncActivities[state.projectId]
    var commitUploading by remember { mutableStateOf(false) }
    var commitStage by remember { mutableStateOf("") }
    var commitProgress by remember { mutableStateOf<Float?>(null) }
    var activeTab by remember { mutableIntStateOf(0) }
    var commitTarget by remember { mutableStateOf<MepPartSlot?>(null) }
    var commitMessage by remember { mutableStateOf("") }
    var historyTarget by remember { mutableStateOf<MepPartSlot?>(null) }
    var commentsTarget by remember { mutableStateOf<MepPartSlot?>(null) }
    var commentInput by remember { mutableStateOf("") }
    var commentPinTime by remember { mutableStateOf(true) }
    var chatInput by remember { mutableStateOf("") }
    var chatTagPart by remember { mutableStateOf(false) }
    var durationTarget by remember { mutableStateOf<MepPartSlot?>(null) }
    var durationSecInput by remember { mutableIntStateOf(6) }
    var revisionTarget by remember { mutableStateOf<MepPartSlot?>(null) }
    var revisionReason by remember { mutableStateOf("") }
    var deadlineTarget by remember { mutableStateOf<MepPartSlot?>(null) }
    var assignTarget by remember { mutableStateOf<MepPartSlot?>(null) }
    var assignResetData by remember { mutableStateOf(false) }
    var guestOpenRequestTarget by remember { mutableStateOf<MepPartSlot?>(null) }
    var importTargetPartId by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    val activeRepoId = project?.repoId
    val focusedPartId = MepSession.focusedPartIds[state.projectId]
    val peers by remember(activeRepoId) {
        if (activeRepoId != null) MepPresenceHub.peersFlow(activeRepoId)
        else kotlinx.coroutines.flow.MutableStateFlow(emptyList())
    }.collectAsState()
    val notifications by remember(activeRepoId) {
        if (activeRepoId != null) MepPresenceHub.notificationsFlow(activeRepoId)
        else kotlinx.coroutines.flow.MutableStateFlow(emptyList())
    }.collectAsState()

    LaunchedEffect(activeRepoId, identity, focusedPartId) {
        val p = project ?: return@LaunchedEffect
        MepPresenceHub.updatePeer(
            p.repoId,
            MepPeerPresence(
                peerId = identity.editorId,
                displayName = identity.displayName,
                isHost = identity.editorId == p.hostId,
                activity = if (focusedPartId != null) MepPeerActivity.Editing else MepPeerActivity.Online,
                activePartId = focusedPartId,
                lastSeenMs = System.currentTimeMillis(),
            ),
            notifyOnline = false,
        )
    }

    val importPicker = rememberDocumentPicker { uri ->
        val p = project ?: return@rememberDocumentPicker
        if (uri == null) return@rememberDocumentPicker
        scope.launch {
            busy = true
            try {
                val imported = withContext(Dispatchers.IO) {
                    val tmp = File(context.cacheDir, "mep_import_${System.currentTimeMillis()}.abspart")
                    try {
                        context.contentResolver.openInputStream(uri)?.use { input ->
                            tmp.outputStream().use { out -> input.copyTo(out) }
                        } ?: error("Cannot read selected file")
                        repo.importPartPackage(p.repoId, tmp, targetPartId = importTargetPartId)
                    } finally {
                        tmp.delete()
                    }
                }
                setProject(imported.first)
                Toast.makeText(context, "Imported ${imported.second.partId}", Toast.LENGTH_SHORT).show()
            } catch (e: MepSpecMismatchException) {
                Toast.makeText(context, e.message ?: "MEP spec mismatch", Toast.LENGTH_LONG).show()
            } catch (t: Throwable) {
                Toast.makeText(context, t.message ?: "Import failed", Toast.LENGTH_LONG).show()
            } finally {
                importTargetPartId = null
                busy = false
            }
        }
    }

    if (durationTarget != null && project != null) {
        val target = durationTarget!!
        val p = project
        AppDialog(
            onDismissRequest = { durationTarget = null },
            onClose = { durationTarget = null },
            title = { Text("${stringResource(R.string.mep_hub_set_duration)} • ${target.label}") },
            containerColor = Am.Field,
            titleContentColor = Am.OnDark,
            textContentColor = Am.OnDark,
            text = {
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 8.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    StepPill("−5s") { durationSecInput = (durationSecInput - 5).coerceAtLeast(1) }
                    Spacer(Modifier.width(8.dp))
                    StepPill("−1s") { durationSecInput = (durationSecInput - 1).coerceAtLeast(1) }
                    Spacer(Modifier.width(14.dp))
                    Text(
                        "${durationSecInput}s",
                        color = Am.OnDark,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(Modifier.width(14.dp))
                    StepPill("+1s") { durationSecInput = (durationSecInput + 1).coerceAtMost(300) }
                    Spacer(Modifier.width(8.dp))
                    StepPill("+5s") { durationSecInput = (durationSecInput + 5).coerceAtMost(300) }
                }
            },
            confirmButton = {
                DialogPill(stringResource(R.string.ok), primary = true, editor = true) {
                    val updated = repo.setPartDurationSec(p.repoId, target.id, durationSecInput)
                    setProject(updated)
                    MepP2pSync.broadcastManifest(updated)
                    val maxEnd = updated.parts.maxOfOrNull { it.endMs } ?: state.project.totalTime
                    state.edit { s ->
                        val resized = if (maxEnd > s.totalTime) app.absentmotion.model.Scene(s.node.with("totalTime", "$maxEnd")) else s
                        resized.withoutBookmarks().withBookmarks(updated.parts.map { it.startMs })
                    }
                    durationTarget = null
                }
            },
            dismissButton = {
                DialogPill(stringResource(R.string.cancel), primary = false, editor = true) { durationTarget = null }
            },
        )
    }

    if (commitTarget != null && project != null) {
        val target = commitTarget!!
        val p = project
        AppDialog(
            onDismissRequest = { if (!commitUploading) commitTarget = null },
            onClose = { if (!commitUploading) commitTarget = null },
            title = { Text("${stringResource(R.string.mep_hub_commit)} • ${target.label}") },
            containerColor = Am.Field,
            titleContentColor = Am.OnDark,
            textContentColor = Am.OnDark,
            text = {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("${MepRepo.formatTimeRange(target.startMs, target.endMs)} • rev #${target.revisionCount + 1}", color = Am.Caption, fontSize = 12.sp)
                    if (!commitUploading) {
                        MepTextInput(commitMessage, { commitMessage = it }, stringResource(R.string.mep_hub_commit_hint))
                    } else {
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(9.dp))
                                .background(Am.PanelInset)
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    color = Am.Accent,
                                    strokeWidth = 2.dp,
                                )
                                Text(
                                    commitStage.ifEmpty { "Uploading commit..." },
                                    color = Am.OnDark,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                            val prog = commitProgress
                            if (prog != null) {
                                LinearProgressIndicator(
                                    progress = { prog.coerceIn(0f, 1f) },
                                    modifier = Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(999.dp)),
                                    color = Am.Accent,
                                    trackColor = Am.Button,
                                )
                            } else {
                                LinearProgressIndicator(
                                    modifier = Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(999.dp)),
                                    color = Am.Accent,
                                    trackColor = Am.Button,
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                DialogPill(
                    if (commitUploading) "Uploading..." else stringResource(R.string.mep_hub_commit),
                    primary = true,
                    editor = true,
                ) {
                    if (commitUploading) return@DialogPill
                    val msg = commitMessage
                    commitUploading = true
                    commitStage = "Packing media & scene..."
                    commitProgress = null
                    scope.launch {
                        busy = true
                        try {
                            val partScene = repo.extractPartScene(state.project, target, p.spec)
                            val commit = withContext(Dispatchers.IO) {
                                repo.commitPart(
                                    repoId = p.repoId,
                                    partId = target.id,
                                    partScene = partScene,
                                    authorId = identity.editorId,
                                    authorName = identity.displayName,
                                    message = msg,
                                    fontsDir = File(context.filesDir, "fonts"),
                                )
                            }
                            val reloaded = repo.load(p.repoId)
                            setProject(reloaded)
                            var cloudOk = false
                            var cloudErr: String? = null
                            if (reloaded != null) {
                                commitStage = "Uploading to Cloud..."
                                val pushRes = MepP2pSync.pushCommitWithProgress(repo, reloaded, commit) { stage, prog ->
                                    commitStage = stage
                                    commitProgress = prog
                                }
                                cloudOk = pushRes.isSuccess
                                cloudErr = pushRes.exceptionOrNull()?.message
                            }
                            commitTarget = null
                            commitMessage = ""
                            if (cloudOk) {
                                Toast.makeText(context, "Committed & synced ${target.label} (${commit.hash.take(6)})", Toast.LENGTH_SHORT).show()
                            } else {
                                Toast.makeText(context, "Saved locally (${commit.hash.take(6)}), cloud pending: ${cloudErr ?: "offline"}", Toast.LENGTH_LONG).show()
                            }
                        } catch (t: Throwable) {
                            Toast.makeText(context, t.message ?: "Commit failed", Toast.LENGTH_LONG).show()
                        } finally {
                            commitUploading = false
                            commitStage = ""
                            commitProgress = null
                            busy = false
                        }
                    }
                }
            },
            dismissButton = if (!commitUploading) {
                { DialogPill(stringResource(R.string.cancel), primary = false, editor = true) { commitTarget = null } }
            } else null,
        )
    }

    if (revisionTarget != null && project != null) {
        val target = revisionTarget!!
        val p = project
        AppDialog(
            onDismissRequest = { revisionTarget = null },
            onClose = { revisionTarget = null },
            title = { Text("Minta Revisi • ${target.label}") },
            containerColor = Am.Field,
            titleContentColor = Am.OnDark,
            textContentColor = Am.OnDark,
            text = {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Catatan revisi akan dikirim ke editor ${target.assigneeName ?: target.label}.", color = Am.Caption, fontSize = 12.sp)
                    MepTextInput(revisionReason, { revisionReason = it }, "Contoh: transisi menit 0:18 kurang halus...")
                }
            },
            confirmButton = {
                DialogPill("Kirim Revisi", primary = true, editor = true) {
                    val reason = revisionReason.trim()
                    val pinMs = state.timeMs.coerceIn(target.startMs, target.endMs)
                    val updated = repo.requestRevision(p.repoId, target.id, pinMs, reason)
                    setProject(updated)
                    MepP2pSync.broadcastManifest(updated)
                    if (reason.isNotEmpty()) {
                        updated.notes.firstOrNull()?.let { MepP2pSync.broadcastComment(updated, "add", it) }
                    }
                    revisionTarget = null
                    revisionReason = ""
                    Toast.makeText(context, "Status ${target.label} diubah ke Revisi", Toast.LENGTH_SHORT).show()
                }
            },
            dismissButton = {
                DialogPill(stringResource(R.string.cancel), primary = false, editor = true) { revisionTarget = null }
            },
        )
    }

    if (deadlineTarget != null && project != null) {
        val target = deadlineTarget!!
        val p = project
        val dayMs = 24L * 60L * 60L * 1000L
        AppDialog(
            onDismissRequest = { deadlineTarget = null },
            onClose = { deadlineTarget = null },
            title = { Text("Deadline • ${target.label}") },
            containerColor = Am.Field,
            titleContentColor = Am.OnDark,
            textContentColor = Am.OnDark,
            text = {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        target.deadlineAt?.let { "Saat ini: ${formatDeadlineLabel(it)}" } ?: "Belum ada tenggat waktu.",
                        color = Am.Caption,
                        fontSize = 12.sp,
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(1 to "+1 Hari", 3 to "+3 Hari", 7 to "+7 Hari").forEach { (days, lbl) ->
                            SmallPill(lbl, accent = false) {
                                val updated = repo.setPartDeadline(p.repoId, target.id, System.currentTimeMillis() + days * dayMs)
                                setProject(updated)
                                MepP2pSync.broadcastManifest(updated)
                                deadlineTarget = null
                            }
                        }
                    }
                    if (target.deadlineAt != null) {
                        SmallPill("Hapus Deadline", accent = false) {
                            val updated = repo.setPartDeadline(p.repoId, target.id, null)
                            setProject(updated)
                            MepP2pSync.broadcastManifest(updated)
                            deadlineTarget = null
                        }
                    }
                }
            },
            confirmButton = {
                DialogPill(stringResource(R.string.action_close), primary = true, editor = true) { deadlineTarget = null }
            },
        )
    }

    if (assignTarget != null && project != null) {
        val target = project.part(assignTarget!!.id) ?: assignTarget!!
        val p = project
        // Build deduplicated directory of editors in this room (Host + online/known peers + current part owners)
        val editorMap = LinkedHashMap<String, Pair<String, Boolean>>() // id -> (name, isHost)
        editorMap[p.hostId] = p.hostName to true
        peers.forEach { peer ->
            if (peer.peerId.isNotEmpty() && peer.peerId !in editorMap) {
                editorMap[peer.peerId] = peer.displayName to peer.isHost
            }
        }
        p.parts.forEach { slot ->
            val aid = slot.assigneeId
            if (!aid.isNullOrEmpty() && aid !in editorMap) {
                editorMap[aid] = (slot.assigneeName ?: "Editor") to (aid == p.hostId)
            }
        }
        fun applyHostAssign(edId: String, edName: String, moveFromId: String?, swap: Boolean) {
            val doReset = assignResetData && target.headCommit != null && target.assigneeId != edId
            val updated = repo.assignPartByHost(
                repoId = p.repoId,
                partId = target.id,
                editorId = edId,
                editorName = edName,
                moveFromPartId = moveFromId,
                swapWithExisting = swap,
                resetPartData = doReset,
            )
            setProject(updated)
            if (doReset) {
                state.edit { s -> MepRepo.clearPartLayers(s, target) }
                MepSession.clearPartUnsynced(state.projectId, target.id)
            }
            MepP2pSync.broadcastManifest(updated)
            Toast.makeText(context, "${target.label} → $edName", Toast.LENGTH_SHORT).show()
            assignTarget = null
            assignResetData = false
        }
        AppDialog(
            onDismissRequest = { assignTarget = null; assignResetData = false },
            onClose = { assignTarget = null; assignResetData = false },
            title = { Text("Atur Editor • ${target.label}") },
            containerColor = Am.Field,
            titleContentColor = Am.OnDark,
            textContentColor = Am.OnDark,
            text = {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        if (target.assigneeName != null) "Pemilik saat ini: ${target.assigneeName}" else "Saat ini kosong (Open)",
                        color = Am.Caption,
                        fontSize = 12.sp,
                    )
                    if (target.headCommit != null) {
                        Row(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(Am.PanelInset).padding(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text("Ganti Editor (Drop-Out)", color = Am.OnDark, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                                Text(
                                    if (assignResetData) "Kosongkan layer lama saat ganti editor" else "Pertahankan editan lama sebagai base",
                                    color = Am.Caption,
                                    fontSize = 10.sp,
                                )
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                SmallPill("Base", accent = !assignResetData) { assignResetData = false }
                                SmallPill("Reset", accent = assignResetData) { assignResetData = true }
                            }
                        }
                    }
                    Column(
                        Modifier.fillMaxWidth().heightIn(max = 260.dp).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        editorMap.forEach { (edId, info) ->
                            val (edName, edIsHost) = info
                            val heldParts = p.partsForEditor(edId)
                            val alreadyHere = target.assigneeId == edId
                            val otherPart = heldParts.firstOrNull { it.id != target.id }
                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(if (alreadyHere) Am.Accent.copy(alpha = 0.14f) else Am.PanelInset)
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        if (edIsHost) "$edName (Host)" else edName,
                                        color = Am.OnDark,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Text(
                                        if (heldParts.isEmpty()) "Belum punya part" else heldParts.joinToString(", ") { it.label },
                                        color = Am.Caption,
                                        fontSize = 10.sp,
                                    )
                                }
                                if (!alreadyHere) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        if (otherPart != null) {
                                            if (target.assigneeId != null) {
                                                SmallPill("Tukar (${otherPart.label})", accent = true) {
                                                    applyHostAssign(edId, edName, moveFromId = otherPart.id, swap = true)
                                                }
                                            }
                                            SmallPill("Pindah", accent = target.assigneeId == null) {
                                                applyHostAssign(edId, edName, moveFromId = otherPart.id, swap = false)
                                            }
                                            SmallPill("+ Tambah", accent = false) {
                                                applyHostAssign(edId, edName, moveFromId = null, swap = false)
                                            }
                                        } else {
                                            SmallPill(if (edIsHost) "Ambil (Host)" else "Tetapkan", accent = true) {
                                                applyHostAssign(edId, edName, moveFromId = null, swap = false)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                SmallPill(stringResource(R.string.action_close)) { assignTarget = null; assignResetData = false }
            },
        )
        return
    }

    if (guestOpenRequestTarget != null && project != null) {
        val target = project.part(guestOpenRequestTarget!!.id) ?: guestOpenRequestTarget!!
        val p = project
        val myActive = p.part(focusedPartId ?: "")?.takeIf { it.assigneeId == identity.editorId }
            ?: p.partForEditor(identity.editorId)
        AppDialog(
            onDismissRequest = { guestOpenRequestTarget = null },
            onClose = { guestOpenRequestTarget = null },
            title = { Text("Minta ${target.label}") },
            containerColor = Am.Field,
            titleContentColor = Am.OnDark,
            textContentColor = Am.OnDark,
            text = {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Kamu sudah memegang ${myActive?.label ?: "part lain"}. Pilih permintaan ke Host:",
                        color = Am.Caption,
                        fontSize = 12.sp,
                    )
                    if (myActive != null) {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(9.dp))
                                .background(Am.Accent)
                                .clickable {
                                    val (updated, req) = repo.submitPartRequest(
                                        repoId = p.repoId,
                                        type = MepRequestType.SwitchPart,
                                        requesterId = identity.editorId,
                                        requesterName = identity.displayName,
                                        fromPartId = myActive.id,
                                        targetPartId = target.id,
                                    )
                                    setProject(updated)
                                    MepP2pSync.broadcastRequest(updated, req)
                                    Toast.makeText(context, "Permintaan pindah ke ${target.label} dikirim ke Host", Toast.LENGTH_SHORT).show()
                                    guestOpenRequestTarget = null
                                }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                        ) {
                            Column {
                                Text("Minta Pindah (${myActive.label} → ${target.label})", color = Am.OnAccent, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                Text("Lepas ${myActive.label} dan ambil ${target.label}", color = Am.OnAccent.copy(alpha = 0.85f), fontSize = 10.sp)
                            }
                        }
                    }
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(9.dp))
                            .background(Am.Button)
                            .clickable {
                                val (updated, req) = repo.submitPartRequest(
                                    repoId = p.repoId,
                                    type = MepRequestType.AddPart,
                                    requesterId = identity.editorId,
                                    requesterName = identity.displayName,
                                    fromPartId = myActive?.id ?: target.id,
                                    targetPartId = target.id,
                                )
                                setProject(updated)
                                MepP2pSync.broadcastRequest(updated, req)
                                Toast.makeText(context, "Permintaan tambah ${target.label} dikirim ke Host", Toast.LENGTH_SHORT).show()
                                guestOpenRequestTarget = null
                            }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        Column {
                            Text("Minta Tambah Part (${target.label})", color = Am.OnDark, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            Text("Tetap pegang part lama + bantu ambil ${target.label}", color = Am.Caption, fontSize = 10.sp)
                        }
                    }
                }
            },
            confirmButton = {
                SmallPill(stringResource(R.string.cancel)) { guestOpenRequestTarget = null }
            },
        )
        return
    }

    if (commentsTarget != null && project != null) {
        val target = project.part(commentsTarget!!.id) ?: commentsTarget!!
        val p = project
        val partComments = p.notes.filter { it.partId == target.id }
        val pinMs = state.timeMs.coerceIn(target.startMs, target.endMs)
        val canManagePolicy = identity.editorId == p.hostId || identity.editorId == target.assigneeId
        val canComment = p.canCommentOn(target.id, identity.editorId)
        AppDialog(
            onDismissRequest = { commentsTarget = null },
            onClose = { commentsTarget = null },
            title = { Text("${stringResource(R.string.mep_hub_comments)} • ${target.label}") },
            containerColor = Am.Field,
            titleContentColor = Am.OnDark,
            textContentColor = Am.OnDark,
            text = {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (canManagePolicy) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .background(Am.PanelInset)
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text("Izin komentar", color = Am.Caption, fontSize = 11.sp, fontWeight = FontWeight.Medium)
                            Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                SmallPill("Semua", accent = target.commentPolicy == MepCommentPolicy.Everyone) {
                                    val updated = repo.setPartCommentPolicy(p.repoId, target.id, identity.editorId, MepCommentPolicy.Everyone)
                                    setProject(updated)
                                    MepP2pSync.broadcastCommentPolicy(updated, target.id, identity.editorId, MepCommentPolicy.Everyone)
                                }
                                SmallPill("Hanya Host", accent = target.commentPolicy == MepCommentPolicy.HostOnly) {
                                    val updated = repo.setPartCommentPolicy(p.repoId, target.id, identity.editorId, MepCommentPolicy.HostOnly)
                                    setProject(updated)
                                    MepP2pSync.broadcastCommentPolicy(updated, target.id, identity.editorId, MepCommentPolicy.HostOnly)
                                }
                            }
                        }
                    }
                    Column(
                        Modifier.fillMaxWidth().heightIn(max = 240.dp).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (partComments.isEmpty()) {
                            Text("No comments on ${target.label} yet.", color = Am.Caption, fontSize = 12.sp)
                        } else {
                            partComments.forEach { note ->
                                PartCommentCard(
                                    note = note,
                                    onSeek = {
                                        if (note.pinnedTime) {
                                            state.playing = false
                                            if (state.inGroup) state.leaveGroups()
                                            if (identity.editorId == p.hostId) MepSession.focusPart(state.projectId, target.id)
                                            state.frame = state.scene.frameAt(note.timeMs)
                                            commentsTarget = null
                                            onDismiss()
                                        }
                                    },
                                    onToggleResolve = {
                                        val updated = repo.resolveReviewNote(p.repoId, note.id, !note.resolved)
                                        setProject(updated)
                                        updated.notes.firstOrNull { it.id == note.id }?.let { MepP2pSync.broadcastComment(updated, "resolve", it) }
                                    },
                                    onDelete = {
                                        val updated = repo.deleteReviewNote(p.repoId, note.id)
                                        setProject(updated)
                                        MepP2pSync.broadcastComment(updated, "delete", note)
                                    },
                                )
                            }
                        }
                    }
                    if (!canComment) {
                        Box(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(Am.PanelInset).padding(10.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text("🔒 Komentar pada part ini dibatasi hanya untuk Host.", color = Am.Caption, fontSize = 11.sp)
                        }
                    } else {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Box(
                                Modifier
                                    .clip(RoundedCornerShape(7.dp))
                                    .background(if (commentPinTime) Am.Accent.copy(alpha = 0.2f) else Am.PanelInset)
                                    .clickable { commentPinTime = !commentPinTime }
                                    .padding(horizontal = 8.dp, vertical = 4.dp),
                            ) {
                                Text(
                                    "📍 " + stringResource(R.string.mep_hub_pin_time, MepRepo.formatTimeMs(pinMs)),
                                    color = if (commentPinTime) Am.Accent else Am.Caption,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                        }
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Box(Modifier.weight(1f)) {
                                MepTextInput(commentInput, { commentInput = it }, stringResource(R.string.mep_hub_comment_hint))
                            }
                            SmallPill(stringResource(R.string.mep_hub_send), accent = true) {
                                if (commentInput.isNotBlank()) {
                                    runCatching {
                                        val updated = repo.addReviewNote(
                                            repoId = p.repoId,
                                            partId = target.id,
                                            timeMs = pinMs,
                                            authorId = identity.editorId,
                                            authorName = identity.displayName,
                                            text = commentInput,
                                            pinnedTime = commentPinTime,
                                        )
                                        setProject(updated)
                                        updated.notes.firstOrNull()?.let { MepP2pSync.broadcastComment(updated, "add", it) }
                                        commentInput = ""
                                    }.onFailure { err ->
                                        Toast.makeText(context, err.message ?: "Tidak dapat mengirim komentar", Toast.LENGTH_SHORT).show()
                                    }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                DialogPill(stringResource(R.string.action_close), primary = true, editor = true) { commentsTarget = null }
            },
        )
    }

    if (historyTarget != null && project != null) {
        val target = historyTarget!!
        val p = project
        val commits = remember(p, target.id) { repo.commitsForPart(p.repoId, target.id) }
        AppDialog(
            onDismissRequest = { historyTarget = null },
            onClose = { historyTarget = null },
            title = { Text("${stringResource(R.string.mep_hub_history)} • ${target.label}") },
            containerColor = Am.Field,
            titleContentColor = Am.OnDark,
            textContentColor = Am.OnDark,
            text = {
                Column(
                    Modifier.fillMaxWidth().heightIn(max = 320.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (commits.isEmpty()) {
                        Text("No commits yet.", color = Am.Caption, fontSize = 13.sp)
                    } else {
                        commits.forEach { c ->
                            val diff = remember(c.hash) { repo.diffCommit(p.repoId, c) }
                            CommitCard(
                                commit = c,
                                diffSummary = "+${diff.addedLayers} / -${diff.removedLayers} • ${diff.totalLayers} layers • ${formatBytes(diff.mediaBytes)}",
                                isHead = c.hash == target.headCommit,
                                onRollback = {
                                    val updated = repo.rollbackPart(p.repoId, target.id, c.hash)
                                    setProject(updated)
                                    MepP2pSync.broadcastManifest(updated)
                                    historyTarget = updated.part(target.id)
                                    Toast.makeText(context, "Restored ${c.hash.take(6)}", Toast.LENGTH_SHORT).show()
                                },
                            )
                        }
                    }
                }
            },
            confirmButton = {
                DialogPill(stringResource(R.string.action_close), primary = true, editor = true) { historyTarget = null }
            },
        )
    }

    if (qrOpen && project != null) {
        val p = project
        AppDialog(
            onDismissRequest = { qrOpen = false },
            onClose = { qrOpen = false },
            title = { Text("Room QR • ${p.roomCode}") },
            containerColor = Am.Field,
            titleContentColor = Am.OnDark,
            textContentColor = Am.OnDark,
            text = {
                Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    MepQrCard(p.roomCode)
                    Text(
                        if (cloudConnected) "Cloud Sync ready (24/7 Async)" else if (p.roomTicket.isNotEmpty()) "P2P Ticket ready" else "Room code ready",
                        color = if (cloudConnected || p.roomTicket.isNotEmpty()) StatusApproved else Am.Caption,
                        fontSize = 11.sp,
                    )
                }
            },
            confirmButton = {
                DialogPill("Copy Code", primary = true, editor = true) {
                    clipboard.setText(AnnotatedString(p.roomCode))
                    Toast.makeText(context, context.getString(R.string.mep_hub_room_copied), Toast.LENGTH_SHORT).show()
                    qrOpen = false
                }
            },
            dismissButton = {
                DialogPill(stringResource(R.string.action_close), primary = false, editor = true) { qrOpen = false }
            },
        )
    }

    val onlineCount = peers.count { it.activity != MepPeerActivity.Offline }.coerceAtLeast(if (project != null) 1 else 0)
    val unreadCount = notifications.count { it.unread }

    AppDialog(
        onDismissRequest = onDismiss,
        onClose = onDismiss,
        title = {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text(stringResource(R.string.mep_hub_title), fontWeight = FontWeight.SemiBold)
                if (project != null) {
                    Row(
                        Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(Am.PanelInset)
                            .clickable { activeTab = 2; MepPresenceHub.markAllRead(project.repoId) }
                            .padding(horizontal = 9.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Box(Modifier.size(7.dp).clip(CircleShape).background(if (cloudConnected || p2pConnected) StatusApproved else StatusOpen))
                        if (syncActivity?.active == true) {
                            CircularProgressIndicator(Modifier.size(10.dp), color = Am.Accent, strokeWidth = 1.6.dp)
                            Text(syncActivity.label.ifEmpty { "Syncing" }, color = Am.Accent, fontSize = 11.sp, fontWeight = FontWeight.Medium)
                        } else {
                            Text("$onlineCount online", color = Am.OnDark, fontSize = 11.sp, fontWeight = FontWeight.Medium)
                        }
                        if (unreadCount > 0) {
                            Box(Modifier.size(6.dp).clip(CircleShape).background(Am.Accent))
                        }
                    }
                }
            }
        },
        containerColor = Am.Field,
        titleContentColor = Am.OnDark,
        textContentColor = Am.OnDark,
        text = {
            val currentProject = project
            if (currentProject == null) {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(stringResource(R.string.mep_hub_setup_desc), color = Am.Caption, fontSize = 12.sp, lineHeight = 16.sp)
                    MepTextInput(nameInput, { nameInput = it }, stringResource(R.string.mep_hub_display_name))
                }
            } else {
                val activePart = focusedPartId?.let { currentProject.part(it) }
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(Am.PanelInset)
                            .clickable {
                                clipboard.setText(AnnotatedString(currentProject.roomCode))
                                Toast.makeText(context, context.getString(R.string.mep_hub_room_copied), Toast.LENGTH_SHORT).show()
                            }
                            .padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Box(
                                Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(if (cloudConnected || (p2pConnected && currentProject.roomTicket.isNotEmpty())) StatusApproved else StatusOpen),
                            )
                            Text(
                                currentProject.roomCode,
                                color = Am.Accent,
                                fontSize = 12.sp,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                "${currentProject.spec.height}p ${currentProject.spec.fps}fps" + if (currentProject.spec.locked) " 🔒" else "",
                                color = Am.Caption,
                                fontSize = 11.sp,
                            )
                            Text(
                                "QR",
                                color = Am.OnDark,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(5.dp))
                                    .background(Am.Button)
                                    .clickable { qrOpen = true }
                                    .padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                    }

                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        MepTabPill("${stringResource(R.string.mep_hub_tab_parts)} (${currentProject.parts.size})", activeTab == 0, Modifier.weight(1f)) { activeTab = 0 }
                        MepTabPill(
                            stringResource(R.string.mep_hub_tab_chat) + if (currentProject.chat.isNotEmpty()) " (${currentProject.chat.size})" else "",
                            activeTab == 1,
                            Modifier.weight(1f),
                        ) { activeTab = 1 }
                        MepTabPill(
                            stringResource(R.string.mep_hub_tab_room) + if (unreadCount > 0) " • $unreadCount" else "",
                            activeTab == 2,
                            Modifier.weight(1f),
                        ) {
                            activeTab = 2
                            MepPresenceHub.markAllRead(currentProject.repoId)
                        }
                    }

                    val isLocalHost = identity.editorId == currentProject.hostId
                    val myOwnedParts = currentProject.partsForEditor(identity.editorId)
                    val myOwnedPart = myOwnedParts.firstOrNull()
                    val pendingReqs = currentProject.pendingRequests
                    Column(
                        Modifier.fillMaxWidth().heightIn(max = 370.dp).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        if (activeTab == 0) {
                            // MEP Progress bar
                            val totalParts = currentProject.parts.size.coerceAtLeast(1)
                            val approvedParts = currentProject.approvedCount
                            val submittedParts = currentProject.parts.count { it.headCommit != null }
                            val progress = approvedParts.toFloat() / totalParts.toFloat()
                            Column(
                                Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(Am.PanelInset).padding(horizontal = 10.dp, vertical = 7.dp),
                                verticalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        "$approvedParts/$totalParts Approved • $submittedParts/$totalParts Committed",
                                        color = if (approvedParts == totalParts) StatusApproved else Am.OnDark,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Text("${(progress * 100).toInt()}%", color = if (approvedParts == totalParts) StatusApproved else Am.Accent, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                }
                                LinearProgressIndicator(
                                    progress = { progress },
                                    modifier = Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(999.dp)),
                                    color = if (approvedParts == totalParts) StatusApproved else Am.Accent,
                                    trackColor = Am.Button,
                                )
                            }

                            // Batch "Sinkronkan Semua" card for pending dimmed parts
                            val pendingDimmedMap = MepSession.unsyncedDimmedParts[state.projectId].orEmpty()
                            val pendingDimmedList = currentProject.parts.mapNotNull { p ->
                                pendingDimmedMap[p.id]
                            }
                            if (pendingDimmedList.isNotEmpty()) {
                                val totalBytes = pendingDimmedList.sumOf { it.downloadBytes }
                                val totalNewLayers = pendingDimmedList.sumOf { it.layerCount }
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(9.dp))
                                        .background(StatusClaimed.copy(alpha = 0.14f))
                                        .border(1.dp, StatusClaimed.copy(alpha = 0.48f), RoundedCornerShape(9.dp))
                                        .padding(horizontal = 10.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            "${pendingDimmedList.size} Part Belum Disinkronkan • ${MepRepo.formatByteSize(totalBytes)}",
                                            color = Am.OnDark,
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Bold,
                                        )
                                        Text(
                                            "$totalNewLayers layer tersedia dari editor lain",
                                            color = Am.Caption,
                                            fontSize = 10.sp,
                                        )
                                    }
                                    SmallPill(if (busy) "Sync…" else "Sinkronkan Semua", accent = true, enabled = !busy) {
                                        scope.launch {
                                            busy = true
                                            try {
                                                if (state.inGroup) state.leaveGroups()
                                                val mediaDir = state.store.mediaDir(state.projectId)
                                                val fontsDir = File(context.filesDir, "fonts")
                                                val syncedIds = LinkedHashSet<String>()
                                                for (info in pendingDimmedList) {
                                                    val res = MepCloudSync.syncPartOnDemand(repo, currentProject, info.partId)
                                                    if (res.isSuccess) {
                                                        withContext(Dispatchers.IO) {
                                                            repo.materializeCommitBlobs(currentProject.repoId, mediaDir, onlyApproved = false, partIds = setOf(info.partId), fontsDir = fontsDir)
                                                        }
                                                        syncedIds += info.partId
                                                    }
                                                }
                                                if (syncedIds.isNotEmpty() && !state.inGroup) {
                                                    state.edit { curScene ->
                                                        repo.autoMergeIntoMaster(
                                                            repoId = currentProject.repoId,
                                                            masterScene = curScene,
                                                            targetMediaDir = mediaDir,
                                                            onlyApproved = false,
                                                            fontsDir = fontsDir,
                                                            partIds = syncedIds,
                                                        ).updatedScene
                                                    }
                                                    syncedIds.forEach { MepSession.clearPartUnsynced(state.projectId, it) }
                                                    Toast.makeText(context, "${syncedIds.size} part berhasil disinkronkan", Toast.LENGTH_SHORT).show()
                                                }
                                            } catch (t: Throwable) {
                                                Toast.makeText(context, t.message ?: "Gagal sinkronkan", Toast.LENGTH_LONG).show()
                                            } finally {
                                                busy = false
                                            }
                                        }
                                    }
                                }
                            }

                            // Timeline layer collapse/expand & transition-edge quick bar
                            val collapsedSet = MepSession.collapsedParts[state.projectId].orEmpty()
                            val hasMergedAny = state.project.layers.any { it.node[MEP_PART_ATTR] != null }
                            if (hasMergedAny) {
                                val edgeOn = MepSession.isTransitionEdgeOnCollapse(state.projectId)
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(Am.PanelInset)
                                        .padding(horizontal = 8.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text("Timeline:", color = Am.Caption, fontSize = 10.5.sp, fontWeight = FontWeight.Medium)
                                    SmallPill(
                                        if (collapsedSet.isNotEmpty()) "Buka Semua" else "Lipat Part Lain",
                                        accent = collapsedSet.isNotEmpty(),
                                    ) {
                                        MepSession.collapseOtherParts(state.projectId, collapsedSet.isEmpty())
                                    }
                                    SmallPill(
                                        if (edgeOn) "Transisi ±0.5s ✓" else "Transisi ±0.5s",
                                        accent = edgeOn,
                                    ) {
                                        MepSession.toggleTransitionEdgeOnCollapse(state.projectId)
                                    }
                                }
                            }

                            // Pending Host Approval Requests
                            if (isLocalHost && pendingReqs.isNotEmpty()) {
                                Column(
                                    Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(9.dp))
                                        .background(StatusSubmitted.copy(alpha = 0.12f))
                                        .border(1.dp, StatusSubmitted.copy(alpha = 0.45f), RoundedCornerShape(9.dp))
                                        .padding(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text("Permintaan Editor (${pendingReqs.size})", color = StatusSubmitted, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                    pendingReqs.forEach { req ->
                                        val fromLbl = currentProject.part(req.fromPartId)?.label ?: req.fromPartId
                                        val toLbl = req.targetPartId?.let { currentProject.part(it)?.label ?: it }
                                        val desc = when (req.type) {
                                            MepRequestType.SwitchPart -> "Pindah $fromLbl → ${toLbl ?: "?"}"
                                            MepRequestType.AddPart -> "Tambah ${toLbl ?: "?"}"
                                            MepRequestType.ReleasePart -> "Lepas $fromLbl"
                                            MepRequestType.SplitPart -> "Bagi $fromLbl (A/B)"
                                        }
                                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                            Column(Modifier.weight(1f)) {
                                                Text("${req.requesterName} • $desc", color = Am.OnDark, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                                                if (req.note.isNotEmpty()) Text(req.note, color = Am.Caption, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            }
                                            SmallPill("Setujui", accent = true) {
                                                val updated = repo.resolvePartRequest(currentProject.repoId, req.id, approve = true)
                                                setProject(updated)
                                                MepP2pSync.broadcastManifest(updated)
                                                state.edit { s -> s.withBookmarks(updated.parts.map { it.startMs }) }
                                                Toast.makeText(context, "Disetujui", Toast.LENGTH_SHORT).show()
                                            }
                                            SmallPill("Tolak", accent = false) {
                                                val updated = repo.resolvePartRequest(currentProject.repoId, req.id, approve = false)
                                                setProject(updated)
                                                MepP2pSync.broadcastManifest(updated)
                                            }
                                        }
                                    }
                                }
                            }

                            if (activePart != null) {
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(Am.Accent.copy(alpha = 0.14f))
                                        .padding(horizontal = 10.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        if (isLocalHost) "${activePart.label} • Others dimmed"
                                        else if (myOwnedParts.size > 1) "🔒 Part Anda (${myOwnedParts.size}): ${myOwnedParts.joinToString(", ") { it.label }}"
                                        else "🔒 Part Anda: ${activePart.label}",
                                        color = Am.Accent,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (isLocalHost) {
                                        Text(
                                            stringResource(R.string.mep_hub_all_parts),
                                            color = Am.OnDark,
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Medium,
                                            modifier = Modifier.clickable {
                                                MepSession.focusPart(state.projectId, null)
                                            },
                                        )
                                    }
                                }
                            }

                            currentProject.parts.forEach { part ->
                                val isFocused = focusedPartId == part.id
                                val isMine = part.assigneeId == identity.editorId
                                val commentCount = currentProject.notes.count { it.partId == part.id && !it.resolved }
                                val hasPendingForPart = pendingReqs.any { it.requesterId == identity.editorId && (it.targetPartId == part.id || it.fromPartId == part.id) }
                                val mergedLayerCount = state.project.layers.count { it.node[MEP_PART_ATTR] == part.id }
                                val isCollapsed = MepSession.isPartCollapsed(state.projectId, part.id)
                                val isVisHidden = mergedLayerCount > 0 && MepRepo.isPartVisuallyHidden(state.project, part.id)
                                SimplePartRow(
                                    part = part,
                                    isFocused = isFocused,
                                    isHost = isLocalHost,
                                    isMine = isMine,
                                    guestHasPart = !isLocalHost && myOwnedPart != null,
                                    hasPendingRequest = hasPendingForPart,
                                    commentCount = commentCount,
                                    mergedLayerCount = mergedLayerCount,
                                    isCollapsed = isCollapsed,
                                    isVisualHidden = isVisHidden,
                                    enabled = !busy,
                                    onToggleCollapse = {
                                        MepSession.togglePartCollapsed(state.projectId, part.id)
                                    },
                                    onToggleVisualHidden = {
                                        val nextHidden = !isVisHidden
                                        state.edit { cur -> MepRepo.setPartVisualHidden(cur, part.id, nextHidden) }
                                        Toast.makeText(context, if (nextHidden) "${part.label} disembunyikan di preview" else "${part.label} ditampilkan di preview", Toast.LENGTH_SHORT).show()
                                    },
                                    onPrimaryAction = {
                                        if (state.inGroup) state.leaveGroups()
                                        when {
                                            isLocalHost -> {
                                                if (isFocused) {
                                                    MepSession.focusPart(state.projectId, null)
                                                    MepP2pSync.broadcastPresenceNow(currentProject, identity, null)
                                                } else {
                                                    MepSession.focusPart(state.projectId, part.id)
                                                    MepP2pSync.broadcastPresenceNow(currentProject, identity, part.id)
                                                    state.playing = false
                                                    state.frame = state.scene.frameAt(part.startMs)
                                                    onDismiss()
                                                }
                                            }
                                            isMine -> {
                                                MepSession.focusPart(state.projectId, part.id)
                                                MepP2pSync.broadcastPresenceNow(currentProject, identity, part.id)
                                                state.playing = false
                                                state.frame = state.scene.frameAt(part.startMs)
                                                onDismiss()
                                            }
                                            myOwnedPart == null && part.assigneeId == null -> {
                                                runCatching {
                                                    val claimed = repo.claimPart(currentProject.repoId, part.id, identity.editorId, identity.displayName, isInitialJoin = true)
                                                    setProject(claimed)
                                                    MepP2pSync.broadcastPartClaim(claimed, part.id, identity.editorId, identity.displayName)
                                                    MepP2pSync.broadcastPresenceNow(claimed, identity, part.id)
                                                    state.playing = false
                                                    state.frame = state.scene.frameAt(part.startMs)
                                                    onDismiss()
                                                }.onFailure { err ->
                                                    Toast.makeText(context, err.message ?: "Tidak dapat mengambil part", Toast.LENGTH_LONG).show()
                                                }
                                            }
                                            myOwnedPart != null && part.assigneeId == null -> {
                                                guestOpenRequestTarget = part
                                            }
                                            else -> {
                                                Toast.makeText(context, "${part.label} sudah dipegang ${part.assigneeName ?: "editor lain"}", Toast.LENGTH_SHORT).show()
                                            }
                                        }
                                    },
                                    onComments = {
                                        commentInput = ""
                                        commentsTarget = part
                                    },
                                    onHostClaimSelf = {
                                        val claimed = repo.claimPart(currentProject.repoId, part.id, identity.editorId, identity.displayName, forceByHost = true)
                                        setProject(claimed)
                                        MepP2pSync.broadcastPartClaim(claimed, part.id, identity.editorId, identity.displayName, forceByHost = true)
                                        Toast.makeText(context, "Host mengambil ${part.label}", Toast.LENGTH_SHORT).show()
                                    },
                                    onHostAssignEditor = {
                                        assignResetData = false
                                        assignTarget = part
                                    },
                                    onToggleCommentPolicy = {
                                        val next = if (part.commentPolicy == MepCommentPolicy.Everyone) MepCommentPolicy.HostOnly else MepCommentPolicy.Everyone
                                        runCatching {
                                            val updated = repo.setPartCommentPolicy(currentProject.repoId, part.id, identity.editorId, next)
                                            setProject(updated)
                                            MepP2pSync.broadcastCommentPolicy(updated, part.id, identity.editorId, next)
                                            Toast.makeText(context, if (next == MepCommentPolicy.HostOnly) "Komentar ${part.label}: Hanya Host" else "Komentar ${part.label}: Semua Orang", Toast.LENGTH_SHORT).show()
                                        }.onFailure { err ->
                                            Toast.makeText(context, err.message ?: "Gagal mengubah izin", Toast.LENGTH_SHORT).show()
                                        }
                                    },
                                    onSplitSubPart = {
                                        val playMs = state.timeMs.takeIf { it > part.startMs + 400 && it < part.endMs - 400 }
                                        if (isLocalHost) {
                                            runCatching {
                                                val updated = repo.splitPartIntoSubParts(currentProject.repoId, part.id, playMs)
                                                setProject(updated)
                                                MepP2pSync.broadcastManifest(updated)
                                                state.edit { s -> s.withBookmarks(updated.parts.map { it.startMs }) }
                                                Toast.makeText(context, "${part.label} berhasil dibagi (A/B)", Toast.LENGTH_SHORT).show()
                                            }.onFailure { err ->
                                                Toast.makeText(context, err.message ?: "Gagal membagi part", Toast.LENGTH_SHORT).show()
                                            }
                                        } else {
                                            val (updated, req) = repo.submitPartRequest(
                                                repoId = currentProject.repoId,
                                                type = MepRequestType.SplitPart,
                                                requesterId = identity.editorId,
                                                requesterName = identity.displayName,
                                                fromPartId = part.id,
                                                splitAtMs = playMs,
                                            )
                                            setProject(updated)
                                            MepP2pSync.broadcastRequest(updated, req)
                                            Toast.makeText(context, "Permintaan bagi ${part.label} (A/B) dikirim ke Host", Toast.LENGTH_SHORT).show()
                                        }
                                    },
                                    onReleaseOrRequest = {
                                        if (isLocalHost) {
                                            val updated = repo.releasePartAssignee(currentProject.repoId, part.id)
                                            setProject(updated)
                                            MepP2pSync.broadcastManifest(updated)
                                            Toast.makeText(context, "${part.label} dilepas", Toast.LENGTH_SHORT).show()
                                        } else {
                                            val (updated, req) = repo.submitPartRequest(
                                                repoId = currentProject.repoId,
                                                type = MepRequestType.ReleasePart,
                                                requesterId = identity.editorId,
                                                requesterName = identity.displayName,
                                                fromPartId = part.id,
                                            )
                                            setProject(updated)
                                            MepP2pSync.broadcastRequest(updated, req)
                                            Toast.makeText(context, "Permintaan lepas ${part.label} dikirim ke Host", Toast.LENGTH_SHORT).show()
                                        }
                                    },
                                    onSetDuration = {
                                        durationSecInput = (part.durationMs / 1000).coerceAtLeast(1)
                                        durationTarget = part
                                    },
                                    onSetDeadline = { deadlineTarget = part },
                                    onCommit = {
                                        commitMessage = "v${part.revisionCount + 1}: "
                                        commitTarget = part
                                    },
                                    onHistory = { historyTarget = part },
                                    onApprove = {
                                        if (part.headCommit != null) {
                                            val updated = repo.approvePart(currentProject.repoId, part.id)
                                            setProject(updated)
                                            MepP2pSync.broadcastManifest(updated)
                                        }
                                    },
                                    onRequestRevision = {
                                        revisionReason = ""
                                        revisionTarget = part
                                    },
                                    onExport = {
                                        if (part.headCommit == null) {
                                            Toast.makeText(context, "Commit this part first", Toast.LENGTH_SHORT).show()
                                        } else {
                                            scope.launch {
                                                busy = true
                                                try {
                                                    val outFile = withContext(Dispatchers.IO) {
                                                        val dir = stagedExportDir(context) ?: File(context.cacheDir, "mep-export")
                                                        dir.mkdirs()
                                                        val safeTitle = MepRepo.safeFileName("${currentProject.title}_${part.id}")
                                                        repo.exportPartPackage(currentProject.repoId, part.id, part.headCommit, File(dir, "$safeTitle.abspart"))
                                                    }
                                                    shareExport(context, ExportResult(listOf(stagedExportUri(context, outFile)), "application/zip", outFile.name))
                                                } catch (t: Throwable) {
                                                    Toast.makeText(context, t.message ?: "Export failed", Toast.LENGTH_LONG).show()
                                                } finally {
                                                    busy = false
                                                }
                                            }
                                        }
                                    },
                                    onImport = {
                                        importTargetPartId = part.id
                                        importPicker.launch()
                                    },
                                    onDelete = if (isLocalHost && currentProject.parts.size > 1) {
                                        {
                                            if (focusedPartId == part.id) MepSession.focusPart(state.projectId, null)
                                            val updated = repo.removePart(currentProject.repoId, part.id)
                                            setProject(updated)
                                            MepP2pSync.broadcastManifest(updated)
                                        }
                                    } else null,
                                )
                            }

                            Spacer(Modifier.height(2.dp))
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (isLocalHost) {
                                    Box(
                                        Modifier
                                            .weight(1f)
                                            .clip(RoundedCornerShape(9.dp))
                                            .background(Am.Button)
                                            .clickable(enabled = !busy) {
                                                val lastEnd = currentProject.parts.maxOfOrNull { it.endMs } ?: 0
                                                val updated = repo.addPart(currentProject.repoId, "Part ${currentProject.parts.size + 1}", lastEnd, lastEnd + 6000)
                                                setProject(updated)
                                                MepP2pSync.broadcastManifest(updated)
                                                val maxEnd = updated.parts.maxOfOrNull { it.endMs } ?: state.project.totalTime
                                                state.edit { s ->
                                                    val resized = if (maxEnd > s.totalTime) app.absentmotion.model.Scene(s.node.with("totalTime", "$maxEnd")) else s
                                                    resized.withBookmarks(updated.parts.map { it.startMs })
                                                }
                                            }
                                            .padding(vertical = 9.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(stringResource(R.string.mep_hub_add_part), color = Am.OnDark, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                    }
                                }
                                Box(
                                    Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(9.dp))
                                        .background(Am.Accent)
                                        .clickable(enabled = !busy) {
                                            if (activePart != null) {
                                                commitMessage = "v${activePart.revisionCount + 1}: "
                                                commitTarget = activePart
                                            } else {
                                                scope.launch {
                                                    busy = true
                                                    try {
                                                        if (state.inGroup) state.leaveGroups()
                                                        val report = withContext(Dispatchers.IO) {
                                                            repo.autoMergeIntoMaster(
                                                                repoId = currentProject.repoId,
                                                                masterScene = state.project,
                                                                targetMediaDir = state.store.mediaDir(state.projectId),
                                                                fontsDir = File(context.filesDir, "fonts"),
                                                            )
                                                        }
                                                        state.edit { report.updatedScene }
                                                        Toast.makeText(context, context.getString(R.string.mep_hub_merged_toast, report.mergedParts), Toast.LENGTH_SHORT).show()
                                                    } catch (t: Throwable) {
                                                        Toast.makeText(context, t.message ?: "Merge failed", Toast.LENGTH_LONG).show()
                                                    } finally {
                                                        busy = false
                                                    }
                                                }
                                            }
                                        }
                                        .padding(vertical = 9.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        if (activePart != null) "${stringResource(R.string.mep_hub_commit)} ${activePart.label}" else stringResource(R.string.mep_hub_auto_merge),
                                        color = Am.OnAccent,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        } else if (activeTab == 1) {
                            if (currentProject.chat.isEmpty()) {
                                Box(
                                    Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(Am.PanelInset).padding(16.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(stringResource(R.string.mep_hub_chat_empty), color = Am.Caption, fontSize = 12.sp, textAlign = TextAlign.Center)
                                }
                            } else {
                                currentProject.chat.takeLast(40).forEach { msg ->
                                    ChatBubble(
                                        message = msg,
                                        isOwn = msg.authorId == identity.editorId,
                                        partLabel = msg.mentionPartId?.let { currentProject.part(it)?.label },
                                        onTapPart = { partId ->
                                            val target = currentProject.part(partId) ?: return@ChatBubble
                                            if (state.inGroup) state.leaveGroups()
                                            MepSession.focusPart(state.projectId, target.id)
                                            state.playing = false
                                            state.frame = state.scene.frameAt(target.startMs)
                                            onDismiss()
                                        },
                                    )
                                }
                            }
                            if (activePart != null) {
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                    Box(
                                        Modifier
                                            .clip(RoundedCornerShape(7.dp))
                                            .background(if (chatTagPart) Am.Accent.copy(alpha = 0.22f) else Am.PanelInset)
                                            .clickable { chatTagPart = !chatTagPart }
                                            .padding(horizontal = 8.dp, vertical = 4.dp),
                                    ) {
                                        Text(
                                            "@${activePart.label}",
                                            color = if (chatTagPart) Am.Accent else Am.Caption,
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.SemiBold,
                                        )
                                    }
                                }
                            }
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Box(Modifier.weight(1f)) {
                                    MepTextInput(chatInput, { chatInput = it }, stringResource(R.string.mep_hub_chat_hint))
                                }
                                SmallPill(stringResource(R.string.mep_hub_send), accent = true) {
                                    if (chatInput.isNotBlank()) {
                                        val updated = repo.sendChatMessage(
                                            repoId = currentProject.repoId,
                                            authorId = identity.editorId,
                                            authorName = identity.displayName,
                                            text = chatInput,
                                            mentionPartId = if (chatTagPart) activePart?.id else null,
                                        )
                                        setProject(updated)
                                        updated.chat.lastOrNull()?.let { MepP2pSync.broadcastChat(updated, it) }
                                        chatInput = ""
                                        chatTagPart = false
                                    }
                                }
                            }
                        } else {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Box(Modifier.weight(1f)) {
                                    MepTextInput(nameInput, { nameInput = it }, stringResource(R.string.mep_hub_display_name))
                                }
                                SmallPill("Save", accent = true) {
                                    identity = repo.setDisplayName(nameInput)
                                    Toast.makeText(context, "Name saved", Toast.LENGTH_SHORT).show()
                                }
                            }

                            Text(stringResource(R.string.mep_hub_online_editors), color = Am.OnDark, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            peers.forEach { peer -> PeerRow(peer, currentProject) }

                            if (isLocalHost) {
                                Column(
                                    Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(Am.PanelInset).padding(horizontal = 10.dp, vertical = 8.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text("Maks. Part per Editor (Saat Join)", color = Am.OnDark, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        listOf(1 to "1 Part", 2 to "2 Part", 3 to "3 Part", 0 to "Bebas").forEach { (limit, lbl) ->
                                            val active = currentProject.maxPartsPerEditor == limit
                                            Box(
                                                Modifier
                                                    .weight(1f)
                                                    .clip(RoundedCornerShape(7.dp))
                                                    .background(if (active) Am.Accent else Am.Button)
                                                    .clickable {
                                                        val updated = repo.setMaxPartsPerEditor(currentProject.repoId, limit)
                                                        setProject(updated)
                                                        MepP2pSync.broadcastManifest(updated)
                                                    }
                                                    .padding(vertical = 6.dp),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                Text(lbl, color = if (active) Am.OnAccent else Am.OnDark, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                                            }
                                        }
                                    }
                                }
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(Am.PanelInset)
                                        .clickable {
                                            setProject(repo.setPublished(currentProject.repoId, false, state.project))
                                            MepSession.focusPart(state.projectId, null)
                                            onDismiss()
                                        }
                                        .padding(horizontal = 10.dp, vertical = 9.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(stringResource(R.string.mep_hub_edit_cuts), color = Am.OnDark, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                                    Text("✂", color = Am.Accent, fontSize = 13.sp)
                                }
                            }

                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(Am.PanelInset)
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(stringResource(R.string.mep_hub_spec_lock), color = Am.OnDark, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                                    Text("Cache ${formatBytes(repo.blobStore(currentProject.repoId).totalBytes())}", color = Am.Caption, fontSize = 10.sp)
                                }
                                if (isLocalHost) {
                                    Switch(
                                        checked = currentProject.spec.locked,
                                        onCheckedChange = {
                                            val updated = repo.setSpecLocked(currentProject.repoId, it)
                                            setProject(updated)
                                            MepP2pSync.broadcastManifest(updated)
                                        },
                                        colors = SwitchDefaults.colors(checkedThumbColor = Am.OnAccent, checkedTrackColor = Am.Accent),
                                    )
                                } else {
                                    Text(
                                        if (currentProject.spec.locked) "Locked" else "Unlocked",
                                        color = Am.Caption,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Medium,
                                    )
                                }
                            }

                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Text(stringResource(R.string.mep_hub_notifications), color = Am.OnDark, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                if (notifications.any { it.unread }) {
                                    Text(
                                        stringResource(R.string.mep_hub_mark_read),
                                        color = Am.Accent,
                                        fontSize = 11.sp,
                                        modifier = Modifier.clickable { MepPresenceHub.markAllRead(currentProject.repoId) },
                                    )
                                }
                            }
                            if (notifications.isEmpty()) {
                                Text("No notifications yet.", color = Am.Caption, fontSize = 11.sp)
                            } else {
                                notifications.take(6).forEach { NotificationRow(it) }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (project == null) {
                DialogPill(stringResource(R.string.mep_hub_enable), primary = true, editor = true) {
                    identity = repo.setDisplayName(nameInput)
                    val created = repo.createFromProject(state.projectId, state.project, hostName = identity.displayName)
                    state.edit { it.withBookmarks(created.parts.map { p -> p.startMs }) }
                    setProject(created)
                    scope.launch {
                        val hosted = MepP2pSync.hostPublishRoom(repo, created)
                        setProject(hosted)
                    }
                }
            } else {
                DialogPill(stringResource(R.string.action_close), primary = true, editor = true) { onDismiss() }
            }
        },
        dismissButton = if (project == null) {
            { DialogPill(stringResource(R.string.cancel), primary = false, editor = true) { onDismiss() } }
        } else null,
    )
}

@Composable
private fun SimplePartRow(
    part: MepPartSlot,
    isFocused: Boolean,
    isHost: Boolean,
    isMine: Boolean,
    guestHasPart: Boolean,
    hasPendingRequest: Boolean,
    commentCount: Int,
    mergedLayerCount: Int,
    isCollapsed: Boolean,
    isVisualHidden: Boolean,
    enabled: Boolean,
    onToggleCollapse: () -> Unit,
    onToggleVisualHidden: () -> Unit,
    onPrimaryAction: () -> Unit,
    onComments: () -> Unit,
    onHostClaimSelf: () -> Unit,
    onHostAssignEditor: () -> Unit,
    onToggleCommentPolicy: () -> Unit,
    onSplitSubPart: () -> Unit,
    onReleaseOrRequest: () -> Unit,
    onSetDuration: () -> Unit,
    onSetDeadline: () -> Unit,
    onCommit: () -> Unit,
    onHistory: () -> Unit,
    onApprove: () -> Unit,
    onRequestRevision: () -> Unit,
    onExport: () -> Unit,
    onImport: () -> Unit,
    onDelete: (() -> Unit)?,
) {
    var menuOpen by remember { mutableStateOf(false) }
    val statusColor = when (part.status) {
        MepPartStatus.Open -> StatusOpen
        MepPartStatus.Claimed -> StatusClaimed
        MepPartStatus.Submitted -> StatusSubmitted
        MepPartStatus.Revision -> StatusRevision
        MepPartStatus.Approved -> StatusApproved
    }
    val deadlineText = part.deadlineAt?.let { formatDeadlineLabel(it) }
    val deadlineOverdue = part.deadlineAt != null && part.deadlineAt < System.currentTimeMillis() && part.status != MepPartStatus.Approved
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(if (isFocused || isMine) Am.Accent.copy(alpha = 0.12f) else Am.PanelInset)
            .border(1.dp, if (isFocused || isMine) Am.Accent.copy(alpha = 0.65f) else Color.Transparent, RoundedCornerShape(10.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(statusColor))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(part.label, color = Am.OnDark, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (part.commentPolicy == MepCommentPolicy.HostOnly) {
                    Text("🔒", fontSize = 9.sp)
                }
                if (commentCount > 0) {
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(5.dp))
                            .background(StatusClaimed.copy(alpha = 0.18f))
                            .clickable(enabled = enabled, onClick = onComments)
                            .padding(horizontal = 5.dp, vertical = 1.dp),
                    ) {
                        Text("💬 $commentCount", color = StatusClaimed, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
                if (deadlineText != null && part.status != MepPartStatus.Approved) {
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(5.dp))
                            .background((if (deadlineOverdue) StatusRevision else StatusSubmitted).copy(alpha = 0.18f))
                            .padding(horizontal = 5.dp, vertical = 1.dp),
                    ) {
                        Text(
                            deadlineText,
                            color = if (deadlineOverdue) StatusRevision else StatusSubmitted,
                            fontSize = 9.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            }
            Text(
                buildString {
                    append(MepRepo.formatTimeRange(part.startMs, part.endMs))
                    append(" (${(part.durationMs / 1000).coerceAtLeast(1)}s)")
                    part.assigneeName?.let { append(" • ").append(it) }
                    if (part.revisionCount > 0) append(" • v${part.revisionCount}")
                    if (part.status == MepPartStatus.Revision) append(" • Revisi")
                },
                color = if (part.status == MepPartStatus.Revision) StatusRevision else Am.Caption,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (isHost) {
            SmallPill(
                label = stringResource(if (isFocused) R.string.mep_hub_active else R.string.mep_hub_focus),
                accent = isFocused,
                enabled = enabled,
                onClick = onPrimaryAction,
            )
        } else {
            val pillLabel = when {
                isMine && isFocused -> "Aktif"
                isMine -> "Part Anda"
                hasPendingRequest -> "Menunggu"
                guestHasPart && part.assigneeId == null -> "Minta"
                !guestHasPart && part.assigneeId == null -> "Ambil"
                else -> "Diambil"
            }
            val pillEnabled = enabled && !hasPendingRequest && (isMine || part.assigneeId == null)
            SmallPill(
                label = pillLabel,
                accent = isMine,
                enabled = pillEnabled,
                onClick = onPrimaryAction,
            )
        }
        Box {
            Box(
                Modifier
                    .size(28.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .clickable(enabled = enabled) { menuOpen = true },
                contentAlignment = Alignment.Center,
            ) {
                Text("⋮", color = Am.OnDark, fontSize = 16.sp, fontWeight = FontWeight.Bold)
            }
            DropdownMenu(
                expanded = menuOpen,
                onDismissRequest = { menuOpen = false },
                containerColor = Am.Button,
            ) {
                DropdownMenuItem(text = { Text(stringResource(R.string.mep_hub_comments) + if (commentCount > 0) " ($commentCount)" else "", color = Am.OnDark, fontSize = 13.sp) }, onClick = { menuOpen = false; onComments() })
                if (mergedLayerCount > 0) {
                    DropdownMenuItem(
                        text = { Text(if (isCollapsed) "▸ Buka Layer di Timeline ($mergedLayerCount)" else "▾ Lipat Layer di Timeline ($mergedLayerCount)", color = Am.OnDark, fontSize = 13.sp) },
                        onClick = { menuOpen = false; onToggleCollapse() },
                    )
                    DropdownMenuItem(
                        text = { Text(if (isVisualHidden) "👁 Tampilkan Visual di Preview" else "🚫 Sembunyikan Visual (Hemat RAM)", color = Am.OnDark, fontSize = 13.sp) },
                        onClick = { menuOpen = false; onToggleVisualHidden() },
                    )
                }
                if (isHost || isMine) {
                    val policyLabel = if (part.commentPolicy == MepCommentPolicy.HostOnly) "Izin Komentar: Hanya Host → Semua" else "Izin Komentar: Semua → Hanya Host"
                    DropdownMenuItem(text = { Text(policyLabel, color = Am.OnDark, fontSize = 13.sp) }, onClick = { menuOpen = false; onToggleCommentPolicy() })
                }
                if (isHost) {
                    if (!isMine) {
                        DropdownMenuItem(text = { Text("Ambil Part (Host)", color = StatusApproved, fontSize = 13.sp) }, onClick = { menuOpen = false; onHostClaimSelf() })
                    }
                    DropdownMenuItem(text = { Text("Atur / Pindah Editor", color = Am.Accent, fontSize = 13.sp) }, onClick = { menuOpen = false; onHostAssignEditor() })
                    DropdownMenuItem(text = { Text("Bagi Part (A/B)", color = Am.Accent, fontSize = 13.sp) }, onClick = { menuOpen = false; onSplitSubPart() })
                    DropdownMenuItem(text = { Text(stringResource(R.string.mep_hub_set_duration), color = Am.OnDark, fontSize = 13.sp) }, onClick = { menuOpen = false; onSetDuration() })
                    DropdownMenuItem(text = { Text("Atur Deadline", color = Am.OnDark, fontSize = 13.sp) }, onClick = { menuOpen = false; onSetDeadline() })
                } else if (isMine) {
                    DropdownMenuItem(text = { Text("Minta Bagi Part (A/B)", color = Am.Accent, fontSize = 13.sp) }, onClick = { menuOpen = false; onSplitSubPart() })
                    DropdownMenuItem(text = { Text("Minta Lepas Part", color = StatusSubmitted, fontSize = 13.sp) }, onClick = { menuOpen = false; onReleaseOrRequest() })
                }
                if (isHost || isMine) {
                    DropdownMenuItem(text = { Text(stringResource(R.string.mep_hub_commit), color = Am.OnDark, fontSize = 13.sp) }, onClick = { menuOpen = false; onCommit() })
                }
                DropdownMenuItem(text = { Text(stringResource(R.string.mep_hub_history), color = Am.OnDark, fontSize = 13.sp) }, onClick = { menuOpen = false; onHistory() })
                if (isHost && part.headCommit != null && (part.status != MepPartStatus.Approved || part.approvedCommit != part.headCommit)) {
                    DropdownMenuItem(text = { Text(stringResource(R.string.mep_hub_approve), color = StatusApproved, fontSize = 13.sp) }, onClick = { menuOpen = false; onApprove() })
                }
                if (isHost && part.headCommit != null) {
                    DropdownMenuItem(text = { Text("Minta Revisi", color = StatusRevision, fontSize = 13.sp) }, onClick = { menuOpen = false; onRequestRevision() })
                }
                if (isHost && part.assigneeId != null) {
                    DropdownMenuItem(text = { Text("Lepas Editor", color = StatusSubmitted, fontSize = 13.sp) }, onClick = { menuOpen = false; onReleaseOrRequest() })
                }
                DropdownMenuItem(text = { Text(stringResource(R.string.mep_hub_export_part) + " .abspart", color = Am.OnDark, fontSize = 13.sp) }, onClick = { menuOpen = false; onExport() })
                if (isHost || isMine) {
                    DropdownMenuItem(text = { Text(stringResource(R.string.mep_hub_import_part), color = Am.OnDark, fontSize = 13.sp) }, onClick = { menuOpen = false; onImport() })
                }
                if (isHost && onDelete != null) {
                    DropdownMenuItem(text = { Text("Delete", color = StatusRevision, fontSize = 13.sp) }, onClick = { menuOpen = false; onDelete() })
                }
            }
        }
    }
}

@Composable
private fun MepTabPill(label: String, selected: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Box(
        modifier
            .clip(RoundedCornerShape(8.dp))
            .background(if (selected) Am.Accent else Am.PanelInset)
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = if (selected) Am.OnAccent else Am.OnDark, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun SmallPill(label: String, accent: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
    Box(
        Modifier
            .clip(RoundedCornerShape(7.dp))
            .background(if (accent) Am.Accent else Am.Button)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = if (accent) Am.OnAccent else Am.OnDark, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

@Composable
private fun StepPill(label: String, onClick: () -> Unit) {
    Box(
        Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(Am.PanelInset)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = Am.OnDark, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun CommitCard(commit: MepCommit, diffSummary: String, isHead: Boolean, onRollback: () -> Unit) {
    val timeText = remember(commit.createdAt) { SimpleDateFormat("HH:mm, dd MMM", Locale.getDefault()).format(Date(commit.createdAt)) }
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(Am.PanelInset).padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text(commit.message, color = Am.OnDark, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (isHead) Text("HEAD", color = StatusApproved, fontSize = 10.sp, fontWeight = FontWeight.Bold)
            else SmallPill(stringResource(R.string.mep_hub_rollback), onClick = onRollback)
        }
        Text("${commit.authorName} • ${commit.hash.take(6)} • $timeText", color = Am.Caption, fontSize = 11.sp)
        Text(diffSummary, color = Am.Accent, fontSize = 11.sp)
    }
}

@Composable
private fun PeerRow(peer: MepPeerPresence, project: MepProject) {
    val dot = when (peer.activity) {
        MepPeerActivity.Online -> StatusApproved
        MepPeerActivity.Editing -> StatusClaimed
        MepPeerActivity.Syncing -> StatusSubmitted
        MepPeerActivity.Offline -> StatusOpen
    }
    val statusText = when (peer.activity) {
        MepPeerActivity.Online -> "Online"
        MepPeerActivity.Editing -> "Editing ${peer.activePartId?.let { project.part(it)?.label ?: it } ?: "Part"}"
        MepPeerActivity.Syncing -> "Syncing…"
        MepPeerActivity.Offline -> "Offline"
    }
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(Am.PanelInset).padding(horizontal = 10.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(dot))
        Text(peer.displayName, color = Am.OnDark, fontSize = 12.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
        Text(statusText, color = Am.Caption, fontSize = 11.sp)
    }
}

@Composable
private fun NotificationRow(notif: MepNotification) {
    val timeText = remember(notif.timestamp) { SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(notif.timestamp)) }
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(Am.PanelInset).padding(horizontal = 10.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (notif.unread) Box(Modifier.size(6.dp).clip(CircleShape).background(Am.Accent))
        Column(Modifier.weight(1f)) {
            Text(notif.title, color = Am.OnDark, fontSize = 12.sp, fontWeight = FontWeight.Medium)
            Text(notif.detail, color = Am.Caption, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Text(timeText, color = Am.Caption, fontSize = 10.sp)
    }
}

@Composable
private fun PartCommentCard(note: MepReviewNote, onSeek: () -> Unit, onToggleResolve: () -> Unit, onDelete: () -> Unit) {
    val timeText = remember(note.createdAt) { SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(note.createdAt)) }
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(Am.PanelInset).padding(9.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(note.authorName, color = Am.OnDark, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                if (!note.layerLabel.isNullOrEmpty()) {
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(5.dp))
                            .background(Am.Accent.copy(alpha = 0.2f))
                            .padding(horizontal = 5.dp, vertical = 1.dp),
                    ) {
                        Text(note.layerLabel, color = Am.Accent, fontSize = 9.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                if (note.pinnedTime) {
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(5.dp))
                            .background(StatusClaimed.copy(alpha = 0.2f))
                            .clickable(onClick = onSeek)
                            .padding(horizontal = 5.dp, vertical = 1.dp),
                    ) {
                        Text("@${MepRepo.formatTimeMs(note.timeMs)}", color = StatusClaimed, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
                Text(timeText, color = Am.Caption, fontSize = 10.sp)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (note.resolved) "✓" else "Resolve",
                    color = if (note.resolved) StatusApproved else Am.Accent,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.clickable(onClick = onToggleResolve),
                )
                Text("×", color = Am.Caption, fontSize = 13.sp, modifier = Modifier.clickable(onClick = onDelete))
            }
        }
        Text(note.text, color = if (note.resolved) Am.Caption else Am.OnDark, fontSize = 12.sp)
    }
}

@Composable
private fun ChatBubble(message: MepChatMessage, isOwn: Boolean, partLabel: String?, onTapPart: (String) -> Unit) {
    val timeText = remember(message.createdAt) { SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(message.createdAt)) }
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = if (isOwn) Arrangement.End else Arrangement.Start,
    ) {
        Column(
            Modifier
                .fillMaxWidth(0.84f)
                .clip(RoundedCornerShape(10.dp))
                .background(if (isOwn) Am.Accent.copy(alpha = 0.2f) else Am.PanelInset)
                .padding(horizontal = 10.dp, vertical = 7.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text(message.authorName, color = if (isOwn) Am.Accent else Am.OnDark, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                    if (message.isHost) {
                        Text("HOST", color = Am.Accent, fontSize = 9.sp, fontWeight = FontWeight.Bold)
                    }
                }
                Text(timeText, color = Am.Caption, fontSize = 9.sp)
            }
            if (partLabel != null && message.mentionPartId != null) {
                Box(
                    Modifier
                        .clip(RoundedCornerShape(5.dp))
                        .background(Am.Accent.copy(alpha = 0.2f))
                        .clickable { onTapPart(message.mentionPartId) }
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                ) {
                    Text("@$partLabel", color = Am.Accent, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
                }
            }
            Text(message.text, color = Am.OnDark, fontSize = 12.sp, lineHeight = 16.sp)
        }
    }
}

@Composable
internal fun MepHostSetupBar(state: EditorState, modifier: Modifier = Modifier) {
    val mep = MepSession.projects[state.projectId] ?: return
    if (mep.published || state.inGroup) return
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    @Suppress("DEPRECATION")
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
    val repo = remember(state.store) { MepRepo(state.store) }
    val nearCut = MepRepo.hasCutNear(mep, state.timeMs)
    var publishing by remember { mutableStateOf(false) }
    Row(
        modifier
            .fillMaxWidth()
            .background(Am.Panel)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        SmallPill("✂ " + stringResource(R.string.mep_hub_cut_part), accent = true) {
            val total = maxOf(
                state.project.totalTime,
                state.project.layers.maxOfOrNull { it.endTime } ?: 0,
            )
            val updated = repo.cutPartAt(mep.repoId, state.timeMs, total)
            state.edit { s -> s.withoutBookmarks().withBookmarks(updated.parts.map { it.startMs }) }
            if (state.settings.vibration) {
                haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.TextHandleMove)
            }
        }
        SmallPill(stringResource(R.string.mep_hub_from_clips)) {
            val updated = repo.partsFromTimeline(mep.repoId, state.project)
            state.edit { s -> s.withoutBookmarks().withBookmarks(updated.parts.map { it.startMs }) }
            Toast.makeText(context, "${updated.parts.size} parts synced", Toast.LENGTH_SHORT).show()
        }
        if (nearCut) {
            Box(
                Modifier
                    .clip(RoundedCornerShape(7.dp))
                    .background(StatusRevision.copy(alpha = 0.22f))
                    .clickable {
                        val updated = repo.removeCutNear(mep.repoId, state.timeMs) ?: return@clickable
                        state.edit { s -> s.withoutBookmarks().withBookmarks(updated.parts.map { it.startMs }) }
                    }
                    .padding(horizontal = 9.dp, vertical = 5.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text("× " + stringResource(R.string.mep_hub_remove_cut), color = StatusRevision, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
            }
        } else if (mep.parts.isNotEmpty()) {
            SmallPill("Undo") {
                val updated = repo.undoLastCut(mep.repoId)
                state.edit { s -> s.withoutBookmarks().withBookmarks(updated.parts.map { it.startMs }) }
            }
        }
        Spacer(Modifier.weight(1f))
        Box(
            Modifier
                .clip(RoundedCornerShape(7.dp))
                .background(StatusApproved)
                .clickable(enabled = !publishing) {
                    publishing = true
                    scope.launch {
                        try {
                            val published = withContext(Dispatchers.IO) {
                                val base = repo.setPublished(mep.repoId, true, state.project)
                                MepP2pSync.hostPublishRoom(repo, base)
                            }
                            state.edit { s -> s.withoutBookmarks().withBookmarks(published.parts.map { it.startMs }) }
                            clipboard.setText(AnnotatedString(published.roomCode))
                            Toast.makeText(context, "Published • ${published.roomCode} copied", Toast.LENGTH_LONG).show()
                        } finally {
                            publishing = false
                        }
                    }
                }
                .padding(horizontal = 10.dp, vertical = 5.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                if (publishing) "Starting P2P…" else "${stringResource(R.string.mep_hub_publish_room)} (${mep.parts.size})",
                color = Color.Black,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun MepQrCard(content: String) {
    val matrix = remember(content) {
        runCatching {
            com.google.zxing.qrcode.QRCodeWriter().encode(content, com.google.zxing.BarcodeFormat.QR_CODE, 0, 0)
        }.getOrNull()
    }
    Box(
        Modifier
            .size(210.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(Color.White)
            .padding(12.dp),
        contentAlignment = Alignment.Center,
    ) {
        if (matrix != null) {
            androidx.compose.foundation.Canvas(Modifier.size(186.dp)) {
                val cols = matrix.width
                val rows = matrix.height
                val cellW = size.width / cols
                val cellH = size.height / rows
                for (y in 0 until rows) {
                    for (x in 0 until cols) {
                        if (matrix[x, y]) {
                            drawRect(
                                Color.Black,
                                androidx.compose.ui.geometry.Offset(x * cellW, y * cellH),
                                androidx.compose.ui.geometry.Size(cellW + 0.5f, cellH + 0.5f),
                            )
                        }
                    }
                }
            }
        } else {
            Text(content.take(24), color = Color.Black, fontSize = 11.sp)
        }
    }
}

@Composable
private fun MepTextInput(value: String, onValueChange: (String) -> Unit, placeholder: String) {
    Box(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(Am.PanelInset).padding(horizontal = 10.dp, vertical = 9.dp),
    ) {
        if (value.isEmpty()) Text(placeholder, color = Am.Caption, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = true,
            textStyle = TextStyle(color = Am.OnDark, fontSize = 13.sp).withUiFont(),
            cursorBrush = SolidColor(Am.Accent),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

private fun formatDeadlineLabel(deadlineAt: Long): String {
    val diffMs = deadlineAt - System.currentTimeMillis()
    if (diffMs <= 0L) return "⚠ Terlambat"
    val hours = diffMs / (60L * 60L * 1000L)
    return if (hours >= 24L) "⏳ ${hours / 24L}h lagi" else "⏳ ${hours.coerceAtLeast(1L)}j lagi"
}

@Composable
internal fun MepLayerCommentsDialog(state: EditorState) {
    val target = MepSession.layerCommentTarget ?: return
    if (target.masterProjectId != state.projectId) return
    val context = LocalContext.current
    val repo = remember(state.store) { MepRepo(state.store) }
    var project by remember(target.masterProjectId, MepSession.projects[target.masterProjectId]) {
        mutableStateOf(MepSession.projects[target.masterProjectId] ?: repo.findByMasterProject(target.masterProjectId))
    }
    val currentProject = project ?: run {
        MepSession.layerCommentTarget = null
        return
    }
    val identity = remember(repo) { repo.localIdentity() }
    val part = currentProject.part(target.partId) ?: currentProject.partAt(target.timeMs) ?: currentProject.parts.firstOrNull()
    val partId = part?.id ?: target.partId
    val canManagePolicy = identity.editorId == currentProject.hostId || (part?.assigneeId != null && part.assigneeId == identity.editorId)
    val canComment = currentProject.canCommentOn(partId, identity.editorId)
    val layerNotes = currentProject.notes.filter { it.layerId == target.layerId }
    var input by remember(target.layerId) { mutableStateOf("") }
    var pinTime by remember(target.layerId) { mutableStateOf(true) }

    fun update(next: MepProject) {
        project = next
        MepSession.bind(next, identity.editorId)
    }

    AppDialog(
        onDismissRequest = { MepSession.layerCommentTarget = null },
        onClose = { MepSession.layerCommentTarget = null },
        title = { Text("💬 ${target.layerLabel}") },
        containerColor = Am.Field,
        titleContentColor = Am.OnDark,
        textContentColor = Am.OnDark,
        text = {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    buildString {
                        append(part?.label ?: partId)
                        append(" • @")
                        append(MepRepo.formatTimeMs(target.timeMs))
                        if (part?.commentPolicy == MepCommentPolicy.HostOnly) append(" • 🔒 Hanya Host")
                    },
                    color = Am.Caption,
                    fontSize = 11.sp,
                )
                if (canManagePolicy && part != null) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(Am.PanelInset)
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text("Siapa boleh komentar?", color = Am.Caption, fontSize = 11.sp, fontWeight = FontWeight.Medium)
                        Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                            SmallPill("Semua", accent = part.commentPolicy == MepCommentPolicy.Everyone) {
                                val updated = repo.setPartCommentPolicy(currentProject.repoId, part.id, identity.editorId, MepCommentPolicy.Everyone)
                                update(updated)
                                MepP2pSync.broadcastCommentPolicy(updated, part.id, identity.editorId, MepCommentPolicy.Everyone)
                            }
                            SmallPill("Hanya Host", accent = part.commentPolicy == MepCommentPolicy.HostOnly) {
                                val updated = repo.setPartCommentPolicy(currentProject.repoId, part.id, identity.editorId, MepCommentPolicy.HostOnly)
                                update(updated)
                                MepP2pSync.broadcastCommentPolicy(updated, part.id, identity.editorId, MepCommentPolicy.HostOnly)
                            }
                        }
                    }
                }
                Column(
                    Modifier.fillMaxWidth().heightIn(max = 220.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (layerNotes.isEmpty()) {
                        Text("Belum ada komentar untuk layer ini.", color = Am.Caption, fontSize = 12.sp)
                    } else {
                        layerNotes.forEach { note ->
                            PartCommentCard(
                                note = note,
                                onSeek = {
                                    if (note.pinnedTime) {
                                        state.playing = false
                                        state.frame = state.scene.frameAt(note.timeMs)
                                        MepSession.layerCommentTarget = null
                                    }
                                },
                                onToggleResolve = {
                                    val updated = repo.resolveReviewNote(currentProject.repoId, note.id, !note.resolved)
                                    update(updated)
                                    updated.notes.firstOrNull { it.id == note.id }?.let { MepP2pSync.broadcastComment(updated, "resolve", it) }
                                },
                                onDelete = {
                                    val updated = repo.deleteReviewNote(currentProject.repoId, note.id)
                                    update(updated)
                                    MepP2pSync.broadcastComment(updated, "delete", note)
                                },
                            )
                        }
                    }
                }
                if (!canComment) {
                    Box(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(Am.PanelInset).padding(10.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("🔒 Pemilik part membatasi komentar hanya untuk Host.", color = Am.Caption, fontSize = 11.sp)
                    }
                } else {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Box(
                            Modifier
                                .clip(RoundedCornerShape(7.dp))
                                .background(if (pinTime) Am.Accent.copy(alpha = 0.2f) else Am.PanelInset)
                                .clickable { pinTime = !pinTime }
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                        ) {
                            Text(
                                "📍 @${MepRepo.formatTimeMs(target.timeMs)}",
                                color = if (pinTime) Am.Accent else Am.Caption,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Box(Modifier.weight(1f)) {
                            MepTextInput(input, { input = it }, "Tulis komentar untuk layer ini...")
                        }
                        SmallPill(stringResource(R.string.mep_hub_send), accent = true) {
                            if (input.isNotBlank()) {
                                runCatching {
                                    val updated = repo.addReviewNote(
                                        repoId = currentProject.repoId,
                                        partId = partId,
                                        timeMs = target.timeMs,
                                        authorId = identity.editorId,
                                        authorName = identity.displayName,
                                        text = input,
                                        pinnedTime = pinTime,
                                        layerId = target.layerId,
                                        layerLabel = target.layerLabel,
                                    )
                                    update(updated)
                                    updated.notes.firstOrNull()?.let { MepP2pSync.broadcastComment(updated, "add", it) }
                                    input = ""
                                }.onFailure { err ->
                                    Toast.makeText(context, err.message ?: "Tidak dapat mengirim komentar", Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            DialogPill(stringResource(R.string.action_close), primary = true, editor = true) {
                MepSession.layerCommentTarget = null
            }
        },
    )
}
