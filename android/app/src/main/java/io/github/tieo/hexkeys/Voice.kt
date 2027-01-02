package io.github.tieo.hexkeys

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/** What a dictation tells the keyboard while it runs; all of it arrives on the main thread. */
class Dictation(
    /** The loudness of the last tenth of a second, 0 to 1. */
    val level: (Float) -> Unit,
    /**
     * Text recognised from one stretch of speech, in the order it was said:
     * the fresh text to put in, the words of it heard before the overlap
     * anchor the previous stretches already put in, and that anchor's word
     * index in the handed-on text (-1 when there are no such words).
     */
    val text: (String, String, Int) -> Unit,
    /** Listening stopped, or a stretch was handed on or finished recognising. */
    val changed: () -> Unit,
    /** The whole dictation re-decoded, replacing what the stretches put in: used when a stretch recognised to nothing. */
    val replace: (String) -> Unit = {},
)

/**
 * Speech input: the model downloaded on request, recording from the
 * microphone at 16 kHz, and handing the recording to the model. A dictation is cut into stretches at pauses; each is recognised
 * while the next is still being spoken and its text put in at once, so a
 * long dictation needs no more than its last stretch recognised after it
 * ends, and nothing said is lost to a length limit. Recording and
 * recognition run off the main thread.
 */
/** Most the debug voice captures may hold on the phone before the oldest go. */
internal const val VOICE_DUMP_CAP_BYTES = 256L * 1024 * 1024

/**
 * Which captures go when the dump is over [capBytes]: the oldest first
 * (names are epoch stamps, so they sort chronologically), only until the
 * rest fits. Under the cap nothing goes, however many dictations a phone
 * has made offline: the monitor collects every pair and deletes it from
 * the phone after a verified pull, so uncollected captures stay until
 * they are collected or storage itself forces a drop.
 */
internal fun retentionDrops(sessions: List<Pair<String, Long>>, capBytes: Long): List<String> {
    var total = sessions.sumOf { it.second }
    val drops = mutableListOf<String>()
    for ((name, size) in sessions) {
        if (total <= capBytes) break
        drops += name
        total -= size
    }
    return drops
}

/** [word] lowercased with marks around it taken off, for comparing words across stretches. */
internal fun cleanedWord(word: String): String =
    word.lowercase().trim { !it.isLetterOrDigit() && it != '\'' }

/** What taking the overlap out of one stretch leaves, and where its kept-before-the-anchor words belong. */
internal class OverlapResult(
    /** The stretch's fresh text: the kept words before the anchor, then the words after the matched segment. */
    val text: String,
    /** The kept words heard before the anchor segment; empty when there are none or they were already handed on. */
    val beforeAnchor: String,
    /** Word index in the previous text where the matched anchor segment starts; -1 when [beforeAnchor] is empty. */
    val anchorWord: Int,
    /** The previous text with this stretch's kept words spliced in where they were said. */
    val merged: String,
)

/**
 * [next] without the words it shares with the end of [previous], fuzzy:
 * the stretch [next] came from starts inside the one before it, so its
 * first words are that stretch's last ones again, recognised afresh and
 * so not word for word. Words of [next] inside the matched window that
 * match nothing after the last matched word still come through: they are
 * new speech the previous stretch misheard or dropped, and discarding
 * them with the overlap loses recognised words.
 */
