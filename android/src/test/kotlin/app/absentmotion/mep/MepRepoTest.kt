package app.absentmotion.mep

import app.absentmotion.model.Layer
import app.absentmotion.model.MediaDeclaration
import app.absentmotion.model.Scene
import app.absentmotion.model.XmlNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class MepRepoTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun emptyScene(width: Int = 1920, height: Int = 1080, fps: Int = 60, totalTime: Int = 24_000, title: String = "AMV Collab"): Scene =
        Scene(
            XmlNode(
                "scene",
                linkedMapOf(
                    "title" to title,
                    "width" to "$width",
                    "height" to "$height",
                    "exportWidth" to "$width",
                    "exportHeight" to "$height",
                    "fps" to "$fps",
                    "bgcolor" to "#ff000000",
                    "totalTime" to "$totalTime",
                ),
            ),
        )

    private fun shapeLayer(id: Long, label: String, startMs: Int, endMs: Int, mediaUri: String? = null): Layer {
        val attrs = linkedMapOf(
            "id" to "$id",
            "label" to label,
            "startTime" to "$startMs",
            "endTime" to "$endMs",
            "fillType" to if (mediaUri != null) "media" else "color",
            "s" to ".rect",
        )
        if (mediaUri != null) attrs["fillImage"] = mediaUri
        return Layer(XmlNode("shape", attrs))
    }

    @Test
    fun createFromProjectSplitsBookmarksAndLocksSpec() {
        val repo = MepRepo(temp.newFolder("mep"))
        val scene = emptyScene(totalTime = 20_000).withBookmarks(listOf(6_000, 13_000))
        val project = repo.createFromProject("p100", scene, hostName = "Hada")

        assertTrue(project.roomCode.startsWith("AM-MEP-"))
        assertTrue(project.spec.locked)
        assertEquals(1920, project.spec.width)
        assertEquals(1080, project.spec.height)
        assertEquals(60, project.spec.fps)
        assertEquals(3, project.parts.size)
        assertEquals(0 to 6_000, project.parts[0].startMs to project.parts[0].endMs)
        assertEquals(6_000 to 13_000, project.parts[1].startMs to project.parts[1].endMs)
        assertEquals(13_000 to 20_000, project.parts[2].startMs to project.parts[2].endMs)
        assertEquals(1, MepPresenceHub.onlinePeers(project.repoId).size)
        assertEquals("Hada", MepPresenceHub.onlinePeers(project.repoId).first().displayName)
    }

    @Test
    fun commitDeduplicatesMediaAndEnforcesSpecLock() {
        val repo = MepRepo(temp.newFolder("mep2"))
        val project = repo.createFromProject("p200", emptyScene())
        val clip = File(temp.root, "anime_clip.mp4").apply { writeBytes("fake-video-payload-123456".toByteArray()) }
        val clipUri = clip.toURI().toString()

        val part1Scene = emptyScene(totalTime = 6_000)
            .withMedia(MediaDeclaration(XmlNode("media", mapOf("uri" to clipUri))))
            .add(shapeLayer(10L, "Clip A", 0, 6_000, clipUri))
        val part2Scene = emptyScene(totalTime = 6_000)
            .withMedia(MediaDeclaration(XmlNode("media", mapOf("uri" to clipUri))))
            .add(shapeLayer(10L, "Clip B", 0, 6_000, clipUri))

        val c1 = repo.commitPart(project.repoId, "part-01", part1Scene, "ed1", "Alice", "v1 clip")
        val c2 = repo.commitPart(project.repoId, "part-02", part2Scene, "ed2", "Bob", "v1 clip")

        assertEquals(1, c1.blobs.size)
        assertEquals(1, c2.blobs.size)
        assertEquals(c1.blobs[0].hash, c2.blobs[0].hash)
        assertTrue(repo.blobStore(project.repoId).verify(c1.blobs[0].hash))

        val badSpecScene = emptyScene(width = 1080, height = 1080, fps = 30, totalTime = 6_000)
        try {
            repo.commitPart(project.repoId, "part-03", badSpecScene, "ed3", "Charlie", "wrong spec")
            fail("Expected MepSpecMismatchException")
        } catch (expected: MepSpecMismatchException) {
            assertEquals(1920, expected.expected.width)
            assertEquals(30, expected.actualFps)
        }
    }

    @Test
    fun zeroConflictAutoMergePreservesHostLayersAndMergesParts() {
        val repo = MepRepo(temp.newFolder("mep3"))
        val audioLayer = Layer(XmlNode("audio", linkedMapOf("id" to "1", "label" to "Master Song", "startTime" to "0", "endTime" to "16000")))
        val watermark = shapeLayer(2L, "Host Watermark", 0, 16_000)
        val master = emptyScene(totalTime = 16_000).add(audioLayer).add(watermark)
        val project = repo.createFromProject("p300", master, partRanges = listOf(0 to 8_000, 8_000 to 16_000))

        val img = File(temp.root, "frame.png").apply { writeBytes(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)) }
        val p1 = emptyScene(totalTime = 8_000)
            .withMedia(MediaDeclaration(XmlNode("media", mapOf("uri" to img.toURI().toString()))))
            .add(shapeLayer(100L, "Part1 Clip", 0, 8_000, img.toURI().toString()))
        val p2 = emptyScene(totalTime = 8_000)
            .add(shapeLayer(100L, "Part2 Shape", 0, 8_000))

        repo.commitPart(project.repoId, "part-01", p1, "ed1", "Alice", "p1 done")
        repo.commitPart(project.repoId, "part-02", p2, "ed2", "Bob", "p2 done")

        val mediaOut = temp.newFolder("master-media")
        val report = repo.autoMergeIntoMaster(project.repoId, master, mediaOut)

        assertEquals(2, report.mergedParts)
        assertEquals(0, report.skippedParts)
        assertEquals(1, report.copiedBlobs)
        val mergedLayers = report.updatedScene.layers
        assertTrue(mergedLayers.any { it.label == "Master Song" })
        assertTrue(mergedLayers.any { it.label == "Host Watermark" })
        val part1Layers = mergedLayers.filter { it.node[MEP_PART_ATTR] == "part-01" }
        val part2Layers = mergedLayers.filter { it.node[MEP_PART_ATTR] == "part-02" }
        assertEquals(1, part1Layers.size)
        assertEquals(1, part2Layers.size)
        // Merged as flat native layers (not wrapped inside embedScene groups)
        assertFalse(part1Layers.first().kind == "embedScene")
        assertFalse(part2Layers.first().kind == "embedScene")
        assertEquals(0, part1Layers.first().startTime)
        assertEquals(8_000, part1Layers.first().endTime)
        assertEquals(8_000, part2Layers.first().startTime)
        assertEquals(16_000, part2Layers.first().endTime)
        val mergedUri = part1Layers.first().node["fillImage"]!!
        assertTrue(mergedUri.startsWith("file:"))
        assertFalse(mergedUri.startsWith(MEP_BLOB_SCHEME))
    }

    @Test
    fun rollbackRestoresEarlierRevision() {
        var clock = 1000L
        val repo = MepRepo(temp.newFolder("mep4"), now = { clock += 1000L; clock })
        val master = emptyScene(totalTime = 16_000)
        val project = repo.createFromProject("p400", master, partRanges = listOf(0 to 8_000, 8_000 to 16_000))

        val v1Scene = emptyScene(totalTime = 8_000).add(shapeLayer(10L, "Base", 0, 8_000))
        val v2Scene = v1Scene.add(shapeLayer(11L, "Overlay 1", 0, 4_000)).add(shapeLayer(12L, "Overlay 2", 4_000, 8_000))

        val c1 = repo.commitPart(project.repoId, "part-01", v1Scene, "ed1", "Alice", "v1 base")
        val c2 = repo.commitPart(project.repoId, "part-01", v2Scene, "ed1", "Alice", "v2 overlays")

        val diff = repo.diffCommit(project.repoId, c2)
        assertEquals(2, diff.addedLayers)
        assertEquals(0, diff.removedLayers)
        assertEquals(3, diff.totalLayers)

        repo.rollbackPart(project.repoId, "part-01", c1.hash)
        val merged = repo.autoMergeIntoMaster(project.repoId, master, temp.newFolder("m4-media"))
        val p1Merged = merged.updatedScene.layers.filter { it.node[MEP_PART_ATTR] == "part-01" }
        assertEquals(1, p1Merged.size)
        assertEquals("Base", p1Merged.first().label)
    }

    @Test
    fun exportAndImportAbsPartRoundTrip() {
        val senderRepo = MepRepo(temp.newFolder("mep-sender"))
        val hostRepo = MepRepo(temp.newFolder("mep-host"))

        val senderProject = senderRepo.createFromProject("p500", emptyScene(totalTime = 16_000), partRanges = listOf(0 to 8_000, 8_000 to 16_000))
        val hostProject = hostRepo.createFromProject("p501", emptyScene(totalTime = 16_000), partRanges = listOf(0 to 8_000, 8_000 to 16_000))

        val clip = File(temp.root, "part1_src.mp4").apply { writeBytes("binary-clip-content-xyz".toByteArray()) }
        val partScene = emptyScene(totalTime = 8_000)
            .withMedia(MediaDeclaration(XmlNode("media", mapOf("uri" to clip.toURI().toString()))))
            .add(shapeLayer(50L, "Synced Clip", 0, 8_000, clip.toURI().toString()))
        val commit = senderRepo.commitPart(senderProject.repoId, "part-01", partScene, "ed-alice", "Alice", "final export")

        val pkg = File(temp.root, "part01.abspart")
        senderRepo.exportPartPackage(senderProject.repoId, "part-01", commit.hash, pkg)
        assertTrue(pkg.isFile && pkg.length() > 0)

        val (updatedHost, importedCommit) = hostRepo.importPartPackage(hostProject.repoId, pkg, targetPartId = "part-01")
        assertEquals(MepPartStatus.Submitted, updatedHost.part("part-01")!!.status)
        assertEquals("Alice", importedCommit.authorName)
        assertEquals(1, importedCommit.blobs.size)
        assertTrue(hostRepo.blobStore(hostProject.repoId).verify(importedCommit.blobs.first().hash))

        val merged = hostRepo.autoMergeIntoMaster(hostProject.repoId, emptyScene(totalTime = 16_000), temp.newFolder("host-media"))
        assertEquals(1, merged.mergedParts)
        assertEquals(1, merged.copiedBlobs)
    }

    @Test
    fun presenceHubTracksOnlineEditorsAndNotifications() {
        val repoId = "mep-presence-test"
        MepPresenceHub.clear(repoId)
        MepPresenceHub.updatePeer(repoId, MepPeerPresence("host", "Hada", isHost = true, activity = MepPeerActivity.Online), notifyOnline = false)
        MepPresenceHub.updatePeer(repoId, MepPeerPresence("ed2", "Rina", isHost = false, activity = MepPeerActivity.Editing, activePartId = "part-02"), notifyOnline = true)

        assertEquals(2, MepPresenceHub.onlinePeers(repoId).size)
        assertEquals(1, MepPresenceHub.unreadCount(repoId))
        assertTrue(MepPresenceHub.notificationsFlow(repoId).value.first().title.contains("Rina"))

        MepPresenceHub.markPeerOffline(repoId, "ed2")
        assertEquals(1, MepPresenceHub.onlinePeers(repoId).size)

        MepPresenceHub.markAllRead(repoId)
        assertEquals(0, MepPresenceHub.unreadCount(repoId))
        MepPresenceHub.clear(repoId)
    }

    @Test
    fun setPartDurationCascadesAndFindByRoomCodeWorks() {
        val repo = MepRepo(temp.newFolder("mep-dur"))
        val ranges = MepRepo.rangesFromDurationsSec(listOf(5, 6, 7))
        val project = repo.createFromProject("p600", emptyScene(totalTime = 18_000), partRanges = ranges, customRoomCode = "AM-MEP-TEST-1234")

        val found = repo.findByRoomCode("am-mep-test-1234")
        assertNotNull(found)
        assertEquals(project.repoId, found!!.repoId)

        val resized = repo.setPartDurationSec(project.repoId, "part-01", 10)
        assertEquals(0 to 10_000, resized.parts[0].startMs to resized.parts[0].endMs)
        assertEquals(10_000 to 16_000, resized.parts[1].startMs to resized.parts[1].endMs)
        assertEquals(16_000 to 23_000, resized.parts[2].startMs to resized.parts[2].endMs)
    }

    @Test
    fun hostTimelineCutterAndPartsFromAudioClips() {
        val repo = MepRepo(temp.newFolder("mep-cut"))
        val base = emptyScene(totalTime = 20_000)
        val draft = repo.createFromProject("p700", base, hostName = "Hada", partRanges = emptyList(), published = false)
        assertFalse(draft.published)
        assertEquals(0, draft.parts.size)

        val cut1 = repo.cutPartAt(draft.repoId, 5_000, 20_000)
        assertEquals(2, cut1.parts.size)
        assertEquals(0 to 5_000, cut1.parts[0].startMs to cut1.parts[0].endMs)
        assertEquals(5_000 to 20_000, cut1.parts[1].startMs to cut1.parts[1].endMs)

        val cut2 = repo.cutPartAt(draft.repoId, 12_000, 20_000)
        assertEquals(3, cut2.parts.size)
        assertEquals(5_000 to 12_000, cut2.parts[1].startMs to cut2.parts[1].endMs)
        assertEquals(12_000 to 20_000, cut2.parts[2].startMs to cut2.parts[2].endMs)

        val undone = repo.undoLastCut(draft.repoId)
        assertEquals(2, undone.parts.size)
        assertEquals(5_000 to 20_000, undone.parts[1].startMs to undone.parts[1].endMs)

        val audioScene = base
            .add(Layer(XmlNode("audio", linkedMapOf("id" to "1", "label" to "Song.mp3", "startTime" to "0", "endTime" to "4200"))))
            .add(Layer(XmlNode("audio", linkedMapOf("id" to "2", "label" to "Song.mp3", "startTime" to "4200", "endTime" to "10500"))))
            .add(Layer(XmlNode("audio", linkedMapOf("id" to "3", "label" to "Song.mp3", "startTime" to "10500", "endTime" to "18000"))))
        val fromClips = repo.partsFromTimeline(draft.repoId, audioScene)
        assertEquals(3, fromClips.parts.size)
        assertEquals(0 to 4_200, fromClips.parts[0].startMs to fromClips.parts[0].endMs)
        assertEquals(4_200 to 10_500, fromClips.parts[1].startMs to fromClips.parts[1].endMs)
        assertEquals(10_500 to 18_000, fromClips.parts[2].startMs to fromClips.parts[2].endMs)
        assertEquals("Song.mp3", fromClips.spec.masterAudioName)

        val published = repo.setPublished(draft.repoId, true, audioScene)
        assertTrue(published.published)
        assertEquals(3, published.parts.size)
    }

    @Test
    fun removeCutNearMergesAdjacentParts() {
        val repo = MepRepo(temp.newFolder("mep-rmcut"))
        val ranges = MepRepo.rangesFromDurationsSec(listOf(4, 5, 6))
        val project = repo.createFromProject("p800", emptyScene(totalTime = 15_000), partRanges = ranges, published = false)
        assertTrue(MepRepo.hasCutNear(project, 4_200))
        assertFalse(MepRepo.hasCutNear(project, 6_500))

        val merged = repo.removeCutNear(project.repoId, 4_200)
        assertNotNull(merged)
        assertEquals(2, merged!!.parts.size)
        assertEquals(0 to 9_000, merged.parts[0].startMs to merged.parts[0].endMs)
        assertEquals(9_000 to 15_000, merged.parts[1].startMs to merged.parts[1].endMs)
        assertEquals("Part 1", merged.parts[0].label)
        assertEquals("Part 2", merged.parts[1].label)
    }

    @Test
    fun partCommentsAndRoomChatPersist() {
        val repo = MepRepo(temp.newFolder("mep-chat"))
        val ranges = MepRepo.rangesFromDurationsSec(listOf(6, 6))
        val project = repo.createFromProject("p900", emptyScene(totalTime = 12_000), hostName = "Hada", partRanges = ranges)

        val commented = repo.addReviewNote(project.repoId, "part-02", 7_500, "ed2", "Rina", "Transisi masuk mantap!", pinnedTime = true)
        assertEquals(1, commented.notes.size)
        assertEquals("part-02", commented.notes.first().partId)
        assertTrue(commented.notes.first().pinnedTime)

        val chatted = repo.sendChatMessage(project.repoId, project.hostId, "Hada", "Gas part 2 ya!", mentionPartId = "part-02")
        assertEquals(1, chatted.chat.size)
        assertTrue(chatted.chat.first().isHost)
        assertEquals("part-02", chatted.chat.first().mentionPartId)

        val reloaded = repo.load(project.repoId)!!
        assertEquals(1, reloaded.notes.size)
        assertEquals(1, reloaded.chat.size)

        val deleted = repo.deleteReviewNote(project.repoId, reloaded.notes.first().id)
        assertEquals(0, deleted.notes.size)
    }

    @Test
    fun autoMergePicksHeadCommitAfterApprovalAndTracksOutdatedParts() {
        val repo = MepRepo(temp.newFolder("mep-live-merge"))
        val mediaDir = temp.newFolder("mep-live-media")
        val master = emptyScene(totalTime = 12_000)
        val project = repo.createFromProject(
            "p950",
            master,
            hostName = "Host",
            partRanges = MepRepo.rangesFromDurationsSec(listOf(6, 6)),
        )

        val v1Scene = emptyScene(totalTime = 6_000)
            .add(Layer(XmlNode("shape", linkedMapOf("id" to "10", "label" to "OldShape", "startTime" to "0", "endTime" to "2000"))))
        val c1 = repo.commitPart(project.repoId, "part-01", v1Scene, "ed2", "Guest", "v1 old")
        val approved = repo.approvePart(project.repoId, "part-01")
        assertEquals(MepPartStatus.Approved, approved.part("part-01")?.status)
        assertEquals(c1.hash, approved.part("part-01")?.approvedCommit)

        // Newer commit v2 arrives after v1 was already approved
        val v2Scene = emptyScene(totalTime = 6_000)
            .add(Layer(XmlNode("shape", linkedMapOf("id" to "11", "label" to "BirdLayer", "startTime" to "300", "endTime" to "2300"))))
        val c2 = repo.commitPart(project.repoId, "part-01", v2Scene, "ed2", "Guest", "v2 bird")
        val afterV2 = repo.load(project.repoId)!!
        assertEquals(MepPartStatus.Submitted, afterV2.part("part-01")?.status)
        assertEquals(c1.hash, afterV2.part("part-01")?.approvedCommit)
        assertEquals(c2.hash, afterV2.part("part-01")?.headCommit)

        // outdatedPartIds sees part-01 unmerged and respects excludePartId
        assertEquals(setOf("part-01"), repo.outdatedPartIds(project.repoId, master))
        assertEquals(emptySet<String>(), repo.outdatedPartIds(project.repoId, master, excludePartId = "part-01"))

        // autoMergeIntoMaster (onlyApproved = false) must pick headCommit (v2 BirdLayer), not stale approvedCommit (v1)
        val report = repo.autoMergeIntoMaster(
            repoId = project.repoId,
            masterScene = master,
            targetMediaDir = mediaDir,
            onlyApproved = false,
            partIds = setOf("part-01"),
        )
        assertEquals(1, report.mergedParts)
        val flatP1 = report.updatedScene.layers.filter { it.node[MEP_PART_ATTR] == "part-01" }
        assertEquals(1, flatP1.size)
        assertEquals(c2.hash, flatP1.first().node[MEP_COMMIT_ATTR])
        assertEquals("BirdLayer", flatP1.first().label)
        assertFalse("Did not expect stale OldShape in merged flat layers", flatP1.any { it.label == "OldShape" })

        // Once merged with latest commit hash, outdatedPartIds returns empty
        assertEquals(emptySet<String>(), repo.outdatedPartIds(project.repoId, report.updatedScene))

        // Visual hide/show toggle per part
        val hiddenScene = MepRepo.setPartVisualHidden(report.updatedScene, "part-01", true)
        assertTrue(MepRepo.isPartVisuallyHidden(hiddenScene, "part-01"))
        val shownScene = MepRepo.setPartVisualHidden(hiddenScene, "part-01", false)
        assertFalse(MepRepo.isPartVisuallyHidden(shownScene, "part-01"))

        // Pending sync info computes byte size & layer count accurately
        val pendingInfo = repo.computePendingSyncInfo(project.repoId, "part-01", master)
        assertNotNull(pendingInfo)
        assertEquals(1, pendingInfo!!.layerCount)
        assertEquals(1, pendingInfo.deltaLayers)
        assertEquals("v2 bird", pendingInfo.message)

        // onlyApproved = true still merges the approved snapshot (v1 OldShape)
        val approvedOnly = repo.autoMergeIntoMaster(
            repoId = project.repoId,
            masterScene = master,
            targetMediaDir = mediaDir,
            onlyApproved = true,
        )
        val approvedFlat = approvedOnly.updatedScene.layers.filter { it.node[MEP_PART_ATTR] == "part-01" }
        assertEquals(1, approvedFlat.size)
        assertEquals(c1.hash, approvedFlat.first().node[MEP_COMMIT_ATTR])
        assertEquals("OldShape", approvedFlat.first().label)
    }

    @Test
    fun liveCloudSyncRoundTripAndWebSocketDelivery() {
        if (System.getProperty("mep.liveCloud") != "true") return
        val repoA = MepRepo(temp.newFolder("cloud-host"))
        val repoB = MepRepo(temp.newFolder("cloud-guest"))
        repoA.setDisplayName("HostPC")
        repoB.setDisplayName("GuestHP")

        val master = emptyScene(totalTime = 10_000)
        val projA = repoA.createFromProject(
            "p-cloud-host",
            master,
            hostName = "HostPC",
            partRanges = MepRepo.rangesFromDurationsSec(listOf(5, 5)),
            published = true,
        )

        val pub = kotlinx.coroutines.runBlocking { MepCloudSync.publishRoom(repoA, projA) }
        assertTrue("publishRoom failed: ${pub.exceptionOrNull()}", pub.isSuccess)

        // Lookup by short Room Code ONLY
        val snap = kotlinx.coroutines.runBlocking { MepCloudSync.lookupRoom(projA.roomCode) }.getOrThrow()
        assertEquals(projA.roomCode, snap.roomCode)
        assertEquals(2, snap.manifest.parts.size)

        val projB = repoB.saveJoinedRemoteProject(snap.manifest, "p-cloud-guest", snap.roomSecret, "", "")

        // Connect Host WebSocket to Cloudflare Durable Object
        MepCloudSync.ensureConnected(repoA, projA)
        Thread.sleep(2500)
        assertTrue("WebSocket did not connect", MepCloudSync.connected.value)

        // Guest commits a 700 KB binary media blob (2 chunks) and pushes with progress
        val imgFile = File(temp.root, "bird_700k.jpg")
        val raw = ByteArray(700 * 1024) { i -> ((i * 31 + 7) and 0xFF).toByte() }
        imgFile.writeBytes(raw)
        val partScene = emptyScene(totalTime = 5_000).add(
            Layer(
                XmlNode(
                    "shape",
                    linkedMapOf(
                        "id" to "77",
                        "label" to "bird_700k.jpg",
                        "startTime" to "0",
                        "endTime" to "2000",
                        "fillType" to "media",
                        "fillImage" to imgFile.toURI().toString(),
                    ),
                ),
            ),
        )
        val commit = repoB.commitPart(
            projB.repoId,
            "part-01",
            partScene,
            repoB.localIdentity().editorId,
            "GuestHP",
            "v1 bird 700KB",
        )
        val progressEvents = ArrayList<String>()
        val push = kotlinx.coroutines.runBlocking {
            MepCloudSync.pushCommitWithProgress(repoB, projB, commit) { stage, prog ->
                progressEvents += "$stage:$prog"
            }
        }
        assertTrue("pushCommitWithProgress failed: ${push.exceptionOrNull()}", push.isSuccess)
        assertTrue("Expected upload progress callbacks", progressEvents.isNotEmpty())

        // Verify Host receives commit + 700KB blob automatically over WebSocket!
        val blobHash = commit.blobs.first().hash
        var received = false
        for (i in 0 until 20) {
            Thread.sleep(500)
            if (repoA.loadCommit(projA.repoId, commit.hash) != null && repoA.blobStore(projA.repoId).exists(blobHash)) {
                received = true
                break
            }
        }
        assertTrue("Host did not auto-receive commit & 700KB blob over WebSocket", received)
        val hostBlob = repoA.blobStore(projA.repoId).fileOf(blobHash)!!
        assertEquals(raw.size.toLong(), hostBlob.length())
    }

    @Test
    fun partLockSwitchRequestSubPartSplitLayerCommentsAndPolicy() {
        val repo = MepRepo(temp.newFolder("mep-governance"))
        val master = emptyScene(totalTime = 24_000)
        val proj = repo.createFromProject(
            "p990",
            master,
            hostName = "Host",
            partRanges = MepRepo.rangesFromDurationsSec(listOf(6, 6, 6, 6)),
        )

        // Guest claims Part 3
        val claimed = repo.claimPart(proj.repoId, "part-03", "ed-guest1", "Rina")
        assertEquals("ed-guest1", claimed.part("part-03")?.assigneeId)

        // Guest cannot switch directly to Part 4 without Host permission
        var blocked = false
        try {
            repo.claimPart(proj.repoId, "part-04", "ed-guest1", "Rina")
        } catch (_: IllegalStateException) {
            blocked = true
        }
        assertTrue("Guest must not directly switch parts without Host approval", blocked)

        // Guest requests Part 3 -> Part 4 switch, Host approves
        val (_, switchReq) = repo.submitPartRequest(
            proj.repoId,
            MepRequestType.SwitchPart,
            "ed-guest1",
            "Rina",
            fromPartId = "part-03",
            targetPartId = "part-04",
        )
        val afterSwitch = repo.resolvePartRequest(proj.repoId, switchReq.id, approve = true)
        assertNull(afterSwitch.part("part-03")?.assigneeId)
        assertEquals("ed-guest1", afterSwitch.part("part-04")?.assigneeId)
        assertEquals(MepRequestStatus.Approved, afterSwitch.requests.first { it.id == switchReq.id }.status)

        // Sub-part split: Part 3 -> Part 3A & Part 3B, then Part 3A -> Part 3A & Part 3C (Part 4 untouched)
        val split1 = repo.splitPartIntoSubParts(proj.repoId, "part-03", splitAtMs = 15_000)
        assertEquals(listOf("Part 1", "Part 2", "Part 3A", "Part 3B", "Part 4"), split1.parts.map { it.label })
        assertEquals(12_000 to 15_000, split1.parts[2].startMs to split1.parts[2].endMs)
        assertEquals(15_000 to 18_000, split1.parts[3].startMs to split1.parts[3].endMs)

        val split2 = repo.splitPartIntoSubParts(proj.repoId, split1.parts[2].id, splitAtMs = 13_500)
        assertEquals(listOf("Part 1", "Part 2", "Part 3A", "Part 3C", "Part 3B", "Part 4"), split2.parts.map { it.label })

        // Part owner sets comment policy on Part 4 to HostOnly
        val restricted = repo.setPartCommentPolicy(proj.repoId, "part-04", "ed-guest1", MepCommentPolicy.HostOnly)
        assertEquals(MepCommentPolicy.HostOnly, restricted.part("part-04")?.commentPolicy)

        // Another guest cannot comment on Part 4 layer
        var commentBlocked = false
        try {
            repo.addReviewNote(proj.repoId, "part-04", 19_000, "ed-other", "Budi", "Halo", layerId = 99L, layerLabel = "Bird")
        } catch (_: IllegalStateException) {
            commentBlocked = true
        }
        assertTrue("Other guest must be blocked when commentPolicy is HostOnly", commentBlocked)

        // Host CAN comment directly on a layer in Part 4
        val withLayerNote = repo.addReviewNote(proj.repoId, "part-04", 19_500, proj.hostId, "Host", "Efek glow mantap", layerId = 99L, layerLabel = "Bird")
        val note = withLayerNote.notes.first()
        assertEquals(99L, note.layerId)
        assertEquals("Bird", note.layerLabel)

        // Deadline persistence
        val dl = System.currentTimeMillis() + 86_400_000L
        val withDeadline = repo.setPartDeadline(proj.repoId, "part-04", dl)
        assertEquals(dl, withDeadline.part("part-04")?.deadlineAt)
    }

    @Test
    fun multiPartJoinHostAssignSwapDropOutAndExportSlice() {
        val repo = MepRepo(temp.newFolder("mep-multi"))
        val audioUri = "file:///tmp/master_song.mp3"
        val baseScene = Scene.create("AMV MEP", 1920, 1080, 60, 0)
            .withMedia(MediaDeclaration(XmlNode("media", mapOf("uri" to audioUri))))
            .add(
                Layer(
                    XmlNode(
                        "audio",
                        linkedMapOf(
                            "id" to "1",
                            "label" to "Master Song",
                            "startTime" to "0",
                            "endTime" to "24000",
                            "src" to audioUri,
                        ),
                    ),
                ),
            )
            .add(
                Layer(
                    XmlNode(
                        "shape",
                        linkedMapOf(
                            "id" to "2",
                            "label" to "Part1Clip",
                            "startTime" to "0",
                            "endTime" to "6000",
                        ),
                    ),
                ),
            )
            .add(
                Layer(
                    XmlNode(
                        "shape",
                        linkedMapOf(
                            "id" to "3",
                            "label" to "Part2Clip",
                            "startTime" to "6000",
                            "endTime" to "12000",
                        ),
                    ),
                ),
            )
        val proj = repo.createFromProject(
            masterProjectId = "master-multi",
            scene = baseScene,
            hostName = "Host",
            partRanges = listOf(0 to 6_000, 6_000 to 12_000, 12_000 to 18_000, 18_000 to 24_000),
            maxPartsPerEditor = 2,
        )

        // Guest picks 2 parts on initial join (allowed since maxPartsPerEditor == 2)
        val joined = repo.claimParts(proj.repoId, listOf("part-02", "part-04"), "ed-alya", "Alya", isInitialJoin = true)
        assertEquals(listOf("part-02", "part-04"), joined.partsForEditor("ed-alya").map { it.id })

        // Guest trying to claim 3 parts on join is rejected by maxPartsPerEditor == 2
        var quotaBlocked = false
        try {
            repo.claimParts(proj.repoId, listOf("part-01", "part-02", "part-03"), "ed-bima", "Bima", isInitialJoin = true)
        } catch (_: IllegalStateException) {
            quotaBlocked = true
        }
        assertTrue("Quota maxPartsPerEditor=2 must block 3-part claim", quotaBlocked)

        // Host can claim a part directly
        val hostClaimed = repo.claimPart(proj.repoId, "part-01", proj.hostId, "Host", forceByHost = true)
        assertEquals(proj.hostId, hostClaimed.part("part-01")?.assigneeId)

        // Another guest claims Part 3
        repo.claimPart(proj.repoId, "part-03", "ed-bima", "Bima", isInitialJoin = true)

        // Host directly swaps Alya (Part 2) and Bima (Part 3) without any user request
        val swapped = repo.assignPartByHost(
            repoId = proj.repoId,
            partId = "part-03",
            editorId = "ed-alya",
            editorName = "Alya",
            moveFromPartId = "part-02",
            swapWithExisting = true,
        )
        assertEquals("ed-alya", swapped.part("part-03")?.assigneeId)
        assertEquals("ed-bima", swapped.part("part-02")?.assigneeId)

        // Guest requests AddPart (Part 1) -> Host approves -> keeps existing parts AND adds Part 1
        val (_, addReq) = repo.submitPartRequest(
            repoId = proj.repoId,
            type = MepRequestType.AddPart,
            requesterId = "ed-bima",
            requesterName = "Bima",
            fromPartId = "part-02",
            targetPartId = "part-01",
        )
        val afterAdd = repo.resolvePartRequest(proj.repoId, addReq.id, approve = true)
        assertEquals(listOf("part-01", "part-02"), afterAdd.partsForEditor("ed-bima").map { it.id })

        // Export slice for Part 2 (6000..12000ms): 0-based 6000ms scene, Master Audio inTime=6000, only Part2Clip included
        val sliced = MepRepo.sliceSceneForExport(baseScene, 6_000, 12_000, "AMV MEP - Part 2")
        assertEquals(6_000, sliced.totalTime)
        assertEquals("AMV MEP - Part 2", sliced.title)
        val audio = sliced.layers.firstOrNull { it.kind == "audio" }
        assertNotNull(audio)
        assertEquals(0, audio!!.startTime)
        assertEquals(6_000, audio.endTime)
        assertEquals("6000", audio.node["inTime"])
        assertEquals(listOf("Part2Clip"), sliced.layers.filter { it.kind != "audio" }.map { it.label })
        assertEquals(0, sliced.layers.first { it.label == "Part2Clip" }.startTime)
        assertEquals(6_000, sliced.layers.first { it.label == "Part2Clip" }.endTime)
    }
}
