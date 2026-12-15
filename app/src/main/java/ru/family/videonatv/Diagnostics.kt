package ru.family.videonatv

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object Diagnostics {
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)
    private val lines = ArrayDeque<String>()

    @Synchronized
    fun log(msg: String) {
        lines.addLast("${fmt.format(Date())} $msg")
        while (lines.size > 80) lines.removeFirst()
    }

    @Synchronized
    fun dump(): String = if (lines.isEmpty()) "(пока пусто)" else lines.joinToString("\n")
}
