package app.absentmotion.mep

import java.io.File
import java.io.InputStream
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.UUID

class MepBlobStore(private val dir: File) {
    init {
        dir.mkdirs()
    }

    fun putBytes(bytes: ByteArray): Pair<String, Long> {
        val hash = sha256Hex(bytes)
        val target = File(dir, hash)
        if (!target.isFile || target.length() != bytes.size.toLong()) {
            val tmp = File(dir, "$hash.${UUID.randomUUID()}.tmp")
            try {
                tmp.writeBytes(bytes)
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
            } catch (t: Throwable) {
                tmp.delete()
                throw t
            }
        }
        return hash to bytes.size.toLong()
    }

    fun putText(text: String): Pair<String, Long> = putBytes(text.toByteArray(Charsets.UTF_8))

    fun putFile(source: File): Pair<String, Long> = source.inputStream().buffered().use { putStream(it) }

    fun putStream(input: InputStream): Pair<String, Long> {
        dir.mkdirs()
        val digest = MessageDigest.getInstance("SHA-256")
        val tmp = File(dir, "in.${UUID.randomUUID()}.tmp")
        var total = 0L
        try {
            tmp.outputStream().buffered().use { out ->
                val dis = DigestInputStream(input, digest)
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = dis.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    total += n
                }
            }
            val hash = digest.digest().toHex()
            val target = File(dir, hash)
            if (target.isFile && target.length() == total) {
                tmp.delete()
            } else if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            return hash to total
        } catch (t: Throwable) {
            tmp.delete()
            throw t
        }
    }

    fun fileOf(hash: String): File? {
        if (!isValidHash(hash)) return null
        return File(dir, hash).takeIf { it.isFile }
    }

    fun exists(hash: String): Boolean = fileOf(hash) != null

    fun readText(hash: String): String? = fileOf(hash)?.readText(Charsets.UTF_8)

    fun readBytes(hash: String): ByteArray? = fileOf(hash)?.readBytes()

    fun verify(hash: String): Boolean {
        val f = fileOf(hash) ?: return false
        val digest = MessageDigest.getInstance("SHA-256")
        f.inputStream().buffered().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().toHex().equals(hash, ignoreCase = true)
    }

    fun totalBytes(): Long = dir.listFiles { f -> f.isFile && isValidHash(f.name) }.orEmpty().sumOf { it.length() }

    companion object {
        private val HexRegex = Regex("^[0-9a-fA-F]{64}$")

        fun isValidHash(hash: String): Boolean = HexRegex.matches(hash)

        fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).toHex()

        fun sha256Hex(text: String): String = sha256Hex(text.toByteArray(Charsets.UTF_8))

        private fun ByteArray.toHex(): String = buildString(size * 2) {
            for (b in this@toHex) {
                val v = b.toInt() and 0xFF
                append(HexDigits[v ushr 4])
                append(HexDigits[v and 0x0F])
            }
        }

        private const val HexDigits = "0123456789abcdef"
    }
}
