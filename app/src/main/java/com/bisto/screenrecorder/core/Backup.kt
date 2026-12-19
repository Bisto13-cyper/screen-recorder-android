package com.bisto.screenrecorder.core

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import javax.xml.parsers.DocumentBuilderFactory

/**
 * V5 backup / restore / migration: a single password-encrypted
 * `.leklaro-backup` file the user saves wherever they like via SAF
 * (Storage Access Framework). Nothing is uploaded — the app has no
 * INTERNET permission and this code opens no sockets.
 *
 * File format v1:
 * ```
 * header (plaintext, authenticated as GCM AAD):
 *   magic "LEKLAROB" (8) | version u16 BE | PBKDF2 iterations u32 BE |
 *   saltLen u8 | salt | ivLen u8 | iv
 * payload: AES-256-GCM ciphertext of a ZIP archive (tag appended).
 *   Key = PBKDF2WithHmacSHA256(password, salt, iterations, 256 bit),
 *   iterations >= 120_000 (default 210_000), random 16-byte salt,
 *   random 12-byte IV, 128-bit tag.
 * ZIP entries (manifest first):
 *   manifest.json                 counts, created, app version, flags
 *   prefs/<name>.xml              every SharedPreferences file
 *                                 (recorder_settings, custom_modes,
 *                                 app_lock, library_prefs, + any others
 *                                 found in shared_prefs/)
 *   sidecars/bookmarks/<file>     filesDir/bookmarks/…
 *   sidecars/transcripts/<file>   filesDir/transcripts/…
 *   sidecars/smartmeta/<file>     filesDir/smartmeta/…
 *   sidecars/taps/<file>          filesDir/taps/… (TapEventStore)
 *   files/crash-log.txt           optional, only if the user opted in
 *   recordings/<display name>     optional, Movies/ScreenRecorder/…
 * ```
 *
 * Restore is two-pass: pass 1 decrypts and authenticates the whole file
 * (GCM tag + manifest count cross-check) and yields the preview; only
 * then does pass 2 apply anything. A wrong password and a tampered file
 * are indistinguishable under GCM and both fail in pass 1, before any
 * local data is touched.
 *
 * Merge vs replace:
 * - Merge: prefs entries are merged key-by-key (backup wins on conflict,
 *   string sets are unioned so favorites from both sides survive),
 *   existing sidecar/crash-log files are kept (collisions skipped),
 *   recordings whose name already exists are skipped.
 * - Replace: prefs are cleared then written from the backup (known prefs
 *   absent from the backup are cleared too), sidecar dirs listed in the
 *   manifest are emptied then rewritten, crash log overwritten,
 *   recordings still skip exact name+size duplicates (MediaStore may
 *   rename a same-name/different-size insert with a " (1)" suffix).
 *
 * Prefs are applied through the SharedPreferences API (not by swapping
 * XML files under a running process) so the in-memory cache and the
 * on-disk file stay consistent; the resulting file content is the same.
 * Restarting the app afterwards is still advised so every screen
 * re-reads settings/modes/favorites from scratch.
 *
 * The crypto/format/prefs-XML layer ([BackupFormat], [PrefsXml],
 * [BackupManifest]) is pure JVM (javax.crypto + java.util.zip) and
 * unit-tested in BackupTest. [BackupStore] is the Android glue.
 */

/** User-facing backup failure. Message is safe to show as-is. */
class BackupException(message: String, cause: Throwable? = null) :
    Exception(message, cause)

enum class RestoreMode { MERGE, REPLACE }

data class RecordingEntry(val name: String, val sizeBytes: Long)

