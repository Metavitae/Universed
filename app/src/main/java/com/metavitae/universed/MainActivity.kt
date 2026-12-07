package com.metavitae.universed

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import com.google.ar.core.ArCoreApk
import java.util.Locale
import kotlin.math.min

/**
 * Universed · "Find the word!" on one phone (pass-and-play).
 * Start (language) -> setup (solo or 2-8 players + how hidden) -> the app picks the phrase -> scan a full circle ->
 * the letters hide -> turns of 30 s, one letter each, found by tapping -> anyone may type a guess at any time ->
 * the reveal -> scores.
 * The look (0.3, founder's pick 2026-12-07, "2 · Party"): the icon's teal, coral and gold; chunky Lilita One letters;
 * big bouncy buttons with a solid shadow under them; white cards; faint letters scattered behind the setup screens;
 * white panels over the camera during the hunt (a timer ring, whose turn, letters found, the phrase as tiles).
 */
class MainActivity : ComponentActivity(), LetterGL.Ui {
    private val ui = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("universed", MODE_PRIVATE) }
    private val tone by lazy { runCatching { ToneGenerator(AudioManager.STREAM_MUSIC, 60) }.getOrNull() }

    // the Party palette (from the icon)
    private val TEAL = 0xFF2BB3A8.toInt(); private val TEAL_D = 0xFF1A7D75.toInt()
    private val CORAL = 0xFFFF5A4E.toInt(); private val CORAL_D = 0xFFB8352C.toInt()
    private val GOLD = 0xFFFFD25A.toInt(); private val GOLD_D = 0xFFC08A1A.toInt()
    private val INK = 0xFF14101C.toInt(); private val WHITE = 0xFFFFFFFF.toInt(); private val GREY = 0xFF6A6472.toInt()
    private val TILE = 0xFFE6F2F0.toInt(); private val SHADOW = 0x40000000

    private val lilita by lazy { runCatching { Typeface.createFromAsset(assets, "fonts/LilitaOne-Regular.ttf") }.getOrDefault(Typeface.DEFAULT_BOLD) }

    /** the phrase language is also the language of the screens */
    private var lang = if (Locale.getDefault().language == "es") "es" else "en"
    private fun say(en: String, sp: String) = if (lang == "es") sp else en

    private lateinit var root: FrameLayout
    // over the camera
    private lateinit var topBox: LinearLayout
    private lateinit var hudRow: LinearLayout
    private lateinit var timer: TimerRing
    private lateinit var hudKicker: TextView; private lateinit var hudName: TextView; private lateinit var hudCount: TextView
    private lateinit var title: TextView; private lateinit var sub: TextView
    private lateinit var bottom: LinearLayout
    private lateinit var tiles: Tiles
    // full-screen cards
    private lateinit var cardFrame: FrameLayout
    private lateinit var card: LinearLayout
    private lateinit var help: TextView
    private lateinit var ring: Ring
    private var gl: LetterGL? = null

    // the game
    private val all by lazy { Phrases.load(this) }
    private var players = 3
    private var level = 0
    private val blendFor = floatArrayOf(0.35f, 0.7f, 0.93f)
    private var scores = IntArray(8)
    private var round = 0
    private var roundPts = IntArray(8)
    private var soloLen = 0
    private var soloStart = 0L
    private var turnPlayer = 0
    private var turnsTaken = 0
    private var phrase: Phrase? = null
    private var font = ""
    private var roundFace: Typeface = Typeface.DEFAULT_BOLD
    private val usedIds = HashSet<String>()
    private val shown = HashSet<Int>()   // slots of found letters
    private var turnEndsAt = 0L
    private var pausedLeft = 0L
    private var turnOn = false
    private var roundOver = false

    private val intro = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { decide(0) }
    private val askCam = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok -> if (ok) startAr() else noCamera() }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        Diary.init(this)
        Diary.note("--- Universed ${packageManager.getPackageInfo(packageName, 0).versionName} opened")
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        lang = prefs.getString("lang", lang) ?: lang
        build()
        if (!prefs.getBoolean("howtoSeen", false)) showHowTo()
        // "Kithe presents Universed" at every start; the camera and Google AR wait until it is over
        if (b == null) intro.launch(Intent(this, IntroActivity::class.java)) else decide(0)
    }

    // ------------------------------------------------------------------ Google AR or not
    private fun decide(tries: Int) {
        val st = runCatching { ArCoreApk.getInstance().checkAvailability(this) }.getOrDefault(ArCoreApk.Availability.UNSUPPORTED_DEVICE_NOT_CAPABLE)
        if (st.isTransient && tries < 15) { ui.postDelayed({ decide(tries + 1) }, 200); return }
        Diary.note("Google AR: $st")
        when (st) {
            ArCoreApk.Availability.SUPPORTED_INSTALLED -> if (hasCam()) startAr() else askCam.launch(Manifest.permission.CAMERA)
            ArCoreApk.Availability.SUPPORTED_APK_TOO_OLD, ArCoreApk.Availability.SUPPORTED_NOT_INSTALLED -> {
                runCatching { ArCoreApk.getInstance().requestInstall(this, true) }
                notice(say("Google AR needs an update", "Google AR necesita actualizarse"), say("Update it, then open Universed again", "Actualízalo y vuelve a abrir Universed"))
            }
            else -> notice(say("This phone has no Google AR", "Este teléfono no tiene Google AR"),
                say("Screen mode for this phone comes in a later version", "El modo pantalla para este teléfono llega en una versión próxima"))
        }
    }
    private fun hasCam() = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    private fun noCamera() = notice(say("Universed needs the camera", "Universed necesita la cámara"), say("Allow it in Settings, then open it again", "Permítela en Ajustes y vuelve a abrirla"))

    private fun startAr() {
        if (gl != null) return
        val g = LetterGL(this, this); gl = g
        root.addView(g.view, 0, FrameLayout.LayoutParams(-1, -1))
        g.view.setOnTouchListener { _, e -> if (e.action == MotionEvent.ACTION_UP) g.tapAt(e.x, e.y); true }
        if (!g.resume()) { notice(say("Google AR could not start", "Google AR no pudo iniciar"), g.failed ?: ""); return }
        players = prefs.getInt("players", 3); level = prefs.getInt("level", 0)
        cardStart()
        intent?.getStringExtra("uiTest")?.let { uiTest(it) }
        ui.postDelayed({ g.shaderError?.let { notice(say("Drawing error: tell CC", "Error de dibujo: avisa a CC"), it.take(120)) } }, 2500)
    }

    override fun onResume() { super.onResume(); if (turnOn && cardFrame.visibility != View.VISIBLE) resumeClock(); gl?.let { if (hasCam() && !it.resume()) notice(say("Google AR could not start", "Google AR no pudo iniciar"), it.failed ?: "") } }
    override fun onPause() { super.onPause(); if (turnOn) pauseClock(); gl?.pause() }
    override fun onDestroy() { super.onDestroy(); gl?.close(); tone?.release() }

    // ------------------------------------------------------------------ full-screen cards
    private fun openCard(kickerText: String?, question: String?, kickerBg: Int = GOLD, kickerInk: Int = INK) {
        card.removeAllViews(); cardFrame.visibility = View.VISIBLE; help.visibility = View.VISIBLE
        topBox.visibility = View.GONE; bottom.visibility = View.GONE
        if (kickerText != null) card.addView(kicker(kickerText, kickerBg, kickerInk), LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(18) })
        if (question != null) card.addView(heading(question, 34f), LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, dp(8), dp(40), dp(16)) })
        cardFrame.alpha = 0f; cardFrame.animate().alpha(1f).setDuration(160).start()
    }
    private fun closeCard() { cardFrame.visibility = View.GONE; help.visibility = View.GONE }
    private fun spacer() = View(this).also { card.addView(it, LinearLayout.LayoutParams(-1, 0, 1f)) }

    // 1 · start: the icon, the name, the language
    private fun cardStart() {
        openCard(null, null)
        val icon = ImageView(this).apply {
            runCatching { assets.open("intro/logo.png").use { setImageBitmap(BitmapFactory.decodeStream(it)) } }
            outlineProvider = object : ViewOutlineProvider() { override fun getOutline(v: View, o: Outline) { o.setRoundRect(0, 0, v.width, v.height, v.width * 0.22f) } }
            clipToOutline = true; elevation = dp(8).toFloat()
        }
        val frameIcon = FrameLayout(this).apply { background = chunky(WHITE, TEAL_D, 36f, 6); setPadding(dp(7), dp(7), dp(7), dp(13)) }
        frameIcon.addView(icon, FrameLayout.LayoutParams(dp(124), dp(124)))
        card.addView(frameIcon, LinearLayout.LayoutParams(-2, -2).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(30) })
        card.addView(kicker(say("18+ party game", "Juego de fiesta 18+"), GOLD, INK), LinearLayout.LayoutParams(-2, -2).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(18) })
        card.addView(heading("UNIVERSED", 44f).apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        card.addView(body(say("Find the word!", "¡Encuentra la palabra!"), 17f, 0xFFE9FFFB.toInt()).apply { gravity = Gravity.CENTER })
        spacer()
        val en = option("EN", "English", "Proverbs, idioms, sayings", lang == "en", CORAL)
        val es = option("ES", "Español", "Refranes, dichos, frases", lang == "es", TEAL)
        fun pick(l: String) { lang = l; prefs.edit().putString("lang", l).apply(); cardStart() }
        en.setOnClickListener { pick("en") }; es.setOnClickListener { pick("es") }
        card.addView(en, gap(12)); card.addView(es, gap(16))
        card.addView(bigButton(say("Let's play!", "¡A jugar!"), CORAL, CORAL_D, WHITE) { cardSetup() }, gap(4))
    }

    // 2 · setup: players and how hidden, together
    private val levels get() = listOf(
        say("Easy", "Fácil") to say("Bright letters, bold fonts.", "Letras de colores vivos, fuentes gruesas."),
        say("Medium", "Medio") to say("Half in the room's colours. Look twice.", "A medias con los colores del cuarto. Mira dos veces."),
        say("Hard", "Difícil") to say("The room's colours, thin fonts. Good luck.", "Los colores del cuarto, fuentes finas. Suerte."))

    private fun cardSetup() {
        openCard(say("Step 1", "Paso 1"), say("Who's playing?", "¿Cuántos juegan?"))
        (card.getChildAt(card.childCount - 1).layoutParams as LinearLayout.LayoutParams).bottomMargin = dp(12)
        val grid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        var row: LinearLayout? = null
        for (n in 1..8) {
            if ((n - 1) % 4 == 0) { row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }; grid.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) }) }
            row!!.addView(chunkyText(if (n == 1) say("Solo", "Solo") else "$n", if (n == 1) 22f else 30f, if (n == players) CORAL else WHITE, if (n == players) CORAL_D else TEAL_D, if (n == players) WHITE else INK, 20f).apply {
                if (n == players) rotation = -4f
                setOnClickListener { players = n; prefs.edit().putInt("players", n).apply(); cardSetup() }
            }, LinearLayout.LayoutParams(0, dp(68), 1f).apply { setMargins(dp(5), 0, dp(5), 0) })
        }
        card.addView(grid)
        card.addView(body(if (players == 1) say("Solo: find the whole phrase as fast as you can.", "Solo: encuentra la frase completa lo más rápido que puedas.")
            else say("Pass the phone. Every letter you find scores: the faster, the more.", "Pásense el teléfono. Cada letra que encuentres suma: entre más rápido, más."), 15f, 0xFFE9FFFB.toInt()), gap(0))
        card.addView(kicker(say("Step 2", "Paso 2"), GOLD, INK), LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(16) })
        card.addView(heading(say("How hidden?", "¿Qué tan escondidas?"), 34f), LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, dp(8), 0, dp(12)) })
        val seg = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        levels.forEachIndexed { i, (t, _) ->
            seg.addView(chunkyText(t, 19f, if (i == level) GOLD else WHITE, if (i == level) GOLD_D else TEAL_D, INK, 16f).apply {
                setOnClickListener { level = i; prefs.edit().putInt("level", i).apply(); cardSetup() }
            }, LinearLayout.LayoutParams(0, dp(56), 1f).apply { setMargins(dp(4), 0, dp(4), 0) })
        }
        card.addView(seg)
        card.addView(body(levels[level].second, 15f, 0xFFE9FFFB.toInt()), gap(0).apply { topMargin = dp(10) })
        spacer()
        card.addView(bigButton(say("Go!", "¡Va!"), CORAL, CORAL_D, WHITE) { newGame() }, gap(2))
        val links = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        links.addView(link(say("Language", "Idioma")) { cardStart() })
        links.addView(link(say("How to play", "Cómo se juega")) { showHowTo() })
        card.addView(links, gap(0))
    }

    private val solo get() = players == 1
    private val lensName get() = listOf(say("Short", "Corta"), say("Medium", "Mediana"), say("Long", "Larga"))

    private fun newGame() {
        scores = IntArray(players); round = 0; usedIds.clear(); turnPlayer = -1
        Diary.note("new game · ${if (solo) "solo" else "$players players"} · level $level · $lang")
        if (solo) cardSoloLength() else nextRound()
    }

    // ------------------------------------------------------------------ the app picks the phrase (founder 2026-12-07: nobody chooses it)
    private fun name(i: Int) = say("Player ${i + 1}", "Jugador ${i + 1}")

    /** multiplayer: the rounds go short, medium, long, short… */
    private fun nextRound() {
        round++
        val p = Phrases.offer(all, lang, usedIds)[(round - 1) % 3]
        openCard(say("Round $round", "Ronda $round"), say("A ${lensName[p.length].lowercase()} phrase", "Una frase ${lensName[p.length].lowercase()}"))
        card.addView(body(say("${p.letters} letters are about to hide around the room. Nobody knows the phrase, not even the phone holder.",
            "${p.letters} letras están por esconderse en el cuarto. Nadie sabe la frase, ni quien tiene el teléfono."), 17f, WHITE), gap(14))
        val panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = chunky(WHITE, TEAL_D, 22f, 6); setPadding(dp(14), dp(14), dp(14), dp(20)) }
        panel.addView(Tiles(this).also { it.set(p.text, emptySet(), Typeface.DEFAULT_BOLD) }, LinearLayout.LayoutParams(-1, -2))
        card.addView(panel, gap(0))
        spacer()
        card.addView(bigButton(say("Hide the letters", "Esconder las letras"), CORAL, CORAL_D, WHITE) { chosen(p) }, gap(4))
    }

    /** solo: pick the length; the best time for each length is kept */
    private fun cardSoloLength() {
        openCard(say("Solo · beat the clock", "Solo · contra el reloj"), say("How long a phrase?", "¿Qué tan larga?"))
        val offer = Phrases.offer(all, lang, usedIds)
        listOf("S", "M", "L").forEachIndexed { i, b ->
            val best = prefs.getLong("best_${lang}_$i", 0L)
            val v = option(b, lensName[i], if (best > 0) say("Best time ${clock(best)}", "Mejor tiempo ${clock(best)}") else say("No time yet", "Aún sin tiempo"), false, if (i == 1) TEAL else CORAL)
            v.setOnClickListener { soloLen = i; round++; chosen(offer[i]) }
            card.addView(v, gap(12))
        }
        spacer()
        card.addView(link(say("Back", "Atrás")) { cardSetup() }, gap(0))
    }
    private fun clock(ms: Long): String { val s = ms / 1000; return "${s / 60}:${"%02d".format(s % 60)}" }

    private fun chosen(p: Phrase) {
        phrase = p; usedIds.add(p.id); shown.clear(); turnsTaken = 0; roundOver = false; roundPts = IntArray(players)
        font = Fonts.pick(level, prefs.getString("lastFont", "") ?: ""); prefs.edit().putString("lastFont", font).apply()
        roundFace = runCatching { Typeface.createFromAsset(assets, "fonts/$font") }.getOrDefault(Typeface.DEFAULT_BOLD)
        Diary.note("round $round: the app picked ${p.id} (${p.letters} letters) · font $font")
        val g = gl ?: return
        g.blend = blendFor[level]
        // the same room as last round: hide straight away if the last scan found enough places
        if (g.placeCount >= p.letters + 3 && g.sectorsSeen >= LetterGL.SECTORS) { closeCard(); notice(say("Hiding the letters…", "Escondiendo las letras…"), ""); hideNow() } else scanScreen()
    }

    // ------------------------------------------------------------------ scan a full circle
    private fun scanScreen() {
        closeCard()
        notice(say("Hiding the letters", "Escondiendo las letras"), say("Stand in the middle and turn slowly all the way round. Each slice of the ring lights up when that side of the room is mapped. The letters hide only after the whole circle is done.",
            "Párate en medio y gira despacio toda la vuelta. Cada parte del anillo se enciende cuando ese lado del cuarto queda listo. Las letras se esconden solo al completar la vuelta."))
        bottom.removeAllViews(); bottom.visibility = View.VISIBLE
        ring.set(0, 0, 0); bottom.addView(ring, LinearLayout.LayoutParams(dp(128), dp(128)).apply { gravity = Gravity.CENTER_HORIZONTAL })
        gl?.startScan()
    }

    override fun scan(sectorsSeen: Int, places: Int) = ui.post {
        val need = (phrase?.letters ?: 0) + 3
        ring.set(sectorsSeen, places, need)
        if (gl?.mode == LetterGL.Mode.SCAN && sectorsSeen >= LetterGL.SECTORS && places >= need) hideNow()
    }.let { }

    private fun hideNow() {
        val p = phrase ?: return
        gl?.mode = LetterGL.Mode.IDLE
        gl?.place(LetterGL.Order(p.text, font))
    }

    override fun placed(ok: Boolean, count: Int) = ui.post {
        if (!ok) {
            Diary.note("placing failed: scanning again")
            notice(say("Not enough places yet", "Aún no hay suficientes lugares"), say("Keep turning slowly, closer to tables and walls", "Sigue girando despacio, más cerca de mesas y paredes"))
            gl?.startScan(); return@post
        }
        beep(ToneGenerator.TONE_PROP_ACK)
        if (solo) startSolo() else { turnPlayer = (round - 2 + players) % players; nextTurnCard(first = true) }
    }.let { }

    // ------------------------------------------------------------------ solo: one clock that counts up
    private fun startSolo() {
        closeCard()
        gl?.mode = LetterGL.Mode.HUNT; gl?.tapsOn = true
        turnOn = true; soloStart = SystemClock.uptimeMillis(); pausedLeft = 0
        hud(say("Solo", "Solo"), "0:00", say("Find all the letters, or guess the phrase", "Encuentra todas las letras o adivina la frase"))
        timer.visibility = View.GONE
        Diary.note("solo start · ${lensName[soloLen]}")
        soloTick()
    }
    private fun soloTick() {
        if (!turnOn || !solo || pausedLeft > 0) return
        hudName.text = clock(SystemClock.uptimeMillis() - soloStart)
        ui.postDelayed({ soloTick() }, 250)
    }

    // ------------------------------------------------------------------ turns (multiplayer)
    private fun nextPlayer(after: Int) = (after + 1) % players
    private fun turnWorth(left: Long) = if (left > 20_000) 3 else if (left > 10_000) 2 else 1

    private fun nextTurnCard(first: Boolean = false) {
        turnOn = false; turnPlayer = nextPlayer(turnPlayer)
        gl?.mode = LetterGL.Mode.HIDDEN
        openCard(if (first) say("The letters are hidden!", "¡Las letras están escondidas!") else say("Next turn", "Siguiente turno"),
            say("${name(turnPlayer)}'s turn", "Turno de ${name(turnPlayer)}"))
        card.addView(body(say("Pass the phone to ${name(turnPlayer)}.", "Pásale el teléfono a ${name(turnPlayer)}."), 18f, WHITE), gap(8))
        card.addView(body(say("30 seconds to find ONE letter and tap it. Found in the first 10 s = 3 points, then 2, then 1. A right guess wins every letter still hidden.",
            "30 segundos para encontrar UNA letra y tocarla. En los primeros 10 s = 3 puntos, luego 2, luego 1. Adivinar la frase gana todas las letras que faltan."), 15f, 0xFFE9FFFB.toInt()), gap(16))
        val panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = chunky(WHITE, TEAL_D, 22f, 6); setPadding(dp(14), dp(14), dp(14), dp(20)) }
        panel.addView(Tiles(this).also { it.set(phrase?.text ?: "", shown, roundFace) }, LinearLayout.LayoutParams(-1, -2))
        card.addView(panel, gap(0))
        spacer()
        card.addView(bigButton(say("Go!", "¡Va!"), CORAL, CORAL_D, WHITE) { startTurn() }, gap(12))
        card.addView(bigButton(say("I know it!", "¡Ya sé cuál es!"), WHITE, TEAL_D, INK, 22f) { guessBox() }, gap(0))
    }

    private fun startTurn() {
        closeCard()
        gl?.mode = LetterGL.Mode.HUNT; gl?.tapsOn = true
        turnOn = true; turnsTaken++
        turnEndsAt = SystemClock.uptimeMillis() + 30_000
        hud(say("Your turn", "Tu turno"), name(turnPlayer), worthLine(30_000))
        timer.visibility = View.VISIBLE
        Diary.note("turn ${turnsTaken}: ${name(turnPlayer)}")
        tick()
    }
    private fun worthLine(left: Long) = say("Find one letter · worth ${turnWorth(left)} now", "Encuentra una letra · vale ${turnWorth(left)} ahora")

    private fun tick() {
        if (!turnOn || solo || pausedLeft > 0) return
        val left = turnEndsAt - SystemClock.uptimeMillis()
        if (left <= 0) {
            turnOn = false; gl?.tapsOn = false; beep(ToneGenerator.TONE_PROP_NACK)
            Diary.note("turn ${turnsTaken}: time ran out")
            timer.set(0f, 0)
            notice(say("Time!", "¡Tiempo!"), say("The turn passes", "El turno pasa"))
            gl?.mode = LetterGL.Mode.HIDDEN
            ui.postDelayed({ if (!roundOver) nextTurnCard() }, 1400); return
        }
        val s = ((left + 999) / 1000).toInt()
        timer.set(left / 30_000f, s)
        if (hint == null) sub.text = worthLine(left)
        if (s <= 5 && left % 1000 > 900) beep(ToneGenerator.TONE_PROP_BEEP)
        ui.postDelayed({ tick() }, 100)
    }
    /** a short message in the hint line (a miss, tracking), then back to "worth N now" */
    private var hint: String? = null
    private fun hintFor(s: String) { hint = s; sub.text = s; ui.removeCallbacks(clearHint); ui.postDelayed(clearHint, 1800) }
    private val clearHint = Runnable { hint = null }

    private fun pauseClock() {
        if (!turnOn || pausedLeft != 0L) return
        pausedLeft = if (solo) (SystemClock.uptimeMillis() - soloStart).coerceAtLeast(1) else (turnEndsAt - SystemClock.uptimeMillis()).coerceAtLeast(1)
    }
    private fun resumeClock() {
        if (pausedLeft <= 0) return
        if (solo) { soloStart = SystemClock.uptimeMillis() - pausedLeft; pausedLeft = 0; soloTick() }
        else { turnEndsAt = SystemClock.uptimeMillis() + pausedLeft; pausedLeft = 0; tick() }
    }

    override fun found(l: Letter) = ui.post {
        if (!turnOn) return@post
        shown.add(l.slot); beep(ToneGenerator.TONE_PROP_ACK)
        val total = gl?.letters?.size ?: 0
        if (solo) {
            refreshHud(); tiles.pop(l.slot); hintFor(say("Found an ${l.ch}!", "¡Encontraste una ${l.ch}!"))
            gl?.tapsOn = true
            if (shown.count { phrase?.text?.getOrNull(it)?.isLetter() == true } >= total) endSolo(false)
            return@post
        }
        turnOn = false
        val pts = turnWorth(turnEndsAt - SystemClock.uptimeMillis())
        scores[turnPlayer] += pts; roundPts[turnPlayer] += pts
        refreshHud(); tiles.pop(l.slot)
        gl?.tapsOn = false   // the found letter stays lit; no more taps this turn
        hint = "x"; sub.text = say("Found an ${l.ch}! +$pts", "¡Encontraste una ${l.ch}! +$pts")
        Diary.note("found ${l.ch} by ${name(turnPlayer)} +$pts")
        if (shown.size >= total) { ui.postDelayed({ endRound(null, 0) }, 1500); return@post }
        ui.postDelayed({ hint = null; if (!roundOver) nextTurnCard() }, 1700)
    }.let { }

    override fun missed() = ui.post { if (turnOn) hintFor(say("Nothing there, keep looking", "Nada ahí, sigue buscando")) }.let { }
    override fun tracking(ok: Boolean, why: String) = ui.post { if (!ok && turnOn) hintFor(say("Move the phone slowly", "Mueve el teléfono despacio")) }.let { }

    // ------------------------------------------------------------------ the panels over the camera
    /** during a turn: the timer ring, whose turn, the count; at the bottom the phrase as tiles and "I know it!" */
    private fun hud(k: String, who: String, line: String) {
        topBox.visibility = View.VISIBLE; hudRow.visibility = View.VISIBLE; title.visibility = View.GONE
        hudKicker.text = k.uppercase(); hudName.text = who; sub.text = line; sub.visibility = View.VISIBLE
        refreshHud()
        bottom.removeAllViews(); bottom.visibility = View.VISIBLE
        bottom.addView(tiles, LinearLayout.LayoutParams(-1, -2))
        bottom.addView(bigButton(say("I know it!", "¡Ya sé cuál es!"), CORAL, CORAL_D, WHITE, 22f) { pauseClock(); guessBox() }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
    }
    private fun refreshHud() {
        val p = phrase ?: return
        val found = shown.count { it < p.text.length && p.text[it].isLetter() }
        hudCount.text = "$found/${p.letters}"
        tiles.set(p.text, shown, roundFace)
    }
    /** a message over the camera (no timer) */
    private fun notice(a: String, b: String) {
        topBox.visibility = View.VISIBLE; hudRow.visibility = View.GONE
        title.visibility = View.VISIBLE; title.text = a
        sub.text = b; sub.visibility = if (b.isEmpty()) View.GONE else View.VISIBLE
        bottom.visibility = View.GONE
        topBox.translationY = -dp(12).toFloat(); topBox.alpha = 0f; topBox.animate().translationY(0f).alpha(1f).setDuration(180).start()
    }

    // ------------------------------------------------------------------ guessing (typed, any player, any time)
    private fun hiddenLetters(): Int { val p = phrase ?: return 0; return p.text.indices.count { p.text[it].isLetter() && it !in shown } }

    private fun guessBox() {
        val wasTurn = pausedLeft > 0
        openCard(say("⏸ The clock is stopped", "⏸ El reloj está detenido"), if (solo) say("What's the phrase?", "¿Cuál es la frase?") else say("Who is guessing?", "¿Quién adivina?"))
        help.visibility = View.GONE
        var who = if (turnPlayer >= 0) turnPlayer else 0
        if (!solo) {
            val chips = ArrayList<TextView>()
            val grid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            var row: LinearLayout? = null
            for (i in 0 until players) {
                if (row == null || row.childCount == 4) { row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }; grid.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) }) }
                val c = chunkyText("${i + 1}", 28f, WHITE, TEAL_D, INK, 20f)
                c.tag = i; chips += c
                c.setOnClickListener { who = i; chips.forEach { v -> paintChip(v, v.tag == who) } }
                row!!.addView(c, LinearLayout.LayoutParams(0, dp(64), 1f).apply { setMargins(dp(5), 0, dp(5), 0) })
            }
            repeat(4 - (row?.childCount ?: 4)) { row?.addView(View(this), LinearLayout.LayoutParams(0, dp(64), 1f).apply { setMargins(dp(5), 0, dp(5), 0) }) }
            chips.forEach { paintChip(it, it.tag == who) }
            card.addView(grid)
        }
        card.addView(body(if (solo) say("Right = you're done. Wrong = +10 seconds.", "Bien = terminaste. Mal = +10 segundos.")
            else say("Right = +2 for each of the ${hiddenLetters()} hidden letters. Wrong = −3.", "Bien = +2 por cada una de las ${hiddenLetters()} letras escondidas. Mal = −3."), 15f, 0xFFE9FFFB.toInt()), gap(4))
        val edit = EditText(this).apply {
            hint = say("Type the whole phrase", "Escribe la frase completa"); setHintTextColor(0xFF9A94A0.toInt()); setTextColor(INK); textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS; imeOptions = EditorInfo.IME_ACTION_DONE
            background = chunky(WHITE, TEAL_D, 20f, 5)
            setPadding(dp(18), dp(16), dp(18), dp(21))
        }
        card.addView(edit, gap(16).apply { topMargin = dp(8) })
        val check = {
            val g = edit.text.toString()
            hideKeyboard(edit)
            val p = phrase
            if (p != null && Phrases.same(g, p.text)) {
                Diary.note("guess by ${if (solo) "solo" else name(who)}: RIGHT ($g)")
                if (solo) endSolo(true) else { val bonus = hiddenLetters() * 2; scores[who] += bonus; roundPts[who] += bonus; endRound(who, bonus) }
            } else {
                Diary.note("guess by ${if (solo) "solo" else name(who)}: wrong ($g)"); beep(ToneGenerator.TONE_PROP_NACK)
                val cost = if (solo) { soloStart -= 10_000; if (pausedLeft > 0) pausedLeft += 10_000; say("+10 seconds", "+10 segundos") }
                    else { val c = min(3, scores[who]); scores[who] -= c; roundPts[who] -= c; "${name(who)} −$c" }
                card.removeAllViews(); spacer()
                card.addView(heading(say("Not it!", "¡No es!"), 56f).apply { gravity = Gravity.CENTER; rotation = -4f })
                card.addView(body(cost, 20f, WHITE).apply { gravity = Gravity.CENTER }, gap(0)); spacer()
                card.getChildAt(1).apply { scaleX = 0.6f; scaleY = 0.6f; animate().scaleX(1f).scaleY(1f).setDuration(220).start() }
                ui.postDelayed({ backFromGuess(wasTurn) }, 1300)
            }
        }
        edit.setOnEditorActionListener { _, a, _ -> if (a == EditorInfo.IME_ACTION_DONE) { check(); true } else false }
        spacer()
        card.addView(bigButton(say("Check", "Revisar"), CORAL, CORAL_D, WHITE) { check() }, gap(2))
        card.addView(link(say("Cancel", "Cancelar")) { hideKeyboard(edit); backFromGuess(wasTurn) }, gap(0))
        edit.requestFocus()
        ui.postDelayed({ (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(edit, 0) }, 200)
    }
    private fun paintChip(v: TextView, on: Boolean) {
        v.background = chunky(if (on) CORAL else WHITE, if (on) CORAL_D else TEAL_D, 20f, 5)
        v.setTextColor(if (on) WHITE else INK); v.rotation = if (on) -4f else 0f
    }
    private fun backFromGuess(wasTurn: Boolean) {
        if (roundOver) return
        if (wasTurn) {
            closeCard()
            if (solo) { hud(say("Solo", "Solo"), clock(pausedLeft), say("Find all the letters, or guess the phrase", "Encuentra todas las letras o adivina la frase")); timer.visibility = View.GONE }
            else hud(say("Your turn", "Tu turno"), name(turnPlayer), worthLine(pausedLeft))
            resumeClock()
        } else nextTurnCardAgain()
    }
    /** back to the same player's "Go!" card (a guess made before the turn started) */
    private fun nextTurnCardAgain() { turnPlayer = (turnPlayer - 1 + players) % players; nextTurnCard() }
    private fun hideKeyboard(v: View) { (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(v.windowToken, 0) }

    // ------------------------------------------------------------------ the end of a round: the reveal and the scores
    private fun endRound(guesser: Int?, bonus: Int) {
        if (roundOver) return
        roundOver = true; turnOn = false; pausedLeft = 0
        closeCard()
        val p = phrase
        shown.addAll((p?.text ?: "").indices)
        Diary.note("round end: ${if (guesser != null) "guessed by ${name(guesser)} after $turnsTaken turns, +$bonus" else "all letters found"} · round ${roundPts.joinToString()}")
        notice(if (guesser != null) say("${name(guesser)} got it! 🎉", "¡${name(guesser)} la adivinó! 🎉") else say("All letters found", "Todas las letras encontradas"),
            say("Look up: here comes the phrase", "Mira: aquí viene la frase"))
        beep(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD)
        gl?.reveal()
        pendingEnd = { scoresCard(guesser, bonus, p?.text ?: "") }
    }
    private var pendingEnd: (() -> Unit)? = null
    override fun revealDone() = ui.post { pendingEnd?.invoke(); pendingEnd = null }.let { }

    private fun scoresCard(guesser: Int?, bonus: Int, phraseText: String) {
        openCard(say("Round $round · the phrase was", "Ronda $round · la frase era"), null)
        card.addView(heading(phraseText, 30f), gap(8).apply { topMargin = dp(8) })
        card.addView(body(if (guesser != null) say("${name(guesser)} guessed it: +$bonus for the hidden letters", "${name(guesser)} la adivinó: +$bonus por las letras escondidas")
            else say("Every letter was found", "Se encontraron todas las letras"), 16f, 0xFFE9FFFB.toInt()), gap(16))
        val board = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = chunky(WHITE, TEAL_D, 22f, 6); setPadding(dp(18), dp(10), dp(18), dp(16)) }
        val best = scores.maxOrNull() ?: 0
        for (i in (0 until players).sortedByDescending { scores[it] }) {
            val lead = scores[i] == best && best > 0
            val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(6), 0, dp(6)) }
            r.addView(TextView(this).apply { text = (if (lead) "👑 " else "") + name(i); typeface = lilita; textSize = 21f; setTextColor(INK) }, LinearLayout.LayoutParams(0, -2, 1f))
            if (roundPts[i] != 0) r.addView(TextView(this).apply { text = (if (roundPts[i] > 0) "+" else "") + roundPts[i]; typeface = lilita; textSize = 17f; setTextColor(if (roundPts[i] > 0) TEAL_D else CORAL_D); setPadding(0, 0, dp(10), 0) })
            r.addView(TextView(this).apply {
                text = "${scores[i]}"; typeface = lilita; textSize = 21f; gravity = Gravity.CENTER; setTextColor(if (lead) INK else WHITE)
                background = GradientDrawable().apply { cornerRadius = dp(14).toFloat(); setColor(if (lead) GOLD else TEAL) }
                setPadding(dp(14), dp(2), dp(14), dp(2)); minWidth = dp(56)
            })
            board.addView(r)
        }
        card.addView(ScrollView(this).apply { addView(board) }, LinearLayout.LayoutParams(-1, 0, 1f))
        card.addView(bigButton(say("Next round", "Siguiente ronda"), CORAL, CORAL_D, WHITE) { gl?.clearLetters(); nextRound() }, gap(2).apply { topMargin = dp(16) })
        card.addView(link(say("New game", "Juego nuevo")) { gl?.clearLetters(); cardSetup() }, gap(0))
    }

    // solo end: the time, the best time for this length
    private fun endSolo(guessed: Boolean) {
        if (roundOver) return
        roundOver = true; turnOn = false
        val ms = if (pausedLeft > 0) pausedLeft else SystemClock.uptimeMillis() - soloStart
        pausedLeft = 0
        closeCard()
        shown.addAll((phrase?.text ?: "").indices)
        val key = "best_${lang}_$soloLen"; val old = prefs.getLong(key, 0L); val record = old == 0L || ms < old
        if (record) prefs.edit().putLong(key, ms).apply()
        Diary.note("solo end · ${lensName[soloLen]} · ${clock(ms)} · ${if (guessed) "guessed" else "all found"}${if (record) " · NEW BEST" else ""}")
        notice(if (guessed) say("You got it! 🎉", "¡La adivinaste! 🎉") else say("All letters found", "Todas las letras encontradas"), say("Look up: here comes the phrase", "Mira: aquí viene la frase"))
        beep(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD)
        gl?.reveal()
        val text = phrase?.text ?: ""
        pendingEnd = {
            openCard(say("Solo · ${lensName[soloLen]}", "Solo · ${lensName[soloLen]}"), null)
            card.addView(heading(text, 30f), gap(16).apply { topMargin = dp(8) })
            val panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; background = chunky(if (record) GOLD else WHITE, if (record) GOLD_D else TEAL_D, 22f, 6); setPadding(dp(18), dp(16), dp(18), dp(22)) }
            panel.addView(TextView(this).apply { this.text = if (record) say("NEW BEST!", "¡NUEVO RÉCORD!") else say("Your time", "Tu tiempo"); typeface = lilita; textSize = 20f; setTextColor(INK) })
            panel.addView(TextView(this).apply { this.text = clock(ms); typeface = lilita; textSize = 64f; setTextColor(INK) })
            if (!record) panel.addView(TextView(this).apply { this.text = say("Best: ${clock(old)}", "Récord: ${clock(old)}"); typeface = Typeface.DEFAULT_BOLD; textSize = 16f; setTextColor(GREY) })
            card.addView(panel, gap(0))
            spacer()
            card.addView(bigButton(say("Again", "Otra vez"), CORAL, CORAL_D, WHITE) { gl?.clearLetters(); cardSoloLength() }, gap(2))
            card.addView(link(say("Menu", "Menú")) { gl?.clearLetters(); cardSetup() }, gap(0))
        }
    }

    // ------------------------------------------------------------------ how to play (opens once after install, reopen with ?)
    private fun showHowTo() {
        prefs.edit().putBoolean("howtoSeen", true).apply()
        val frame = FrameLayout(this).apply { setBackgroundColor(TEAL); isClickable = true }
        frame.addView(BgLetters(this), FrameLayout.LayoutParams(-1, -1))
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(22), dp(36), dp(22), dp(8)) }
        box.addView(kicker(say("How to play", "Cómo se juega"), GOLD, INK), LinearLayout.LayoutParams(-2, -2))
        box.addView(heading(say("Find the word!", "¡Encuentra la palabra!"), 36f), LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, dp(8), 0, dp(14)) })
        listOf(
            say("The phone picks a known phrase. Its letters hide around the room, in order, all the way round. Nobody knows it.",
                "El teléfono elige una frase conocida. Sus letras se esconden por el cuarto, en orden, toda la vuelta. Nadie la sabe."),
            say("The letters take the room's colours. A little magnifier marks the first and the last one.",
                "Las letras toman los colores del cuarto. Una lupa marca la primera y la última."),
            say("Your turn: 30 seconds to find ONE letter and tap it. Found fast = 3 points, then 2, then 1.",
                "Tu turno: 30 segundos para encontrar UNA letra y tocarla. Rápido = 3 puntos, luego 2, luego 1."),
            say("Anyone can guess the whole phrase with \"I know it!\": right wins 2 points for every letter still hidden. Solo: beat your best time.",
                "Cualquiera puede adivinar la frase con \"¡Ya sé cuál es!\": si acierta gana 2 puntos por cada letra escondida. Solo: supera tu mejor tiempo."),
            say("The camera is only used for the game, on this phone. Nothing is sent anywhere.",
                "La cámara solo se usa para el juego, en este teléfono. No se envía nada a ningún lado.")
        ).forEachIndexed { i, s ->
            val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; background = chunky(WHITE, TEAL_D, 20f, 5); setPadding(dp(12), dp(10), dp(14), dp(15)) }
            r.addView(badge("${i + 1}", if (i % 2 == 0) CORAL else TEAL), LinearLayout.LayoutParams(dp(40), dp(40)))
            r.addView(TextView(this).apply { text = s; textSize = 14.5f; setTextColor(INK); typeface = Typeface.DEFAULT_BOLD; setLineSpacing(0f, 1.1f) }, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(12) })
            box.addView(r, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
        }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(ScrollView(this).apply { addView(box); isVerticalFadingEdgeEnabled = true; setFadingEdgeLength(dp(28)) }, LinearLayout.LayoutParams(-1, 0, 1f))
        col.addView(bigButton(say("Let's play!", "¡A jugar!"), CORAL, CORAL_D, WHITE) { root.removeView(frame) }, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(22), dp(8), dp(22), dp(22)) })
        frame.addView(col, FrameLayout.LayoutParams(-1, -1))
        root.addView(frame, FrameLayout.LayoutParams(-1, -1))
        frame.alpha = 0f; frame.animate().alpha(1f).setDuration(160).start()
    }

    /** CC's screen check only (never reached in play): shows a screen from inside a round with a sample phrase */
    private fun uiTest(which: String) {
        val p = Phrases.offer(all, lang, HashSet()).last()
        phrase = p; players = 4; round = 2; turnPlayer = 1; turnsTaken = 3; scores = intArrayOf(16, 30, 0, 10); roundPts = intArrayOf(3, 14, 0, 2)
        usedIds.add(p.id); shown.clear(); p.text.indices.filter { p.text[it].isLetter() }.take(6).forEach { shown.add(it) }
        roundFace = runCatching { Typeface.createFromAsset(assets, "fonts/Chango-Regular.ttf") }.getOrDefault(Typeface.DEFAULT_BOLD)
        Diary.note("CC screen check: $which")
        when (which) {
            "hud" -> { closeCard(); hud(say("Your turn", "Tu turno"), name(1), worthLine(19_000)); timer.set(19 / 30f, 19); ui.postDelayed({ tiles.pop(shown.max()) }, 600) }
            "turn" -> { turnPlayer = 0; nextTurnCard(first = true) }
            "guess" -> guessBox()
            "scores" -> scoresCard(1, 12, p.text)
            "round" -> { round = 0; usedIds.clear(); nextRound() }
            "solo" -> { players = 1; cardSoloLength() }
            "solohud" -> { players = 1; closeCard(); hud("Solo", "1:07", say("Find all the letters, or guess the phrase", "Encuentra todas las letras o adivina la frase")); timer.visibility = View.GONE }
            "scan" -> { closeCard(); scanScreen() }
        }
    }

    // ------------------------------------------------------------------ the screen
    private fun build() {
        root = FrameLayout(this).apply { setBackgroundColor(INK) }
        // the top panel over the camera
        topBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = chunky(WHITE, SHADOW, 24f, 5); setPadding(dp(14), dp(12), dp(16), dp(17)); visibility = View.GONE }
        hudRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        timer = TimerRing(this)
        hudRow.addView(timer, LinearLayout.LayoutParams(dp(60), dp(60)))
        val who = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), 0, 0, 0) }
        hudKicker = TextView(this).apply { textSize = 11f; typeface = Typeface.DEFAULT_BOLD; setTextColor(GREY); letterSpacing = 0.08f }
        hudName = TextView(this).apply { textSize = 25f; typeface = lilita; setTextColor(INK) }
        who.addView(hudKicker); who.addView(hudName)
        hudRow.addView(who, LinearLayout.LayoutParams(0, -2, 1f))
        hudCount = TextView(this).apply { textSize = 18f; typeface = lilita; setTextColor(WHITE); background = GradientDrawable().apply { cornerRadius = dp(14).toFloat(); setColor(TEAL) }; setPadding(dp(12), dp(5), dp(12), dp(5)) }
        hudRow.addView(hudCount)
        title = TextView(this).apply { textSize = 24f; typeface = lilita; setTextColor(INK) }
        sub = TextView(this).apply { textSize = 14.5f; typeface = Typeface.DEFAULT_BOLD; setTextColor(GREY); setPadding(0, dp(4), 0, 0) }
        topBox.addView(hudRow); topBox.addView(title); topBox.addView(sub)
        root.addView(topBox, FrameLayout.LayoutParams(-1, -2, Gravity.TOP).apply { setMargins(dp(12), dp(20), dp(12), 0) })
        // the bottom panel over the camera
        bottom = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = chunky(WHITE, SHADOW, 24f, 5); setPadding(dp(14), dp(14), dp(14), dp(19)); visibility = View.GONE }
        root.addView(bottom, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply { setMargins(dp(12), 0, dp(12), dp(20)) })
        tiles = Tiles(this)
        // full-screen cards: teal with faint letters behind
        cardFrame = FrameLayout(this).apply { setBackgroundColor(TEAL); isClickable = true; visibility = View.GONE }
        cardFrame.addView(BgLetters(this), FrameLayout.LayoutParams(-1, -1))
        card = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(22), dp(28), dp(22), dp(26)) }
        cardFrame.addView(card, FrameLayout.LayoutParams(-1, -1))
        root.addView(cardFrame, FrameLayout.LayoutParams(-1, -1))
        help = chunkyText("?", 24f, WHITE, TEAL_D, TEAL, 22f).apply { setOnClickListener { showHowTo() }; visibility = View.GONE }
        root.addView(help, FrameLayout.LayoutParams(dp(48), dp(52), Gravity.TOP or Gravity.END).apply { setMargins(0, dp(22), dp(18), 0) })
        ring = Ring(this)
        setContentView(root)
        // before Google AR answers: the start screen's colours, not a black screen
        openCard(null, null); help.visibility = View.GONE
    }

    // ------------------------------------------------------------------ the Party pieces
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun gap(below: Int) = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(below) }

    /** a solid shape with a darker copy peeking out underneath (the "bouncy" look) */
    private fun chunky(face: Int, shade: Int, r: Float, depth: Int): Drawable {
        val rr = dp(r.toInt()).toFloat()
        val ld = LayerDrawable(arrayOf(GradientDrawable().apply { cornerRadius = rr; setColor(shade) }, GradientDrawable().apply { cornerRadius = rr; setColor(face) }))
        ld.setLayerInset(0, 0, dp(depth), 0, 0); ld.setLayerInset(1, 0, 0, 0, dp(depth))
        return ld
    }
    /** pressed = it sinks into its shadow */
    @Suppress("ClickableViewAccessibility")
    private fun View.press(depth: Int = 5): View {
        setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> v.animate().translationY(dp(depth - 1).toFloat()).scaleX(0.985f).scaleY(0.985f).setDuration(60).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.animate().translationY(0f).scaleX(1f).scaleY(1f).setDuration(140).start()
            }
            false
        }
        return this
    }
    private fun heading(s: String, size: Float) = TextView(this).apply {
        text = s; textSize = size; typeface = lilita; setTextColor(WHITE); setLineSpacing(0f, 0.95f)
        setShadowLayer(0.01f, 0f, dp(3).toFloat(), TEAL_D)
    }
    private fun body(s: String, size: Float, color: Int) = TextView(this).apply {
        text = s; textSize = size; typeface = Typeface.DEFAULT_BOLD; setTextColor(color); setLineSpacing(0f, 1.1f)
    }
    private fun kicker(s: String, bg: Int, ink: Int) = TextView(this).apply {
        text = s; textSize = 15f; typeface = lilita; setTextColor(ink); letterSpacing = 0.04f
        background = GradientDrawable().apply { cornerRadius = dp(20).toFloat(); setColor(bg) }
        setPadding(dp(12), dp(4), dp(12), dp(5)); rotation = -3f
    }
    private fun badge(s: String, bg: Int) = TextView(this).apply {
        text = s; textSize = 21f; typeface = lilita; setTextColor(WHITE); gravity = Gravity.CENTER
        background = GradientDrawable().apply { cornerRadius = dp(13).toFloat(); setColor(bg) }
    }
    private fun chunkyText(s: String, size: Float, face: Int, shade: Int, ink: Int, r: Float) = TextView(this).apply {
        text = s; textSize = size; typeface = lilita; setTextColor(ink); gravity = Gravity.CENTER
        background = chunky(face, shade, r, 5); setPadding(0, 0, 0, dp(5)); isClickable = true
    }.also { it.press() }
    private fun bigButton(s: String, face: Int, shade: Int, ink: Int, size: Float = 26f, on: () -> Unit) = TextView(this).apply {
        text = s; textSize = size; typeface = lilita; setTextColor(ink); gravity = Gravity.CENTER; letterSpacing = 0.02f
        background = chunky(face, shade, 40f, 6); setPadding(dp(18), dp(13), dp(18), dp(19)); minHeight = dp(64)
        setOnClickListener { on() }
    }.also { it.press(6) }
    private fun link(s: String, on: () -> Unit) = TextView(this).apply {
        text = s; textSize = 18f; typeface = lilita; setTextColor(WHITE); gravity = Gravity.CENTER; alpha = 0.92f
        setPadding(dp(16), dp(14), dp(16), dp(8)); minHeight = dp(48); setOnClickListener { on() }
    }
    /** a white card with a coloured letter badge: a language, a phrase */
    private fun option(b: String, t: String, line: String, chosen: Boolean, badgeBg: Int) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        background = chunky(if (chosen) GOLD else WHITE, if (chosen) GOLD_D else TEAL_D, 22f, 6)
        setPadding(dp(14), dp(12), dp(16), dp(18)); minimumHeight = dp(76); isClickable = true
        addView(badge(b, badgeBg), LinearLayout.LayoutParams(dp(48), dp(48)))
        val col = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), 0, 0, 0) }
        col.addView(TextView(context).apply { text = t; textSize = 21f; typeface = lilita; setTextColor(INK); setLineSpacing(0f, 0.95f) })
        col.addView(TextView(context).apply { text = line; textSize = 13f; typeface = Typeface.DEFAULT_BOLD; setTextColor(GREY) })
        addView(col, LinearLayout.LayoutParams(0, -2, 1f))
    }.also { it.press(6) }
    private fun beep(t: Int) { runCatching { tone?.startTone(t, 150) } }

    /** faint letters in the game's fonts scattered behind the teal screens */
    inner class BgLetters(c: Context) : View(c) {
        private val faces = listOf("Bungee-Regular", "Pacifico-Regular", "AlfaSlabOne-Regular", "Lobster-Regular", "TitanOne-Regular", "RammettoOne-Regular")
            .mapNotNull { runCatching { Typeface.createFromAsset(assets, "fonts/$it.ttf") }.getOrNull() }
        private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x2E0C4F4A }
        private val chars = "UNIVERSEDKHAWPYZ?!"
        override fun onDraw(cv: Canvas) {
            if (faces.isEmpty()) return
            val rnd = java.util.Random(7)
            for (i in 0 until 22) {
                p.typeface = faces[i % faces.size]; p.textSize = width * (0.14f + rnd.nextFloat() * 0.12f)
                cv.save(); cv.translate(rnd.nextFloat() * width, rnd.nextFloat() * height); cv.rotate(rnd.nextFloat() * 60f - 30f)
                cv.drawText(chars[i % chars.length].toString(), 0f, 0f, p); cv.restore()
            }
        }
    }

    /** the turn's 30 seconds as a ring that empties; the number in the middle; coral, then red in the last 5 s */
    inner class TimerRing(c: Context) : View(c) {
        private var frac = 1f; private var secs = 30
        private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = 0xFFF0E9E9.toInt(); strokeCap = Paint.Cap.ROUND }
        private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = CORAL; strokeCap = Paint.Cap.ROUND }
        private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = INK; textAlign = Paint.Align.CENTER; typeface = lilita }
        fun set(f: Float, s: Int) { frac = f.coerceIn(0f, 1f); secs = s; invalidate() }
        override fun onDraw(cv: Canvas) {
            val sw = width * 0.1f; track.strokeWidth = sw; arc.strokeWidth = sw
            arc.color = if (secs <= 5) 0xFFE0302A.toInt() else CORAL
            val r = RectF(sw / 2 + 1, sw / 2 + 1, width - sw / 2 - 1, height - sw / 2 - 1)
            cv.drawArc(r, 0f, 360f, false, track); cv.drawArc(r, -90f, 360f * frac, false, arc)
            txt.textSize = width * 0.4f; cv.drawText("$secs", width / 2f, height / 2f + txt.textSize * 0.35f, txt)
        }
    }

    /** the phrase as tiles: a dark tile with a gold letter when found, a pale empty tile when not; words wrap whole */
    inner class Tiles(c: Context) : View(c) {
        private var text = ""; private var found: Set<Int> = emptySet(); private var face: Typeface = Typeface.DEFAULT_BOLD
        private var popSlot = -1; private var popAt = 0L
        private val bg = Paint(Paint.ANTI_ALIAS_FLAG); private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
        private var tile = 0f; private var lines = 1
        fun set(t: String, f: Set<Int>, tf: Typeface) { text = t.uppercase(); found = HashSet(f); face = tf; requestLayout(); invalidate() }
        fun pop(slot: Int) { popSlot = slot; popAt = SystemClock.uptimeMillis(); invalidate() }
        private fun words(): List<IntRange> { val out = ArrayList<IntRange>(); var s = -1
            text.forEachIndexed { i, ch -> if (ch == ' ') { if (s >= 0) out += s until i; s = -1 } else if (s < 0) s = i }
            if (s >= 0) out += s until text.length; return out }
        /** the biggest tile that fits the width in at most 3 lines */
        private fun layout(w: Int): List<List<IntRange>> {
            var t = dp(34).toFloat(); val gap = { tt: Float -> tt * 0.14f }
            while (true) {
                val rows = ArrayList<MutableList<IntRange>>(); var x = 0f
                for (wd in words()) {
                    val ww = wd.count() * (t + gap(t)) - gap(t)
                    if (rows.isEmpty() || (x > 0 && x + t * 0.55f + ww > w)) { rows += mutableListOf(wd); x = ww } else { rows.last() += wd; x += t * 0.55f + ww }
                }
                if (rows.size <= 3 && rows.all { r -> r.sumOf { it.count() } * (t + gap(t)) + (r.size - 1) * t * 0.55f <= w + 1 } || t < dp(14)) { tile = t; lines = rows.size; return rows }
                t -= dp(1)
            }
        }
        override fun onMeasure(wm: Int, hm: Int) {
            val w = MeasureSpec.getSize(wm); layout(w)
            setMeasuredDimension(w, (lines * tile * 1.3f + tile * 0.1f).toInt().coerceAtLeast(dp(30)))
        }
        override fun onDraw(cv: Canvas) {
            val rows = layout(width); val g = tile * 0.14f; val sp = tile * 0.55f
            var y = 0f; var animating = false
            for (r in rows) {
                var x = 0f
                for (wd in r) {
                    for (i in wd) {
                        val ch = text[i]; val rect = RectF(x, y, x + tile, y + tile * 1.2f)
                        val isFound = i in found || !ch.isLetter()
                        var s = 1f
                        if (i == popSlot) { val k = (SystemClock.uptimeMillis() - popAt) / 400f; if (k < 1f) { s = 1f + 0.35f * kotlin.math.sin(k * Math.PI).toFloat(); animating = true } }
                        cv.save(); cv.scale(s, s, rect.centerX(), rect.centerY())
                        if (ch.isLetter()) { bg.shader = null; bg.color = if (isFound) INK else TILE; cv.drawRoundRect(rect, tile * 0.2f, tile * 0.2f, bg) }
                        if (isFound) {
                            ink.typeface = if (ch.isLetter()) face else Typeface.DEFAULT_BOLD; ink.textSize = tile * 0.82f
                            ink.shader = if (ch.isLetter()) LinearGradient(0f, rect.top, 0f, rect.bottom, intArrayOf(0xFFFFF3B0.toInt(), GOLD, 0xFFE8A21C.toInt(), 0xFFB8740E.toInt()), null, Shader.TileMode.CLAMP) else null
                            ink.color = if (ch.isLetter()) GOLD else INK
                            cv.drawText(ch.toString(), rect.centerX(), rect.centerY() + ink.textSize * 0.34f, ink)
                        }
                        cv.restore()
                        x += tile + g
                    }
                    x += sp - g
                }
                y += tile * 1.3f
            }
            if (animating) postInvalidateOnAnimation()
        }
    }

    /** the scan's progress: twelve slices of the circle light up as the player turns; the middle counts places found */
    inner class Ring(c: Context) : View(c) {
        private var seen = 0; private var places = 0; private var need = 0
        private val pOn = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; color = CORAL }
        private val pOff = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; color = TILE }
        private val pTxt = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = INK; textAlign = Paint.Align.CENTER; typeface = lilita }
        fun set(s: Int, p: Int, n: Int) { seen = s; places = p; need = n; invalidate() }
        override fun onDraw(cv: Canvas) {
            val sw = width * 0.09f; pOn.strokeWidth = sw; pOff.strokeWidth = sw
            val r = RectF(sw, sw, width - sw, height - sw)
            for (i in 0 until LetterGL.SECTORS) cv.drawArc(r, -90f + i * 30f + 4f, 22f, false, if (i < seen) pOn else pOff)
            pTxt.textSize = min(width, height) * 0.26f; pTxt.color = INK; cv.drawText("$places", width / 2f, height / 2f + pTxt.textSize * 0.2f, pTxt)
            pTxt.textSize = width * 0.1f; pTxt.color = GREY; cv.drawText(if (lang == "es") "lugares" else "places", width / 2f, height / 2f + width * 0.2f, pTxt)
        }
    }
}
