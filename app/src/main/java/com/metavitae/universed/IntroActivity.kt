package com.metavitae.universed

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Color
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.SoundPool
import android.os.Bundle
import android.provider.Settings
import android.webkit.JavascriptInterface
import android.webkit.WebView
import java.util.Locale

/**
 * "Kithe presents Universed", concept A "One right spot" (founder's pick 2026-12-06). About 14 s of three.js in
 * assets/intro/intro.html: Kithe's K in pieces at different depths lines up from one exact spot, then UNIVERSED does
 * the same. Plays at every start; one tap skips (0.3 s fade of picture and sound). Its music (v2) is an original film
 * noir cue on real recorded instruments (CC0, assets/intro/LICENSES-sounds.md), played here through SoundPool from
 * assets/intro/snd. Phone on silent or vibrate = no music; Android "Remove animations" = the last picture for a moment.
 * (The screen pattern is the one Camufauna uses; the opening itself is Universed's own.)
 */
class IntroActivity : Activity() {
    private var web: WebView? = null
    private lateinit var pool: SoundPool
    private val streams = ArrayList<Int>()
    private val inst = HashMap<String, List<Pair<Int, Float>>>()
    private val hits = HashMap<String, Int>()
    private fun snd(n: String) = assets.openFd("intro/snd/$n.ogg").use { pool.load(it, 1) }
    @Volatile private var finished = false
    private val ui = android.os.Handler(android.os.Looper.getMainLooper())

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        Diary.init(this)
        pool = SoundPool.Builder().setMaxStreams(20).setAudioAttributes(AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_GAME).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()).build()
        val mute = getSystemService(AudioManager::class.java).ringerMode != AudioManager.RINGER_MODE_NORMAL
        if (!mute) {
            inst["sax"] = listOf("sax_As2" to 46f, "sax_E3" to 52f, "sax_C4" to 60f, "sax_Fs4" to 66f).map { snd(it.first) to it.second }
            inst["piano"] = listOf("piano_Cs2" to 37f, "piano_Cs3" to 49f, "piano_Cs4" to 61f, "piano_Cs5" to 73f).map { snd(it.first) to it.second }
            inst["tpt"] = listOf("mtrumpet_As3" to 58f, "mtrumpet_C4" to 60f, "mtrumpet_G4" to 67f, "mtrumpet_As4" to 70f, "mtrumpet_D5" to 74f).map { snd(it.first) to it.second }
            inst["bass"] = listOf("upbass_E1" to 28f, "upbass_As1" to 34f, "upbass_C2" to 36f, "upbass_E2" to 40f).map { snd(it.first) to it.second }
            inst["cello"] = listOf("cello_C2" to 36f, "cello_G2" to 43f).map { snd(it.first) to it.second }
            inst["strings"] = listOf("strings_G3" to 55f, "strings_D4" to 62f).map { snd(it.first) to it.second }
            for ((k, n) in listOf("ride" to "ride_1", "ride2" to "ride_2", "timp" to "timpani_1", "timp2" to "timpani_2", "rim" to "rim_1")) hits[k] = snd(n)
        }
        val calm = Settings.Global.getFloat(contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
        val lang = getSharedPreferences("universed", MODE_PRIVATE).getString("lang", null) ?: Locale.getDefault().language
        val es = lang == "es"
        val w = WebView(this)
        w.setBackgroundColor(Color.parseColor("#14101C"))
        w.settings.javaScriptEnabled = true
        w.settings.allowFileAccess = true
        @Suppress("DEPRECATION") w.settings.allowFileAccessFromFileURLs = true   // the page loads the game's fonts from the app
        w.settings.mediaPlaybackRequiresUserGesture = false
        w.addJavascriptInterface(object {
            /** one note: an instrument at a MIDI pitch (the nearest recording, re-pitched), or a drum (midi ignored) */
            @JavascriptInterface fun note(name: String, midi: Int, vol: Float) {
                if (finished || mute) return
                val hit = hits[name]
                val s = if (hit != null) pool.play(hit, vol, vol, 1, 0, 1f) else {
                    val set = inst[name] ?: return
                    val (id, base) = set.minByOrNull { kotlin.math.abs(it.second - midi) } ?: return
                    pool.play(id, vol, vol, 1, 0, Math.pow(2.0, (midi - base) / 12.0).toFloat().coerceIn(0.5f, 2f))
                }
                if (s != 0) synchronized(streams) { streams += s }
            }
            /** the same, but the note stops after ms milliseconds (a short fade), so a melody doesn't smear; 0 = let it ring */
            @JavascriptInterface fun note2(name: String, midi: Int, vol: Float, ms: Int) {
                if (finished || mute) return
                val before = synchronized(streams) { streams.size }
                note(name, midi, vol)
                val s = synchronized(streams) { if (streams.size > before) streams.last() else 0 }
                if (s != 0 && ms > 0) {
                    ui.postDelayed({ pool.setVolume(s, vol * 0.4f, vol * 0.4f) }, ms.toLong())
                    ui.postDelayed({ pool.setVolume(s, vol * 0.12f, vol * 0.12f) }, ms + 50L)
                    ui.postDelayed({ pool.stop(s) }, ms + 110L)
                }
            }
            /** tap to skip: the sound fades with the picture (0.3 s) */
            @JavascriptInterface fun skip() {
                Thread { for (k in 5 downTo 0) { val v = k / 5f; synchronized(streams) { for (s in streams) pool.setVolume(s, v, v) }; try { Thread.sleep(60) } catch (_: Exception) {} } }.start()
            }
            @JavascriptInterface fun stats(json: String) { Diary.note("OPENING $json") }
            @JavascriptInterface fun done() { runOnUiThread { close() } }
        }, "Kithe")
        web = w
        setContentView(w)
        Diary.note("opening started · music ${if (mute) "off (silent/vibrate)" else "on"}${if (calm) " · animations off" else ""}")
        w.loadUrl("file:///android_asset/intro/intro.html?es=${if (es) 1 else 0}&mute=${if (mute) 1 else 0}&calm=${if (calm) 1 else 0}")
    }

    private fun close() {
        if (finished) return
        finished = true
        setResult(RESULT_OK); finish(); overridePendingTransition(0, android.R.anim.fade_out)
    }
    override fun onPause() { super.onPause(); if (isFinishing) web?.loadUrl("about:blank") }
    // the last notes ring out for a moment after the picture fades (a skip has already faded the sound)
    override fun onDestroy() { web?.destroy(); web = null; val p = pool; android.os.Handler(mainLooper).postDelayed({ p.release() }, 1500); super.onDestroy() }
    @Deprecated("Deprecated in Java") override fun onBackPressed() { close() }
}
