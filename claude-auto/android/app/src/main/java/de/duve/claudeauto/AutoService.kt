package de.duve.claudeauto

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper
import android.text.SpannableString
import android.text.Spanned
import androidx.car.app.CarAppService
import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.Screen
import androidx.car.app.Session
import androidx.car.app.constraints.ConstraintManager
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.CarColor
import androidx.car.app.model.CarIcon
import androidx.car.app.model.ParkedOnlyOnClickListener
import androidx.car.app.model.ForegroundCarColorSpan
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.LongMessageTemplate
import androidx.car.app.model.MessageTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import androidx.car.app.validation.HostValidator
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class AutoService : CarAppService() {
    override fun createHostValidator(): HostValidator = HostValidator.ALLOW_ALL_HOSTS_VALIDATOR

    override fun onCreateSession(): Session = object : Session() {
        init {
            lifecycle.addObserver(object : DefaultLifecycleObserver {
                // Aus dem Auto ausgestiegen: sofort Ruhe – keine Aufnahme, kein Warten, kein Vorlesen
                override fun onDestroy(owner: LifecycleOwner) { Hub.stopAll() }
            })
        }

        override fun onCreateScreen(intent: Intent): Screen {
            Hub.init(carContext)
            Hub.log("Auto verbunden (Car API ${carContext.carAppApiLevel})")
            return SessionListScreen(carContext)
        }
    }
}

/** Claude-Orange: als Primärfarbe im Auto-Thema hinterlegt (Textfarben dürfen keine eigenen Farben sein). */
internal val ORANGE: CarColor = CarColor.PRIMARY
internal fun hhmm(seconds: Double = System.currentTimeMillis() / 1000.0): String =
    SimpleDateFormat("HH:mm", Locale.GERMANY).format(Date((seconds * 1000).toLong()))
internal fun oneLine(t: String) = Speaker.cleanForSpeech(t).replace(Regex("\\s+"), " ").trim()

/**
 * Kurze Vorschau für die Liste: erster Satz, ohne Dateipfade, Code und Technik-Klammern, höchstens ~90 Zeichen.
 * Mouna 10.12.: „sieht sehr technisch aus“.
 */
internal fun shortPreview(t: String): String {
    var x = oneLine(t)
        .replace(Regex("\\([^)]*[/\\\\][^)]*\\)"), "")                       // (src/app/loading.tsx)
        .replace(Regex("\\S*[/\\\\]\\S*"), "")                                 // Pfade
        .replace(Regex("\\b[\\w-]+\\.(tsx?|jsx?|kt|kts|py|md|json|sh|xml|sql|yml|yaml|html|css)\\b"), "")
        .replace(Regex("\\s+([,.;:!?])"), "$1")
        .replace(Regex("\\s{2,}"), " ").trim()
    x = x.split(Regex("(?<=[.!?])\\s+")).firstOrNull()?.trim().orEmpty().ifBlank { x }
    return if (x.length > 90) x.take(88).substringBeforeLast(' ') + " …" else x
}
/** Weiß für Symbol und Schrift auf orangem Knopf (Mouna 11.12.) */
internal val WHITE: CarColor = CarColor.createCustom(android.graphics.Color.WHITE, android.graphics.Color.WHITE)

/** Festes Orange für Symbole ohne Hintergrund (Mouna 14.12.: Mikro und Vorlesen nur als oranges Icon). */
internal val ORANGE_ICON: CarColor = CarColor.createCustom(0xFFC96442.toInt(), 0xFFC96442.toInt())
internal fun white(t: String): CharSequence =
    SpannableString(t).apply { setSpan(ForegroundCarColorSpan.create(WHITE), 0, t.length, Spanned.SPAN_INCLUSIVE_EXCLUSIVE) }
internal fun orange(t: String): CharSequence =
    SpannableString(t).apply { setSpan(ForegroundCarColorSpan.create(ORANGE), 0, t.length, Spanned.SPAN_INCLUSIVE_EXCLUSIVE) }

