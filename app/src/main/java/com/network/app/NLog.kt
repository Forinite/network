package com.network.app

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Small in-memory connection log, shown in the app so connection problems can be diagnosed. */
object NLog {
    private val lines = ArrayList<String>()
    private val f = SimpleDateFormat("HH:mm:ss", Locale.US)
    @Synchronized fun add(s: String) { lines.add("${f.format(Date())}  $s"); while (lines.size > 300) lines.removeAt(0) }
    @Synchronized fun text(max: Int = 80): String = lines.takeLast(max).joinToString("\n").ifEmpty { "(nothing yet)" }
}
