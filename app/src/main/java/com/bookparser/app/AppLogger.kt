package com.bookparser.app

import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Встроенный потокобезопасный логгер: перехватывает Log.d/i/w/e и хранит последние 500 строк в памяти.
 * Слушатели уведомляются на любом потоке — в UI обязательно runOnUiThread.
 */
object AppLogger {

    private const val MAX_LINES = 500
    private val lock = Any()
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault())
    private val lines = ArrayDeque<String>(MAX_LINES)
    private val listeners = CopyOnWriteArrayList<(String) -> Unit>()

    fun d(tag: String, msg: String) { append("D", tag, msg); try { Log.d(tag, msg) } catch (_: Throwable) {} }
    fun i(tag: String, msg: String) { append("I", tag, msg); try { Log.i(tag, msg) } catch (_: Throwable) {} }
    fun w(tag: String, msg: String) { append("W", tag, msg); try { Log.w(tag, msg) } catch (_: Throwable) {} }
    fun e(tag: String, msg: String, t: Throwable? = null) {
        val full = if (t != null) "$msg\n${t.stackTraceToString()}" else msg
        append("E", tag, full)
        try { if (t != null) Log.e(tag, msg, t) else Log.e(tag, msg) } catch (_: Throwable) {}
    }

    private fun append(level: String, tag: String, msg: String) {
        val line = synchronized(lock) {
            val formatted = "${fmt.format(Date())} $level/$tag: $msg"
            if (lines.size >= MAX_LINES) lines.removeFirst()
            lines.addLast(formatted)
            formatted
        }
        listeners.forEach { it(line) }
    }

    fun addListener(l: (String) -> Unit) { listeners.add(l) }
    fun removeListener(l: (String) -> Unit) { listeners.remove(l) }

    fun getAll(): String = synchronized(lock) { lines.joinToString("\n") }
    fun clear() { synchronized(lock) { lines.clear() } }
}