/**
 * Einziger Bildschirm im Auto: alle Sitzungen, je Zeile ▶ Hören und 🎙 Sprechen.
 * Die Liste bleibt immer stehen – Aufnahme, Senden und Antwort zeigen sich in der Zeile der Sitzung.
 * Zeile antippen öffnet den Verlauf zum Lesen.
 */
class SessionListScreen(carContext: CarContext) : Screen(carContext) {
    private enum class Phase { NONE, RECORDING, RECOGNIZING, SENDING }

    private val main = Handler(Looper.getMainLooper())
    private var status: Status? = null
    private var error: String? = null
    private var loading = false
    /** Reihenfolge wie vom Mac geliefert: zuletzt aktive Sitzung oben (lastActivityAt, auch eigene Antworten).
     *  Umsortieren zählt bei Android Auto als neuer Schritt; Mouna nimmt ein mögliches Hängen in Kauf (10.12.). */
    private var order: List<String> = emptyList()
    /** Letzte Antwort je Sitzung für die Vorschau in der Zeile. */
    private val previews = HashMap<String, Reply>()
    /** Gesendete Nachricht je Sitzung mit Uhrzeit, für „gesendet · 10:32“. */
    private val sent = HashMap<String, Pair<String, String>>()

    private var phase = Phase.NONE
    private var target: ChatSession? = null
    private var recorder: Recorder? = null
    /** Nummer der laufenden Aufnahme; Abbrechen zählt hoch, damit eine verworfene Aufnahme nie noch gesendet wird. */
    @Volatile private var recId = 0
    /** Sitzung, deren Antwort gerade per ▶ vorgelesen wird – nochmal ▶ hält an. */
    private var hearing: String? = null

    private val listener = { invalidate() }
    private val refresher = object : Runnable {
        override fun run() { load(); main.postDelayed(this, 20_000) }
    }

    private val api = carContext.carAppApiLevel
    private val limit: Int = runCatching {
        carContext.getCarService(ConstraintManager::class.java).getContentLimit(ConstraintManager.CONTENT_LIMIT_TYPE_LIST)
    }.getOrDefault(6).also { Hub.log("Auto zeigt höchstens $it Zeilen, Car API $api") }

    private val playIcon by lazy { CarIcon.Builder(IconCompat.createWithResource(carContext, R.drawable.ui_play)).build() }
    private val pauseIcon by lazy { CarIcon.Builder(IconCompat.createWithResource(carContext, R.drawable.ui_pause)).build() }
    /** Diese Sitzung wird gerade vorgelesen (läuft, nicht angehalten). */
    private fun playing(s: ChatSession) = Hub.speaker.speaking && !Hub.speaker.paused &&
        (Hub.speaker.owner == s.id || hearing == s.id)
    private fun pausedFor(s: ChatSession) = Hub.speaker.speaking && Hub.speaker.paused &&
        (Hub.speaker.owner == s.id || hearing == s.id)
    private val closeIcon by lazy { CarIcon.Builder(IconCompat.createWithResource(carContext, R.drawable.ui_close)).build() }
    // Android Auto zeichnet Symbole nur als einfarbige Maske (oranger Kreis wurde zum weißen Punkt, Test 10.12.).
    // Darum reines Mikro-Symbol, eingefärbt mit der Akzentfarbe des Themes (CarColor.PRIMARY = Orange).
    private val micIcon by lazy {
        CarIcon.Builder(IconCompat.createWithResource(carContext, R.drawable.ui_mic)).setTint(ORANGE_ICON).build()
    }