internal fun overlapOf(previous: String, next: String): OverlapResult {
    val beforeRaw = previous.split(Regex("\\s+")).filter { cleanedWord(it).isNotEmpty() }
    val before = beforeRaw.map(::cleanedWord)
    val words = next.split(Regex("\\s+")).filter { cleanedWord(it).isNotEmpty() }
    val upcoming = words.map(::cleanedWord)
    for (length in minOf(before.size, upcoming.size) downTo 2) {
        // The previous stretch may add a word or two of its own at
        // the end that the next one does not have.
        for (extra in 0..3) {
            val end = before.size - extra
            if (end - length < 0) continue
            val shared = before.subList(end - length, end)
            for (at in 0..6) {
                if (at + length > upcoming.size) continue
                val segment = upcoming.subList(at, at + length)
                val matches = shared.indices.count { shared[it] == segment[it] }
                if (matches >= maxOf(2, (7 * length + 9) / 10) && (shared[0] == segment[0] || matches == length)) {
                    val lastMatched = shared.indices.lastOrNull { shared[it] == segment[it] } ?: (length - 1)
                    // Words before the matched segment are usually the
                    // overlap re-heard, already handed on as the previous
                    // text's run-up to the anchor. When they are not that
                    // run-up, the previous stretch missed them and this
                    // one heard them first: keep them rather than
                    // discarding everything before the anchor, and put
                    // them where they were said, before the anchor's
                    // words, not after everything handed on so far.
                    val anchorStart = end - length
                    val beforeSegment = upcoming.subList(0, at)
                    val alreadyHanded = beforeSegment.size <= anchorStart &&
                        before.subList(anchorStart - beforeSegment.size, anchorStart) == beforeSegment
                    val post = words.drop(at + lastMatched + 1)
                    val keptBefore = if (alreadyHanded) emptyList() else words.subList(0, at)
                    val merged = (beforeRaw.subList(0, anchorStart) + keptBefore +
                        beforeRaw.subList(anchorStart, beforeRaw.size) + post).joinToString(" ")
                    return OverlapResult(
                        text = (keptBefore + post).joinToString(" "),
                        beforeAnchor = keptBefore.joinToString(" "),
                        anchorWord = if (alreadyHanded) -1 else anchorStart,
                        merged = merged,
                    )
                }
            }
        }
    }
    return OverlapResult(next, "", -1, if (previous.isEmpty()) next else "$previous $next")
}

/** [next] without the words it shares with the end of [previous]; see [overlapOf]. */
internal fun stripOverlap(previous: String, next: String): String = overlapOf(previous, next).text

/**
 * The character index in [inserted] where its word number [anchorWord]
 * starts, counting words as [overlapOf] does; null when there is no such word.
 */
internal fun anchorCharOffset(inserted: String, anchorWord: Int): Int? {
    if (anchorWord < 0) return null
    var word = -1
    var at = 0
    while (at < inserted.length) {
        while (at < inserted.length && inserted[at].isWhitespace()) at++
        if (at >= inserted.length) break
        val start = at
        while (at < inserted.length && !inserted[at].isWhitespace()) at++
        if (cleanedWord(inserted.substring(start, at)).isNotEmpty()) {
            word++
            if (word == anchorWord) return start
        }
    }
    return null
}

/** Samples [from]..[to] of [samples], clamped to what is there. */
internal fun sliceRange(samples: FloatArray, from: Long, to: Long): FloatArray {
    val start = from.coerceIn(0, samples.size.toLong()).toInt()
    val end = to.coerceIn(start.toLong(), samples.size.toLong()).toInt()
    return samples.copyOfRange(start, end)
}

class Voice(private val context: Context) {

    private val main = Handler(Looper.getMainLooper())

    /**
     * Recognition runs below the keyboard's own priority, as do the threads
     * the model starts from it, which inherit it: at full speed on every fast
     * core it held up the keyboard's drawing for over a second at a time.
     */
    private val worker = Executors.newSingleThreadExecutor { task ->
        Thread {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            task.run()
        }
    }

    private var recognizer: Recognizer? = null

    /** Whether it is listening now. */
    @Volatile
    var listening = false
        private set

    /** Stretches handed on and not recognised yet. */
    var pending = 0
        private set

    /** Text handed on so far in this dictation; the next stretch's overlap with it is taken back out. */
    private var recognisedText = ""

    /** Stretches of speech that recognised to nothing, even after retries: the dictation is re-decoded whole at the end for them. */
    @Volatile
    private var failedStretches = 0

    /** The running dictation's kept audio file, for extended-context slice retries. */
    @Volatile
    private var activeSessionFile: File? = null

    /** The current session's debug log file, recognised text included: logcat rotates, this stays with the recording. */
    private var dumpLogFile: File? = null

    /** When listening started, as [android.os.SystemClock.uptimeMillis]. */
    var startedAt = 0L
        private set

