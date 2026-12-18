package de.duve.claudeauto

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Gemeinsamer Zustand der App. Wartet für jede angesprochene Sitzung im Hintergrund
 * auf die Antwort und liest sie vor, auch wenn gerade ein anderer Chat offen ist.
 */
object Hub {
    lateinit var prefs: Prefs; private set
    lateinit var relay: Relay; private set
    lateinit var stt: Stt; private set
    lateinit var speaker: Speaker; private set
    val io = Executors.newCachedThreadPool()
    private val main = Handler(Looper.getMainLooper())
    private var started = false

    /** Letzte bekannte Antwort je Sitzung (für "Nochmal vorlesen"). */
    val lastReply = ConcurrentHashMap<String, Reply>()
    /** Zuletzt gesendeter Text je Sitzung, damit Mouna im Player sieht, was rausging. */
    val lastSent = ConcurrentHashMap<String, String>()
    private val waiting = ConcurrentHashMap<String, Boolean>()
    private val listeners = mutableSetOf<() -> Unit>()

    fun init(context: Context) {
        if (started) return
        prefs = Prefs(context.applicationContext)
        relay = Relay(prefs)
        stt = Stt(prefs, context)
        speaker = Speaker(context.applicationContext)
        started = true
        // Abstürze festhalten und beim nächsten Start ins Protokoll schicken – sonst sehen wir nur „Dienst gestartet“
        prefs.lastCrash.takeIf { it.isNotBlank() }?.let { log("Absturz beim letzten Mal: $it"); prefs.lastCrash = "" }
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            runCatching { prefs.saveCrash("${java.util.Date()} [${t.name}] ${android.util.Log.getStackTraceString(e).take(3000)}") }
            previous?.uncaughtException(t, e)
        }
    }

    private val logBuffer = java.util.concurrent.ConcurrentLinkedQueue<String>()

    /** Protokolliert lokal und schickt die Zeile gebündelt ans Relay. */
    fun log(msg: String) {
        android.util.Log.i("ClaudeAuto", msg)
        logBuffer += "${java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.GERMANY).format(java.util.Date())} $msg"
        io.execute {
            val lines = generateSequence { logBuffer.poll() }.toList()
            // Bei Funkloch nicht wegwerfen, sondern beim nächsten Mal mitschicken (sonst fehlen genau die Fehlerzeilen)
            if (lines.isNotEmpty() && prefs.deviceToken.isNotBlank() && runCatching { relay.log(lines) }.isFailure)
                lines.takeLast(200).forEach { logBuffer.offer(it) }
        }
    }

    fun isWaiting(sessionId: String) = waiting[sessionId] == true

    /** Senden mit drei Versuchen; wirft erst, wenn die Verbindung wirklich weg ist. */
    fun sendWithRetry(sessionId: String, text: String) {
        var last: Exception? = null
        for (attempt in 1..3) {
            try { relay.send(sessionId, text); return } catch (e: Exception) {
                last = e; log("Senden Versuch $attempt fehlgeschlagen: $e")
                if (attempt < 3) Thread.sleep(2_000)
            }
        }
        throw last!!
    }

    /** Erhöht beim Aussteigen: laufende Warteschleifen hören auf und lesen nichts mehr vor. */
    @Volatile private var generation = 0

    /** Aus dem Auto ausgestiegen: nicht weiter auf Antworten warten, nichts mehr vorlesen. */
    fun stopAll() {
        generation++
        waiting.clear()
        main.post { speaker.stop() }
        changed()
        log("Ausgestiegen: Warten und Vorlesen beendet")
    }

    /** Antwort wurde vorgelesen oder angezeigt: merken, damit die Liste sie nicht mehr als neu zeigt. */
    fun markHeard(sessionId: String, r: Reply) {
        lastReply[sessionId] = r
        if (r.id > prefs.heardReply(sessionId)) { prefs.setHeardReply(sessionId, r.id); prefs.setAskedViaApp(sessionId, false); changed() }
    }

    /** Nachricht ging über die App raus – nur dann interessiert die Antwort hier (Ansage, „neue Antwort“). */
    fun markSent(sessionId: String, text: String) {
        lastSent[sessionId] = text
        prefs.setAskedViaApp(sessionId, true)
    }

    /**
     * Neue Antwort auf eine Nachricht aus der App, die Mouna noch nicht gehört hat. Antworten auf Arbeit direkt in der
     * Claude-App zählen nicht – die hat sie dort schon gelesen (Mouna 12.11.).
     */
    fun hasNewReply(s: ChatSession): Boolean {
        if (!prefs.askedViaApp(s.id)) return false
        val heard = prefs.heardReply(s.id)
        if (heard < 0) { prefs.setHeardReply(s.id, s.lastReplyId); return false }
        return s.lastReplyId > heard
    }

    fun stateLabel(s: ChatSession) = when {
        isWaiting(s.id) -> "wartet auf Antwort"
        hasNewReply(s) -> "neue Antwort"
        s.busy -> "arbeitet"
        else -> "bereit"
    }
    fun anyWaiting() = waiting.isNotEmpty()

    /** Mouna spricht gerade im Auto: neue Antworten warten mit dem Vorlesen, bis sie fertig ist. */
    @Volatile var recording = false

    /** Liest vor, sobald gerade niemand spricht (Aufnahme läuft = warten). */
    fun speakWhenFree(text: String, onDone: (() -> Unit)? = null) = speakWhenFree(text, null, onDone)

    fun speakWhenFree(text: String, who: String?, onDone: (() -> Unit)? = null) {
        if (recording) { main.postDelayed({ speakWhenFree(text, who, onDone) }, 500); return }
        speaker.speak(text, who, onDone)
    }

    fun addListener(l: () -> Unit) { listeners += l }
    fun removeListener(l: () -> Unit) { listeners -= l }
    fun changed() = main.post { listeners.toList().forEach { it() } }

    /**
     * Wartet bis zu 20 Minuten auf die nächste Antwort nach `after` und liest sie vor.
     * `onReply` bekommt die Antwort (null = keine gekommen), `onSpoken` läuft, wenn fertig vorgelesen ist.
     * false = für diese Sitzung wird schon gewartet.
     */
    fun awaitReply(
        sessionId: String, name: String, after: Long,
        onReply: ((Reply?) -> Unit)? = null, onSpoken: (() -> Unit)? = null,
        followUp: Boolean = false,
    ): Boolean {
        if (waiting.put(sessionId, true) == true) return false
        val token = followToken.merge(sessionId, 1, Int::plus)!!
        changed()
        val gen = generation
        io.execute {
            val until = System.currentTimeMillis() + 20 * 60_000
            var errors = 0
            var announced = false
            var got: Reply? = null
            try {
                while (System.currentTimeMillis() < until && gen == generation) {
                    val r = try { relay.waitReply(sessionId, after, oldest = true) } catch (e: Exception) {
                        // Im Hintergrund drosselt Android das Netz – nicht aufgeben, sondern mit wachsendem Abstand
                        // weiter versuchen, bis die 20 Minuten um sind. Die Antwort liegt ja sicher auf dem Relay.
                        log("Antwort abholen fehlgeschlagen: $e")
                        if (++errors == 3 && !announced) {
                            announced = true
                            main.post { speaker.speak("Verbindung unterbrochen. Deine Nachricht ist angekommen, ich warte weiter auf die Antwort von $name.") }
                        }
                        Thread.sleep(minOf(30_000L, 3_000L * errors))
                        continue
                    }
                    errors = 0
                    if (announced) { announced = false; log("Verbindung wieder da"); if (r == null) main.post { speaker.speak("Verbindung wieder da.") } }
                    if (r == null) continue
                    if (gen != generation) break // inzwischen ausgestiegen
                    log("Antwort von $name erhalten (${r.text.length} Zeichen), lese vor")
                    lastReply[sessionId] = r
                    got = r
                    // Mouna will direkt die Antwort hören, ohne Vorspann. Erst nach dem Vorlesen als gehört zählen –
                    // bleibt es stumm, steht in der Liste weiter „neue Antwort“.
                    main.post {
                        speakWhenFree(r.text, sessionId) {
                            log("Antwort von $name vorgelesen")
                            markHeard(sessionId, r)
                            onSpoken?.invoke()
                        }
                    }
                    break
                }
            } finally {
                if (gen == generation) waiting.remove(sessionId)
                changed()
                onReply?.let { cb -> main.post { cb(got) } }
            }
            got?.let { if (followUp) followUpReplies(sessionId, name, it.id, token, gen) }
        }
        return true
    }

    /** Je Sitzung hochgezählt, sobald neu gewartet wird – eine ältere Nachlese hört dann auf. */
    private val followToken = ConcurrentHashMap<String, Int>()

    /**
     * Nach der ersten Antwort noch FOLLOW_UP_MS weiter lauschen und jede weitere Antwort derselben Sitzung
     * der Reihe nach vorlesen (Mouna 18.12.: zweite Antworten gingen verloren, weil nur die erste zählte).
     */
    private fun followUpReplies(sessionId: String, name: String, start: Long, token: Int, gen: Int) {
        var after = start
        var until = System.currentTimeMillis() + FOLLOW_UP_MS
        while (System.currentTimeMillis() < until && gen == generation && followToken[sessionId] == token) {
            val r = try { relay.waitReply(sessionId, after, oldest = true) } catch (e: Exception) {
                Thread.sleep(5_000); continue
            } ?: continue
            if (gen != generation || followToken[sessionId] != token) break
            log("Weitere Antwort von $name erhalten (${r.text.length} Zeichen), lese vor")
            after = r.id
            lastReply[sessionId] = r
            until = System.currentTimeMillis() + FOLLOW_UP_MS
            main.post {
                speakWhenFree(r.text, sessionId) {
                    log("Weitere Antwort von $name vorgelesen")
                    markHeard(sessionId, r)
                }
            }
        }
    }

    private const val FOLLOW_UP_MS = 3 * 60_000L

    /**
     * Sendet; klappt es nicht (Sitzung gerade nicht in der Liste, kein Netz), wird die Nachricht nicht verworfen,
     * sondern bis zu zwei Stunden lang alle 20 s erneut versucht (Mouna 18.12.: Nachricht an „JBL Stachus layouts“
     * war weg, weil Remote Control aus war). `onSent` bekommt die Antwort-ID, ab der gewartet wird.
     * true = sofort raus, false = wartet.
     */
    fun deliver(sessionId: String, name: String, text: String, fallbackAfter: Long, onSent: (Long) -> Unit): Boolean {
        fun afterNow() = maxOf(
            lastReply[sessionId]?.id ?: 0,
            runCatching { relay.status().sessions.firstOrNull { it.id == sessionId }?.lastReplyId }.getOrNull() ?: fallbackAfter,
        )
        try {
            val a = afterNow()
            sendWithRetry(sessionId, text)
            onSent(a)
            return true
        } catch (e: Exception) {
            val missing = e is HttpException && e.code == 404
            log("Nachricht an $name wartet (${if (missing) "Sitzung nicht in der Liste" else "keine Verbindung"}): $e")
            val gen = generation
            main.post {
                speakWhenFree(
                    if (missing) "$name ist gerade nicht erreichbar. Deine Nachricht wartet und geht raus, sobald die Sitzung wieder da ist."
                    else "Keine Verbindung. Deine Nachricht an $name wartet und geht raus, sobald es wieder geht.",
                    sessionId, null,
                )
            }
            io.execute {
                val until = System.currentTimeMillis() + 2 * 3600_000L
                while (System.currentTimeMillis() < until) {
                    Thread.sleep(20_000)
                    val a = afterNow()
                    if (runCatching { relay.send(sessionId, text) }.isFailure) continue
                    log("Nachgesendet an $name")
                    if (gen == generation) main.post { speakWhenFree("Deine Nachricht an $name ist jetzt raus.", sessionId, null) }
                    onSent(a)
                    return@execute
                }
                log("Nachricht an $name nach zwei Stunden aufgegeben")
                if (gen == generation) main.post { speakWhenFree("Deine Nachricht an $name konnte nicht zugestellt werden.", sessionId, null) }
            }
            return false
        }
    }
}
