package com.arnav.island.overlay

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.Display
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Screen on/off and lock state. The island hides (and stops every animation) the instant the
 * screen turns off; it never tries to draw over AOD or the lock screen.
 */
class ScreenStateMonitor(private val context: Context) {

    data class ScreenState(val interactive: Boolean, val locked: Boolean) {
        val usable: Boolean get() = interactive && !locked
    }

    private val power = context.getSystemService(PowerManager::class.java)
    private val keyguard = context.getSystemService(KeyguardManager::class.java)
    private val _state = MutableStateFlow(read())
    val state: StateFlow<ScreenState> = _state.asStateFlow()
    private var registered = false
    private val handler = Handler(Looper.getMainLooper())
    private val displays = context.getSystemService(DisplayManager::class.java)
    private var lastDisplayState = Display.STATE_UNKNOWN

    // Some devices do not deliver USER_PRESENT reliably, or report a stale keyguard
    // state during SCREEN_ON. Reconcile only while awake and waiting for unlock.
    private val recheck = Runnable { refresh() }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit

        override fun onDisplayChanged(displayId: Int) {
            if (!registered || displayId != Display.DEFAULT_DISPLAY) return
            val current = displays.getDisplay(displayId)?.state ?: Display.STATE_UNKNOWN
            if (current == lastDisplayState) return
            lastDisplayState = current
            refresh()
            // The display can turn on just before PowerManager becomes interactive.
            if (current == Display.STATE_ON && !_state.value.interactive) {
                handler.postDelayed(recheck, RECHECK_MS)
            }
        }
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            if (!registered) return
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    handler.removeCallbacks(recheck)
                    _state.value = ScreenState(interactive = false, locked = true)
                }
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> {
                    // Never infer that the keyguard is gone from a broadcast alone.
                    refresh()
                    if (intent.action == Intent.ACTION_SCREEN_ON && !_state.value.interactive) {
                        handler.postDelayed(recheck, RECHECK_MS)
                    }
                }
            }
        }
    }

    private fun read() = ScreenState(power.isInteractive, keyguard.isKeyguardLocked)

    fun start() {
        if (registered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        registered = true
        lastDisplayState = displays.getDisplay(Display.DEFAULT_DISPLAY)?.state ?: Display.STATE_UNKNOWN
        displays.registerDisplayListener(displayListener, handler)
        refresh()
    }

    /** Read actual system state; no frames or recurring checks while the screen is off. */
    fun refresh() {
        handler.removeCallbacks(recheck)
        if (!registered) return
        val current = read()
        _state.value = current
        if (current.interactive && current.locked) {
            handler.postDelayed(recheck, RECHECK_MS)
        }
    }

    fun stop() {
        if (!registered) return
        registered = false
        handler.removeCallbacks(recheck)
        displays.unregisterDisplayListener(displayListener)
        context.unregisterReceiver(receiver)
    }

    private companion object {
        const val RECHECK_MS = 500L
    }
}