data class BackupManifest(
    val formatVersion: Int = BackupFormat.VERSION,
    val createdEpochMs: Long,
    val appVersion: String,
    val includesRecordings: Boolean,
    val includesCrashLog: Boolean,
    val prefsCount: Int,
    val sidecarCount: Int,
    val recordingsCount: Int,
    val recordingsBytes: Long,
    /** Sum of all ZIP entry sizes except manifest.json itself. */
    val totalPayloadBytes: Long,
    val sidecarDirs: List<String>,
    val prefsNames: List<String>,
    val recordings: List<RecordingEntry>,
) {
    fun toJson(): String = buildString {
        append("{\"format\":\"leklaro-backup\"")
        append(",\"version\":").append(formatVersion)
        append(",\"createdEpochMs\":").append(createdEpochMs)
        append(",\"appVersion\":").append(jsonString(appVersion))
        append(",\"includesRecordings\":").append(includesRecordings)
        append(",\"includesCrashLog\":").append(includesCrashLog)
        append(",\"prefsCount\":").append(prefsCount)
        append(",\"sidecarCount\":").append(sidecarCount)
        append(",\"recordingsCount\":").append(recordingsCount)
        append(",\"recordingsBytes\":").append(recordingsBytes)
        append(",\"totalPayloadBytes\":").append(totalPayloadBytes)
        append(",\"sidecarDirs\":[")
        append(sidecarDirs.joinToString(",") { jsonString(it) })
        append("],\"prefsNames\":[")
        append(prefsNames.joinToString(",") { jsonString(it) })
        append("],\"recordings\":[")
        append(recordings.joinToString(",") {
            "{\"name\":${jsonString(it.name)},\"size\":${it.sizeBytes}}"
        })
        append("]}")
    }

    companion object {
        /**
         * Parse a manifest written by [toJson]. Deliberately a small
         * field extractor (no org.json) so the format layer stays pure
         * JVM; unknown fields are ignored for forward compatibility.
         */
        fun parse(json: String): BackupManifest {
            if (!json.contains("\"leklaro-backup\"")) {
                throw BackupException("Not a Leklaro backup (bad manifest).")
            }
            fun longField(name: String): Long =
                Regex("\"$name\"\\s*:\\s*(-?\\d+)").find(json)
                    ?.groupValues?.get(1)?.toLongOrNull()
                    ?: throw BackupException("Corrupt backup manifest (missing $name).")
            fun boolField(name: String): Boolean =
                Regex("\"$name\"\\s*:\\s*(true|false)").find(json)
                    ?.groupValues?.get(1)?.toBoolean() ?: false
            fun stringField(name: String): String =
                Regex("\"$name\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"").find(json)
                    ?.groupValues?.get(1)?.let { jsonUnescape(it) } ?: ""
            fun stringArray(name: String): List<String> {
                val body = Regex("\"$name\"\\s*:\\s*\\[([^\\]]*)\\]").find(json)
                    ?.groupValues?.get(1) ?: return emptyList()
                return Regex("\"((?:\\\\.|[^\"\\\\])*)\"").findAll(body)
                    .map { jsonUnescape(it.groupValues[1]) }.toList()
            }
            val recordingsBody =
                Regex("\"recordings\"\\s*:\\s*\\[(.*)\\]\\s*}\\s*$", RegexOption.DOT_MATCHES_ALL)
                    .find(json)?.groupValues?.get(1) ?: ""
            val recordings = Regex(
                "\\{\"name\":\"((?:\\\\.|[^\"\\\\])*)\",\"size\":(-?\\d+)\\}"
            ).findAll(recordingsBody).map {
                RecordingEntry(
                    jsonUnescape(it.groupValues[1]),
                    it.groupValues[2].toLongOrNull() ?: 0L,
                )
            }.toList()
            return BackupManifest(
                formatVersion = longField("version").toInt(),
                createdEpochMs = longField("createdEpochMs"),
                appVersion = stringField("appVersion"),
                includesRecordings = boolField("includesRecordings"),
                includesCrashLog = boolField("includesCrashLog"),
                prefsCount = longField("prefsCount").toInt(),
                sidecarCount = longField("sidecarCount").toInt(),
                recordingsCount = longField("recordingsCount").toInt(),
                recordingsBytes = longField("recordingsBytes"),
                totalPayloadBytes = longField("totalPayloadBytes"),
                sidecarDirs = stringArray("sidecarDirs"),
                prefsNames = stringArray("prefsNames"),
                recordings = recordings,
            )
        }
    }
}

internal fun jsonString(value: String): String = buildString {
    append('"')
    for (c in value) when (c) {
        '"' -> append("\\\"")
        '\\' -> append("\\\\")
        '\n' -> append("\\n")
        '\r' -> append("\\r")
        '\t' -> append("\\t")
        else -> if (c.code < 0x20) append("\\u%04x".format(c.code)) else append(c)
    }
    append('"')
}

internal fun jsonUnescape(value: String): String {
    if ('\\' !in value) return value
    val out = StringBuilder(value.length)
    var i = 0
    while (i < value.length) {
        val c = value[i]
        if (c == '\\' && i + 1 < value.length) {
            when (val e = value[i + 1]) {
                'n' -> { out.append('\n'); i += 2 }
                'r' -> { out.append('\r'); i += 2 }
                't' -> { out.append('\t'); i += 2 }
                'u' -> {
                    val hex = value.substring(i + 2, minOf(i + 6, value.length))
                    out.append(hex.toIntOrNull(16)?.toChar() ?: '?')
                    i += 2 + hex.length
                }
                else -> { out.append(e); i += 2 }
            }
        } else {
            out.append(c); i++
        }
    }
    return out.toString()
}

/** One ZIP entry to write: name, declared size, and a stream factory. */
class BackupEntrySource(
    val name: String,
    val sizeBytes: Long,
    val open: () -> InputStream,
)

/**
 * Pure-JVM encrypted backup format. All functions stream; recordings
 * are never held in memory. Call off the main thread.
 */
object BackupFormat {
    const val VERSION = 1
    const val DEFAULT_ITERATIONS = 210_000
    const val MIN_ITERATIONS = 120_000
    const val MANIFEST_ENTRY = "manifest.json"
    private val MAGIC = "LEKLAROB".toByteArray(Charsets.US_ASCII)
    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128
    private const val MAX_ITERATIONS = 5_000_000
    private const val BUFFER = 64 * 1024

    /**
     * Encrypt [manifest] + [entries] to [out] (closed on return, since
     * the GCM tag is emitted at close). [onProgress] receives payload
     * bytes written so far (uncompressed, manifest excluded) and the
     * manifest's total.
     */
    fun write(
        out: OutputStream,
        password: CharArray,
        manifest: BackupManifest,
        entries: List<BackupEntrySource>,
        iterations: Int = DEFAULT_ITERATIONS,
        onProgress: ((doneBytes: Long, totalBytes: Long) -> Unit)? = null,
    ) {
        require(password.isNotEmpty()) { "password must not be empty" }
        require(iterations >= MIN_ITERATIONS) {
            "iterations must be >= $MIN_ITERATIONS"
        }
        val random = SecureRandom()
        val salt = ByteArray(SALT_BYTES).also { random.nextBytes(it) }
        val iv = ByteArray(IV_BYTES).also { random.nextBytes(it) }
        val header = buildHeader(iterations, salt, iv)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            deriveKey(password, salt, iterations),
            GCMParameterSpec(TAG_BITS, iv),
        )
        cipher.updateAAD(header)
        val buffered = BufferedOutputStream(out, BUFFER)
        buffered.write(header)
        val encrypting = GcmEncryptingOutputStream(buffered, cipher)
        ZipOutputStream(BufferedOutputStream(encrypting, BUFFER)).use { zip ->
            zip.setLevel(1) // recordings are already compressed
            zip.putNextEntry(ZipEntry(MANIFEST_ENTRY))
            zip.write(manifest.toJson().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            var done = 0L
            val buf = ByteArray(BUFFER)
            for (entry in entries) {
                zip.putNextEntry(ZipEntry(entry.name))
                entry.open().use { input ->
                    while (true) {
                        val read = input.read(buf)
                        if (read < 0) break
                        zip.write(buf, 0, read)
                        done += read
                        onProgress?.invoke(done, manifest.totalPayloadBytes)
                    }
                }
                zip.closeEntry()
            }
        }
    }

    /**
     * Decrypt + authenticate the whole file and return its manifest,
     * cross-checking the manifest counts against the actual entries.
     * Throws [BackupException] with a clear message on wrong password /
     * tampering / not-a-backup. Consumes [input] fully; does not close it.
     */
    fun readManifest(
        input: InputStream,
        password: CharArray,
        onProgress: ((doneBytes: Long) -> Unit)? = null,
    ): BackupManifest {
        var prefs = 0
        var sidecars = 0
        var recordings = 0
        var recordingsBytes = 0L
        var payloadBytes = 0L
        // forEachEntry parses manifest.json itself and returns it; the
        // handler sees every other entry. Returning at all means the
        // GCM tag verified.
        val manifest = forEachEntry(input, password) { name, entryInput ->
            val size = drainCounting(entryInput)
            payloadBytes += size
            when {
                name.startsWith("prefs/") -> prefs++
                name.startsWith("sidecars/") -> sidecars++
                name.startsWith("recordings/") -> {
                    recordings++; recordingsBytes += size
                }
            }
            onProgress?.invoke(payloadBytes)
        }
        if (prefs != manifest.prefsCount ||
            sidecars != manifest.sidecarCount ||
            recordings != manifest.recordingsCount ||
            recordingsBytes != manifest.recordingsBytes ||
            payloadBytes != manifest.totalPayloadBytes
        ) {
            throw BackupException(
                "Backup contents do not match its manifest. Nothing was changed.")
        }
        return manifest
    }

    /**
     * Stream every entry of an encrypted backup to [handler] in order
     * (manifest first). The handler may read some or all of the entry
     * stream; any remainder is drained before the next entry. The GCM
     * tag is verified when the stream is fully consumed — which this
     * function always does before returning the parsed manifest, so a
     * successful return means the file is authentic and the password
     * was correct. Throws [BackupException] otherwise.
     *
     * Note: entries handed to [handler] before the tag check at EOF are
     * not yet authenticated. Callers that mutate local state must first
     * complete a verify pass ([readManifest]) over the same file —
     * [BackupStore.restore] does exactly that.
     */
    fun forEachEntry(
        input: InputStream,
        password: CharArray,
        handler: (name: String, entryInput: InputStream) -> Unit,
    ): BackupManifest {
        val buffered = BufferedInputStream(input, BUFFER)
        val header = readHeader(buffered)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            deriveKey(password, header.salt, header.iterations),
            GCMParameterSpec(TAG_BITS, header.iv),
        )
        cipher.updateAAD(header.bytes)
        val decrypting = GcmDecryptingInputStream(buffered, cipher)
        var manifest: BackupManifest? = null
        try {
            ZipInputStream(BufferedInputStream(decrypting, BUFFER)).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    if (entry.isDirectory) continue
                    if (entry.name == MANIFEST_ENTRY) {
                        val bytes = readEntryBytes(zip, MAX_MANIFEST_BYTES)
                        manifest = BackupManifest.parse(
                            String(bytes, Charsets.UTF_8))
                        if (manifest!!.formatVersion > VERSION) {
                            throw BackupException(
                                "This backup was made by a newer version " +
                                    "of the app (format v${manifest!!.formatVersion}). " +
                                    "Update the app to restore it.")
                        }
                    } else {
                        handler(entry.name, zip)
                        drainCounting(zip) // remainder, if handler stopped early
                    }
                    zip.closeEntry()
                }
                // Consume to EOF so the GCM tag is verified even though
                // ZipInputStream stops at the central directory.
                drainCounting(decrypting)
            }
        } catch (e: BackupException) {
            throw e
        } catch (e: Exception) {
            throw mapDecryptFailure(e)
        }
        return manifest
            ?: throw BackupException("Not a Leklaro backup (no manifest).")
    }

    private const val MAX_MANIFEST_BYTES = 4 * 1024 * 1024

    internal fun readEntryBytes(input: InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val read = input.read(buf)
            if (read < 0) break
            total += read
            if (total > maxBytes) {
                throw BackupException("Backup entry is unexpectedly large.")
            }
            out.write(buf, 0, read)
        }
        return out.toByteArray()
    }

    internal fun drainCounting(input: InputStream): Long {
        val buf = ByteArray(BUFFER)
        var total = 0L
        while (true) {
            val read = input.read(buf)
            if (read < 0) break
            total += read
        }
        return total
    }

    private fun mapDecryptFailure(e: Exception): BackupException = when {
        e is javax.crypto.AEADBadTagException ||
            e.cause is javax.crypto.AEADBadTagException ||
            e is javax.crypto.BadPaddingException ->
            BackupException(
                "Wrong password, or the backup file is damaged/tampered. " +
                    "Nothing was changed.", e)
        e is IOException ->
            BackupException("Could not read the backup file: ${e.message}", e)
        else -> BackupException("Could not open the backup: ${e.message}", e)
    }

    private fun deriveKey(
        password: CharArray,
        salt: ByteArray,
        iterations: Int,
    ): SecretKeySpec {
        val spec = PBEKeySpec(password, salt, iterations, 256)
        try {
            val encoded = SecretKeyFactory
                .getInstance("PBKDF2WithHmacSHA256")
                .generateSecret(spec).encoded
            return SecretKeySpec(encoded, "AES")
        } finally {
            spec.clearPassword()
        }
    }

    private fun buildHeader(
        iterations: Int,
        salt: ByteArray,
        iv: ByteArray,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(MAGIC)
        out.write(VERSION ushr 8); out.write(VERSION)
        out.write(iterations ushr 24); out.write(iterations ushr 16)
        out.write(iterations ushr 8); out.write(iterations)
        out.write(salt.size); out.write(salt)
        out.write(iv.size); out.write(iv)
        return out.toByteArray()
    }

    private class Header(
        val bytes: ByteArray,
        val iterations: Int,
        val salt: ByteArray,
        val iv: ByteArray,
    )

    private fun readHeader(input: InputStream): Header {
        val captured = ByteArrayOutputStream()
        fun readExact(n: Int): ByteArray {
            val buf = ByteArray(n)
            var off = 0
            while (off < n) {
                val read = input.read(buf, off, n - off)
                if (read < 0) {
                    throw BackupException(
                        "Not a Leklaro backup (file too short).")
                }
                off += read
            }
            captured.write(buf)
            return buf
        }
        val magic = readExact(MAGIC.size)
        if (!magic.contentEquals(MAGIC)) {
            throw BackupException(
                "Not a Leklaro backup file (.leklaro-backup expected).")
        }
        val versionBytes = readExact(2)
        val version = (versionBytes[0].toInt() and 0xFF shl 8) or
            (versionBytes[1].toInt() and 0xFF)
        if (version > VERSION || version < 1) {
            throw BackupException(
                "Unsupported backup format version $version. " +
                    "Update the app to restore it.")
        }
        val iterBytes = readExact(4)
        val iterations = (iterBytes[0].toInt() and 0xFF shl 24) or
            (iterBytes[1].toInt() and 0xFF shl 16) or
            (iterBytes[2].toInt() and 0xFF shl 8) or
            (iterBytes[3].toInt() and 0xFF)
        if (iterations < 1_000 || iterations > MAX_ITERATIONS) {
            throw BackupException("Corrupt backup header (iterations).")
        }
        val saltLen = readExact(1)[0].toInt() and 0xFF
        if (saltLen !in 8..64) {
            throw BackupException("Corrupt backup header (salt).")
        }
        val salt = readExact(saltLen)
        val ivLen = readExact(1)[0].toInt() and 0xFF
        if (ivLen !in 12..16) {
            throw BackupException("Corrupt backup header (iv).")
        }
        val iv = readExact(ivLen)
        return Header(captured.toByteArray(), iterations, salt, iv)
    }
}

