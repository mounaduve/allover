package de.duve.claudeauto

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.car.app.CarContext
import androidx.car.app.media.CarAudioRecord
import java.io.ByteArrayOutputStream
import java.util.Locale
import kotlin.math.sqrt

/**
 * Nimmt übers Automikrofon auf, bis "Fertig" gedrückt wird oder nach dem Sprechen
 * eine Pause kommt. Liefert 16-kHz-PCM (16 Bit, mono).
 */
class Recorder(
    private val carContext: CarContext,
    private val swapBytes: Boolean,
    private val pauseSeconds: Double = PAUSE_SECONDS,
) {
    @Volatile private var stopRequested = false
    /** Bekommt jeden aufgenommenen Block, damit die Erkennung (auch Whisper auf dem Mac) schon während der Aufnahme läuft. */
    var onAudio: ((ByteArray, Int) -> Unit)? = null
    private var focus: AudioFocusRequest? = null

    fun stop() { stopRequested = true }

    /** Blockiert; im Hintergrund-Thread aufrufen. null = kein Audiofokus. */
    fun record(): ByteArray? {
        val audio = carContext.getSystemService(AudioManager::class.java) ?: return null
        val rec = CarAudioRecord.create(carContext)
        val attrs = AudioAttributes.Builder()
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            // Nicht als Sprachassistent anmelden: sonst bleibt das Auto teils auf seinem Sprachkanal hängen,
            // Musik zu leise, Lautstärketasten regeln nur noch die Sprache (Mouna 16.12.)
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .build()
        Hub.log("Lautstärken vor Aufnahme: ${volumes(audio)}")
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
            .setAudioAttributes(attrs)
            .setOnAudioFocusChangeListener { if (it == AudioManager.AUDIOFOCUS_LOSS) stopRequested = true }
            .build()
        if (audio.requestAudioFocus(req) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return null
        focus = req
        val out = ByteArrayOutputStream()
        try {
            rec.startRecording()
            val buf = ByteArray(CarAudioRecord.AUDIO_CONTENT_BUFFER_SIZE)
            val bytesPerSecond = CarAudioRecord.AUDIO_CONTENT_SAMPLING_RATE * 2
            var heardSpeech = false
            var silentBytes = 0
            while (!stopRequested) {
                val n = rec.read(buf, 0, buf.size)
                if (n < 0) break
                if (n == 0) continue
                if (swapBytes) for (i in 0 until n - 1 step 2) { val t = buf[i]; buf[i] = buf[i + 1]; buf[i + 1] = t }
                out.write(buf, 0, n)
                onAudio?.invoke(buf, n)
                val loud = rms(buf, n) > SPEECH_RMS
                if (loud) { heardSpeech = true; silentBytes = 0 } else silentBytes += n
                val total = out.size()
                if (heardSpeech && silentBytes > bytesPerSecond * pauseSeconds) break
                if (!heardSpeech && total > bytesPerSecond * NO_SPEECH_SECONDS) break
                if (total > bytesPerSecond * MAX_SECONDS) break
            }
        } finally {
            runCatching { rec.stopRecording() }
            audio.abandonAudioFocusRequest(req)
            focus = null
            releaseCallMode(audio, "nach Aufnahme")
            backToMusic(audio)
        }
        return out.toByteArray()
    }

    companion object {
        const val SPEECH_RMS = 700.0
        const val PAUSE_SECONDS = 2.0
        const val NO_SPEECH_SECONDS = 10
        const val MAX_SECONDS = 300
    }
}

/**
 * Nimmt über das Handy-Mikrofon auf (Gespräch am Handy). Im Auto nimmt die Vorlagen-App über das
 * Automikrofon auf (Recorder) – die Bluetooth-Freisprechverbindung wird nicht mehr benutzt.
 */
class PhoneRecorder(
    private val context: Context,
    private val swapBytes: Boolean,
    private val stopOnPause: Boolean = true,
    private val noSpeechSeconds: Int = Recorder.NO_SPEECH_SECONDS,
    private val pauseSeconds: Double = Recorder.PAUSE_SECONDS,
) {
    @Volatile private var stopRequested = false
    /** Ob überhaupt gesprochen wurde – im Gespräch endet es, wenn Mouna nichts mehr sagt. */
    @Volatile var heardSpeech = false; private set
    /** Aktuelle Lautstärke (RMS) für die Pegelanzeige. */
    @Volatile var level = 0.0; private set
    /** Welches Mikrofon zuletzt benutzt wurde, fürs Fehlerprotokoll. */
    var micName = "Handy"; private set
    /** Bekommt jeden aufgenommenen Block, z. B. für die Erkennung schon während der Aufnahme. */
    var onAudio: ((ByteArray, Int) -> Unit)? = null

    fun stop() { stopRequested = true }

    fun record(): ByteArray {
        val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, RATE,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, 3200) * 4)
        val out = ByteArrayOutputStream()
        try {
            rec.startRecording()
            val buf = ByteArray(3200) // 100 ms
            val bytesPerSecond = RATE * 2
            var silentBytes = 0
            while (!stopRequested) {
                val n = rec.read(buf, 0, buf.size)
                if (n < 0) break
                if (n == 0) continue
                if (swapBytes) for (i in 0 until n - 1 step 2) { val t = buf[i]; buf[i] = buf[i + 1]; buf[i + 1] = t }
                out.write(buf, 0, n)
                onAudio?.invoke(buf, n)
                level = rms(buf, n)
                if (level > Recorder.SPEECH_RMS) { heardSpeech = true; silentBytes = 0 } else silentBytes += n
                val total = out.size()
                if (stopOnPause && heardSpeech && silentBytes > bytesPerSecond * pauseSeconds) break
                if (!heardSpeech && total > bytesPerSecond * noSpeechSeconds) break
                if (total > bytesPerSecond * Recorder.MAX_SECONDS) break
            }
        } finally {
            runCatching { rec.stop() }
            rec.release()
        }
        return out.toByteArray()
    }

    companion object { const val RATE = 16000 }
}

