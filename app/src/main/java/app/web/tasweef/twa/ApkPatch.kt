package app.web.tasweef.twa

import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.zip.InflaterInputStream

/**
 * Rebuilds a new APK from the installed one and a small patch holding only what changed (tools/apk_patch.py makes
 * it, and describes its format). The result is used only if it is exactly the released APK.
 */
internal object ApkPatch {
    /** False: this patch isn't for this APK, or it came damaged; the whole APK is downloaded instead. */
    fun apply(old: File, patch: File, out: File): Boolean = try {
        patch.inputStream().use { raw ->
            val head = DataInputStream(raw)
            val magic = ByteArray(4).also { head.readFully(it) }
            val oldSum = ByteArray(32).also { head.readFully(it) }
            val newSum = ByteArray(32).also { head.readFully(it) }
            val size = head.readLong()
            String(magic, Charsets.US_ASCII) == "TWP1" && MessageDigest.isEqual(sum(old), oldSum) &&
                build(old, raw, out, size) && MessageDigest.isEqual(sum(out), newSum)
        }
    } catch (_: Exception) {
        false
    }

    private fun build(old: File, raw: InputStream, out: File, size: Long): Boolean {
        val ops = DataInputStream(BufferedInputStream(InflaterInputStream(raw), 64 * 1024))
        val buf = ByteArray(256 * 1024)
        var made = 0L
        RandomAccessFile(old, "r").use { from ->
            out.outputStream().use { to ->
                while (true) {
                    val op = ops.readByte().toInt()
                    if (op == 0) break
                    if (op == 1) from.seek(ops.readLong()) else if (op != 2) return false
                    var left = if (op == 1) ops.readLong() else ops.readInt().toLong()
                    made += left
                    if (left < 0 || made > size) return false
                    while (left > 0) {
                        val n = minOf(left, buf.size.toLong()).toInt()
                        if (op == 1) from.readFully(buf, 0, n) else ops.readFully(buf, 0, n)
                        to.write(buf, 0, n)
                        left -= n
                    }
                }
            }
        }
        return made == size
    }

    private fun sum(f: File): ByteArray {
        val d = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(256 * 1024)
        f.inputStream().use { while (true) { val n = it.read(buf); if (n < 0) break; d.update(buf, 0, n) } }
        return d.digest()
    }
}