/**
 * Manual streaming GCM encryption. CipherOutputStream is avoided on
 * purpose: some providers swallow AEAD tag failures there, which would
 * silently accept a wrong password / tampered file.
 */
private class GcmEncryptingOutputStream(
    out: OutputStream,
    private val cipher: Cipher,
) : FilterOutputStream(out) {
    private var closed = false
    override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
    override fun write(b: ByteArray, off: Int, len: Int) {
        val encrypted = cipher.update(b, off, len)
        if (encrypted != null && encrypted.isNotEmpty()) out.write(encrypted)
    }
    override fun close() {
        if (closed) return
        closed = true
        try {
            val tail = cipher.doFinal() // appends the GCM tag
            if (tail != null && tail.isNotEmpty()) out.write(tail)
            out.flush()
        } finally {
            out.close()
        }
    }
}

/** Manual streaming GCM decryption; tag verified in doFinal at EOF. */
private class GcmDecryptingInputStream(
    input: InputStream,
    private val cipher: Cipher,
) : FilterInputStream(input) {
    private var plain = ByteArray(0)
    private var plainOff = 0
    private var finished = false
    private val cipherBuf = ByteArray(64 * 1024)

    private fun fill(): Boolean {
        if (plainOff < plain.size) return true
        if (finished) return false
        while (true) {
            val read = `in`.read(cipherBuf)
            if (read < 0) {
                finished = true
                // Throws AEADBadTagException on wrong password/tamper.
                plain = cipher.doFinal() ?: ByteArray(0)
                plainOff = 0
                return plain.isNotEmpty()
            }
            val decrypted = cipher.update(cipherBuf, 0, read)
            if (decrypted != null && decrypted.isNotEmpty()) {
                plain = decrypted
                plainOff = 0
                return true
            }
            // GCM holds back the tag bytes; keep feeding it.
        }
    }

    override fun read(): Int {
        if (!fill()) return -1
        return plain[plainOff++].toInt() and 0xFF
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (!fill()) return -1
        val n = minOf(len, plain.size - plainOff)
        System.arraycopy(plain, plainOff, b, off, n)
        plainOff += n
        return n
    }
}

