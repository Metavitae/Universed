package com.metavitae.universed

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** One line per event, read by CC after a session: Android/data/com.metavitae.universed/files/diary.txt */
object Diary {
    private var file: File? = null
    private val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)

    fun init(c: Context) {
        file = File(c.getExternalFilesDir(null) ?: c.filesDir, "diary.txt")
    }

    @Synchronized fun note(line: String) {
        runCatching { file?.appendText("${fmt.format(Date())}  $line\n") }
    }
}
