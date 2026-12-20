package app.absentmotion.mep

object MepP2pNative {
    val available: Boolean = runCatching {
        System.loadLibrary("mep_p2p")
        true
    }.getOrDefault(false)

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