/**
 * SharedPreferences XML codec (the format Android writes to
 * shared_prefs/<name>.xml) plus merge semantics. Pure JVM:
 * javax.xml.parsers exists on both Android and the desktop JDK.
 * Values: String, Set<String>, Int, Long, Float, Boolean.
 */
object PrefsXml {

    fun encode(values: Map<String, Any?>): String = buildString {
        append("<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n")
        append("<map>\n")
        for ((key, value) in values.toSortedMap()) {
            when (value) {
                is String -> append("    <string name=\"${escape(key)}\">")
                    .append(escape(value)).append("</string>\n")
                is Set<*> -> {
                    append("    <set name=\"${escape(key)}\">\n")
                    for (item in value) {
                        append("        <string>").append(escape(item.toString()))
                            .append("</string>\n")
                    }
                    append("    </set>\n")
                }
                is Int -> append("    <int name=\"${escape(key)}\" value=\"$value\" />\n")
                is Long -> append("    <long name=\"${escape(key)}\" value=\"$value\" />\n")
                is Float -> append("    <float name=\"${escape(key)}\" value=\"$value\" />\n")
                is Boolean -> append(
                    "    <boolean name=\"${escape(key)}\" value=\"$value\" />\n")
                null -> Unit // SharedPreferences never stores nulls
                else -> append("    <string name=\"${escape(key)}\">")
                    .append(escape(value.toString())).append("</string>\n")
            }
        }
        append("</map>\n")
    }