    init {
        Hub.addListener(listener)
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) { main.post(refresher) }
            override fun onStop(owner: LifecycleOwner) { main.removeCallbacks(refresher) }
            override fun onDestroy(owner: LifecycleOwner) {
                recId++; recorder?.stop(); Hub.recording = false
                Hub.removeListener(listener)
            }
        })
    }

    // ---------- Daten ----------

    private fun load() {
        if (loading) return
        loading = true
        Hub.io.execute {
            try {
                val st = Hub.relay.status()
                error = null
                val ids = st.sessions.map { it.id }
                post {
                    status = st
                    order = ids
                    invalidate()
                }
                // Vorschau nur für sichtbare Zeilen und nur, wenn eine neuere Antwort da ist
                for (s in st.sessions) {
                    if (s.lastReplyId <= 0 || previews[s.id]?.id == s.lastReplyId) continue
                    val r = runCatching { Hub.relay.waitReply(s.id, s.lastReplyId - 1, wait = 0) }.getOrNull() ?: continue
                    post { previews[s.id] = r; invalidate() }
                }
            } catch (e: HttpException) {
                error = if (e.code == 401) "Nicht gekoppelt. Bitte am Handy die App öffnen und koppeln." else "Relay-Fehler ${e.code}"
                post { invalidate() }
            } catch (e: Exception) {
                error = "Keine Verbindung zum Relay."
                post { invalidate() }
            } finally {
                loading = false
            }
        }
    }


    private fun post(r: () -> Unit) = main.post(r)

    /** Mikro-Knopf als Hauptaktion mit orangem Hintergrund (Knopfhintergründe darf die App färben; ob das Auto es zeigt, entscheidet der Host). */
    private fun micAction(s: ChatSession) = Action.Builder().setIcon(micIcon)
        .setOnClickListener { speak(s) }.build()



    // ---------- Anzeige ----------

    override fun onGetTemplate(): Template {
        val err = error
        if (Hub.prefs.deviceToken.isBlank() || (err != null && status == null)) {
            return MessageTemplate.Builder(err ?: "Nicht gekoppelt. Bitte am Handy die App öffnen und koppeln.")
                .setTitle("Claude").setHeaderAction(Action.APP_ICON)
                .addAction(Action.Builder().setTitle(white("Nochmal")).setFlags(Action.FLAG_PRIMARY)
                    .setBackgroundColor(CarColor.PRIMARY).setOnClickListener { load() }.build())
                .build()
        }
        val st = status ?: return ListTemplate.Builder().setTitle("Claude").setHeaderAction(Action.APP_ICON).setLoading(true).build()
        val byId = st.sessions.associateBy { it.id }
        val items = ItemList.Builder()
        items.setNoItemsMessage(if (st.macOnline) "Keine laufenden Sitzungen." else "Mac schläft oder ist offline.")
        order.mapNotNull { byId[it] }.take(limit).forEach { items.addItem(row(it, st.macOnline)) }

        val b = ListTemplate.Builder().setTitle("Claude").setHeaderAction(Action.APP_ICON).setSingleList(items.build())
        if (phase == Phase.RECORDING) {
            b.setActionStrip(
                ActionStrip.Builder()
                    .addAction(Action.Builder().setTitle("Jetzt senden").setOnClickListener { finishRecording() }.build())
                    .addAction(Action.Builder().setIcon(closeIcon).setOnClickListener { cancelRecording() }.build())
                    .build()
            )
        }
        return b.build()
    }

    private fun row(s: ChatSession, macOnline: Boolean): Row {
        val r = Row.Builder().setTitle(s.name.ifBlank { "Ohne Namen" })
        val mine = target?.id == s.id && phase != Phase.NONE
        val last = previews[s.id] ?: Hub.lastReply[s.id]
        val sentNow = sent[s.id]
        val lastShort = last?.text?.let(::shortPreview) ?: ""
        // Status nur, wenn gerade etwas passiert – kein „bereit“ (Mouna 10.12.)
        val (state, preview) = when {
            mine && phase == Phase.RECORDING -> orange("● hört zu …") to "Pause = senden"
            mine && phase == Phase.RECOGNIZING -> orange("erkennt …") to ""
            mine && phase == Phase.SENDING -> orange("sendet …") to ""
            Hub.isWaiting(s.id) && sentNow != null -> orange("gesendet · ${sentNow.second}") to shortPreview(sentNow.first)
            Hub.hasNewReply(s) -> orange("neue Antwort${last?.let { " · " + hhmm(it.created) } ?: ""}") to lastShort
            !macOnline -> ("Mac offline" as CharSequence) to lastShort
            s.busy -> ("arbeitet …" as CharSequence) to lastShort
            else -> (null as CharSequence?) to lastShort
        }
        state?.let { r.addText(it) }
        // Bild vorne nur, wenn etwas los ist: Mikro beim Zuhören, Punkt bei neuer Antwort/Aktivität.
        // Kein App-Logo vor jedem Chat (Mouna 10.12.)
        val img = when {
            mine && phase == Phase.RECORDING -> R.drawable.car_mic_orange
            mine || Hub.hasNewReply(s) || Hub.isWaiting(s.id) -> R.drawable.car_dot_orange
            else -> null
        }
        img?.let { r.setImage(CarIcon.Builder(IconCompat.createWithResource(carContext, it)).build()) }
        // Titel darf keine Farbe haben, Textzeilen schon: Vorschau auch orange (Mouna: „alles orange, was geht“)
        if (preview.isNotBlank()) r.addText(orange(preview))

        when {
            // Zwei Knöpfe je Zeile gibt es ab Car API 8, einen ab 6
            api >= 8 -> {
                r.addAction(Action.Builder().setIcon(if (playing(s)) pauseIcon else playIcon).setOnClickListener { hear(s) }.build())
                r.addAction(micAction(s))
                r.setOnClickListener { open(s) }
            }
            api >= 6 -> {
                r.addAction(micAction(s))
                r.setOnClickListener { open(s) }
            }
            // Ohne Knöpfe in der Zeile: neue Antwort da = hören, sonst sprechen
            else -> r.setOnClickListener { if (Hub.hasNewReply(s) && phase == Phase.NONE) hear(s) else speak(s) }
        }
        return r.build()
    }

    /** Sitzung antippen: gleich der ganze Text der letzten Antwort (im Stand), von dort Vorlesen oder Verlauf. */
    private fun open(s: ChatSession) {
        val r = previews[s.id] ?: Hub.lastReply[s.id]
        if (r == null) { screenManager.push(HistoryScreen(carContext, s)); return }
        screenManager.push(FullTextScreen(carContext, s.name, r.text, onHear = { hear(s) }, onHistory = { screenManager.push(HistoryScreen(carContext, s)) }))
    }

    // ---------- Hören ----------

    private fun hear(s: ChatSession) {
        if (phase == Phase.RECORDING) { toast("Erst fertig sprechen"); return }
        // Läuft gerade diese Sitzung: anhalten; angehalten: weiterlesen (Mouna 10.12.: Play wird zu Pause)
        if (playing(s)) { Hub.speaker.pause(); invalidate(); return }
        if (pausedFor(s)) { Hub.speaker.resume(); invalidate(); return }
        Hub.speaker.stop()
        hearing = s.id
        val known = previews[s.id] ?: Hub.lastReply[s.id]
        Hub.io.execute {
            val r = known?.takeIf { it.id >= s.lastReplyId }
                ?: runCatching { Hub.relay.waitReply(s.id, maxOf(0, s.lastReplyId - 1), wait = 0) }.getOrNull()
                ?: known
            post {
                if (hearing != s.id) return@post
                if (r == null) { Hub.speaker.speak("Noch keine Antwort von ${s.name}."); return@post }
                previews[s.id] = r
                Hub.speaker.speak(r.text, s.id) { Hub.markHeard(s.id, r); post { if (hearing == s.id) hearing = null } }
            }
        }
    }

    // ---------- Sprechen ----------

    private fun speak(s: ChatSession) {
        if (phase == Phase.RECORDING && target?.id == s.id) { finishRecording(); return }
        if (phase != Phase.NONE) { toast("Nachricht an ${target?.name} läuft noch"); return }
        if (carContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            carContext.requestPermissions(listOf(Manifest.permission.RECORD_AUDIO)) { granted, _ ->
                if (granted.isNotEmpty()) speak(s) else toast("Mikrofon nicht erlaubt")
            }
            return
        }
        Hub.speaker.stop(); hearing = null
        target = s
        val id = ++recId
        phase = Phase.RECORDING
        Hub.recording = true
        invalidate()
        // Kurzer Ton statt Ansage; erst danach aufnehmen, damit der Ton nicht mit drauf ist
        Beep.play()
        main.postDelayed({
            if (id != recId || phase != Phase.RECORDING) return@postDelayed
            val rec = Recorder(carContext, Hub.prefs.swapBytes, Hub.prefs.sendPauseSeconds.toDouble())
            val live = Hub.stt.live()
            rec.onAudio = live::feed
            recorder = rec
            Hub.io.execute { record(rec, live, s, id) }
        }, 250)
    }

    private fun finishRecording() { if (phase == Phase.RECORDING) recorder?.stop() }

    private fun cancelRecording() {
        if (phase != Phase.RECORDING) return
        recId++
        recorder?.stop()
        Beep.play(ToneGenerator.TONE_PROP_NACK, 200)
        phase = Phase.NONE; target = null; Hub.recording = false
        invalidate()
    }

    private fun record(rec: Recorder, live: Stt.Live, s: ChatSession, id: Int) {
        val pcm = try { rec.record() } catch (e: Exception) { Hub.log("Aufnahme fehlgeschlagen: $e"); null }
        Hub.log("Aufnahme Auto ${pcm?.size ?: 0} Bytes")
        if (id != recId) { live.cancel(); return } // abgebrochen
        recorder = null
        Hub.recording = false
        if (pcm == null) { live.cancel(); fail("Mikrofon nicht frei."); return }
        if (pcm.size < 16000) { live.cancel(); fail("Nichts gehört."); return }
        // Doppelton = fertig, geht raus. Kein Vorlesen des Erkannten (Mouna 10.12.: dauert sonst ewig)
        post { Beep.play(double = true); phase = Phase.RECOGNIZING; invalidate() }
        val text = try { live.finish() } catch (e: Exception) {
            Hub.log("Spracherkennung fehlgeschlagen: ${e.message}")
            fail("Spracherkennung fehlgeschlagen, bitte nochmal sprechen."); return
        }
        Hub.log("Erkannt (${text.length} Zeichen)")
        if (id != recId) return
        if (text.isBlank()) { fail("Nicht verstanden, bitte nochmal sprechen."); return }
        post { phase = Phase.SENDING; invalidate() }
        try {
            val after = maxOf(
                Hub.lastReply[s.id]?.id ?: 0,
                runCatching { Hub.relay.status().sessions.firstOrNull { it.id == s.id }?.lastReplyId }.getOrNull() ?: s.lastReplyId,
            )
            Hub.sendWithRetry(s.id, text)
            Hub.markSent(s.id, text)
            Hub.log("Gesendet an ${s.name}")
            post {
                sent[s.id] = text to hhmm()
                phase = Phase.NONE; target = null
                invalidate()
            }
            // Antwort wird vorgelesen, sobald sie da ist – auch wenn gerade eine andere Sitzung dran ist
            Hub.awaitReply(s.id, s.name, after, onReply = { r -> r?.let { previews[s.id] = it }; invalidate() })
            KeepAliveService.start(carContext)
        } catch (e: Exception) {
            Hub.log("Senden fehlgeschlagen: $e")
            fail("Keine Verbindung. Nachricht an ${s.name} nicht gesendet.")
        }
    }

    /** Fehler: tiefer Ton und kurz sagen, was los ist – beim Fahren sieht Mouna die Anzeige nicht. */
    private fun fail(msg: String) = post {
        phase = Phase.NONE; target = null; Hub.recording = false
        invalidate()
        Beep.play(ToneGenerator.TONE_PROP_NACK, 200)
        main.postDelayed({ Hub.speaker.speak(msg) }, 300)
    }

    private fun toast(msg: String) = CarToast.makeText(carContext, msg, CarToast.LENGTH_SHORT).show()
}

