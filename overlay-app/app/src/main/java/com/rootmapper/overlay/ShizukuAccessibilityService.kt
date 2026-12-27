package com.rootmapper.overlay

import android.accessibilityservice.AccessibilityService
import android.os.Build
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.accessibility.AccessibilityEvent

class ShizukuAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile var instance: ShizukuAccessibilityService? = null
    }

    private var lastMouseX = -1f
    private var lastMouseY = -1f

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        ShizukuEngine.init(this)
        if (Build.VERSION.SDK_INT >= 34) {
            runCatching {
                val info = serviceInfo
                info.motionEventSources = InputDevice.SOURCE_JOYSTICK or InputDevice.SOURCE_DPAD or InputDevice.SOURCE_MOUSE
                serviceInfo = info
            }
        }
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString() ?: return
        if (pkg.isNotEmpty() && pkg != packageName) {
            ShizukuEngine.currentPkg = pkg
        }
    }

    override fun onInterrupt() {}

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (!BackendMode.isShizuku(this)) return false
        val kc = event.keyCode
        if (kc == KeyEvent.KEYCODE_VOLUME_UP || kc == KeyEvent.KEYCODE_VOLUME_DOWN || kc == KeyEvent.KEYCODE_POWER) {
            return false
        }
        if (event.repeatCount > 0) return ShizukuEngine.isConsumingInput()
        val pressed = event.action == KeyEvent.ACTION_DOWN
        if (event.action != KeyEvent.ACTION_DOWN && event.action != KeyEvent.ACTION_UP) return false
        val name = mapKeyCode(kc) ?: return false
        return ShizukuEngine.onKeyInput(name, pressed)
    }

    override fun onMotionEvent(event: MotionEvent) {
        if (!BackendMode.isShizuku(this)) return
        val src = event.source
        if ((src and InputDevice.SOURCE_JOYSTICK) != 0 || (src and InputDevice.SOURCE_DPAD) != 0) {
            val lx = event.getAxisValue(MotionEvent.AXIS_X)
            val ly = event.getAxisValue(MotionEvent.AXIS_Y)
            var rx = event.getAxisValue(MotionEvent.AXIS_Z)
            var ry = event.getAxisValue(MotionEvent.AXIS_RZ)
            if (rx == 0f && ry == 0f) {
                val arx = event.getAxisValue(MotionEvent.AXIS_RX)
                val ary = event.getAxisValue(MotionEvent.AXIS_RY)
                if (arx != 0f || ary != 0f) { rx = arx; ry = ary }
            }
            val lt = maxOf(event.getAxisValue(MotionEvent.AXIS_BRAKE), event.getAxisValue(MotionEvent.AXIS_LTRIGGER))
            val rt = maxOf(event.getAxisValue(MotionEvent.AXIS_GAS), event.getAxisValue(MotionEvent.AXIS_RTRIGGER))
            val hx = event.getAxisValue(MotionEvent.AXIS_HAT_X)
            val hy = event.getAxisValue(MotionEvent.AXIS_HAT_Y)
            ShizukuEngine.onStickAxis(lx, ly, rx, ry, lt, rt, hx, hy)
        } else if ((src and InputDevice.SOURCE_MOUSE) != 0) {
            val relX = event.getAxisValue(MotionEvent.AXIS_RELATIVE_X)
            val relY = event.getAxisValue(MotionEvent.AXIS_RELATIVE_Y)
            if (relX != 0f || relY != 0f) {
                ShizukuEngine.onMouseMotion(relX, relY)
            } else {
                val x = event.x
                val y = event.y
                if (lastMouseX >= 0f && lastMouseY >= 0f) {
                    val dx = x - lastMouseX
                    val dy = y - lastMouseY
                    if (dx != 0f || dy != 0f) ShizukuEngine.onMouseMotion(dx, dy)
                }
                lastMouseX = x
                lastMouseY = y
            }
            val vscroll = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
            if (vscroll != 0f) ShizukuEngine.onMouseWheel(vscroll)
        }
    }

    private fun mapKeyCode(kc: Int): String? {
        return when (kc) {
            KeyEvent.KEYCODE_BUTTON_A -> "BTN_A"
            KeyEvent.KEYCODE_BUTTON_B -> "BTN_B"
            KeyEvent.KEYCODE_BUTTON_X -> "BTN_X"
            KeyEvent.KEYCODE_BUTTON_Y -> "BTN_Y"
            KeyEvent.KEYCODE_BUTTON_L1 -> "BTN_LB"
            KeyEvent.KEYCODE_BUTTON_R1 -> "BTN_RB"
            KeyEvent.KEYCODE_BUTTON_L2 -> "TRIGGER_L"
            KeyEvent.KEYCODE_BUTTON_R2 -> "TRIGGER_R"
            KeyEvent.KEYCODE_BUTTON_THUMBL -> "L3"
            KeyEvent.KEYCODE_BUTTON_THUMBR -> "R3"
            KeyEvent.KEYCODE_BUTTON_START -> "BTN_START"
            KeyEvent.KEYCODE_BUTTON_SELECT -> "BTN_SELECT"
            KeyEvent.KEYCODE_BUTTON_MODE -> "HOME"
            KeyEvent.KEYCODE_DPAD_UP -> "DPAD_UP"
            KeyEvent.KEYCODE_DPAD_DOWN -> "DPAD_DOWN"
            KeyEvent.KEYCODE_DPAD_LEFT -> "DPAD_LEFT"
            KeyEvent.KEYCODE_DPAD_RIGHT -> "DPAD_RIGHT"
            KeyEvent.KEYCODE_SPACE -> "KEY_SPACE"
            KeyEvent.KEYCODE_SHIFT_LEFT -> "KEY_LEFTSHIFT"
            KeyEvent.KEYCODE_SHIFT_RIGHT -> "KEY_RIGHTSHIFT"
            KeyEvent.KEYCODE_ALT_LEFT -> "KEY_LEFTALT"
            KeyEvent.KEYCODE_ALT_RIGHT -> "KEY_RIGHTALT"
            KeyEvent.KEYCODE_CTRL_LEFT -> "KEY_LEFTCTRL"
            KeyEvent.KEYCODE_CTRL_RIGHT -> "KEY_RIGHTCTRL"
            KeyEvent.KEYCODE_F11 -> "KEY_F11"
            KeyEvent.KEYCODE_F12 -> "KEY_F12"
            else -> {
                val s = KeyEvent.keyCodeToString(kc)
                if (s.startsWith("KEYCODE_")) "KEY_" + s.removePrefix("KEYCODE_") else null
            }
        }
    }
}