    /**
     * Starts listening; false when there is no model or no permission to
     * use the microphone, which settings take care of.
     */
    @SuppressLint("MissingPermission")
    fun start(dictation: Dictation): Boolean {
        if (listening) return false
        if (!ready(context)) return false
        val minimum = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        // Four seconds of buffer, so a delayed reader (a stretch being
        // recognised, the model loading) overruns into the buffer instead
        // of dropping samples the microphone already captured.
        val record = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minimum, RATE * 4),
        )
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            return false
        }
        listening = true
        recognisedText = ""
        failedStretches = 0
        startedAt = android.os.SystemClock.uptimeMillis()
        // Loaded while the first words are spoken rather than after them.
        worker.execute { runCatching { load() } }
        record.startRecording()
        Thread {
            // Recording outranks recognition, which runs four threads at
            // background priority: a starved reader overruns the buffer
            // above and loses the words it was too late for.
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
            try {
                listen({ chunk -> record.read(chunk, 0, chunk.size) }, dictation)
            } finally {
                record.stop()
                record.release()
            }
        }.start()
        return true
    }

    /**
     * Dictates from recorded 16 kHz audio instead of the microphone, at the
     * pace it was spoken, for testing where there is no microphone.
     */
    fun dictate(audio: ShortArray, dictation: Dictation) {
        if (listening) return
        listening = true
        recognisedText = ""
        failedStretches = 0
        startedAt = android.os.SystemClock.uptimeMillis()
        var position = 0
        Thread {
            listen({ chunk ->
                Thread.sleep(CHUNK_MS.toLong())
                val count = minOf(chunk.size, audio.size - position)
                if (count <= 0) {
                    // No more audio: -1 ends dictation (see listen).
                    listening = false
                    return@listen -1
                }
                audio.copyInto(chunk, 0, position, position + count)
                position += count
                count
            }, dictation)
        }.start()
    }

    /** Stops listening; what was said last is still recognised and put in. */
    fun stop() {
        listening = false
    }

    /**
     * Records until stopped or [MAX_MINUTES] are up, cutting a stretch off
     * after a pause once some speech came before it, or at the quietest
     * moment of its last seconds when it grows to [MAX_STRETCH_MS].
     * Stretches without speech are dropped: recognising silence costs time
     * and can make up words.
     */
    private fun listen(read: (ShortArray) -> Int, dictation: Dictation) {
        // Loudness is measured per fixed 100 ms frame, however the reads
        // arrive: a read is not a frame, and treating it as one shifted
        // every later cut by the parts it fell short by.
        val raw = ShortArray(CHUNK)
        val limit = RATE * MAX_STRETCH_MS / 1000
        val stretch = FloatArray(limit + CHUNK)
        var count = 0
        val loudness = ArrayList<Float>()
        var spoken = false
        var quietFor = 0
        // Seeded low, not from the first frame: that frame may already be
        // speech, and a floor taken from it puts the threshold above the
        // speech that follows, so the first stretch is thrown away.
        var floor = SPEECH_LEVEL / 3f
        var frameCount = 0
        var frameSum = 0f
        val until = startedAt + MAX_MINUTES * 60_000L

        // Debug builds keep the raw microphone stream and a timing log of
        // every read and stretch, so a dictation that lost words can be
        // replayed whole and compared with what the stretches made of it:
        // whether the audio itself is missing, cut wrongly, or recognised
        // and then lost on its way into the field.
        var dumpPcm: BufferedOutputStream? = null
        var dumpLog: java.io.BufferedWriter? = null
        var dumpSamples = 0L
        var dumpReads = 0
        var stretchAbsStart = 0L
        // The whole dictation's audio, kept in every build: if a stretch
        // of speech recognises to nothing (some slices decode empty
        // however they are padded), the dictation is decoded whole from
        // this at the end instead of losing those sentences.
        val sessionFile = File(context.cacheDir, "voice-session.pcm")
        activeSessionFile = sessionFile
        val sessionPcm = runCatching { BufferedOutputStream(FileOutputStream(sessionFile), 65_536) }.getOrNull()
        if (BuildConfig.DEBUG) {
            val dir = File(context.filesDir, "voice-dump").apply { mkdirs() }
            // Every dictation keeps its own capture until the monitor has
            // collected it (and deleted the phone's copy after a verified
            // pull); only the storage cap drops uncollected captures, and
            // every such drop is written into the new session's log below.
            val stamp = System.currentTimeMillis()
            val dumps = dir.listFiles()?.filter { it.name.startsWith("mic-") && it.name.endsWith(".pcm") }
                ?.sortedBy { it.name } ?: emptyList()
            val dropped = retentionDrops(dumps.map { it.name to it.length() }, VOICE_DUMP_CAP_BYTES)
            for (name in dropped) {
                File(dir, name).delete()
                File(dir, name.replace(".pcm", ".log")).delete()
            }
            // Logs whose audio is already gone carry nothing to collect.
            dir.listFiles()?.filter {
                it.name.startsWith("mic-") && it.name.endsWith(".log") &&
                    !File(dir, it.name.replace(".log", ".pcm")).exists()
            }?.forEach { it.delete() }
            File(dir, "mic.pcm").delete()
            File(dir, "mic.log").delete()
            dumpPcm = BufferedOutputStream(FileOutputStream(File(dir, "mic-$stamp.pcm")), 65_536)
            val logFile = File(dir, "mic-$stamp.log")
            dumpLogFile = logFile
            // Append mode: recognised lines are appended through a second
            // writer, and a writer holding a stale offset would overwrite
            // them when it next flushes.
            dumpLog = java.io.BufferedWriter(java.io.FileWriter(logFile, true))
            dumpLog?.write("session startedAt=$startedAt wall=${System.currentTimeMillis()}\n")
            for (name in dropped) {
                dumpLog?.write("retention: dropped uncollected $name over the $VOICE_DUMP_CAP_BYTES-byte storage cap\n")
            }
            dumpLog?.flush()
        }
        fun dlog(message: String) {
            // The capture is a witness, never a fault of its own.
            runCatching {
                val log = dumpLog ?: return
                log.write("at=${android.os.SystemClock.uptimeMillis()} samples=$dumpSamples $message\n")
                if (++dumpReads % 20 == 0) log.flush()
            }
        }

        fun hasSpeech(frames: List<Float>): Boolean {
            if (frames.isEmpty()) return false
            val peak = frames.max()
            // Above the absolute level, or clearly above the stretch's own
            // quietest frame: a soft word after a pause, in a quiet room,
            // is speech however far below the level it sits. Steady room
            // noise is neither modulated nor loud, and is left alone.
            return peak > SPEECH_LEVEL * 0.6f &&
                (peak > frames.min() * 2f || peak > MAX_SPEECH_LEVEL)
        }

        /** Hands the stretch up to [recogniseEnd] on; [keepFrom] stays as the next stretch's start. */
        fun handOn(recogniseEnd: Int, keepFrom: Int) {
            val handed = loudness.subList(0, (recogniseEnd / CHUNK).coerceAtMost(loudness.size))
            dlog("handOn absStart=$stretchAbsStart absEnd=${stretchAbsStart + recogniseEnd} end=$recogniseEnd keepFrom=$keepFrom count=$count peak=${handed.maxOrNull()} min=${handed.minOrNull()} speech=${hasSpeech(handed)}")
            val start = stretchAbsStart
            stretchAbsStart += keepFrom
            if (hasSpeech(handed)) recognise(stretch.copyOf(recogniseEnd), dictation, start)
            stretch.copyInto(stretch, 0, keepFrom, count)
            count -= keepFrom
            loudness.subList(0, (keepFrom / CHUNK).coerceAtMost(loudness.size)).clear()
            // Only what follows the end handed on counts as new speech:
            // the overlap kept for context must not trigger another cut
            // of its own while the speaker is still pausing.
            val afterEnd = ((recogniseEnd - keepFrom) / CHUNK).coerceIn(0, loudness.size)
            spoken = loudness.drop(afterEnd).any { it > threshold(floor) }
            quietFor = 0
        }

        fun onFrame(rms: Float) {
            loudness += rms
            if (rms > threshold(floor)) {
                spoken = true
                quietFor = 0
            } else {
                quietFor += CHUNK_MS
                // A quiet frame is the room's own noise: follow it down at
                // once and up slowly, so a pause does not lift the
                // threshold over the soft speech that resumes after it.
                floor = if (rms < floor) rms.coerceAtLeast(MIN_FLOOR)
                else floor + (rms - floor) * 0.02f
            }
            main.post { dictation.level(rms) }
            if (spoken && quietFor >= PAUSE_MS && count >= RATE * MIN_STRETCH_MS / 1000) {
                // The pause is below the threshold, so no word is in it:
                // handing it to both stretches gives the next one leading
                // quiet to start in, instead of speech at its first sample.
                handOn(count, maxOf(0, count - RATE * OVERLAP_MS / 1000))
            } else if (count >= limit) {
                // Too long without a pause: cut at the quietest tenth of a
                // second of the last few, that tenth of a second going to
                // both sides as the quiet each cut speech needs.
                val recent = loudness.size - CUT_SEARCH_CHUNKS
                val quietest = (maxOf(1, recent) until loudness.size).minBy { loudness[it] }
                handOn(minOf(count, (quietest + 1) * CHUNK), maxOf(0, quietest * CHUNK - RATE * OVERLAP_MS / 1000))
            }
        }

        try {
            while (listening && android.os.SystemClock.uptimeMillis() < until) {
                val read = read(raw)
                if (read < 0) {
                    dlog("read error $read")
                    break
                }
                if (read == 0) continue
                if (dumpPcm != null || sessionPcm != null) {
                    val bytes = ByteArray(read * 2)
                    for (i in 0 until read) {
                        bytes[i * 2] = (raw[i].toInt() and 0xff).toByte()
                        bytes[i * 2 + 1] = (raw[i].toInt() shr 8 and 0xff).toByte()
                    }
                    runCatching { dumpPcm?.write(bytes) }
                    runCatching { sessionPcm?.write(bytes) }
                    dumpSamples += read
                    dlog("read n=$read")
                }
                for (i in 0 until read) {
                    val value = raw[i] / 32768f
                    stretch[count++] = value
                    frameSum += value * value
                    if (++frameCount == CHUNK) {
                        val rms = kotlin.math.sqrt(frameSum / frameCount)
                        frameCount = 0
                        frameSum = 0f
                        onFrame(rms)
                    }
                }
            }
            // The last frame may be cut short by stopping; it still counts.
            if (frameCount > 0) {
                val rms = kotlin.math.sqrt(frameSum / frameCount)
                loudness += rms
                if (rms > threshold(floor)) spoken = true
            }
            dlog("final absStart=$stretchAbsStart absEnd=${stretchAbsStart + count} count=$count peak=${loudness.maxOrNull()} min=${loudness.minOrNull()} speech=${hasSpeech(loudness)}")
            if (count > 0 && hasSpeech(loudness)) {
                recognise(stretch.copyOf(count), dictation, stretchAbsStart)
            }
        } finally {
            // The last stretch is still decoding on the worker when
            // stopping ends the loop: wait for every queued decode (and
            // its failure count) before deciding on the whole re-decode
            // below, or a final stretch that recognises to nothing is
            // counted only after the session audio it needs is deleted.
            val drained = java.util.concurrent.CountDownLatch(1)
            worker.execute { drained.countDown() }
            drained.await(120, java.util.concurrent.TimeUnit.SECONDS)
            if (BuildConfig.DEBUG) {
                runCatching { dumpLog?.flush() }
                runCatching { dumpPcm?.flush() }
                runCatching { dumpLog?.close() }
                runCatching { dumpPcm?.close() }
            }
            runCatching { sessionPcm?.flush() }
            runCatching { sessionPcm?.close() }
            // A stretch of speech recognised to nothing, even retried:
            // decode the whole dictation from the session audio and let
            // it replace what the stretches put in.
            if (failedStretches > 0 && dumpSamples in 1..(120L * RATE)) {
                main.post {
                    pending += 1
                    dictation.changed()
                }
                worker.execute {
                    val whole = runCatching { decodeWhole(sessionFile) }.getOrDefault("")
                    if (BuildConfig.DEBUG) android.util.Log.i("hexkeys", "voice whole re-decoded: $whole")
                    logLine("whole: $whole")
                    main.post {
                        pending -= 1
                        if (whole.isNotBlank()) dictation.replace(whole)
                        dictation.changed()
                    }
                    runCatching { sessionFile.delete() }
                }
            } else {
                runCatching { sessionFile.delete() }
            }
            listening = false
            main.post { dictation.changed() }
        }
    }

    /** The level a frame must pass to count as speech: the room's noise, three times over, but never so high that soft speech in a loud room falls under it. */
    private fun threshold(floor: Float) = minOf(maxOf(SPEECH_LEVEL, floor * 3f), MAX_SPEECH_LEVEL)

    /** Recognises one stretch after those before it and hands on its text. */
    private fun recognise(stretch: FloatArray, dictation: Dictation, absStart: Long) {
        main.post {
            pending += 1
            dictation.changed()
        }
        worker.execute {
            var text = decodeSlice(stretch)
            // Some slices decode to nothing however they are padded,
            // speech throughout them: starting a little later into the
            // slice often gives the decoder a footing it can use.
            if (text.isBlank()) {
                for (trim in listOf(RATE * 160 / 1000, RATE * 500 / 1000)) {
                    if (stretch.size > trim + RATE) {
                        text = decodeSlice(stretch.copyOfRange(trim, stretch.size))
                        if (text.isNotBlank()) break
                    }
                }
            }
            if (text.isBlank()) {
                // Still nothing: decode the slice with its neighbours
                // from the kept session audio. The decoder sometimes
                // needs the speech after the slice to find a footing in
                // it; words before or after come back out through the
                // overlap handling when their own slices are handed on.
                val file = activeSessionFile
                if (file != null) {
                    text = decodeRange(file, absStart - RATE / 2, absStart + stretch.size + RATE)
                }
            }
            if (BuildConfig.DEBUG) android.util.Log.i("hexkeys", "voice stretch recognised: $text")
            logLine("recognised: $text")
            // Counted here, on the worker, so the listen loop's finally
            // sees it once the queue has drained: the main-thread post
            // below can run after that decision.
            if (text.isBlank()) failedStretches += 1
            main.post {
                pending -= 1
                if (text.isNotBlank()) {
                    // The stretch starts inside the one before it, for
                    // context: the words already handed on are in its
                    // text again, and come back out of it.
                    val overlap = overlapOf(recognisedText, text)
                    if (overlap.text.isNotBlank()) {
                        recognisedText = overlap.merged
                        dictation.text(overlap.text, overlap.beforeAnchor, overlap.anchorWord)
                    }
                }
                dictation.changed()
            }
        }
    }

    /** Appends a line to the current session's debug log, next to its recording. */
    private fun logLine(line: String) {
        if (!BuildConfig.DEBUG) return
        runCatching { java.io.FileWriter(dumpLogFile ?: return, true).use { it.write("$line\n") } }
    }

    /** Decodes one slice of audio, with quiet padding at both ends, however it begins and ends. */
    private fun decodeSlice(slice: FloatArray): String {
        // Quiet before and after, whatever the slice begins and ends
        // with: speech starting at the first sample or cut off at the
        // last loses its first or last words, at the start of a dictation
        // and at every cut in the middle of one.
        val audio = FloatArray(PAD_SAMPLES * 2 + slice.size)
        slice.copyInto(audio, PAD_SAMPLES)
        return runCatching {
            // A new line in the text would send the message in some apps.
            load()?.transcribe(audio)?.replace(Regex("\\s+"), " ")?.trim().orEmpty()
        }.onFailure {
            if (BuildConfig.DEBUG) android.util.Log.e("hexkeys", "transcribe failed", it)
        }.getOrDefault("")
    }

    /** Decodes a whole dictation kept as 16 kHz s16le audio in [file]. */
    private fun decodeWhole(file: File): String = decodeRange(file, 0, Long.MAX_VALUE)

    /** Decodes samples [from]..[to] of the kept session audio in [file], clamped to what is written so far. */
    private fun decodeRange(file: File, from: Long, to: Long): String {
        val bytes = runCatching { file.readBytes() }.getOrDefault(ByteArray(0))
        val count = bytes.size / 2
        if (count <= 0) return ""
        val shorts = ShortArray(count)
        java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(shorts)
        val samples = FloatArray(count) { shorts[it] / 32768f }
        return decodeSlice(sliceRange(samples, from, to))
    }

    /** Loads the model unless it is loaded already; null when it is not downloaded. Runs on [worker]. */
    private fun load(): Recognizer? {
        if (!enabled(context)) return null
        return recognizer ?: VoiceModels.load(folder(context), THREADS).also { recognizer = it }
    }

    fun release() {
        listening = false
        worker.execute { recognizer?.release() }
        worker.shutdown()
    }

    companion object {
        private const val RATE = 16_000

        /** Audio is read a tenth of a second at a time. */
        private const val CHUNK_MS = 100
        private const val CHUNK = RATE * CHUNK_MS / 1000

        /** A pause this long after speech ends a stretch: the breath between sentences. */
        private const val PAUSE_MS = 900

        /**
         * How much of the stretch just handed on stays at the start of the
         * next one, so it is recognised with the speech before it as
         * context; the words it already produced are taken back out of
         * the next stretch's text (see recognise).
         */
        private const val OVERLAP_MS = 2000

        /** A stretch is at least this long, so a short breath does not split a sentence. */
        private const val MIN_STRETCH_MS = 4000

        /**
         * A stretch is at most this long, so speech without pauses still turns
         * into text every few seconds rather than once at the end.
         */
        private const val MAX_STRETCH_MS = 20_000

        /** Where a stretch too long for a pause is cut: its quietest tenth of a second within the last four seconds. */
        private const val CUT_SEARCH_CHUNKS = 40

        /** Loudness below which nothing counts as speech, however quiet the room. */
        private const val SPEECH_LEVEL = 0.01f

        /** The level speech counts at, however loud the room: soft speech under a louder floor is still speech. */
        private const val MAX_SPEECH_LEVEL = 0.025f

        /** The quietest room the floor can sink to. */
        private const val MIN_FLOOR = 0.001f

        /** Quiet padding at both ends of what the model hears, so no word sits at its first or last sample. */
        private const val PAD_SAMPLES = RATE * 300 / 1000

        /** The longest dictation. */
        private const val MAX_MINUTES = 10

        /** Preference holding the model's id while speech input is on. */
        const val MODEL = "voice_model"

        /** Threads recognition runs on: the phone's fast cores. */
        const val THREADS = 4

        val SPEECH_MODEL = VoiceModels.PARAKEET

        /** Whether speech input is on: switched on and its model downloaded. */
        fun enabled(context: Context) =
            Dictionaries.preferences(context).getString(MODEL, null) == SPEECH_MODEL.id && downloaded(context)

        /** Where the model's files are. */
        fun folder(context: Context) = File(File(context.filesDir, "voice"), SPEECH_MODEL.id)

        /** Deletes whatever else lies in the voice folder: models offered before, and their timings. */
        fun cleanUp(context: Context) {
            File(context.filesDir, "voice").listFiles()?.filter { it.name != SPEECH_MODEL.id }?.forEach { it.deleteRecursively() }
            val preferences = Dictionaries.preferences(context)
            val stale = preferences.all.keys.filter { it.startsWith("voice_timing_") }
            if (stale.isNotEmpty()) preferences.edit().apply { stale.forEach(::remove) }.apply()
        }

        /** Switches speech input off and deletes the model. */
        fun delete(context: Context) {
            Dictionaries.preferences(context).edit().remove(MODEL).apply()
            folder(context).deleteRecursively()
        }

        fun downloaded(context: Context) =
            SPEECH_MODEL.files.all { File(folder(context), it.name).length() == it.bytes }

        fun permitted(context: Context) =
            context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

        /** Whether speaking can start: speech input is on and the microphone allowed. */
        fun ready(context: Context) = enabled(context) && permitted(context)

        /**
         * Downloads a model's files, reporting progress from 0 to 1, each
         * checked against the SHA-256 it had at the pinned commit; throws
         * when one fails. Files already in place are kept.
         */
        fun download(context: Context, progress: (Float) -> Unit) {
            val model = SPEECH_MODEL
            val folder = folder(context).apply { mkdirs() }
            val total = model.files.sumOf { it.bytes }.toFloat()
            var done = 0L
            for (file in model.files) {
                val target = File(folder, file.name)
                if (target.length() == file.bytes) {
                    done += file.bytes
                    continue
                }
                val partial = File(target.path + ".part")
                val digest = java.security.MessageDigest.getInstance("SHA-256")
                val connection = URL(model.url(file)).openConnection() as HttpURLConnection
                try {
                    connection.connectTimeout = 15_000
                    connection.readTimeout = 30_000
                    connection.instanceFollowRedirects = true
                    if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                        throw java.io.IOException("HTTP ${connection.responseCode}")
                    }
                    connection.inputStream.use { input ->
                        partial.outputStream().use { output ->
                            val buffer = ByteArray(256 * 1024)
                            while (true) {
                                val read = input.read(buffer)
                                if (read < 0) break
                                output.write(buffer, 0, read)
                                digest.update(buffer, 0, read)
                                done += read
                                progress(done / total)
                            }
                        }
                    }
                    val hash = digest.digest().joinToString("") { "%02x".format(it) }
                    if (file.sha256.isNotEmpty() && hash != file.sha256) throw java.io.IOException("${file.name} is not the file pinned")
                    if (!partial.renameTo(target)) throw java.io.IOException("cannot store ${file.name}")
                } finally {
                    connection.disconnect()
                    partial.delete()
                }
            }
        }
    }
}