/** Verlauf einer Sitzung zum Lesen. Eintrag antippen = ganzer Text (nur im Stand, das regelt Android Auto). */
class HistoryScreen(carContext: CarContext, private val session: ChatSession) : Screen(carContext) {
    private var items: List<HistoryItem>? = null

    init {
        Hub.io.execute {
            val list = runCatching { Hub.relay.history(session.id) }.getOrNull() ?: fallback()
            Handler(Looper.getMainLooper()).post { items = list; invalidate() }
        }
    }

    /** Relay ohne Verlauf: wenigstens die letzte eigene Nachricht und die letzte Antwort zeigen. */
    private fun fallback(): List<HistoryItem> {
        val out = mutableListOf<HistoryItem>()
        val reply = Hub.lastReply[session.id]
            ?: runCatching { Hub.relay.waitReply(session.id, 0, wait = 0) }.getOrNull()
        reply?.let { out += HistoryItem(false, it.text, it.created) }
        Hub.lastSent[session.id]?.let { out += HistoryItem(true, it, 0.0) }
        return out
    }

    override fun onGetTemplate(): Template {
        val list = items ?: return ListTemplate.Builder().setTitle(session.name).setLoading(true)
            .setHeaderAction(Action.BACK).build()
        val b = ItemList.Builder().setNoItemsMessage("Noch kein Verlauf.")
        list.take(20).forEach { h ->
            val who = if (h.mine) "Du" else "Claude"
            val title = if (h.created > 0) "$who · ${hhmm(h.created)}" else who
            b.addItem(
                Row.Builder().setTitle(title).addText(shortPreview(h.text).ifBlank { "…" })
                    .setOnClickListener { screenManager.push(FullTextScreen(carContext, title, h.text)) }
                    .build()
            )
        }
        return ListTemplate.Builder().setTitle(session.name).setHeaderAction(Action.BACK).setSingleList(b.build()).build()
    }
}

