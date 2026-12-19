package com.bisto.screenrecorder

import com.bisto.screenrecorder.core.BackupEntrySource
import com.bisto.screenrecorder.core.BackupException
import com.bisto.screenrecorder.core.BackupFormat
import com.bisto.screenrecorder.core.BackupManifest
import com.bisto.screenrecorder.core.PrefsXml
import com.bisto.screenrecorder.core.RecordingEntry
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/**
 * Pure-JVM tests for the V5 backup format: AES-256-GCM + PBKDF2 +
 * streamed ZIP, manifest counts, and SharedPreferences XML merge.
 * No Android APIs are touched.
 */
class BackupTest {

    private val password = "correct horse battery".toCharArray()

    private fun sampleEntries(): List<Pair<String, ByteArray>> = listOf(
        "prefs/recorder_settings.xml" to
            PrefsXml.encode(mapOf("fps" to 60, "watermarkText" to "Leklaro"))
                .toByteArray(Charsets.UTF_8),
        "prefs/library_prefs.xml" to
            PrefsXml.encode(mapOf("favorites" to setOf("a.mp4", "b.mp4")))
                .toByteArray(Charsets.UTF_8),
        "sidecars/bookmarks/a.mp4.json" to "[{\"atMs\":1000}]".toByteArray(),
        "sidecars/transcripts/a.mp4.json" to "[]".toByteArray(),
        "recordings/a.mp4" to ByteArray(200_000) { (it % 251).toByte() },
        "recordings/b.mp4" to ByteArray(1234) { 7 },
    )

    private fun sampleManifest(
        entries: List<Pair<String, ByteArray>>,
    ): BackupManifest {
        val recordings = entries.filter { it.first.startsWith("recordings/") }
        return BackupManifest(
            createdEpochMs = 1_767_000_000_000L,
            appVersion = "1.4.0 (6)",
            includesRecordings = true,
            includesCrashLog = false,
            prefsCount = entries.count { it.first.startsWith("prefs/") },
            sidecarCount = entries.count { it.first.startsWith("sidecars/") },
            recordingsCount = recordings.size,
            recordingsBytes = recordings.sumOf { it.second.size.toLong() },
            totalPayloadBytes = entries.sumOf { it.second.size.toLong() },
            sidecarDirs = listOf("bookmarks", "transcripts", "smartmeta"),
            prefsNames = listOf("library_prefs", "recorder_settings"),
            recordings = recordings.map {
                RecordingEntry(
                    it.first.removePrefix("recordings/"),
                    it.second.size.toLong(),
                )
            },
        )
    }

    private fun encrypt(
        entries: List<Pair<String, ByteArray>> = sampleEntries(),
        manifest: BackupManifest = sampleManifest(entries),
        password: CharArray = this.password,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        BackupFormat.write(
            out, password, manifest,
            entries.map { (name, bytes) ->
                BackupEntrySource(name, bytes.size.toLong()) {
                    ByteArrayInputStream(bytes)
                }
            },
        )
        return out.toByteArray()
    }

    // ---- round trip ----

    @Test
    fun roundTripRestoresEveryEntryByteForByte() {
        val entries = sampleEntries()
        val encrypted = encrypt(entries)
        val restored = LinkedHashMap<String, ByteArray>()
        val manifest = BackupFormat.forEachEntry(
            ByteArrayInputStream(encrypted), password,
        ) { name, input -> restored[name] = input.readBytes() }
        assertEquals(sampleManifest(entries), manifest)
        assertEquals(entries.map { it.first }, restored.keys.toList())
        for ((name, bytes) in entries) {
            assertArrayEquals("entry $name", bytes, restored[name])
        }
    }

    @Test
    fun headerIsMagicVersionAndStrongKdf() {
        val encrypted = encrypt()
        assertEquals("LEKLAROB", String(encrypted, 0, 8, Charsets.US_ASCII))
        val version = (encrypted[8].toInt() and 0xFF shl 8) or
            (encrypted[9].toInt() and 0xFF)
        assertEquals(BackupFormat.VERSION, version)
        val iterations = (encrypted[10].toInt() and 0xFF shl 24) or
            (encrypted[11].toInt() and 0xFF shl 16) or
            (encrypted[12].toInt() and 0xFF shl 8) or
            (encrypted[13].toInt() and 0xFF)
        assertTrue("iterations=$iterations", iterations >= 120_000)
        // Plaintext must not leak: entry names / prefs content are inside
        // the ciphertext, not visible in the file.
        val asText = String(encrypted, Charsets.ISO_8859_1)
        assertFalse(asText.contains("recorder_settings"))
        assertFalse(asText.contains("watermarkText"))
        assertFalse(asText.contains("manifest.json"))
    }

    @Test
    fun samePasswordProducesDifferentFiles() {
        // Random salt + IV per backup.
        val first = encrypt()
        val second = encrypt()
        assertFalse(first.contentEquals(second))
    }

    // ---- wrong password / tamper ----

    @Test
    fun wrongPasswordFailsWithClearError() {
        val encrypted = encrypt()
        try {
            BackupFormat.readManifest(
                ByteArrayInputStream(encrypted),
                "wrong password".toCharArray(),
            )
            fail("expected BackupException")
        } catch (e: BackupException) {
            assertTrue(e.message!!.contains("Wrong password"))
        }
    }

    @Test
    fun tamperedCiphertextIsDetected() {
        val encrypted = encrypt()
        // Flip a byte well inside the ciphertext (last bytes are the tag).
        encrypted[encrypted.size - 20] =
            (encrypted[encrypted.size - 20].toInt() xor 0xFF).toByte()
        try {
            BackupFormat.readManifest(ByteArrayInputStream(encrypted), password)
            fail("expected BackupException")
        } catch (e: BackupException) {
            assertTrue(e.message!!.contains("Wrong password"))
        }
    }

