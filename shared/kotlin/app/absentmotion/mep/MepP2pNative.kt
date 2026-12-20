package app.absentmotion.mep

import java.io.File

object MepP2pNative {
    val available: Boolean = loadNativeLibrary()

    private fun loadNativeLibrary(): Boolean {
        val os = System.getProperty("os.name").orEmpty().lowercase()
        val libFileName = when {
            os.contains("win") -> "mep_p2p.dll"
            os.contains("mac") -> "libmep_p2p.dylib"
            else -> "libmep_p2p.so"
        }
        val candidates = buildList {
            System.getProperty("compose.application.resources.dir")?.let { add(File(it, libFileName)) }
            System.getProperty("am.native")?.let { File(it).parentFile?.let { dir -> add(File(dir, libFileName)) } }
        }
        for (file in candidates) {
            if (file.isFile) {
                val ok = runCatching { System.load(file.absolutePath); true }.getOrDefault(false)
                if (ok) return true
            }
        }
        return runCatching {
            System.loadLibrary("mep_p2p")
            true
        }.getOrDefault(false)
    }

    fun initAndroidContext(context: Any) {
        if (!available) return
        runCatching { nativeInitAndroidContext(context) }
    }

    @JvmStatic
    external fun nativeInitAndroidContext(context: Any): Boolean

    @JvmStatic
    external fun nativeStartNode(storageDir: String): String

    @JvmStatic
    external fun nativeRegisterLocalRepo(repoId: String, repoDir: String, secretHex: String): Boolean

    @JvmStatic
    external fun nativeCreateRoomTicket(repoId: String, shortCode: String, secretHex: String): String

    @JvmStatic
    external fun nativeJoinRoom(ticket: String): String

    @JvmStatic
    external fun nativeBroadcast(secretHex: String, payloadJson: String): Boolean

    @JvmStatic
    external fun nativeFetchBlob(
        peerAddrJson: String,
        secretHex: String,
        repoId: String,
        sha256: String,
        destPath: String,
    ): String

    @JvmStatic
    external fun nativePollEvent(timeoutMs: Int): String?

    @JvmStatic
    external fun nativeStopNode()
}