/** Ganzer Text einer Nachricht. Android Auto zeigt ihn nur im Stand, beim Fahren nur gekürzt. */
class FullTextScreen(
    carContext: CarContext, private val title: String, private val text: String,
    private val onHear: (() -> Unit)? = null, private val onHistory: (() -> Unit)? = null,
) : Screen(carContext) {
    override fun onGetTemplate(): Template {
        val b = LongMessageTemplate.Builder(readable(text).ifBlank { " " }).setTitle(title).setHeaderAction(Action.BACK)
        onHear?.let { h -> b.addAction(Action.Builder().setIcon(CarIcon.Builder(IconCompat.createWithResource(carContext, R.drawable.ui_play)).setTint(ORANGE_ICON).build()).setOnClickListener(ParkedOnlyOnClickListener.create { h() }).build()) }
        onHistory?.let { h -> b.addAction(Action.Builder().setTitle("Verlauf").setOnClickListener(ParkedOnlyOnClickListener.create { h() }).build()) }
        return b.build()
    }
}

/** Markdown-Zeichen raus, Absätze bleiben. */
internal fun readable(t: String) = t
    .replace(Regex("```.*?```", RegexOption.DOT_MATCHES_ALL), "")
    .replace(Regex("!?\\[([^\\]]*)\\]\\([^)]*\\)"), "$1")
    .replace(Regex("[*_#`]+"), "")
    .replace(Regex("\\n{3,}"), "\n\n")
    .trim()