/**
 * Gibt den Freisprech-Modus frei, falls die App ihn hält (Mouna 10.12.: danach ließ sich auch Spotify nicht mehr
 * lauter/leiser stellen). setMode wirkt seit Android 12 nur für die eigene App – ein echtes Telefonat bleibt unberührt.
 */
internal fun releaseCallMode(audio: AudioManager, why: String) {
    if (audio.mode != AudioManager.MODE_IN_COMMUNICATION) return
    runCatching { audio.mode = AudioManager.MODE_NORMAL }
    if (android.os.Build.VERSION.SDK_INT >= 31) runCatching { audio.clearCommunicationDevice() }
    Hub.log("Freisprechen freigegeben ($why) → ${modeName(audio.mode)}")
}

internal fun modeName(m: Int) = when (m) {
    AudioManager.MODE_NORMAL -> "Musik"
    AudioManager.MODE_IN_COMMUNICATION -> "Freisprechen"
    AudioManager.MODE_IN_CALL -> "Telefonat"
    AudioManager.MODE_RINGTONE -> "Klingeln"
    else -> "Modus $m"
}

/** Lautstärken der wichtigsten Kanäle fürs Protokoll (aktuell/max). */
internal fun volumes(audio: AudioManager): String {
    fun v(st: Int, name: String) = runCatching { "$name ${audio.getStreamVolume(st)}/${audio.getStreamMaxVolume(st)}" }.getOrDefault("$name ?")
    return listOf(v(AudioManager.STREAM_MUSIC, "Musik"), v(AudioManager.STREAM_VOICE_CALL, "Sprache"),
        v(AudioManager.STREAM_RING, "Klingeln"), v(10 /* STREAM_ACCESSIBILITY */, "Bedienhilfe")).joinToString(", ") +
        ", ${audioState(audio)}"
}

/**
 * Holt nach der Aufnahme kurz den Musikkanal, damit das Auto wieder auf Musik schaltet und die
 * Lautstärketasten wieder die Musik regeln (Mouna 16.12.). Läuft im Aufnahme-Thread, blockiert ~0,3 s.
 */