    @Test
    fun tamperedHeaderIsDetected() {
        val encrypted = encrypt()
        // Header is GCM AAD: flipping a salt byte breaks authentication
        // (and derives a different key).
        encrypted[15] = (encrypted[15].toInt() xor 0x01).toByte()
        try {
            BackupFormat.readManifest(ByteArrayInputStream(encrypted), password)
            fail("expected BackupException")
        } catch (e: BackupException) {
            // any clear BackupException is fine
        }
    }

    @Test
    fun truncatedFileIsDetected() {
        val encrypted = encrypt()
        val truncated = encrypted.copyOf(encrypted.size / 2)
        try {
            BackupFormat.readManifest(ByteArrayInputStream(truncated), password)
            fail("expected BackupException")
        } catch (e: BackupException) {
            // expected
        }
    }

    @Test
    fun notABackupIsRejected() {
        try {
            BackupFormat.readManifest(
                ByteArrayInputStream("hello world, not a backup".toByteArray()),
                password,
            )
            fail("expected BackupException")
        } catch (e: BackupException) {
            assertTrue(e.message!!.contains("Not a Leklaro backup"))
        }
    }

    // ---- manifest ----

    @Test
    fun manifestCountsAreVerifiedAgainstEntries() {
        val entries = sampleEntries()
        val lyingManifest = sampleManifest(entries).copy(recordingsCount = 99)
        val encrypted = encrypt(entries, lyingManifest)
        try {
            BackupFormat.readManifest(ByteArrayInputStream(encrypted), password)
            fail("expected BackupException")
        } catch (e: BackupException) {
            assertTrue(e.message!!.contains("manifest"))
        }
    }

    @Test
    fun manifestJsonRoundTrips() {
        val manifest = sampleManifest(sampleEntries()).copy(
            appVersion = "1.4.0 \"beta\" \\ (6)",
            recordings = listOf(RecordingEntry("my \"clip\" [1].mp4", 42)),
        )
        assertEquals(manifest, BackupManifest.parse(manifest.toJson()))
    }

    @Test
    fun readManifestReturnsCountsForPreview() {
        val entries = sampleEntries()
        val manifest = BackupFormat.readManifest(
            ByteArrayInputStream(encrypt(entries)), password)
        assertEquals(2, manifest.prefsCount)
        assertEquals(2, manifest.sidecarCount)
        assertEquals(2, manifest.recordingsCount)
        assertEquals(201_234L, manifest.recordingsBytes)
        assertTrue(manifest.includesRecordings)
        assertFalse(manifest.includesCrashLog)
        assertEquals(
            listOf("bookmarks", "transcripts", "smartmeta"),
            manifest.sidecarDirs,
        )
    }

    @Test
    fun emptyBackupRoundTrips() {
        val manifest = BackupManifest(
            createdEpochMs = 0L,
            appVersion = "1.4.0 (6)",
            includesRecordings = false,
            includesCrashLog = false,
            prefsCount = 0,
            sidecarCount = 0,
            recordingsCount = 0,
            recordingsBytes = 0,
            totalPayloadBytes = 0,
            sidecarDirs = listOf("bookmarks", "transcripts", "smartmeta"),
            prefsNames = emptyList(),
            recordings = emptyList(),
        )
        val encrypted = encrypt(emptyList(), manifest)
        assertEquals(
            manifest,
            BackupFormat.readManifest(ByteArrayInputStream(encrypted), password),
        )
    }

    // ---- prefs XML ----

    @Test
    fun prefsXmlRoundTripsAllTypes() {
        val values = mapOf<String, Any>(
            "name" to "Leklaro <&> \"quoted\" 'apos'",
            "favorites" to setOf("a.mp4", "b & c.mp4"),
            "fps" to 60,
            "startedAt" to 1_767_000_000_000L,
            "opacity" to 0.75f,
            "captions" to true,
            "empty" to "",
        )
        assertEquals(values, PrefsXml.decode(PrefsXml.encode(values)))
    }

    @Test
    fun prefsXmlDecodesAndroidWrittenFormat() {
        // Shape SharedPreferences itself writes to shared_prefs/*.xml.
        val xml = """
            <?xml version='1.0' encoding='utf-8' standalone='yes' ?>
            <map>
                <string name="watermarkText">Hello &amp; welcome</string>
                <set name="favorites">
                    <string>clip.mp4</string>
                </set>
                <int name="fps" value="30" />
                <long name="when" value="123456789" />
                <float name="size" value="18.0" />
                <boolean name="shake" value="false" />
            </map>
        """.trimIndent()
        val decoded = PrefsXml.decode(xml)
        assertEquals("Hello & welcome", decoded["watermarkText"])
        assertEquals(setOf("clip.mp4"), decoded["favorites"])
        assertEquals(30, decoded["fps"])
        assertEquals(123456789L, decoded["when"])
        assertEquals(18.0f, decoded["size"])
        assertEquals(false, decoded["shake"])
    }

    @Test
    fun prefsMergeUnionsSetsAndBackupWinsConflicts() {
        val existing = mapOf<String, Any>(
            "favorites" to setOf("mine.mp4"),
            "fps" to 30,
            "onlyMine" to "keep",
        )
        val incoming = mapOf<String, Any>(
            "favorites" to setOf("theirs.mp4"),
            "fps" to 60,
        )
        val merged = PrefsXml.merge(existing, incoming)
        assertEquals(setOf("mine.mp4", "theirs.mp4"), merged["favorites"])
        assertEquals(60, merged["fps"])
        assertEquals("keep", merged["onlyMine"])
    }
}