    fun decode(xml: String): Map<String, Any> {
        val factory = DocumentBuilderFactory.newInstance()
        // XXE hardening; some Android parsers reject individual
        // features, so each is best-effort.
        for (feature in listOf(
            "http://apache.org/xml/features/disallow-doctype-decl",
            "http://xml.org/sax/features/external-general-entities",
            "http://xml.org/sax/features/external-parameter-entities",
        )) {
            try { factory.setFeature(feature, false) } catch (_: Throwable) {}
        }
        try { factory.isExpandEntityReferences = false } catch (_: Throwable) {}
        val doc = factory.newDocumentBuilder()
            .parse(ByteArrayInputStream(xml.toByteArray(Charsets.UTF_8)))
        val result = LinkedHashMap<String, Any>()
        val children = doc.documentElement.childNodes
        for (i in 0 until children.length) {
            val node = children.item(i)
            if (node.nodeType != org.w3c.dom.Node.ELEMENT_NODE) continue
            val name = node.attributes?.getNamedItem("name")?.nodeValue
                ?: continue
            val valueAttr = node.attributes?.getNamedItem("value")?.nodeValue
            when (node.nodeName) {
                "string" -> result[name] = node.textContent ?: ""
                "set" -> {
                    val items = LinkedHashSet<String>()
                    val setChildren = node.childNodes
                    for (j in 0 until setChildren.length) {
                        val child = setChildren.item(j)
                        if (child.nodeName == "string") {
                            items += child.textContent ?: ""
                        }
                    }
                    result[name] = items
                }
                "int" -> valueAttr?.toIntOrNull()?.let { result[name] = it }
                "long" -> valueAttr?.toLongOrNull()?.let { result[name] = it }
                "float" -> valueAttr?.toFloatOrNull()?.let { result[name] = it }
                "boolean" -> valueAttr?.let { result[name] = it.toBoolean() }
            }
        }
        return result
    }

    /**
     * Merge [incoming] into [existing]: backup wins on conflict, except
     * string sets which are unioned (so ★ favorites from both devices
     * survive a merge). Existing-only keys are kept.
     */
    fun merge(
        existing: Map<String, Any?>,
        incoming: Map<String, Any>,
    ): Map<String, Any> {
        val result = LinkedHashMap<String, Any>()
        for ((k, v) in existing) if (v != null) result[k] = v
        for ((k, v) in incoming) {
            val current = result[k]
            result[k] = if (current is Set<*> && v is Set<*>) {
                @Suppress("UNCHECKED_CAST")
                (current as Set<String>) union (v as Set<String>)
            } else {
                v
            }
        }
        return result
    }

    private fun escape(value: String): String = buildString {
        for (c in value) when (c) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            '\'' -> append("&apos;")
            '\u0000' -> Unit
            else -> append(c)
        }
    }
}

// ---------------------------------------------------------------------
// Android glue
// ---------------------------------------------------------------------

data class RecordingsInfo(val count: Int, val totalBytes: Long)

data class RestoreSummary(
    val mode: RestoreMode,
    val prefsApplied: Int,
    val sidecarsWritten: Int,
    val sidecarsSkipped: Int,
    val recordingsRestored: Int,
    val recordingsSkipped: Int,
    val crashLogRestored: Boolean,
)

/**
 * Export / preview / restore against the live app data. Every function
 * does IO and must be called off the main thread; failures throw
 * [BackupException] (and are written to [CrashLog]).
 */
object BackupStore {

    /** Prefs files this app is known to use; others are auto-discovered. */
    private val KNOWN_PREFS = listOf(
        "recorder_settings", // RecordingSettings
        "custom_modes",      // CustomModeStore
        "app_lock",          // AppLockStore (PIN hash — see UI warning)
        "library_prefs",     // favorites (RecordingsRepository)
    )
    private val SIDECAR_DIRS =
        listOf("bookmarks", "transcripts", "smartmeta", "taps")
    private val OPTIONAL_SIDECAR_DIRS = emptyList<String>()
    private const val CRASH_LOG_NAME = "crash-log.txt"
    private const val RECORDINGS_PATH = "Movies/ScreenRecorder"
    private const val MAX_PREFS_BYTES = 10 * 1024 * 1024
    private const val MAX_SIDECAR_BYTES = 64 * 1024 * 1024
    private val SAFE_NAME = Regex("[A-Za-z0-9_][A-Za-z0-9_.-]*")

