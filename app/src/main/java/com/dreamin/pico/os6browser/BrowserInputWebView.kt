package com.dreamin.pico.os6browser

import android.content.Context
import android.view.KeyEvent
import android.webkit.WebView

internal class BrowserInputWebView(context: Context) : WebView(context) {
    // 模拟器的 qwerty2 会在漏报松键后持续连发。PICO 输入法收到连发就会逐次提交文本。
    private fun KeyEvent.isEmulatorDigitRepeat(): Boolean =
        action == KeyEvent.ACTION_DOWN && repeatCount > 0 &&
            (keyCode in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 ||
                keyCode in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9) &&
            unicodeChar in '0'.code..'9'.code && device?.name == "qwerty2"

    override fun onKeyPreIme(keyCode: Int, event: KeyEvent): Boolean =
        event.isEmulatorDigitRepeat() || super.onKeyPreIme(keyCode, event)

    // 输入法尚未接管的几帧，系统也可能直接将同一个连发交给 WebView。
    override fun dispatchKeyEvent(event: KeyEvent): Boolean =
        event.isEmulatorDigitRepeat() || super.dispatchKeyEvent(event)
}
