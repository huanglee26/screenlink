package com.makitian.screenlink

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import rikka.shizuku.Shizuku

/** The virtual gamepads, seen from the app. Reports may come from any thread; everything else from the main one. */
class Pads(context: Context, private val onLost: () -> Unit) {
    private class Slot { var at = 0L; var idle = true }

    private val main = Handler(Looper.getMainLooper())
    private val slots = HashMap<Int, Slot>()
    private val waiting = ArrayList<(String?) -> Unit>()
    @Volatile private var helper: IPads? = null
    private val args = Shizuku.UserServiceArgs(ComponentName(context.packageName, PadService::class.java.name))
        .daemon(false).processNameSuffix("pads").version(BuildConfig.VERSION_CODE)

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            helper = IPads.Stub.asInterface(binder)
            finishWaiting(null)
        }
        override fun onServiceDisconnected(name: ComponentName?) {
            helper = null
            synchronized(slots) { slots.clear() }
            onLost()
        }
    }

    // If a friend's connection stalls mid-race, let go of everything instead of holding the last button.
    private val watch = object : Runnable {
        override fun run() {
            synchronized(slots) {
                val now = System.nanoTime()
                for ((n, s) in slots) if (!s.idle && now - s.at > 400_000_000L) {
                    s.idle = true
                    send(n, PadReport.NEUTRAL)
                }
            }
            main.postDelayed(this, 100)
        }
    }

    fun open(slot: Int, done: (String?) -> Unit) {
        connect { problem ->
            val error = problem ?: try {
                checkNotNull(helper) { "Shizuku stopped." }.open(slot, "ScreenLink Player $slot")
            } catch (e: Exception) { e.message ?: e.toString() }
            if (error == null) synchronized(slots) { slots[slot] = Slot() }
            main.removeCallbacks(watch)
            main.post(watch)
            done(error)
        }
    }

    private fun connect(then: (String?) -> Unit) {
        if (helper?.asBinder()?.pingBinder() == true) return then(null)
        waiting.add(then)
        if (waiting.size > 1) return
        try {
            Shizuku.bindUserService(args, connection)
            main.postDelayed({ if (helper == null) finishWaiting("Shizuku didn't answer. Restart it and try again.") }, 10_000)
        } catch (e: Exception) {
            finishWaiting("Shizuku refused: ${e.message}")
        }
    }

    private fun finishWaiting(error: String?) {
        val all = waiting.toList()
        waiting.clear()
        all.forEach { it(error) }
    }

    fun report(slot: Int, report: ByteArray) {
        synchronized(slots) {
            val s = slots[slot] ?: return
            s.at = System.nanoTime()
            s.idle = report.contentEquals(PadReport.NEUTRAL)
            send(slot, report)
        }
    }

    private fun send(slot: Int, report: ByteArray) {
        try { helper?.report(slot, report) } catch (_: Exception) {}
    }

    fun close(slot: Int) {
        synchronized(slots) { slots.remove(slot) }
        try { helper?.close(slot) } catch (_: Exception) {}
    }

    fun shutdown() {
        main.removeCallbacksAndMessages(null)
        waiting.clear()
        synchronized(slots) { slots.clear() }
        if (helper != null) try { Shizuku.unbindUserService(args, connection, true) } catch (_: Exception) {}
        helper = null
    }

    companion object {
        fun running() = try { Shizuku.pingBinder() } catch (_: Exception) { false }
        fun allowed() = try { Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED } catch (_: Exception) { false }
    }
}
