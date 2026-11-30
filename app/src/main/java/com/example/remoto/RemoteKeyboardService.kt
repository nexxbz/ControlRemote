package com.example.remoto

import android.content.ComponentName
import android.content.Context
import android.inputmethodservice.InputMethodService
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.InputType
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager

/**
 * Teclado remoto invisible (IME): envía teclas reales de teclado de PC
 * (Up, Down, Left, Right, Enter y texto) sin mostrar un teclado en pantalla.
 */
class RemoteKeyboardService : InputMethodService() {

    private val main = Handler(Looper.getMainLooper())
    private var pendingUp: Runnable? = null
    private val virtualKcm: KeyCharacterMap by lazy {
        KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD)
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onBindInput() {
        super.onBindInput()
        instance = this
    }

    override fun onDestroy() {
        pendingUp?.let { main.removeCallbacks(it) }
        pendingUp = null
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onEvaluateInputViewShown(): Boolean = false

    override fun onEvaluateFullscreenMode(): Boolean = false

    override fun onShowInputRequested(flags: Int, configChange: Boolean): Boolean = false

    override fun onCreateInputView(): View = View(this).apply { visibility = View.GONE }

    fun currentDisplayId(): Int? = try {
        window?.window?.decorView?.display?.displayId
    } catch (_: Throwable) {
        null
    }

    fun hasInputConnection(): Boolean = currentInputConnection != null

    fun sendPcKey(keyCode: Int): Boolean {
        val ic = currentInputConnection ?: return false
        pendingUp?.let {
            main.removeCallbacks(it)
            it.run()
        }
        val source = if (keyCode in KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_CENTER) {
            InputDevice.SOURCE_KEYBOARD or InputDevice.SOURCE_DPAD
        } else {
            InputDevice.SOURCE_KEYBOARD
        }
        val downTime = SystemClock.uptimeMillis()
        val down = KeyEvent(
            downTime,
            downTime,
            KeyEvent.ACTION_DOWN,
            keyCode,
            0,
            0,
            KeyCharacterMap.VIRTUAL_KEYBOARD,
            0,
            0,
            source
        )
        if (!ic.sendKeyEvent(down)) return false
        val upRunnable = Runnable {
            pendingUp = null
            val targetIc = currentInputConnection ?: ic
            val up = KeyEvent(
                downTime,
                SystemClock.uptimeMillis(),
                KeyEvent.ACTION_UP,
                keyCode,
                0,
                0,
                KeyCharacterMap.VIRTUAL_KEYBOARD,
                0,
                0,
                source
            )
            targetIc.sendKeyEvent(up)
        }
        pendingUp = upRunnable
        main.postDelayed(upRunnable, 20L)
        return true
    }

    private fun sendTextAsKeys(ic: InputConnection, text: String, allowCommitFallback: Boolean): Boolean {
        var sentAny = false
        for (ch in text) {
            var events = virtualKcm.getEvents(charArrayOf(ch))
            if (events == null) {
                if (allowCommitFallback) {
                    if (ic.commitText(ch.toString(), 1)) sentAny = true
                    continue
                }
                val normalized = java.text.Normalizer.normalize(ch.toString(), java.text.Normalizer.Form.NFD)
                    .replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
                if (normalized.isNotEmpty()) {
                    events = virtualKcm.getEvents(normalized.toCharArray())
                }
            }
            if (events != null) {
                for (ev in events) {
                    if (ic.sendKeyEvent(ev)) sentAny = true
                }
            }
        }
        return sentAny
    }

    fun commitText(text: String): Boolean {
        val ic = currentInputConnection ?: return false
        pendingUp?.let {
            main.removeCallbacks(it)
            it.run()
        }
        val ei = currentInputEditorInfo
        val inputType = ei?.inputType ?: InputType.TYPE_NULL
        val hasRealInput = ei != null && (inputType and InputType.TYPE_MASK_CLASS) != InputType.TYPE_NULL
        val variation = inputType and InputType.TYPE_MASK_VARIATION
        val isWebInput = variation == InputType.TYPE_TEXT_VARIATION_WEB_EDIT_TEXT ||
            variation == InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS ||
            variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
        if (!hasRealInput || isWebInput) {
            return sendTextAsKeys(ic, text, allowCommitFallback = hasRealInput)
        }
        return ic.commitText(text, 1)
    }

    fun backspace(): Boolean {
        if (sendPcKey(KeyEvent.KEYCODE_DEL)) return true
        val ic = currentInputConnection ?: return false
        return ic.deleteSurroundingText(1, 0)
    }

    companion object {
        @Volatile
        var instance: RemoteKeyboardService? = null
            private set

        fun isEnabled(context: Context): Boolean {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return false
            val pkg = context.packageName
            val svc = RemoteKeyboardService::class.java.name
            return imm.enabledInputMethodList.any { it.packageName == pkg && it.serviceName == svc }
        }

        fun isSelected(context: Context): Boolean {
            val current = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.DEFAULT_INPUT_METHOD
            ) ?: return false
            val cn = ComponentName(context, RemoteKeyboardService::class.java)
            return current == cn.flattenToShortString() || current == cn.flattenToString()
        }

        fun showPicker(context: Context) {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
            imm.showInputMethodPicker()
        }
    }
}