internal fun backToMusic(audio: AudioManager) {
    val media = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
    val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        .setAudioAttributes(media).setOnAudioFocusChangeListener { }.build()
    val got = runCatching { audio.requestAudioFocus(req) }.getOrDefault(-1)
    runCatching { Thread.sleep(300) }
    runCatching { audio.abandonAudioFocusRequest(req) }
    Hub.log("Musikkanal zurückgeholt ($got), Lautstärken nach Aufnahme: ${volumes(audio)}")
}

/** Kurzer Zustand fürs Protokoll: Modus, ob gerade Musik läuft. */
internal fun audioState(audio: AudioManager): String =
    "Modus ${modeName(audio.mode)}, Musik aktiv ${audio.isMusicActive}"

/** Piepton, der den Ton danach wieder freigibt (eigener Tongeber je Ton, danach weggeräumt). */
object Beep {
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    fun play(tone: Int = android.media.ToneGenerator.TONE_PROP_BEEP, ms: Int = 150, double: Boolean = false) {
        val g = runCatching { android.media.ToneGenerator(AudioManager.STREAM_MUSIC, 90) }.getOrNull() ?: return
        g.startTone(tone, ms)
        val gap = ms + 70
        if (double) main.postDelayed({ runCatching { g.startTone(tone, ms) } }, gap.toLong())
        main.postDelayed({ runCatching { g.release() } }, (if (double) gap + ms else ms) + 300L)
    }
}

internal fun rms(b: ByteArray, n: Int): Double {
    var sum = 0.0
    var count = 0
    var i = 0
    while (i + 1 < n) {
        val s = ((b[i + 1].toInt() shl 8) or (b[i].toInt() and 0xff)).toShort().toDouble()
        sum += s * s; count++; i += 2
    }
    return if (count == 0) 0.0 else sqrt(sum / count)
}

/**
 * Vorlesen als Medienton (läuft so über Android Auto).
 * Jeder Text wird erst in Audiodateien umgewandelt und dann abgespielt – so lässt er sich anhalten,
 * an derselben Stelle fortsetzen und der Player zeigt Länge und Position.
 * Stimme: ElevenLabs, wenn eingeschaltet (verbraucht Credits), sonst die gewählte Handy-Stimme.
 */