    fun suggestedFileName(nowMs: Long = System.currentTimeMillis()): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date(nowMs))
        return "leklaro-backup-$stamp.leklaro-backup"
    }

    /** Count + total size of Movies/ScreenRecorder, for the size warning. */
    fun recordingsInfo(context: Context): RecordingsInfo = try {
        val recordings = queryRecordings(context)
        RecordingsInfo(recordings.size, recordings.sumOf { it.sizeBytes })
    } catch (t: Throwable) {
        CrashLog.logError("backup.recordingsInfo", t)
        RecordingsInfo(0, 0)
    }

    fun export(
        context: Context,
        destination: Uri,
        password: String,
        includeRecordings: Boolean,
        includeCrashLog: Boolean,
        onProgress: ((doneBytes: Long, totalBytes: Long) -> Unit)? = null,
    ): BackupManifest {
        try {
            val entries = mutableListOf<BackupEntrySource>()

            // --- prefs: serialize live values (captures apply() writes
            // that may not have hit disk yet) for every prefs file.
            val prefsNames = discoverPrefsNames(context)
            for (name in prefsNames) {
                val values = context
                    .getSharedPreferences(name, Context.MODE_PRIVATE).all
                val bytes = PrefsXml.encode(values).toByteArray(Charsets.UTF_8)
                entries += BackupEntrySource(
                    "prefs/$name.xml", bytes.size.toLong(),
                ) { ByteArrayInputStream(bytes) }
            }

            // --- sidecars
            val sidecarDirs = SIDECAR_DIRS +
                OPTIONAL_SIDECAR_DIRS.filter { File(context.filesDir, it).isDirectory }
            var sidecarCount = 0
            for (dir in sidecarDirs) {
                val files = File(context.filesDir, dir)
                    .listFiles { f -> f.isFile }?.sortedBy { it.name }
                    ?: emptyList()
                for (file in files) {
                    sidecarCount++
                    entries += BackupEntrySource(
                        "sidecars/$dir/${file.name}", file.length(),
                    ) { file.inputStream() }
                }
            }

            // --- crash log (opt-in)
            var crashLogIncluded = false
            if (includeCrashLog) {
                val file = File(context.filesDir, CRASH_LOG_NAME)
                if (file.isFile && file.length() > 0) {
                    crashLogIncluded = true
                    entries += BackupEntrySource(
                        "files/$CRASH_LOG_NAME", file.length(),
                    ) { file.inputStream() }
                }
            }

            // --- recordings (opt-in, streamed from MediaStore)
            val recordings = if (includeRecordings) {
                queryRecordings(context)
            } else {
                emptyList()
            }
            val usedNames = HashSet<String>()
            val recordingEntries = mutableListOf<RecordingEntry>()
            for (recording in recordings) {
                val uniqueName = uniqueEntryName(recording.name, usedNames)
                recordingEntries += RecordingEntry(uniqueName, recording.sizeBytes)
                val uri = recording.uri
                entries += BackupEntrySource(
                    "recordings/$uniqueName", recording.sizeBytes,
                ) {
                    context.contentResolver.openInputStream(uri)
                        ?: throw BackupException(
                            "Could not open recording ${recording.name} for backup.")
                }
            }

            val manifest = BackupManifest(
                createdEpochMs = System.currentTimeMillis(),
                appVersion = appVersion(context),
                includesRecordings = includeRecordings,
                includesCrashLog = crashLogIncluded,
                prefsCount = prefsNames.size,
                sidecarCount = sidecarCount,
                recordingsCount = recordingEntries.size,
                recordingsBytes = recordingEntries.sumOf { it.sizeBytes },
                totalPayloadBytes = entries.sumOf { it.sizeBytes },
                sidecarDirs = sidecarDirs,
                prefsNames = prefsNames,
                recordings = recordingEntries,
            )

            val out = context.contentResolver.openOutputStream(destination, "wt")
                ?: throw BackupException("Could not open the chosen file for writing.")
            val passwordChars = password.toCharArray()
            try {
                BackupFormat.write(out, passwordChars, manifest, entries,
                    onProgress = onProgress)
            } finally {
                passwordChars.fill('\u0000')
            }
            return manifest
        } catch (e: BackupException) {
            CrashLog.logError("backup.export", e)
            throw e
        } catch (t: Throwable) {
            CrashLog.logError("backup.export", t)
            throw BackupException("Backup failed: ${t.message}", t)
        }
    }

    /**
     * Verify + read the manifest for the preview dialog. Authenticates
     * the whole file (so a large recordings backup takes a moment) and
     * changes nothing.
     */
    fun preview(
        context: Context,
        source: Uri,
        password: String,
        onProgress: ((doneBytes: Long) -> Unit)? = null,
    ): BackupManifest {
        try {
            val input = openInput(context, source)
            val passwordChars = password.toCharArray()
            try {
                return input.use {
                    BackupFormat.readManifest(it, passwordChars, onProgress)
                }
            } finally {
                passwordChars.fill('\u0000')
            }
        } catch (e: BackupException) {
            CrashLog.logError("backup.preview", e)
            throw e
        } catch (t: Throwable) {
            CrashLog.logError("backup.preview", t)
            throw BackupException("Could not open the backup: ${t.message}", t)
        }
    }

    /**
     * Restore after a full verify pass. [mode] decides merge vs
     * replace (see file header). Caller should advise restarting the
     * app afterwards. Partial application is possible only if local IO
     * fails mid-apply (authenticity is proven before anything changes).
     */
    fun restore(
        context: Context,
        source: Uri,
        password: String,
        mode: RestoreMode,
        onProgress: ((doneBytes: Long, totalBytes: Long) -> Unit)? = null,
    ): RestoreSummary {
        try {
            val passwordChars = password.toCharArray()
            try {
                // Pass 1: authenticate everything before touching data.
                val manifest = openInput(context, source).use {
                    BackupFormat.readManifest(it, passwordChars)
                }

                // Pass 2: apply.
                var prefsApplied = 0
                var sidecarsWritten = 0
                var sidecarsSkipped = 0
                var recordingsRestored = 0
                var recordingsSkipped = 0
                var crashLogRestored = false
                var doneBytes = 0L
                val existingRecordings = queryRecordings(context)
                    .groupBy({ it.name }, { it.sizeBytes })
                val recordingSizes = manifest.recordings
                    .associate { it.name to it.sizeBytes }
                var replacePrepared = false

                fun prepareReplace() {
                    if (replacePrepared || mode != RestoreMode.REPLACE) return
                    replacePrepared = true
                    // Empty the sidecar dirs the backup knows about.
                    for (dir in manifest.sidecarDirs) {
                        if (dir !in SIDECAR_DIRS + OPTIONAL_SIDECAR_DIRS) continue
                        File(context.filesDir, dir).listFiles()
                            ?.forEach { if (it.isFile) it.delete() }
                    }
                    // Known prefs absent from the backup are cleared.
                    for (name in KNOWN_PREFS) {
                        if (name !in manifest.prefsNames) {
                            context.getSharedPreferences(name, Context.MODE_PRIVATE)
                                .edit().clear().commit()
                        }
                    }
                }

                openInput(context, source).use { input ->
                    BackupFormat.forEachEntry(input, passwordChars) { name, entry ->
                        prepareReplace()
                        when {
                            name.startsWith("prefs/") && name.endsWith(".xml") -> {
                                val prefsName = name
                                    .removePrefix("prefs/").removeSuffix(".xml")
                                val bytes = BackupFormat.readEntryBytes(
                                    entry, MAX_PREFS_BYTES)
                                doneBytes += bytes.size
                                if (SAFE_NAME.matches(prefsName)) {
                                    applyPrefs(context, prefsName, bytes, mode)
                                    prefsApplied++
                                }
                            }
                            name.startsWith("sidecars/") -> {
                                val parts = name.removePrefix("sidecars/")
                                    .split("/", limit = 2)
                                val dir = parts.getOrNull(0).orEmpty()
                                val fileName = parts.getOrNull(1).orEmpty()
                                if (dir in SIDECAR_DIRS + OPTIONAL_SIDECAR_DIRS &&
                                    isSafeFileName(fileName)
                                ) {
                                    val target = File(
                                        File(context.filesDir, dir), fileName)
                                    if (mode == RestoreMode.MERGE && target.exists()) {
                                        doneBytes += BackupFormat.drainCounting(entry)
                                        sidecarsSkipped++
                                    } else {
                                        doneBytes += writeEntryToFile(
                                            entry, target, MAX_SIDECAR_BYTES)
                                        sidecarsWritten++
                                    }
                                } else {
                                    doneBytes += BackupFormat.drainCounting(entry)
                                    sidecarsSkipped++
                                }
                            }
                            name == "files/$CRASH_LOG_NAME" -> {
                                val target = File(context.filesDir, CRASH_LOG_NAME)
                                if (mode == RestoreMode.MERGE && target.exists()) {
                                    doneBytes += BackupFormat.drainCounting(entry)
                                } else {
                                    doneBytes += writeEntryToFile(
                                        entry, target, MAX_SIDECAR_BYTES)
                                    crashLogRestored = true
                                }
                            }
                            name.startsWith("recordings/") -> {
                                val fileName = name.removePrefix("recordings/")
                                val size = recordingSizes[fileName] ?: -1L
                                val existingSizes =
                                    existingRecordings[fileName].orEmpty()
                                val duplicate = when (mode) {
                                    RestoreMode.MERGE -> existingSizes.isNotEmpty()
                                    RestoreMode.REPLACE -> size in existingSizes
                                }
                                if (!isSafeFileName(fileName) || duplicate) {
                                    doneBytes += BackupFormat.drainCounting(entry)
                                    recordingsSkipped++
                                } else {
                                    val written = insertRecording(
                                        context, fileName, entry)
                                    doneBytes += written
                                    if (written >= 0) recordingsRestored++
                                    else recordingsSkipped++
                                }
                            }
                            else -> doneBytes += BackupFormat.drainCounting(entry)
                        }
                        onProgress?.invoke(doneBytes, manifest.totalPayloadBytes)
                    }
                }
                return RestoreSummary(
                    mode = mode,
                    prefsApplied = prefsApplied,
                    sidecarsWritten = sidecarsWritten,
                    sidecarsSkipped = sidecarsSkipped,
                    recordingsRestored = recordingsRestored,
                    recordingsSkipped = recordingsSkipped,
                    crashLogRestored = crashLogRestored,
                )
            } finally {
                passwordChars.fill('\u0000')
            }
        } catch (e: BackupException) {
            CrashLog.logError("backup.restore", e)
            throw e
        } catch (t: Throwable) {
            CrashLog.logError("backup.restore", t)
            throw BackupException("Restore failed: ${t.message}", t)
        }
    }

    // ---- internals ----

    private fun openInput(context: Context, source: Uri): InputStream =
        context.contentResolver.openInputStream(source)
            ?: throw BackupException("Could not open the chosen backup file.")

    private fun discoverPrefsNames(context: Context): List<String> {
        val names = LinkedHashSet(KNOWN_PREFS)
        try {
            val dir = File(context.dataDir, "shared_prefs")
            dir.listFiles { f -> f.isFile && f.name.endsWith(".xml") }
                ?.forEach { names += it.name.removeSuffix(".xml") }
        } catch (_: Throwable) {
            // Known names still cover settings/modes/lock/favorites.
        }
        return names.filter { SAFE_NAME.matches(it) }.sorted()
    }

    private fun applyPrefs(
        context: Context,
        prefsName: String,
        xmlBytes: ByteArray,
        mode: RestoreMode,
    ) {
        val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        val incoming = try {
            PrefsXml.decode(String(xmlBytes, Charsets.UTF_8))
        } catch (t: Throwable) {
            if (mode == RestoreMode.REPLACE) {
                // Unparseable XML: fall back to overwriting the file
                // itself; takes effect after an app restart.
                val dir = File(context.dataDir, "shared_prefs")
                dir.mkdirs()
                File(dir, "$prefsName.xml").writeBytes(xmlBytes)
                return
            }
            throw BackupException(
                "Backup preferences '$prefsName' could not be read for merging.", t)
        }
        val values = when (mode) {
            RestoreMode.REPLACE -> incoming
            RestoreMode.MERGE -> PrefsXml.merge(prefs.all, incoming)
        }
        val editor = prefs.edit()
        if (mode == RestoreMode.REPLACE) editor.clear()
        for ((key, value) in values) putValue(editor, key, value)
        if (!editor.commit()) {
            throw BackupException("Could not save restored preferences '$prefsName'.")
        }
    }

    private fun putValue(
        editor: SharedPreferences.Editor,
        key: String,
        value: Any,
    ) {
        when (value) {
            is String -> editor.putString(key, value)
            is Set<*> -> {
                @Suppress("UNCHECKED_CAST")
                editor.putStringSet(key, value as Set<String>)
            }
            is Int -> editor.putInt(key, value)
            is Long -> editor.putLong(key, value)
            is Float -> editor.putFloat(key, value)
            is Boolean -> editor.putBoolean(key, value)
            else -> editor.putString(key, value.toString())
        }
    }

    private fun writeEntryToFile(
        entry: InputStream,
        target: File,
        maxBytes: Int,
    ): Long {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, target.name + ".restore-tmp")
        var total = 0L
        try {
            BufferedOutputStream(tmp.outputStream()).use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val read = entry.read(buf)
                    if (read < 0) break
                    total += read
                    if (total > maxBytes) {
                        throw BackupException(
                            "Backup entry ${target.name} is unexpectedly large.")
                    }
                    out.write(buf, 0, read)
                }
            }
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            return total
        } catch (t: Throwable) {
            tmp.delete()
            throw t
        }
    }

    /** Insert into MediaStore pending, stream, publish. -1 on failure. */
    private fun insertRecording(
        context: Context,
        displayName: String,
        entry: InputStream,
    ): Long {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Video.Media.MIME_TYPE, mimeFor(displayName))
            put(MediaStore.Video.Media.RELATIVE_PATH, RECORDINGS_PATH)
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return -1
        var total = 0L
        try {
            val out = resolver.openOutputStream(uri, "wt")
                ?: throw IOException("Could not open MediaStore entry")
            BufferedOutputStream(out).use { buffered ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val read = entry.read(buf)
                    if (read < 0) break
                    buffered.write(buf, 0, read)
                    total += read
                }
            }
            val publish = ContentValues().apply {
                put(MediaStore.Video.Media.IS_PENDING, 0)
            }
            resolver.update(uri, publish, null, null)
            return total
        } catch (t: Throwable) {
            try { resolver.delete(uri, null, null) } catch (_: Throwable) {}
            CrashLog.logError("backup.restoreRecording", t)
            return -1
        }
    }

    private class MediaRecording(
        val uri: Uri,
        val name: String,
        val sizeBytes: Long,
    )

    private fun queryRecordings(context: Context): List<MediaRecording> {
        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.SIZE,
        )
        val result = mutableListOf<MediaRecording>()
        context.contentResolver.query(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            projection,
            "${MediaStore.Video.Media.RELATIVE_PATH} LIKE ?",
            arrayOf("$RECORDINGS_PATH%"),
            "${MediaStore.Video.Media.DATE_ADDED} ASC",
        )?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
            val nameCol =
                cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
            val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)
            while (cursor.moveToNext()) {
                val name = cursor.getString(nameCol) ?: continue
                result += MediaRecording(
                    uri = ContentUris.withAppendedId(
                        MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                        cursor.getLong(idCol)),
                    name = name,
                    sizeBytes = cursor.getLong(sizeCol).coerceAtLeast(0),
                )
            }
        }
        return result
    }

    private fun uniqueEntryName(name: String, used: MutableSet<String>): String {
        val cleaned = name.replace('/', '_').replace('\\', '_')
            .ifBlank { "recording.mp4" }
        if (used.add(cleaned)) return cleaned
        val dot = cleaned.lastIndexOf('.')
        val base = if (dot > 0) cleaned.substring(0, dot) else cleaned
        val ext = if (dot > 0) cleaned.substring(dot) else ""
        var n = 2
        while (true) {
            val candidate = "$base ($n)$ext"
            if (used.add(candidate)) return candidate
            n++
        }
    }

    private fun isSafeFileName(name: String): Boolean =
        name.isNotBlank() && name != "." && name != ".." &&
            '/' !in name && '\\' !in name && '\u0000' !in name

    private fun mimeFor(name: String): String =
        when (name.substringAfterLast('.', "").lowercase(Locale.US)) {
            "webm" -> "video/webm"
            "mkv" -> "video/x-matroska"
            "mov" -> "video/quicktime"
            "3gp" -> "video/3gpp"
            else -> "video/mp4"
        }

    private fun appVersion(context: Context): String = try {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION") info.versionCode.toLong()
        }
        "${info.versionName} ($code)"
    } catch (_: Throwable) {
        "unknown"
    }
}
