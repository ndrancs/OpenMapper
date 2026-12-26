package com.rootmapper.overlay

import android.annotation.SuppressLint
import android.hardware.input.InputManager
import android.os.SystemClock
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyEvent
import android.view.MotionEvent
import java.io.BufferedReader
import java.io.InputStreamReader
import java.lang.reflect.Method
import kotlin.system.exitProcess

@SuppressLint("PrivateApi", "DiscouragedPrivateApi")
class ShizukuUserService : IShizukuInjector.Stub() {

    private var imInstance: Any? = null
    private var injectMethod: Method? = null

    init {
        initInjector()
    }

    private fun initInjector() {
        runCatching {
            val imgClass = Class.forName("android.hardware.input.InputManagerGlobal")
            val getInst = imgClass.getMethod("getInstance")
            imInstance = getInst.invoke(null)
            injectMethod = imgClass.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType)
        }.onFailure {
            runCatching {
                val imClass = InputManager::class.java
                val getInst = imClass.getMethod("getInstance")
                imInstance = getInst.invoke(null)
                injectMethod = imClass.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType)
            }
        }
    }

    override fun destroy() {
        exitProcess(0)
    }

    override fun injectTouch(
        downTime: Long,
        eventTime: Long,
        action: Int,
        pointerCount: Int,
        ids: IntArray,
        xs: FloatArray,
        ys: FloatArray
    ): Boolean {
        val im = imInstance ?: return false
        val m = injectMethod ?: return false
        if (pointerCount <= 0) return false

        val props = Array(pointerCount) { i ->
            MotionEvent.PointerProperties().apply {
                id = ids[i]
                toolType = MotionEvent.TOOL_TYPE_FINGER
            }
        }
        val coords = Array(pointerCount) { i ->
            MotionEvent.PointerCoords().apply {
                x = xs[i]
                y = ys[i]
                pressure = 1.0f
                size = 1.0f
            }
        }
        val ev = MotionEvent.obtain(
            downTime, eventTime, action, pointerCount,
            props, coords, 0, 0, 1.0f, 1.0f, 0, 0,
            InputDevice.SOURCE_TOUCHSCREEN, 0
        )
        return try {
            m.invoke(im, ev, 0) as? Boolean ?: false
        } catch (_: Throwable) {
            false
        } finally {
            ev.recycle()
        }
    }

    override fun injectKey(keyCode: Int, action: Int): Boolean {
        val im = imInstance ?: return false
        val m = injectMethod ?: return false
        val now = SystemClock.uptimeMillis()
        val ev = KeyEvent(now, now, action, keyCode, 0)
        return try {
            m.invoke(im, ev, 0) as? Boolean ?: false
        } catch (_: Throwable) {
            false
        }
    }

    override fun getWindowState(): String {
        return runCatching {
            val p = Runtime.getRuntime().exec(arrayOf("dumpsys", "window", "displays"))
            val text = BufferedReader(InputStreamReader(p.inputStream)).readText()
            p.waitFor()
            var rot = 0
            var pkg = ""
            for (line in text.lines()) {
                if (line.contains("mCurrentRotation=")) {
                    val tok = line.substringAfter("mCurrentRotation=").trim().split(" ").firstOrNull() ?: ""
                    rot = when (tok) {
                        "ROTATION_90", "1" -> 1
                        "ROTATION_180", "2" -> 2
                        "ROTATION_270", "3" -> 3
                        else -> 0
                    }
                }
                if (pkg.isEmpty() && line.contains("mCurrentFocus=Window{")) {
                    val rest = line.substringAfter("mCurrentFocus=Window{")
                    for (part in rest.split(" ")) {
                        if (part.contains("/")) {
                            pkg = part.substringBefore("/")
                            break
                        }
                    }
                }
            }
            "$rot|$pkg"
        }.getOrDefault("0|")
    }
}