class Speaker(private val context: Context) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val attrs = AudioAttributes.Builder()
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .build()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setAudioAttributes(attrs)
        // Sprache wird nicht leise weitergespielt: Ton weg = anhalten, Ton zurück = weiterlesen (Mouna 10.12.)
        .setWillPauseWhenDucked(true)
        .setOnAudioFocusChangeListener { onFocus(it) }
        .build()
    @Volatile private var pausedByFocus = false

    private fun onFocus(change: Int) {
        if (change < 0) {
            Hub.log("Ton: Vorlesen hat den Ton verloren ($change), angehalten")
            if (speaking && !paused) { pausedByFocus = true; pause() }
        } else if (change == AudioManager.AUDIOFOCUS_GAIN) {
            if (pausedByFocus && paused) { Hub.log("Ton zurück, lese weiter"); pausedByFocus = false; resume() }
        }
    }

    /** Sitzung, deren Antwort gerade vorgelesen wird (für den Pause-Knopf im Auto). */
    @Volatile var owner: String? = null; private set
    @Volatile private var ready = false
    private val readyLatch = java.util.concurrent.CountDownLatch(1)
    private val synthDone = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CountDownLatch>()
    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor()
    /** Erzeugt die Sprachdateien, während der Worker schon die ersten abspielt. */
    private val synth = java.util.concurrent.Executors.newSingleThreadExecutor()
    @Volatile private var generation = 0
    @Volatile private var player: MediaPlayer? = null
    @Volatile private var partDone: java.util.concurrent.CountDownLatch? = null
    @Volatile private var durations: List<Int> = emptyList()
    @Volatile private var index = 0

    /** Es gibt etwas vorzulesen (läuft oder ist angehalten). */
    @Volatile var speaking = false; private set
    @Volatile var paused = false; private set
    /** ElevenLabs hat Konto/Stimme abgelehnt; wird beim Speichern der Einstellungen zurückgesetzt. */
    @Volatile var elevenBlocked = false

    /** Gesamtlänge und aktuelle Position des laufenden Textes in Millisekunden. */
    val durationMs: Long get() = durations.sum().toLong()
    fun positionMs(): Long = durations.take(index).sum().toLong() + (runCatching { player?.currentPosition }.getOrNull() ?: 0)

    // Google-Sprachausgabe bevorzugen, falls installiert – klingt deutlich besser als Samsungs
    private val tts: TextToSpeech = TextToSpeech(context.applicationContext, { st ->
        if (st == TextToSpeech.SUCCESS) {
            tts.language = Locale.GERMANY
            applyVoice()
            ready = true
        }
        readyLatch.countDown()
    }, if (isInstalled(context, GOOGLE_TTS)) GOOGLE_TTS else null)

    /** Alle deutschen Stimmen der Sprachausgabe, beste zuerst. */
    fun germanVoices(): List<android.speech.tts.Voice> =
        (if (ready) tts.voices else null).orEmpty()
            .filter { it.locale.language == "de" }
            .sortedWith(compareBy({ it.features.contains("notInstalled") }, { -it.quality }, { it.name }))

    /** Engine-Name, damit Mouna sieht, ob Google oder Samsung spricht. */
    fun engineName(): String = if (ready) tts.defaultEngine ?: "?" else "lädt …"

    private fun applyVoice() {
        val voices = tts.voices?.filter { it.locale.language == "de" }.orEmpty()
        val chosen = voices.firstOrNull { it.name == Hub.prefs.androidVoice }
            ?: voices.filter { !it.features.contains("notInstalled") }.maxByOrNull { it.quality * 10 - it.latency }
        chosen?.let { tts.voice = it }
    }

    init {
        // Fehlerprotokoll: jeden Wechsel des Tonmodus mitschreiben, um das Hängen in „Freisprechen“ zu finden
        if (android.os.Build.VERSION.SDK_INT >= 31) runCatching {
            audio?.addOnModeChangedListener(context.mainExecutor) { m -> Hub.log("Tonmodus jetzt ${modeName(m)} (Vorlesen ${if (speaking) "läuft" else "aus"}, Aufnahme ${Hub.recording})") }
        }
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) { id?.let { synthDone.remove(it)?.countDown() } }
            @Deprecated("alt") override fun onError(id: String?) { id?.let { synthDone.remove(it)?.countDown() } }
        })
    }

    /** Liest vor (hinter dem, was gerade läuft); `onDone` läuft, wenn alles fertig gesprochen ist. */
    fun speak(raw: String, onDone: (() -> Unit)? = null) = speak(raw, null, onDone)

    fun speak(raw: String, who: String?, onDone: (() -> Unit)? = null) {
        val text = cleanForSpeech(raw)
        val gen = generation
        worker.execute {
            if (gen != generation || text.isBlank()) return@execute
            owner = who
            // Teile einzeln erzeugen und sofort abspielen – bei langen Antworten sonst minutenlang Stille
            val eleven = Hub.prefs.naturalVoice && Hub.prefs.elevenKey.isNotBlank() && !elevenBlocked
            val parts = splitSentences(text, if (eleven) 1500 else 1200)
            val files = parts.map { part -> synth.submit<java.io.File?> { if (gen != generation) null else renderPart(part) } }
            playAll(files, parts.map { it.length * 65 }, gen)
            if (gen == generation) onDone?.invoke()
        }
    }

    /** Ein Textteil → Audiodatei. ElevenLabs bei Bedarf, sonst (oder bei Fehlern) Handy-Stimme. */
    private fun renderPart(part: String): java.io.File? = try {
        var f: java.io.File? = null
        if (Hub.prefs.naturalVoice && Hub.prefs.elevenKey.isNotBlank() && !elevenBlocked) {
            try { f = fetchEleven(part) } catch (e: Exception) {
                Hub.log("ElevenLabs-Stimme fehlgeschlagen: ${e.message}")
                // Konto/Stimme nicht erlaubt: bis zum nächsten Speichern nicht mehr versuchen, spart Wartezeit
                if (e is HttpException && e.code in listOf(401, 402, 403)) elevenBlocked = true
            }
        }
        f ?: synthAndroid(part).also { if (it == null) Hub.log("Handy-Stimme lieferte nichts (${part.length} Zeichen)") }
    } catch (e: Exception) { Hub.log("Vorlesen fehlgeschlagen: $e"); null }

    private fun synthAndroid(text: String): java.io.File? {
        readyLatch.await(10, java.util.concurrent.TimeUnit.SECONDS)
        if (!ready) return null
        tts.setSpeechRate(Hub.prefs.speechRate)
        if (Hub.prefs.androidVoice.isNotBlank() && tts.voice?.name != Hub.prefs.androidVoice) applyVoice()
        val f = java.io.File.createTempFile("tts", ".wav", context.cacheDir)
        val id = "f${System.nanoTime()}"
        val latch = java.util.concurrent.CountDownLatch(1)
        synthDone[id] = latch
        if (tts.synthesizeToFile(text, Bundle(), f, id) != TextToSpeech.SUCCESS) { synthDone.remove(id); f.delete(); return null }
        latch.await(60, java.util.concurrent.TimeUnit.SECONDS)
        return f.takeIf { it.length() > 100 } ?: run { f.delete(); null }
    }

    private fun fetchEleven(text: String, voice: String = Hub.prefs.elevenVoice): java.io.File {
        val body = org.json.JSONObject()
            .put("text", text)
            .put("model_id", "eleven_flash_v2_5")
            .put("language_code", "de")
            .put("voice_settings", org.json.JSONObject().put("speed", Hub.prefs.speechRate.coerceIn(0.7f, 1.2f).toDouble()))
            .toString().toByteArray()
        val c = java.net.URL("https://api.elevenlabs.io/v1/text-to-speech/$voice?output_format=mp3_44100_64")
            .openConnection() as java.net.HttpURLConnection
        c.requestMethod = "POST"; c.connectTimeout = 10_000; c.readTimeout = 30_000; c.doOutput = true
        c.setRequestProperty("xi-api-key", Hub.prefs.elevenKey)
        c.setRequestProperty("Content-Type", "application/json")
        c.setRequestProperty("Accept", "audio/mpeg")
        c.outputStream.use { it.write(body) }
        if (c.responseCode != 200) {
            val err = c.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
            throw HttpException(c.responseCode, "${c.responseCode} ${err.take(200)}")
        }
        val f = java.io.File.createTempFile("tts", ".mp3", context.cacheDir)
        c.inputStream.use { inp -> f.outputStream().use { inp.copyTo(it) } }
        return f
    }

    private fun lengthMs(f: java.io.File): Int = runCatching {
        val r = android.media.MediaMetadataRetriever()
        r.setDataSource(f.path)
        val d = r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toInt() ?: 0
        r.release(); d
    }.getOrDefault(0)

    /** Spielt alle Teile nacheinander, sobald sie fertig erzeugt sind; wartet auch, solange angehalten ist. */
    private fun playAll(files: List<java.util.concurrent.Future<java.io.File?>>, estimates: List<Int>, gen: Int) {
        val lengths = estimates.toMutableList()
        durations = lengths.toList()
        index = 0
        paused = false
        speaking = true
        val got = audio?.requestAudioFocus(focus)
        if (got != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) Hub.log("Ton: Vorlesen bekommt den Ton nicht ($got)")
        try {
            for ((i, fut) in files.withIndex()) {
                if (gen != generation) break
                index = i
                val f = runCatching { fut.get() }.getOrNull() ?: continue
                try {
                    if (gen != generation) break
                    lengths[i] = lengthMs(f); durations = lengths.toList()
                    val done = java.util.concurrent.CountDownLatch(1)
                    val mp = try {
                        MediaPlayer().apply {
                            setAudioAttributes(attrs)
                            setDataSource(f.path)
                            setOnCompletionListener { done.countDown() }
                            setOnErrorListener { _, _, _ -> done.countDown(); true }
                            prepare()
                        }
                    } catch (e: Exception) { Hub.log("Abspielen fehlgeschlagen: $e"); continue }
                    partDone = done
                    player = mp
                    if (!paused) mp.start()
                    Hub.changed()
                    done.await()
                    player = null
                    runCatching { mp.release() }
                } finally { f.delete() }
            }
        } finally {
            // Was nicht mehr abgespielt wurde, aufräumen
            files.forEach { fut -> if (fut.isDone) runCatching { fut.get()?.delete() } else fut.cancel(false) }
            if (gen == generation) {
                speaking = false; paused = false; pausedByFocus = false; owner = null; durations = emptyList(); index = 0
                audio?.abandonAudioFocusRequest(focus)
                audio?.let { Hub.log("Ton nach Vorlesen: ${volumes(it)}"); releaseCallMode(it, "nach Vorlesen") }
                Hub.changed()
            }
        }
    }

    /** Anhalten, ohne den Text zu verwerfen. */
    fun pause() {
        if (!speaking || paused) return
        Hub.log("Vorlesen angehalten")
        paused = true
        runCatching { player?.pause() }
        Hub.changed()
    }

    /** An derselben Stelle weiterlesen. */
    fun resume() {
        if (!paused) return
        paused = false; pausedByFocus = false
        audio?.requestAudioFocus(focus)
        runCatching { player?.start() }
        Hub.changed()
    }

    /**
     * Probe einer ElevenLabs-Stimme (blockiert, im Hintergrund aufrufen).
     * Gibt null zurück, wenn die Stimme mit diesem Konto geht (und spielt die Probe ab), sonst den Fehler.
     */
    fun previewEleven(voiceId: String): String? {
        val f = try { fetchEleven("So klinge ich.", voiceId) } catch (e: HttpException) {
            return if (e.code == 402) "nur mit Bezahlplan" else "Fehler ${e.code}"
        } catch (e: Exception) { return "Fehler: ${e.message}" }
        stop()
        val gen = generation
        worker.execute { playAll(listOf(java.util.concurrent.CompletableFuture.completedFuture(f)), listOf(0), gen) }
        return null
    }

    /** Alles abbrechen, auch was noch in der Warteschlange liegt. */
    fun stop() {
        generation++
        tts.stop()
        // Laufende Erzeugung nicht bis zum Zeitlimit hängen lassen – sonst startet „Nochmal anhören“ erst nach einer Minute
        synthDone.values.forEach { it.countDown() }; synthDone.clear()
        player?.let { p -> runCatching { p.stop() } }
        partDone?.countDown()
        speaking = false; paused = false; pausedByFocus = false; owner = null
        audio?.abandonAudioFocusRequest(focus); Hub.changed()
    }

    companion object {
        /** Gleiche Aufbereitung wie im Telegram-Vorlese-Hook: Code, Links und Markdown raus. */
        fun cleanForSpeech(t: String): String = t
            // Zitierte Frage („> Aus dem Auto: …“) nicht vorlesen – auch nicht hinter einem vorangestellten Satz
            .replace(Regex(">\\s*Aus dem Auto:[^\\n]*"), "")
            .replace(Regex("```.*?```", RegexOption.DOT_MATCHES_ALL), " Codeblock übersprungen. ")
            .replace(Regex("`([^`]*)`"), "$1")
            .replace(Regex("!?\\[([^\\]]*)\\]\\([^)]*\\)"), "$1")
            .replace(Regex("https?://\\S+"), " Link ")
            .replace(Regex("(?m)^\\s*\\|.*\\|\\s*$"), "")
            .replace(Regex("[*_#>]+"), "")
            .replace(Regex("(?m)^\\s*[-•]\\s*"), "")
            .replace(Regex("\\n{2,}"), ". ")
            .replace(Regex("[ \\t]{2,}"), " ")
            .trim()

        const val GOOGLE_TTS = "com.google.android.tts"

        fun isInstalled(c: Context, pkg: String) =
            runCatching { c.packageManager.getPackageInfo(pkg, 0) }.isSuccess

        /** Teilt an Satzenden, damit die Stimme nicht mitten im Satz neu ansetzt. */
        fun splitSentences(t: String, max: Int): List<String> {
            val out = mutableListOf<String>()
            val cur = StringBuilder()
            for (s in t.split(Regex("(?<=[.!?])\\s+"))) {
                if (cur.isNotEmpty() && cur.length + s.length > max) { out += cur.toString(); cur.clear() }
                if (cur.isNotEmpty()) cur.append(' ')
                cur.append(s)
            }
            if (cur.isNotBlank()) out += cur.toString()
            return out.flatMap { it.chunked(max) }
        }
    }
}
