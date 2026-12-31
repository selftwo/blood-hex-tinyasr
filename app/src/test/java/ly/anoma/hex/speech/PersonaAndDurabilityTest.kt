package ly.anoma.hex.speech

import ly.anoma.hex.recordings.DurableWavWriter
import ly.anoma.hex.recordings.RecordingEntry
import ly.anoma.hex.recordings.RecordingStore
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile

class PersonaAndDurabilityTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    // Persona 1: Traveler doing long dictation whose phone crashes / kills IME mid-recording
    @Test
    fun personaTraveler_longDictationAndCrashRecoveryPreservesAllAudio() {
        val dir = tempFolder.newFolder("traveler_recordings")
        val id = "rec_travel_flight_01"
        val wavFile = RecordingStore.wavFileFor(dir, id)

        // Simulate streaming 4 seconds of 16 kHz mono audio (64,000 samples = 128,000 bytes)
        val chunk = ShortArray(1600) { i -> ((i * 13) % 10000).toShort() }
        DurableWavWriter(wavFile).use { writer ->
            repeat(40) { writer.appendPcm16(chunk, 0, chunk.size) }
            assertEquals(4000L, writer.durationMs)
        }
        assertEquals(44L + 128_000L, wavFile.length())

        // Now simulate a SIGKILL mid-dictation: overwrite WAV header with 0-byte length + append 1 stray odd byte
        RandomAccessFile(wavFile, "rw").use { raf ->
            raf.seek(0L)
            raf.write(BloodCoreNative.wavHeader(0L))
            raf.seek(raf.length())
            raf.writeByte(0x7F) // odd trailing byte from mid-sample crash
        }
        RecordingStore.upsertIn(
            dir,
            RecordingEntry(
                id = id,
                createdAtMs = 1_767_200_000_000L,
                durationMs = 0L,
                language = "en",
                packId = "en-es-it-pt",
                audioPath = wavFile.absolutePath,
                audioBytes = 44L,
                transcript = "",
                targetApp = "WhatsApp",
                status = "recording"
            )
        )

        // Simulate also an orphan WAV whose sidecar was never written before process death
        val orphanId = "rec_orphan_crash"
        val orphanWav = RecordingStore.wavFileFor(dir, orphanId)
        DurableWavWriter(orphanWav).use { writer ->
            repeat(15) { writer.appendPcm16(chunk, 0, chunk.size) } // 1.5s
        }
        RandomAccessFile(orphanWav, "rw").use { raf ->
            raf.seek(0L)
            raf.write(BloodCoreNative.wavHeader(0L))
        }

        // On app relaunch, RecordingStore.refreshIn repairs BOTH WAV headers and marks them "interrupted"
        val recovered = RecordingStore.refreshIn(dir)
        assertEquals(2, recovered.size)

        val mainEntry = recovered.first { it.id == id }
        assertEquals("interrupted", mainEntry.status)
        assertEquals(4000L, mainEntry.durationMs)
        assertEquals(44L + 128_000L, wavFile.length()) // odd byte trimmed, header patched!
        val checkMain = DurableWavWriter.inspectAndRepair(wavFile)
        assertNotNull(checkMain)
        assertFalse(checkMain!!.first) // already clean now!
        assertEquals(4000L, checkMain.second)

        val orphanEntry = recovered.first { it.id == orphanId }
        assertEquals("interrupted", orphanEntry.status)
        assertEquals(1500L, orphanEntry.durationMs)
    }

    // Persona 2: Bilingual Indian user speaking English, Hindi, Hinglish, and regional Indian languages
    @Test
    fun personaBilingualIndia_prebundledPacksAndHinglishFormatting() {
        val prebundled = TinyAsrCatalog.packs.filter { it.prebundled }.map { it.id }.toSet()
        assertTrue("English pack must be prebundled", "en-es-it-pt" in prebundled)
        assertTrue("Hindi pack must be prebundled", "hi-mr-ur" in prebundled)
        assertTrue("Catalog must cover >= 37 TinyASR packs", TinyAsrCatalog.packs.size >= 37)

        // Verify Indian language routing
        assertEquals("en-es-it-pt", BloodCoreNative.packForLang("en-IN"))
        assertEquals("hi-mr-ur", BloodCoreNative.packForLang("hi_IN"))
        assertEquals("hi-mr-ur", BloodCoreNative.packForLang("hi-Deva"))
        assertEquals("hi-mr-ur", BloodCoreNative.packForLang("mr"))
        assertEquals("hi-mr-ur", BloodCoreNative.packForLang("ur"))
        assertEquals("ta-te-kn-ml", BloodCoreNative.packForLang("ta"))
        assertEquals("ta-te-kn-ml", BloodCoreNative.packForLang("te"))
        assertEquals("gu-bn-pa-si-or-as", BloodCoreNative.packForLang("gu"))
        assertEquals("bn", BloodCoreNative.packForLang("bn"))

        // Verify TinyLID candidate list prioritizes English + Hindi cleanly without duplicate hi-Deva
        val cands = BloodCoreNative.lidCandidates(listOf("en-es-it-pt", "hi-mr-ur"), listOf("hi", "en"))
        assertTrue(cands.startsWith("hi,en,"))
        assertFalse(cands.contains("hi-Deva"))
        assertTrue(cands.contains("mr"))
        assertTrue(cands.contains("ur"))

        // Verify Hinglish + Devanagari SRT and timestamped text formatting
        val hinglishWords = """[
            {"text":"नमस्ते","start":0.2,"end":0.6},
            {"text":"भाई,","start":0.6,"end":1.0},
            {"text":"S23","start":1.0,"end":1.4},
            {"text":"Ultra","start":1.4,"end":1.8},
            {"text":"पर","start":1.8,"end":2.0},
            {"text":"TinyASR","start":2.0,"end":2.6},
            {"text":"सुपर","start":2.6,"end":3.0},
            {"text":"फास्ट","start":3.0,"end":3.4},
            {"text":"है।","start":3.4,"end":3.8}
        ]"""
        val srt = BloodCoreNative.formatSrt(hinglishWords)
        assertTrue(srt.contains("00:00:00,200 --> 00:00:03,800"))
        assertTrue(srt.contains("नमस्ते भाई, S23 Ultra पर TinyASR सुपर फास्ट है।"))

        val ts = BloodCoreNative.formatTimestampedTxt(hinglishWords)
        assertEquals("[00:00] नमस्ते भाई, S23 Ultra पर TinyASR सुपर फास्ट है।", ts)
    }

    // Persona 3: Wispr Flow Archivist searching, analyzing, and importing recordings
    @Test
    fun personaWisprFlowArchivist_searchStatsAndAudioResampling() {
        val entries = listOf(
            RecordingEntry(
                id = "r1", createdAtMs = 1_000L, durationMs = 60_000L, language = "en",
                packId = "en-es-it-pt", audioPath = "/tmp/r1.wav", audioBytes = 1_920_044L,
                transcript = "Send the flight confirmation to hotel concierge in Mumbai.",
                targetApp = "Gmail", status = "completed", wordCount = 120, starred = false
            ),
            RecordingEntry(
                id = "r2", createdAtMs = 2_000L, durationMs = 120_000L, language = "hi",
                packId = "hi-mr-ur", audioPath = "/tmp/r2.wav", audioBytes = 3_840_044L,
                transcript = "Mumbai airport terminal two se cab book kar li hai.",
                targetApp = "WhatsApp", status = "completed", wordCount = 240, starred = true
            ),
            RecordingEntry(
                id = "r3", createdAtMs = 3_000L, durationMs = 30_000L, language = "en",
                packId = "en-es-it-pt", audioPath = "/tmp/r3.wav", audioBytes = 960_044L,
                transcript = "", targetApp = "Notes", status = "interrupted", wordCount = 0
            )
        )

        val mumbaiHits = RecordingStore.search(entries, "mumbai")
        assertEquals(2, mumbaiHits.size)
        val whatsappHits = RecordingStore.search(entries, "whatsapp airport")
        assertEquals(1, whatsappHits.size)
        assertEquals("r2", whatsappHits.first().id)

        val stats = RecordingStore.stats(entries)
        assertEquals(3, stats.totalRecordings)
        assertEquals(2, stats.completedRecordings)
        assertEquals(1, stats.interruptedRecordings)
        assertEquals(360, stats.totalWords)
        assertEquals(210_000L, stats.totalDurationMs)
        assertTrue(stats.avgWpm >= 100)
        assertTrue(stats.estimatedMinutesSaved >= 5)

        // Stereo 48 kHz -> Mono 16 kHz linear resampler verification
        val stereo48k = ShortArray(48_000 * 2) { idx -> if (idx % 2 == 0) 1000 else 3000 }
        val mono16k = RecordingStore.downsampleToMono16k(stereo48k, channels = 2, sampleRate = 48_000)
        assertEquals(16_000, mono16k.size)
        assertEquals(2000.toShort(), mono16k[8000])
    }

    // Persona 4: Live streaming dictation with partials, commits, EOU, and TinyPar paragraphs
    @Test
    fun personaLiveStreamer_commitPartialEouAndParagraphReplace() {
        val s1 = TinyAsrEventParser.merge(
            null,
            """[{"type":"partial","open":[{"text":"Hello","start":0.1,"end":0.3}],"tail":[{"text":"world...","start":0.3,"end":0.6}]}]"""
        )
        assertEquals("", s1.committedText)
        assertEquals("Hello world...", s1.partialText)
        assertEquals(2, s1.wordCount)

        val s2 = TinyAsrEventParser.merge(
            s1,
            """[{"type":"commit","words":[{"text":"Hello,","start":0.1,"end":0.3},{"text":"world.","start":0.3,"end":0.6}]},{"type":"eou","at":0.9,"p":0.92}]"""
        )
        assertEquals("Hello, world.", s2.committedText)
        assertEquals("", s2.partialText)
        assertTrue(s2.eouDetected)

        val s3 = TinyAsrEventParser.merge(
            s2,
            """[{"type":"replace","words":[{"text":"Hello,","start":0.1,"end":0.3},{"text":"world.","start":0.3,"end":0.6},{"text":"\n\n","start":0.6,"end":0.6,"join":true},{"text":"Next","start":1.2,"end":1.5},{"text":"paragraph.","start":1.5,"end":2.0}]}]"""
        )
        assertEquals("Hello, world.\n\nNext paragraph.", s3.committedText)
        assertEquals(4, s3.wordCount)
    }

    // Persona 5: Chaos & hostile inputs never crash
    @Test
    fun personaChaos_corruptFilesAndMalformedJsonNeverCrash() {
        // Malformed JSON
        val badSnap = TinyAsrEventParser.merge(null, "{not valid json[[[")
        assertEquals("", badSnap.fullText)
        assertEquals(0, badSnap.wordCount)

        // Corrupt non-RIFF WAV file
        val badFile = File(tempFolder.root, "corrupt.wav")
        badFile.writeBytes("NOT_A_WAV_FILE_AT_ALL_01234567890123456789012345".toByteArray())
        assertNull(DurableWavWriter.inspectAndRepair(badFile))

        // Truncated 10-byte file
        val tinyFile = File(tempFolder.root, "tiny.wav")
        tinyFile.writeBytes(ByteArray(10))
        assertNull(DurableWavWriter.inspectAndRepair(tinyFile))

        // Huge 5 GiB WAV header clamping (must not overflow uint32)
        val clampedHdr = BloodCoreNative.wavHeader(5_000_000_000L)
        assertEquals(44, clampedHdr.size)
        assertEquals("RIFF", String(clampedHdr, 0, 4, Charsets.US_ASCII))
    }

    // Persona 6: Audit regression checks (Devanagari danda, Hinglish QWERTY, active-recording protection, stub pruning)
    @Test
    fun personaAuditRegressions_devanagariDandaHinglishQwertyAndActiveRecordingProtection() {
        // 1. Devanagari danda (।) must NOT get a stray English period appended in Polished mode
        val hiOpts = SpeechOptions(Style.Polished, DictationLanguage.Hindi, clean = true, translate = false)
        assertEquals("नमस्ते दुनिया।", SpokenText.format("नमस्ते दुनिया।", hiOpts))
        assertEquals("क्या हाल है?", SpokenText.format("क्या हाल है?", hiOpts))

        // 2. Hindi / Hinglish dictation keeps QWERTY swipe + autocorrect typing layout
        assertEquals(Spoken.English, typingLayout(null, DictationLanguage.Hindi))

        // 3. Active recording must NOT be prematurely truncated/marked interrupted by concurrent refreshIn()
        val dir = tempFolder.newFolder("active_race_recordings")
        val activeId = "rec_live_active_01"
        val activeWav = RecordingStore.wavFileFor(dir, activeId)
        val chunk = ShortArray(1600) { 1000 }
        DurableWavWriter(activeWav).use { writer ->
            repeat(10) { writer.appendPcm16(chunk, 0, chunk.size) } // 1.0s
        }
        RecordingStore.upsertIn(
            dir,
            RecordingEntry(
                id = activeId, createdAtMs = 1_767_300_000_000L, durationMs = 1000L,
                language = "en", packId = "en-es-it-pt", audioPath = activeWav.absolutePath,
                audioBytes = activeWav.length(), transcript = "", targetApp = "Notes", status = "recording"
            )
        )
        RecordingStore.markRecordingActive(activeId)
        try {
            val duringLive = RecordingStore.refreshIn(dir)
            val liveEntry = duringLive.first { it.id == activeId }
            assertEquals("recording", liveEntry.status)
        } finally {
            RecordingStore.markRecordingInactive(activeId)
        }

        // 4. Empty <250ms crashed stub is pruned cleanly on refreshIn()
        val stubId = "rec_empty_stub"
        val stubWav = RecordingStore.wavFileFor(dir, stubId)
        DurableWavWriter(stubWav).use { writer ->
            writer.appendPcm16(ShortArray(1600), 0, 1600) // 100ms < 250ms
        }
        RecordingStore.upsertIn(
            dir,
            RecordingEntry(
                id = stubId, createdAtMs = 1_767_300_001_000L, durationMs = 100L,
                language = "en", packId = "en-es-it-pt", audioPath = stubWav.absolutePath,
                audioBytes = stubWav.length(), transcript = "", targetApp = "Notes", status = "recording"
            )
        )
        val afterRefresh = RecordingStore.refreshIn(dir)
        assertFalse("Empty <250ms crashed stub should be pruned", afterRefresh.any { it.id == stubId })
        assertFalse("Empty stub WAV file should be deleted", stubWav.exists())
    }

    // Persona 7: Malayalam prebundled offline + Manglish QWERTY + RecordingStore cache invalidation
    @Test
    fun personaMalayalamAndCacheInvalidation() {
        val mlPack = TinyAsrCatalog.byId("ta-te-kn-ml")
        assertNotNull(mlPack)
        assertTrue("Malayalam pack must be prebundled offline", mlPack!!.prebundled)
        assertEquals("ta-te-kn-ml", BloodCoreNative.packForLang("ml"))
        assertEquals("ta-te-kn-ml", BloodCoreNative.packForLang("ml-IN"))
        assertEquals(Spoken.English, typingLayout(null, DictationLanguage.Malayalam))

        // Verify Malayalam stays out of automatic() when English layout is active
        assertEquals(DictationLanguage.English, DictationLanguage.automatic(Spoken.English, listOf("en")))

        // Verify RecordingStore search/stats cache invalidates cleanly across upsert/delete
        val dir = tempFolder.newFolder("cache_inval_recordings")
        val e1 = RecordingEntry(
            id = "c1", createdAtMs = 1_767_400_000_000L, durationMs = 10_000L,
            language = "ml", packId = "ta-te-kn-ml", audioPath = File(dir, "c1.wav").absolutePath,
            audioBytes = 320_044L, transcript = "Kochi airport expressway", targetApp = "WhatsApp",
            status = "completed", wordCount = 3
        )
        RecordingStore.upsertIn(dir, e1)
        val list1 = RecordingStore.refreshIn(dir)
        assertEquals(1, RecordingStore.search(list1, "kochi").size)
        assertEquals(3, RecordingStore.stats(list1).totalWords)

        val e2 = e1.copy(id = "c2", transcript = "Mumbai metro ticket", wordCount = 5)
        RecordingStore.upsertIn(dir, e2)
        val list2 = RecordingStore.refreshIn(dir)
        assertEquals(1, RecordingStore.search(list2, "mumbai").size)
        assertEquals(8, RecordingStore.stats(list2).totalWords)

        RecordingStore.deleteIn(dir, "c1")
        val list3 = RecordingStore.refreshIn(dir)
        assertEquals(0, RecordingStore.search(list3, "kochi").size)
        assertEquals(5, RecordingStore.stats(list3).totalWords)
    }
}
