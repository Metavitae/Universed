package com.metavitae.universed

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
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
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import com.google.ar.core.ArCoreApk
import java.util.Locale

/**
 * Universed 0.1 · "Find the word!" on one phone (pass-and-play), the 8T first.
 * Language -> players -> level -> the picker chooses a phrase -> scan a full circle -> the letters hide ->
 * turns of 30 s, one letter each, found by tapping -> anyone may type a guess at any time -> the reveal -> scores.
 */
class MainActivity : ComponentActivity(), LetterGL.Ui {
    private val ui = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("universed", MODE_PRIVATE) }
    private val tone by lazy { runCatching { ToneGenerator(AudioManager.STREAM_MUSIC, 60) }.getOrNull() }

    // the look: deep night, the guide's red hair as the accent, her teal dress as the second colour
    private val NIGHT = 0xFF14101C.toInt(); private val GLASS = 0xC81E1828.toInt()
    private val CORAL = 0xFFFF5A4E.toInt(); private val TEAL = 0xFF2BB3A8.toInt(); private val CREAM = 0xFFFFF4E6.toInt()

    /** the phrase language is also the language of the screens */
    private var lang = if (Locale.getDefault().language == "es") "es" else "en"
    private fun say(en: String, sp: String) = if (lang == "es") sp else en

    private lateinit var root: FrameLayout
    private lateinit var topBox: LinearLayout
    private lateinit var step: TextView; private lateinit var title: TextView; private lateinit var sub: TextView
    private lateinit var phraseBar: TextView
    private lateinit var clockView: TextView
    private lateinit var bottom: LinearLayout
    private lateinit var card: LinearLayout
    private lateinit var ring: Ring
    private var gl: LetterGL? = null

    // the game
    private val all by lazy { Phrases.load(this) }
    private var players = 3
    private var level = 0
    private val blendFor = floatArrayOf(0.35f, 0.7f, 0.93f)
    private var scores = IntArray(8)
    private var picker = 0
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
                message(say("Google AR needs an update", "Google AR necesita actualizarse"), say("Update it, then open Universed again", "Actualízalo y vuelve a abrir Universed"))
            }
            else -> message(say("This phone has no Google AR", "Este teléfono no tiene Google AR"),
                say("Screen mode for this phone comes in a later version", "El modo pantalla para este teléfono llega en una versión próxima"))
        }
    }
    private fun hasCam() = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    private fun noCamera() = message(say("Universed needs the camera", "Universed necesita la cámara"), say("Allow it in Settings, then open it again", "Permítela en Ajustes y vuelve a abrirla"))

    private fun startAr() {
        if (gl != null) return
        val g = LetterGL(this, this); gl = g
        root.addView(g.view, 0, FrameLayout.LayoutParams(-1, -1))
        g.view.setOnTouchListener { _, e -> if (e.action == MotionEvent.ACTION_UP) g.tapAt(e.x, e.y); true }
        if (!g.resume()) { message(say("Google AR could not start", "Google AR no pudo iniciar"), g.failed ?: ""); return }
        lang = prefs.getString("lang", lang) ?: lang
        players = prefs.getInt("players", 3); level = prefs.getInt("level", 0)
        cardLanguage()
        ui.postDelayed({ g.shaderError?.let { message(say("Drawing error: tell CC", "Error de dibujo: avisa a CC"), it.take(120)) } }, 2500)
    }

    override fun onResume() { super.onResume(); if (turnOn && card.visibility != View.VISIBLE) resumeClock(); gl?.let { if (hasCam() && !it.resume()) message(say("Google AR could not start", "Google AR no pudo iniciar"), it.failed ?: "") } }
    override fun onPause() { super.onPause(); if (turnOn) pauseClock(); gl?.pause() }
    override fun onDestroy() { super.onDestroy(); gl?.close(); tone?.release() }

    // ------------------------------------------------------------------ setup cards: one question each
    private fun openCard(stepText: String, question: String) {
        card.removeAllViews(); card.visibility = View.VISIBLE; topBox.visibility = View.GONE; bottom.removeAllViews()
        card.addView(small(stepText)); card.addView(text(question, 26f, true), wide(4, 18))
    }

    private fun cardLanguage() {
        openCard(say("Step 1 of 3", "Paso 1 de 3"), say("Phrases in which language?", "¿Frases en qué idioma?"))
        card.addView(choice("Español", "Refranes, dichos y frases de siempre", lang == "es") { lang = "es"; prefs.edit().putString("lang", "es").apply(); cardPlayers() }, wide(0, 10))
        card.addView(choice("English", "Proverbs, idioms and everyday sayings", lang == "en") { lang = "en"; prefs.edit().putString("lang", "en").apply(); cardPlayers() }, wide(0, 10))
    }

    private fun cardPlayers() {
        openCard(say("Step 2 of 3", "Paso 2 de 3"), say("How many players?", "¿Cuántos jugadores?"))
        card.addView(text(say("Pass the phone around. One picks the phrase, the others hunt.", "Pásense el teléfono. Uno elige la frase y los demás buscan."), 16f, false), wide(0, 14))
        val r1 = row(); val r2 = row()
        for (n in 2..8) (if (n <= 5) r1 else r2).addView(chip("$n", n == players) { players = n; prefs.edit().putInt("players", n).apply(); cardLevel() },
            LinearLayout.LayoutParams(dp(60), dp(60)).apply { setMargins(dp(6), dp(6), dp(6), dp(6)) })
        card.addView(r1); card.addView(r2)
        card.addView(btn(say("Back", "Atrás"), quiet = true) { cardLanguage() }, wide(18, 0))
    }

    private val levels get() = listOf(
        say("Easy", "Fácil") to say("Letters in bright colours, bold fonts", "Letras de colores vivos, fuentes gruesas"),
        say("Medium", "Medio") to say("Letters half in the room's colours", "Letras a medias con los colores del cuarto"),
        say("Hard", "Difícil") to say("Letters in the room's colours, thin fonts", "Letras con los colores del cuarto, fuentes finas"))

    private fun cardLevel() {
        openCard(say("Step 3 of 3", "Paso 3 de 3"), say("How hidden?", "¿Qué tan escondidas?"))
        levels.forEachIndexed { i, (t, l) -> card.addView(choice(t, l, i == level) { level = i; prefs.edit().putInt("level", i).apply(); newGame() }, wide(0, 10)) }
        card.addView(btn(say("Back", "Atrás"), quiet = true) { cardPlayers() }, wide(18, 0))
    }

    private fun newGame() {
        scores = IntArray(players); picker = 0; usedIds.clear()
        Diary.note("new game · $players players · level $level · $lang")
        cardPicker()
    }

    // ------------------------------------------------------------------ the picker chooses (the others look away)
    private fun name(i: Int) = say("Player ${i + 1}", "Jugador ${i + 1}")

    private fun cardPicker() {
        openCard(say("Round ${usedIds.size + 1}", "Ronda ${usedIds.size + 1}"), say("${name(picker)} picks the phrase", "${name(picker)} elige la frase"))
        card.addView(text(say("Everyone else, look away!", "¡Los demás, no miren!"), 18f, false), wide(0, 18))
        card.addView(btn(say("I'm ${name(picker)}: show me", "Soy ${name(picker)}: muéstrame"), primary = true) { cardOffer() }, wide(0, 0))
    }

    private fun cardOffer() {
        openCard(say("Only ${name(picker)} looks", "Solo mira ${name(picker)}"), say("Pick one", "Elige una"))
        val lens = listOf(say("Short", "Corta"), say("Medium", "Mediana"), say("Long", "Larga"))
        for (p in Phrases.offer(all, lang, usedIds)) {
            val tag = if (p.type == "spicy") " · 18+" else if (p.type == "themed") " · ${p.theme}" else ""
            card.addView(choice(p.text, "${lens[p.length]} · ${p.letters} ${say("letters", "letras")}$tag", false) { chosen(p) }, wide(0, 10))
        }
        card.addView(btn(say("Three others", "Otras tres"), quiet = true) { cardOffer() }, wide(12, 0))
    }

    private fun chosen(p: Phrase) {
        phrase = p; usedIds.add(p.id); shown.clear(); turnsTaken = 0; roundOver = false
        font = Fonts.pick(level, prefs.getString("lastFont", "") ?: ""); prefs.edit().putString("lastFont", font).apply()
        roundFace = runCatching { Typeface.createFromAsset(assets, "fonts/$font") }.getOrDefault(Typeface.DEFAULT_BOLD)
        Diary.note("round: ${name(picker)} picked ${p.id} (${p.letters} letters) · font $font")
        val g = gl ?: return
        g.blend = blendFor[level]
        // the same room as last round: hide straight away if the last scan found enough places
        if (g.placeCount >= p.letters + 3 && g.sectorsSeen >= LetterGL.SECTORS) { hideNow() } else scanScreen()
    }

    // ------------------------------------------------------------------ scan a full circle
    private fun scanScreen() {
        card.visibility = View.GONE; topBox.visibility = View.VISIBLE; phraseBar.visibility = View.GONE; clockView.visibility = View.GONE
        message(say("Hiding the letters", "Escondiendo las letras"), say("Stand in the middle and turn slowly in a full circle. Aim at tables, shelves, the floor and walls.",
            "Párate en medio y gira despacio una vuelta completa. Apunta a mesas, repisas, el piso y las paredes."))
        bottom.removeAllViews(); ring.set(0, 0, 0); bottom.addView(ring, LinearLayout.LayoutParams(dp(120), dp(120)))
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
            message(say("Not enough places yet", "Aún no hay suficientes lugares"), say("Keep turning slowly, closer to tables and walls", "Sigue girando despacio, más cerca de mesas y paredes"))
            gl?.startScan(); return@post
        }
        beep(ToneGenerator.TONE_PROP_ACK)
        turnPlayer = picker
        nextTurnCard(first = true)
    }.let { }

    // ------------------------------------------------------------------ turns
    private fun nextPlayer(after: Int): Int { var n = (after + 1) % players; if (n == picker) n = (n + 1) % players; return n }

    private fun nextTurnCard(first: Boolean = false) {
        turnOn = false; turnPlayer = nextPlayer(turnPlayer)
        gl?.mode = LetterGL.Mode.HIDDEN
        openCard(if (first) say("The letters are hidden", "Las letras están escondidas") else say("Next turn", "Siguiente turno"),
            say("${name(turnPlayer)}'s turn", "Turno de ${name(turnPlayer)}"))
        if (first) card.addView(text(say("${name(picker)}: pass the phone.", "${name(picker)}: pasa el teléfono."), 17f, false), wide(0, 6))
        card.addView(text(say("30 seconds to find ONE letter. Tap it when you see it. Anyone can guess the phrase at any time.",
            "30 segundos para encontrar UNA letra. Tócala cuando la veas. Cualquiera puede adivinar la frase en cualquier momento."), 16f, false), wide(0, 14))
        card.addView(barCopy(), wide(0, 16))
        card.addView(btn(say("Go!", "¡Va!"), primary = true) { startTurn() }, wide(0, 8))
        card.addView(btn(say("Guess the phrase", "Adivinar la frase")) { guessBox() }, wide(0, 0))
    }

    private fun startTurn() {
        card.visibility = View.GONE; topBox.visibility = View.VISIBLE
        gl?.mode = LetterGL.Mode.HUNT; gl?.tapsOn = true
        turnOn = true; turnsTaken++
        turnEndsAt = SystemClock.uptimeMillis() + 30_000
        message(name(turnPlayer), say("Find one letter", "Encuentra una letra"))
        phraseBar.visibility = View.VISIBLE; clockView.visibility = View.VISIBLE; refreshBar()
        bottom.removeAllViews(); bottom.addView(btn(say("Guess the phrase", "Adivinar la frase"), primary = true) { pauseClock(); guessBox() }, wide(0, 0))
        Diary.note("turn ${turnsTaken}: ${name(turnPlayer)}")
        tick()
    }

    private fun tick() {
        if (!turnOn || pausedLeft > 0) return
        val left = turnEndsAt - SystemClock.uptimeMillis()
        if (left <= 0) {
            turnOn = false; gl?.tapsOn = false; beep(ToneGenerator.TONE_PROP_NACK)
            Diary.note("turn ${turnsTaken}: time ran out")
            message(say("Time!", "¡Tiempo!"), say("The turn passes", "El turno pasa"))
            gl?.mode = LetterGL.Mode.HIDDEN
            ui.postDelayed({ if (!roundOver) nextTurnCard() }, 1400); return
        }
        val s = ((left + 999) / 1000).toInt()
        clockView.text = "$s"
        clockView.setTextColor(if (s <= 5) CORAL else CREAM)
        if (s <= 5 && left % 1000 > 900) beep(ToneGenerator.TONE_PROP_BEEP)
        ui.postDelayed({ tick() }, 100)
    }

    private fun pauseClock() { if (turnOn && pausedLeft == 0L) pausedLeft = (turnEndsAt - SystemClock.uptimeMillis()).coerceAtLeast(1) }
    private fun resumeClock() { if (pausedLeft > 0) { turnEndsAt = SystemClock.uptimeMillis() + pausedLeft; pausedLeft = 0; tick() } }

    override fun found(l: Letter) = ui.post {
        if (!turnOn) return@post
        turnOn = false; shown.add(l.slot); refreshBar(); beep(ToneGenerator.TONE_PROP_ACK)
        gl?.tapsOn = false   // the found letter stays lit; no more taps this turn
        message(say("Found an ${l.ch}!", "¡Encontraste una ${l.ch}!"), say("It shows in its place", "Aparece en su lugar"))
        val total = gl?.letters?.size ?: 0
        if (shown.size >= total) { ui.postDelayed({ endRound(null) }, 1500); return@post }
        ui.postDelayed({ if (!roundOver) nextTurnCard() }, 1700)
    }.let { }

    override fun missed() = ui.post { if (turnOn) { sub.text = say("Nothing there, keep looking", "Nada ahí, sigue buscando") } }.let { }
    override fun tracking(ok: Boolean, why: String) = ui.post {
        if (!ok && turnOn) sub.text = say("Move the phone slowly", "Mueve el teléfono despacio") else if (ok && turnOn) sub.text = say("Find one letter", "Encuentra una letra")
    }.let { }

    // ------------------------------------------------------------------ the phrase bar: found letters in their place, gaps for the rest
    private fun barText(): String {
        val t = (phrase?.text ?: "").uppercase()
        return buildString { t.forEachIndexed { i, c -> append(if (!c.isLetter()) c else if (i in shown) c else '_'); append(' ') } }.trim()
    }
    private fun refreshBar() { phraseBar.typeface = roundFace; phraseBar.text = barText() }
    private fun barCopy() = TextView(this).apply {
        text = barText(); typeface = roundFace; textSize = 24f; setTextColor(CREAM); gravity = Gravity.CENTER; letterSpacing = 0.05f
    }

    // ------------------------------------------------------------------ guessing (typed, any player, any time)
    private fun guessBox() {
        val wasTurn = pausedLeft > 0
        card.removeAllViews(); card.visibility = View.VISIBLE; topBox.visibility = View.GONE
        card.addView(small(say("The clock is stopped", "El reloj está detenido")))
        card.addView(text(say("Who is guessing?", "¿Quién adivina?"), 24f, true), wide(4, 10))
        var who = if (turnPlayer != picker) turnPlayer else nextPlayer(picker)
        val chips = ArrayList<TextView>()
        val r1 = row(); val r2 = row()
        for (i in 0 until players) {
            if (i == picker) continue
            val c = chip("${i + 1}", i == who) {}
            c.setOnClickListener { who = i; chips.forEach { v -> paintChip(v, v.tag == who) } }
            c.tag = i; chips.add(c)
            (if (r1.childCount < 4) r1 else r2).addView(c, LinearLayout.LayoutParams(dp(56), dp(56)).apply { setMargins(dp(5), dp(5), dp(5), dp(5)) })
        }
        card.addView(r1); if (r2.childCount > 0) card.addView(r2)
        val edit = EditText(this).apply {
            hint = say("Type the whole phrase", "Escribe la frase completa"); setHintTextColor(0x99FFF4E6.toInt()); setTextColor(CREAM); textSize = 20f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS; imeOptions = EditorInfo.IME_ACTION_DONE
            background = GradientDrawable().apply { cornerRadius = dp(16).toFloat(); setColor(0x33FFFFFF); setStroke(dp(1), TEAL) }
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        card.addView(edit, wide(14, 14))
        val check = {
            val g = edit.text.toString()
            hideKeyboard(edit)
            val p = phrase
            if (p != null && Phrases.same(g, p.text)) { Diary.note("guess by ${name(who)}: RIGHT ($g)"); endRound(who) }
            else {
                Diary.note("guess by ${name(who)}: wrong ($g)"); beep(ToneGenerator.TONE_PROP_NACK)
                card.removeAllViews(); card.addView(text(say("Not it!", "¡No es!"), 34f, true))
                ui.postDelayed({ backFromGuess(wasTurn) }, 1100)
            }
        }
        edit.setOnEditorActionListener { _, a, _ -> if (a == EditorInfo.IME_ACTION_DONE) { check(); true } else false }
        card.addView(btn(say("Check", "Revisar"), primary = true) { check() }, wide(0, 8))
        card.addView(btn(say("Cancel", "Cancelar"), quiet = true) { hideKeyboard(edit); backFromGuess(wasTurn) }, wide(4, 0))
        edit.requestFocus()
        ui.postDelayed({ (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(edit, 0) }, 200)
    }
    private fun backFromGuess(wasTurn: Boolean) {
        if (roundOver) return
        if (wasTurn) { card.visibility = View.GONE; topBox.visibility = View.VISIBLE; resumeClock() } else nextTurnCardAgain()
    }
    /** back to the same player's "Go!" card (a guess made before the turn started) */
    private fun nextTurnCardAgain() { turnPlayer = (turnPlayer - 1 + players) % players; if (turnPlayer == picker) turnPlayer = (turnPlayer - 1 + players) % players; nextTurnCard() }
    private fun hideKeyboard(v: View) { (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(v.windowToken, 0) }

    // ------------------------------------------------------------------ the end of a round: the reveal and the scores
    /** scoring (default until the founder decides): the guesser +10; the picker +2 a turn (up to 20), only if someone guessed */
    private fun endRound(guesser: Int?) {
        if (roundOver) return
        roundOver = true; turnOn = false; pausedLeft = 0
        card.visibility = View.GONE; topBox.visibility = View.VISIBLE; bottom.removeAllViews(); clockView.visibility = View.GONE
        val p = phrase
        shown.addAll((p?.text ?: "").indices); refreshBar()
        var pickerPts = 0
        if (guesser != null) { scores[guesser] += 10; pickerPts = (turnsTaken * 2).coerceAtMost(20); scores[picker] += pickerPts }
        Diary.note("round end: ${if (guesser != null) "guessed by ${name(guesser)} after $turnsTaken turns, picker +$pickerPts" else "all letters found, nobody guessed"}")
        message(if (guesser != null) say("${name(guesser)} got it!", "¡${name(guesser)} la adivinó!") else say("All letters found", "Todas las letras encontradas"),
            say("Look up: here comes the phrase", "Mira: aquí viene la frase"))
        beep(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD)
        gl?.reveal()
        pendingScore = Triple(guesser, pickerPts, p?.text ?: "")
    }
    private var pendingScore: Triple<Int?, Int, String>? = null

    override fun revealDone() = ui.post {
        val (guesser, pickerPts, phraseText) = pendingScore ?: return@post
        message(phraseText, if (guesser != null) say("${name(guesser)} +10 · ${name(picker)} (picked it) +$pickerPts", "${name(guesser)} +10 · ${name(picker)} (la eligió) +$pickerPts")
            else say("Nobody scores this round", "Nadie gana puntos esta ronda"))
        bottom.removeAllViews()
        val board = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = glass(20f); setPadding(dp(16), dp(10), dp(16), dp(10)) }
        val best = scores.maxOrNull() ?: 0
        for (i in 0 until players) board.addView(TextView(this).apply {
            text = "${name(i)}   ${scores[i]}"; textSize = 16f; setTextColor(if (scores[i] == best && best > 0) CORAL else CREAM)
            typeface = if (scores[i] == best && best > 0) Typeface.DEFAULT_BOLD else Typeface.DEFAULT; gravity = Gravity.CENTER
        })
        bottom.addView(board, wide(0, 10))
        bottom.addView(btn(say("Next round", "Siguiente ronda"), primary = true) {
            gl?.clearLetters(); picker = (picker + 1) % players; topBox.visibility = View.GONE; phraseBar.visibility = View.GONE; cardPicker()
        }, wide(0, 6))
        bottom.addView(btn(say("New game", "Juego nuevo"), quiet = true) { gl?.clearLetters(); phraseBar.visibility = View.GONE; cardLanguage() }, wide(0, 0))
    }.let { }

    // ------------------------------------------------------------------ how to play (opens once after install, reopen with ?)
    private fun showHowTo() {
        prefs.edit().putBoolean("howtoSeen", true).apply()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setPadding(dp(28), dp(28), dp(28), dp(28))
            setBackgroundColor(0xF214101C.toInt()); isClickable = true
        }
        box.addView(text("Universed", 34f, true).apply { setTextColor(CORAL) })
        box.addView(text(say("Find the word!", "¡Encuentra la palabra!"), 20f, true), wide(0, 16))
        listOf(
            say("One player picks a known phrase. Its letters hide around the room, in order, left to right, all the way around.",
                "Un jugador elige una frase conocida. Sus letras se esconden por el cuarto, en orden, de izquierda a derecha, toda la vuelta."),
            say("The letters take the room's colours. A red-haired guide stands by the first and the last one.",
                "Las letras toman los colores del cuarto. Una guía pelirroja está junto a la primera y la última."),
            say("On your turn you have 30 seconds to find ONE letter: tap it. It shows in its place in the phrase.",
                "En tu turno tienes 30 segundos para encontrar UNA letra: tócala. Aparece en su lugar en la frase."),
            say("Anyone can type a guess of the whole phrase at any time. Right = the letters gather in front of you.",
                "Cualquiera puede escribir la frase completa en cualquier momento. Si aciertas, las letras se juntan frente a ti."),
            say("The camera is only used for the game, on this phone. Nothing is sent anywhere.",
                "La cámara solo se usa para el juego, en este teléfono. No se envía nada a ningún lado.")
        ).forEach { box.addView(text(it, 16f, false), wide(0, 10)) }
        box.addView(btn(say("Let's play", "A jugar"), primary = true) { root.removeView(box) }, wide(16, 0))
        root.addView(box, FrameLayout.LayoutParams(-1, -1))
    }

    // ------------------------------------------------------------------ the screen
    private fun build() {
        root = FrameLayout(this).apply { setBackgroundColor(NIGHT) }
        topBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; background = glass(22f); setPadding(dp(18), dp(10), dp(18), dp(12)) }
        step = small(""); title = text("Universed", 22f, true); sub = text("", 15f, false)
        phraseBar = TextView(this).apply { textSize = 22f; setTextColor(CREAM); gravity = Gravity.CENTER; letterSpacing = 0.05f; visibility = View.GONE; setPadding(0, dp(6), 0, 0) }
        clockView = TextView(this).apply { textSize = 30f; typeface = Typeface.DEFAULT_BOLD; setTextColor(CREAM); gravity = Gravity.CENTER; visibility = View.GONE }
        topBox.addView(step); topBox.addView(title); topBox.addView(sub); topBox.addView(phraseBar); topBox.addView(clockView)
        root.addView(topBox, FrameLayout.LayoutParams(-1, -2, Gravity.TOP).apply { setMargins(dp(12), dp(34), dp(12), 0) })
        bottom = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
        root.addView(bottom, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply { setMargins(dp(12), 0, dp(12), dp(28)) })
        card = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setPadding(dp(24), dp(28), dp(24), dp(28)); setBackgroundColor(0xF014101C.toInt()); visibility = View.GONE; isClickable = true }
        root.addView(card, FrameLayout.LayoutParams(-1, -1))
        val help = btn("?") { showHowTo() }
        root.addView(help, FrameLayout.LayoutParams(dp(44), dp(44), Gravity.TOP or Gravity.END).apply { setMargins(0, dp(6), dp(10), 0) })
        ring = Ring(this)
        setContentView(root)
    }

    private fun message(a: String, b: String) { step.visibility = View.GONE; title.text = a; sub.text = b; topBox.visibility = View.VISIBLE }
    private fun small(s: String) = text(s, 13f, true).apply { setTextColor(CORAL); letterSpacing = 0.06f; isAllCaps = true }
    private fun wide(above: Int, below: Int) = LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(8), dp(above), dp(8), dp(below)) }
    private fun choice(t: String, line: String, chosen: Boolean, on: () -> Unit) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(14), dp(20), dp(14)); minimumHeight = dp(64)
        background = GradientDrawable().apply { cornerRadius = dp(18).toFloat(); setColor(if (chosen) CORAL else GLASS); setStroke(dp(1), 0x88FF5A4E.toInt()) }
        val ink = if (chosen) NIGHT else CREAM
        addView(TextView(context).apply { text = t; textSize = 19f; typeface = Typeface.DEFAULT_BOLD; setTextColor(ink) })
        addView(TextView(context).apply { text = line; textSize = 14f; setTextColor(ink); alpha = 0.85f })
        isClickable = true; setOnClickListener { on() }
    }
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun glass(r: Float) = GradientDrawable().apply { cornerRadius = r * resources.displayMetrics.density; setColor(GLASS); setStroke(dp(1), 0x66FF5A4E) }
    private fun text(s: String, size: Float, bold: Boolean) = TextView(this).apply {
        text = s; textSize = size; setTextColor(CREAM); gravity = Gravity.CENTER
        if (bold) typeface = Typeface.DEFAULT_BOLD; setPadding(0, dp(4), 0, dp(4))
    }
    private fun btn(s: String, primary: Boolean = false, quiet: Boolean = false, on: () -> Unit) = TextView(this).apply {
        text = s; textSize = if (quiet) 15f else if (primary) 18f else 16f; typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER
        setTextColor(if (primary) NIGHT else CREAM)
        if (quiet) { alpha = 0.85f; setShadowLayer(6f, 0f, 1f, Color.BLACK) }
        else background = GradientDrawable().apply { cornerRadius = dp(26).toFloat(); setColor(if (primary) CORAL else GLASS); setStroke(dp(1), 0x88FF5A4E.toInt()) }
        minHeight = dp(if (primary) 56 else 48); minWidth = dp(44); setPadding(dp(16), dp(10), dp(16), dp(10))
        setOnClickListener { on() }
    }
    private fun chip(s: String, on: Boolean, f: () -> Unit) = btn(s, primary = on, on = f).apply { textSize = 20f; setPadding(0, 0, 0, 0) }
    private fun paintChip(v: TextView, on: Boolean) {
        v.setTextColor(if (on) NIGHT else CREAM)
        v.background = GradientDrawable().apply { cornerRadius = dp(26).toFloat(); setColor(if (on) CORAL else GLASS); setStroke(dp(1), 0x88FF5A4E.toInt()) }
    }
    private fun row() = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
    private fun beep(t: Int) { runCatching { tone?.startTone(t, 150) } }

    /** the scan's progress: twelve slices of the circle light up as the player turns; the middle counts places found */
    inner class Ring(c: Context) : View(c) {
        private var seen = 0; private var places = 0; private var need = 0
        private val pOn = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; color = CORAL }
        private val pOff = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; color = 0x55FFF4E6 }
        private val pTxt = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = CREAM; textAlign = Paint.Align.CENTER; typeface = Typeface.DEFAULT_BOLD }
        fun set(s: Int, p: Int, n: Int) { seen = s; places = p; need = n; invalidate() }
        override fun onDraw(cv: Canvas) {
            val sw = width * 0.09f; pOn.strokeWidth = sw; pOff.strokeWidth = sw
            val r = RectF(sw, sw, width - sw, height - sw)
            for (i in 0 until LetterGL.SECTORS) cv.drawArc(r, -90f + i * 30f + 4f, 22f, false, if (i < seen) pOn else pOff)
            pTxt.textSize = width * 0.2f; cv.drawText("$places", width / 2f, height / 2f + pTxt.textSize * 0.2f, pTxt)
            pTxt.textSize = width * 0.1f; cv.drawText(if (lang == "es") "lugares" else "places", width / 2f, height / 2f + width * 0.2f, pTxt)
        }
    }
}
