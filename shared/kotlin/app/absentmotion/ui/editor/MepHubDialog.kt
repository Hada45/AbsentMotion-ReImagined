package app.absentmotion.ui.editor

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.absentmotion.R
import app.absentmotion.editor.EditorState
import app.absentmotion.export.ExportResult
import app.absentmotion.export.formatBytes
import app.absentmotion.mep.MepCommit
import app.absentmotion.mep.MepNotification
import app.absentmotion.mep.MepPartSlot
import app.absentmotion.mep.MepPartStatus
import app.absentmotion.mep.MepPeerActivity
import app.absentmotion.mep.MepPeerPresence
import app.absentmotion.mep.MepPresenceHub
import app.absentmotion.mep.MepProject
import app.absentmotion.mep.MepRepo
import app.absentmotion.mep.MepReviewNote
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
    var project by remember(state.projectId) { mutableStateOf(repo.findByMasterProject(state.projectId)) }
    var activeTab by remember { mutableIntStateOf(0) }
    var commitTarget by remember { mutableStateOf<MepPartSlot?>(null) }
    var commitMessage by remember { mutableStateOf("") }
    var historyTarget by remember { mutableStateOf<MepPartSlot?>(null) }
    var noteInput by remember { mutableStateOf("") }
    var importTargetPartId by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    val activeRepoId = project?.repoId
    val peers by remember(activeRepoId) {
        if (activeRepoId != null) MepPresenceHub.peersFlow(activeRepoId)
        else kotlinx.coroutines.flow.MutableStateFlow(emptyList())
    }.collectAsState()
    val notifications by remember(activeRepoId) {
        if (activeRepoId != null) MepPresenceHub.notificationsFlow(activeRepoId)
        else kotlinx.coroutines.flow.MutableStateFlow(emptyList())
    }.collectAsState()

    LaunchedEffect(activeRepoId, identity) {
        val p = project ?: return@LaunchedEffect
        MepPresenceHub.updatePeer(
            p.repoId,
            MepPeerPresence(
                peerId = identity.editorId,
                displayName = identity.displayName,
                isHost = identity.editorId == p.hostId,
                activity = MepPeerActivity.Online,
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
                project = imported.first
                Toast.makeText(context, "Imported ${imported.second.partId} (${imported.second.message})", Toast.LENGTH_SHORT).show()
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

    if (commitTarget != null && project != null) {
        val target = commitTarget!!
        val p = project!!
        AppDialog(
            onDismissRequest = { commitTarget = null },
            onClose = { commitTarget = null },
            title = { Text("${stringResource(R.string.mep_hub_commit_title)} • ${target.label}") },
            containerColor = Am.Field,
            titleContentColor = Am.OnDark,
            textContentColor = Am.OnDark,
            text = {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        "${MepRepo.formatTimeRange(target.startMs, target.endMs)} • rev #${target.revisionCount + 1}",
                        color = Am.Caption,
                        fontSize = 12.sp,
                    )
                    MepTextInput(
                        value = commitMessage,
                        onValueChange = { commitMessage = it },
                        placeholder = stringResource(R.string.mep_hub_commit_hint),
                    )
                }
            },
            confirmButton = {
                DialogPill(stringResource(R.string.mep_hub_commit), primary = true, editor = true) {
                    val msg = commitMessage
                    commitTarget = null
                    commitMessage = ""
                    scope.launch {
                        busy = true
                        try {
                            val masterScene = state.project
                            val partScene = repo.extractPartScene(masterScene, target, p.spec)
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
                            project = repo.load(p.repoId)
                            Toast.makeText(context, "Committed ${target.label} (${commit.hash.take(8)})", Toast.LENGTH_SHORT).show()
                        } catch (t: Throwable) {
                            Toast.makeText(context, t.message ?: "Commit failed", Toast.LENGTH_LONG).show()
                        } finally {
                            busy = false
                        }
                    }
                }
            },
            dismissButton = {
                DialogPill(stringResource(R.string.cancel), primary = false, editor = true) { commitTarget = null }
            },
        )
    }

    if (historyTarget != null && project != null) {
        val target = historyTarget!!
        val p = project!!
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
                    Modifier.fillMaxWidth().heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (commits.isEmpty()) {
                        Text("No commits recorded for this part yet.", color = Am.Caption, fontSize = 13.sp)
                    } else {
                        commits.forEach { c ->
                            val diff = remember(c.hash) { repo.diffCommit(p.repoId, c) }
                            val isHead = c.hash == target.headCommit
                            CommitCard(
                                commit = c,
                                diffSummary = "+${diff.addedLayers} / -${diff.removedLayers} • ${diff.totalLayers} layers • ${formatBytes(diff.mediaBytes)}",
                                isHead = isHead,
                                onRollback = {
                                    project = repo.rollbackPart(p.repoId, target.id, c.hash)
                                    historyTarget = project?.part(target.id)
                                    Toast.makeText(context, "Rolled back ${target.label} to ${c.hash.take(8)}", Toast.LENGTH_SHORT).show()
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

    val onlineCount = peers.count { it.activity != MepPeerActivity.Offline }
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
                            .clickable { activeTab = 1; MepPresenceHub.markAllRead(project!!.repoId) }
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box(Modifier.size(8.dp).clip(CircleShape).background(StatusApproved))
                        Text("$onlineCount online", color = Am.OnDark, fontSize = 11.sp, fontWeight = FontWeight.Medium)
                        if (unreadCount > 0) {
                            Box(
                                Modifier.clip(CircleShape).background(Am.Accent).padding(horizontal = 5.dp, vertical = 1.dp),
                            ) {
                                Text("$unreadCount", color = Am.OnAccent, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                            }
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
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(R.string.mep_hub_setup_desc), color = Am.Caption, fontSize = 12.sp, lineHeight = 17.sp)
                    Box(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(Am.PanelInset).padding(12.dp),
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("Locked Project Specs", color = Am.OnDark, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                            Text(
                                "${state.project.width}×${state.project.height} • ${state.project.fps} fps • ${MepRepo.formatTimeMs(state.project.totalTime.coerceAtLeast(16_000))}",
                                color = Am.Accent,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                            )
                            val bmCount = state.project.bookmarks.size
                            Text(
                                if (bmCount > 0) "Auto-split parts from $bmCount timeline bookmark(s)" else "Auto-split into 4 equal Part slots (editable anytime)",
                                color = Am.Caption,
                                fontSize = 11.sp,
                            )
                        }
                    }
                    Text(stringResource(R.string.mep_hub_display_name), color = Am.Caption, fontSize = 12.sp)
                    MepTextInput(value = nameInput, onValueChange = { nameInput = it }, placeholder = "Host / Editor name")
                }
            } else {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(
                            Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(8.dp))
                                .background(Am.PanelInset)
                                .clickable {
                                    clipboard.setText(AnnotatedString(currentProject.roomCode))
                                    Toast.makeText(context, context.getString(R.string.mep_hub_room_copied), Toast.LENGTH_SHORT).show()
                                }
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                currentProject.roomCode,
                                color = Am.Accent,
                                fontSize = 12.sp,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text("COPY", color = Am.Caption, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
                        }
                        Box(
                            Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (currentProject.spec.locked) Am.PanelInset else Am.Button)
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                        ) {
                            Text(
                                "${currentProject.spec.width}×${currentProject.spec.height} ${currentProject.spec.fps}p" + if (currentProject.spec.locked) " 🔒" else "",
                                color = Am.OnDark,
                                fontSize = 11.sp,
                            )
                        }
                    }

                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        MepTabPill(stringResource(R.string.mep_hub_tab_parts) + " (${currentProject.parts.size})", activeTab == 0, Modifier.weight(1f)) { activeTab = 0 }
                        MepTabPill(
                            stringResource(R.string.mep_hub_tab_online) + if (unreadCount > 0) " ($unreadCount)" else " ($onlineCount)",
                            activeTab == 1,
                            Modifier.weight(1f),
                        ) {
                            activeTab = 1
                            MepPresenceHub.markAllRead(currentProject.repoId)
                        }
                        MepTabPill(stringResource(R.string.mep_hub_tab_notes), activeTab == 2, Modifier.weight(1f)) { activeTab = 2 }
                    }

                    Column(
                        Modifier.fillMaxWidth().heightIn(max = 390.dp).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        when (activeTab) {
                            0 -> {
                                Row(
                                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    SmallActionPill(stringResource(R.string.mep_hub_split_playhead)) {
                                        project = repo.splitPartAt(currentProject.repoId, state.timeMs)
                                    }
                                    SmallActionPill(stringResource(R.string.mep_hub_add_part)) {
                                        val lastEnd = currentProject.parts.maxOfOrNull { it.endMs } ?: 0
                                        project = repo.addPart(currentProject.repoId, "Part ${currentProject.parts.size + 1}", lastEnd, lastEnd + 8000)
                                    }
                                    SmallActionPill(stringResource(R.string.mep_hub_auto_merge), accent = true, enabled = !busy) {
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
                                                Toast.makeText(
                                                    context,
                                                    context.getString(R.string.mep_hub_merged_toast, report.mergedParts),
                                                    Toast.LENGTH_SHORT,
                                                ).show()
                                            } catch (t: Throwable) {
                                                Toast.makeText(context, t.message ?: "Merge failed", Toast.LENGTH_LONG).show()
                                            } finally {
                                                busy = false
                                            }
                                        }
                                    }
                                    SmallActionPill(stringResource(R.string.mep_hub_import_part), enabled = !busy) {
                                        importTargetPartId = null
                                        importPicker.launch()
                                    }
                                }

                                currentProject.parts.forEach { part ->
                                    PartSlotCard(
                                        part = part,
                                        enabled = !busy,
                                        onEdit = {
                                            if (state.inGroup) state.leaveGroups()
                                            val (updatedMaster, containerId) = repo.ensurePartContainer(state.project, part, currentProject.spec)
                                            state.edit { updatedMaster }
                                            project = repo.claimPart(currentProject.repoId, part.id, identity.editorId, identity.displayName)
                                            state.playing = false
                                            state.frame = state.scene.frameAt(part.startMs)
                                            state.enterGroup(containerId)
                                            onDismiss()
                                        },
                                        onCommit = {
                                            commitMessage = "v${part.revisionCount + 1}: "
                                            commitTarget = part
                                        },
                                        onHistory = { historyTarget = part },
                                        onApprove = {
                                            if (part.headCommit != null) {
                                                project = repo.approvePart(currentProject.repoId, part.id)
                                            }
                                        },
                                        onExport = {
                                            if (part.headCommit == null) {
                                                Toast.makeText(context, "Commit this part first before exporting", Toast.LENGTH_SHORT).show()
                                            } else {
                                                scope.launch {
                                                    busy = true
                                                    try {
                                                        val outFile = withContext(Dispatchers.IO) {
                                                            val dir = stagedExportDir(context) ?: File(context.cacheDir, "mep-export")
                                                            dir.mkdirs()
                                                            val safeTitle = MepRepo.safeFileName("${currentProject.title}_${part.id}")
                                                            val target = File(dir, "$safeTitle.abspart")
                                                            repo.exportPartPackage(currentProject.repoId, part.id, part.headCommit, target)
                                                        }
                                                        val uri = stagedExportUri(context, outFile)
                                                        shareExport(context, ExportResult(listOf(uri), "application/zip", outFile.name))
                                                    } catch (t: Throwable) {
                                                        Toast.makeText(context, t.message ?: "Export failed", Toast.LENGTH_LONG).show()
                                                    } finally {
                                                        busy = false
                                                    }
                                                }
                                            }
                                        },
                                        onImportInto = {
                                            importTargetPartId = part.id
                                            importPicker.launch()
                                        },
                                    )
                                }
                            }

                            1 -> {
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Box(Modifier.weight(1f)) {
                                        MepTextInput(value = nameInput, onValueChange = { nameInput = it }, placeholder = stringResource(R.string.mep_hub_display_name))
                                    }
                                    SmallActionPill("Save", accent = true) {
                                        identity = repo.setDisplayName(nameInput)
                                        MepPresenceHub.updatePeer(
                                            currentProject.repoId,
                                            MepPeerPresence(
                                                peerId = identity.editorId,
                                                displayName = identity.displayName,
                                                isHost = identity.editorId == currentProject.hostId,
                                                activity = MepPeerActivity.Online,
                                                lastSeenMs = System.currentTimeMillis(),
                                            ),
                                            notifyOnline = false,
                                        )
                                        Toast.makeText(context, "Editor name updated", Toast.LENGTH_SHORT).show()
                                    }
                                }
                                Text(stringResource(R.string.mep_hub_online_editors), color = Am.OnDark, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                                peers.forEach { peer ->
                                    PeerRow(peer, currentProject)
                                }
                                Box(
                                    Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(Am.PanelInset).padding(10.dp),
                                ) {
                                    Text(stringResource(R.string.mep_hub_p2p_phase2_hint), color = Am.Caption, fontSize = 11.sp, lineHeight = 15.sp)
                                }
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    Text(stringResource(R.string.mep_hub_notifications), color = Am.OnDark, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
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
                                    Text("No recent activity yet.", color = Am.Caption, fontSize = 12.sp)
                                } else {
                                    notifications.take(20).forEach { notif ->
                                        NotificationRow(notif)
                                    }
                                }
                            }

                            2 -> {
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(Am.PanelInset)
                                        .padding(horizontal = 12.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(stringResource(R.string.mep_hub_spec_lock), color = Am.OnDark, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                                        Text(
                                            "${currentProject.spec.width}×${currentProject.spec.height} @ ${currentProject.spec.fps} fps • Cache ${formatBytes(repo.blobStore(currentProject.repoId).totalBytes())}",
                                            color = Am.Caption,
                                            fontSize = 11.sp,
                                        )
                                    }
                                    Switch(
                                        checked = currentProject.spec.locked,
                                        onCheckedChange = { locked ->
                                            project = repo.setSpecLocked(currentProject.repoId, locked)
                                        },
                                        colors = SwitchDefaults.colors(checkedThumbColor = Am.OnAccent, checkedTrackColor = Am.Accent),
                                    )
                                }

                                Text(stringResource(R.string.mep_hub_review_notes), color = Am.OnDark, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Box(Modifier.weight(1f)) {
                                        MepTextInput(value = noteInput, onValueChange = { noteInput = it }, placeholder = stringResource(R.string.mep_hub_add_note_hint))
                                    }
                                    SmallActionPill("Add", accent = true) {
                                        if (noteInput.isNotBlank()) {
                                            val partId = currentProject.parts.firstOrNull { state.timeMs in it.startMs..it.endMs }?.id
                                                ?: currentProject.parts.firstOrNull()?.id ?: "part-01"
                                            project = repo.addReviewNote(currentProject.repoId, partId, state.timeMs, identity.editorId, identity.displayName, noteInput)
                                            noteInput = ""
                                        }
                                    }
                                }
                                if (currentProject.notes.isEmpty()) {
                                    Text("No timestamped notes yet. Seek to any frame and add feedback.", color = Am.Caption, fontSize = 12.sp)
                                } else {
                                    currentProject.notes.forEach { note ->
                                        ReviewNoteRow(
                                            note = note,
                                            partLabel = currentProject.part(note.partId)?.label ?: note.partId,
                                            onSeek = {
                                                state.playing = false
                                                if (state.inGroup) state.leaveGroups()
                                                state.frame = state.scene.frameAt(note.timeMs)
                                                onDismiss()
                                            },
                                            onToggleResolve = {
                                                project = repo.resolveReviewNote(currentProject.repoId, note.id, !note.resolved)
                                            },
                                        )
                                    }
                                }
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
                    val marks = created.parts.map { it.startMs }
                    if (marks.isNotEmpty()) state.edit { it.withBookmarks(marks) }
                    project = created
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
private fun MepTabPill(label: String, selected: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Box(
        modifier
            .clip(RoundedCornerShape(8.dp))
            .background(if (selected) Am.Accent else Am.PanelInset)
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            color = if (selected) Am.OnAccent else Am.OnDark,
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun SmallActionPill(label: String, accent: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
    Box(
        Modifier
            .clip(RoundedCornerShape(7.dp))
            .background(if (accent) Am.Accent else Am.Button)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            color = if (accent) Am.OnAccent else Am.OnDark,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
        )
    }
}

@Composable
private fun PartSlotCard(
    part: MepPartSlot,
    enabled: Boolean,
    onEdit: () -> Unit,
    onCommit: () -> Unit,
    onHistory: () -> Unit,
    onApprove: () -> Unit,
    onExport: () -> Unit,
    onImportInto: () -> Unit,
) {
    val statusColor = when (part.status) {
        MepPartStatus.Open -> StatusOpen
        MepPartStatus.Claimed -> StatusClaimed
        MepPartStatus.Submitted -> StatusSubmitted
        MepPartStatus.Revision -> StatusRevision
        MepPartStatus.Approved -> StatusApproved
    }
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(Am.PanelInset)
            .border(1.dp, statusColor.copy(alpha = 0.35f), RoundedCornerShape(10.dp))
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(part.label, color = Am.OnDark, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    buildString {
                        append(MepRepo.formatTimeRange(part.startMs, part.endMs))
                        part.assigneeName?.let { append(" • ").append(it) }
                        if (part.revisionCount > 0) append(" • v${part.revisionCount}")
                        part.headCommit?.let { append(" (").append(it.take(6)).append(")") }
                    },
                    color = Am.Caption,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Box(
                Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(statusColor.copy(alpha = 0.18f))
                    .padding(horizontal = 8.dp, vertical = 3.dp),
            ) {
                Text(part.status.name, color = statusColor, fontSize = 10.sp, fontWeight = FontWeight.Bold)
            }
        }
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            SmallActionPill(stringResource(R.string.mep_hub_edit_part), accent = true, enabled = enabled, onClick = onEdit)
            SmallActionPill(stringResource(R.string.mep_hub_commit), enabled = enabled, onClick = onCommit)
            SmallActionPill(stringResource(R.string.mep_hub_history), enabled = enabled, onClick = onHistory)
            if (part.headCommit != null && part.status != MepPartStatus.Approved) {
                SmallActionPill(stringResource(R.string.mep_hub_approve), enabled = enabled, onClick = onApprove)
            }
            SmallActionPill(stringResource(R.string.mep_hub_export_part), enabled = enabled, onClick = onExport)
            SmallActionPill("Import", enabled = enabled, onClick = onImportInto)
        }
    }
}

@Composable
private fun CommitCard(commit: MepCommit, diffSummary: String, isHead: Boolean, onRollback: () -> Unit) {
    val timeText = remember(commit.createdAt) {
        SimpleDateFormat("HH:mm, dd MMM", Locale.getDefault()).format(Date(commit.createdAt))
    }
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(Am.PanelInset).padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text(commit.message, color = Am.OnDark, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (isHead) {
                Text("HEAD", color = StatusApproved, fontSize = 10.sp, fontWeight = FontWeight.Bold)
            } else {
                SmallActionPill(stringResource(R.string.mep_hub_rollback), onClick = onRollback)
            }
        }
        Text("${commit.authorName} • ${commit.hash.take(8)} • $timeText", color = Am.Caption, fontSize = 11.sp)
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
        Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(Am.PanelInset).padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(Modifier.size(9.dp).clip(CircleShape).background(dot))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(peer.displayName, color = Am.OnDark, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                if (peer.isHost) {
                    Text("HOST", color = Am.Accent, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                }
            }
            Text(statusText, color = Am.Caption, fontSize = 11.sp)
        }
    }
}

@Composable
private fun NotificationRow(notif: MepNotification) {
    val timeText = remember(notif.timestamp) {
        SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(notif.timestamp))
    }
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(Am.PanelInset).padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (notif.unread) {
            Box(Modifier.size(7.dp).clip(CircleShape).background(Am.Accent))
        }
        Column(Modifier.weight(1f)) {
            Text(notif.title, color = Am.OnDark, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            Text(notif.detail, color = Am.Caption, fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        Text(timeText, color = Am.Caption, fontSize = 10.sp)
    }
}

@Composable
private fun ReviewNoteRow(note: MepReviewNote, partLabel: String, onSeek: () -> Unit, onToggleResolve: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(Am.PanelInset)
            .clickable(onClick = onSeek)
            .padding(10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                "${MepRepo.formatTimeMs(note.timeMs)} • $partLabel • ${note.authorName}",
                color = if (note.resolved) Am.Caption else Am.Accent,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Text(note.text, color = if (note.resolved) Am.Caption else Am.OnDark, fontSize = 12.sp)
        }
        SmallActionPill(if (note.resolved) "Done" else "Resolve", accent = !note.resolved, onClick = onToggleResolve)
    }
}

@Composable
private fun MepTextInput(value: String, onValueChange: (String) -> Unit, placeholder: String) {
    Box(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(Am.PanelInset)
            .padding(horizontal = 10.dp, vertical = 9.dp),
    ) {
        if (value.isEmpty()) {
            Text(placeholder, color = Am.Caption, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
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
