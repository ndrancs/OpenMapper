package com.rootmapper.overlay

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.os.*
import android.view.*
import android.widget.*
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.math.abs

class PointerArrowView(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; style = Paint.Style.STROKE; strokeWidth = 2.0f * density }
    private val path = Path()

    override fun onDraw(canvas: Canvas) {
        val s = 22f * density
        path.reset()
        path.moveTo(2f, 2f)
        path.lineTo(2f, s)
        path.lineTo(s * 0.36f, s * 0.72f)
        path.lineTo(s * 0.62f, s * 1.05f)
        path.lineTo(s * 0.76f, s * 0.96f)
        path.lineTo(s * 0.50f, s * 0.64f)
        path.lineTo(s * 0.85f, s * 0.62f)
        path.close()
        canvas.drawPath(path, fill)
        canvas.drawPath(path, stroke)
    }
}

class OverlayService : Service() {

    private lateinit var wm: WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private var bubbleView: View? = null
    private var cursorView: PointerArrowView? = null
    private var cursorParams: WindowManager.LayoutParams? = null
    @Volatile private var cursorLoopAlive = false

    private var editorRoot: FrameLayout? = null
    private var editorCanvas: EditorOverlayView? = null
    private var inspectorBox: LinearLayout? = null
    private var captureBanner: LinearLayout? = null
    private var currentPkg: String = ""
    private var captureRunnable: Runnable? = null
    private var lastCapturedSeq: Long = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        startForegroundNotif()
        showBubble()
        startCursorLoop()
    }

    override fun onDestroy() {
        cursorLoopAlive = false
        stopCapturePolling()
        removeCursor()
        removeEditor()
        removeBubble()
        ApiClient.setEditorMode(false)
        super.onDestroy()
    }

    private fun startForegroundNotif() {
        val chId = "rm_overlay"
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(chId, "RootMapper Overlay", NotificationManager.IMPORTANCE_LOW))
        val notif = Notification.Builder(this, chId)
            .setContentTitle("OpenMapper")
            .setContentText("Overlay and touch cursor are active")
            .setSmallIcon(android.R.drawable.ic_menu_manage)
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(1, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(1, notif)
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private val theme: ThemeYou get() = ThemeYou(this)
    private val str: LangPack get() = AppStrings.of(this)

    private fun pillBg(color: Int, radiusDp: Int = 12): GradientDrawable {
        return GradientDrawable().apply { setColor(color); cornerRadius = dp(radiusDp).toFloat() }
    }

    private fun startCursorLoop() {
        cursorLoopAlive = true
        thread {
            while (cursorLoopAlive) {
                val c = ApiClient.getCursorSync()
                val active = c?.optBoolean("active", false) == true &&
                    c.optString("mode", "touch") == "touch" && editorRoot == null
                if (active && c != null) {
                    val nx = c.optDouble("x", 0.5).toFloat()
                    val ny = c.optDouble("y", 0.5).toFloat()
                    mainHandler.post { updateCursorOverlay(true, nx, ny) }
                    Thread.sleep(16)
                } else {
                    mainHandler.post { updateCursorOverlay(false, 0.5f, 0.5f) }
                    Thread.sleep(250)
                }
            }
        }
    }

    private fun updateCursorOverlay(show: Boolean, nx: Float, ny: Float) {
        if (!show) { removeCursor(); return }
        val metrics = resources.displayMetrics
        val px = (nx * metrics.widthPixels).toInt()
        val py = (ny * metrics.heightPixels).toInt()
        if (cursorView == null) {
            val v = PointerArrowView(this)
            val lp = WindowManager.LayoutParams(
                dp(32), dp(32), WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                x = px; y = py
            }
            cursorView = v; cursorParams = lp
            runCatching { wm.addView(v, lp) }
        } else {
            val lp = cursorParams ?: return
            if (lp.x != px || lp.y != py) {
                lp.x = px; lp.y = py
                runCatching { wm.updateViewLayout(cursorView, lp) }
            }
        }
    }

    private fun removeCursor() {
        cursorView?.let { runCatching { wm.removeView(it) } }
        cursorView = null; cursorParams = null
    }

    private fun showBubble() {
        if (bubbleView != null) return
        val btn = TextView(this).apply {
            text = "OM"; setTextColor(theme.onPrimary); textSize = 14f; gravity = Gravity.CENTER
            background = pillBg(theme.primary, 24)
            setPadding(dp(12), dp(12), dp(12), dp(12)); alpha = 0.78f
        }
        val lp = WindowManager.LayoutParams(
            dp(48), dp(48), WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START; x = dp(16); y = dp(140) }

        var sx = 0f; var sy = 0f; var ix = 0; var iy = 0; var moved = false
        btn.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> { sx = ev.rawX; sy = ev.rawY; ix = lp.x; iy = lp.y; moved = false; true }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (ev.rawX - sx).toInt(); val dy = (ev.rawY - sy).toInt()
                    if (abs(dx) > 10 || abs(dy) > 10) moved = true
                    lp.x = ix + dx; lp.y = iy + dy; wm.updateViewLayout(btn, lp); true
                }
                MotionEvent.ACTION_UP -> { if (!moved) openEditor(); true }
                else -> false
            }
        }
        bubbleView = btn
        wm.addView(btn, lp)
    }

    private fun removeBubble() {
        bubbleView?.let { runCatching { wm.removeView(it) } }
        bubbleView = null
    }

    private fun openEditor() {
        removeBubble(); removeCursor()
        ApiClient.setEditorMode(true)
        ApiClient.getStatus { st ->
            ApiClient.getProfile { prof ->
                mainHandler.post {
                    if (prof == null) {
                        Toast.makeText(this, "RootMapper daemon is not running!", Toast.LENGTH_SHORT).show()
                        ApiClient.setEditorMode(false); showBubble(); return@post
                    }
                    currentPkg = st?.optString("pkg", "") ?: ""
                    buildEditorUi(prof)
                }
            }
        }
    }

    private fun buildEditorUi(prof: JSONObject) {
        removeEditor()
        val root = FrameLayout(this)
        val canvas = EditorOverlayView(this) { sel -> rebuildInspector(sel) }
        canvas.profile = prof
        root.addView(canvas, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        val topScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = pillBg(theme.withAlpha(theme.surface, 232), 14); setPadding(dp(8), dp(6), dp(8), dp(6))
        }
        topBar.addView(TextView(this).apply {
            val pkgShort = if (currentPkg.isNotBlank()) currentPkg.substringAfterLast(".") else "Global"
            text = "[$pkgShort]"; setTextColor(Color.rgb(120, 220, 255)); textSize = 12f; setPadding(dp(4), 0, dp(8), 0)
        })

        fun toolBtn(label: String, bgColor: Int, onClick: () -> Unit): TextView {
            return TextView(this).apply {
                text = label; setTextColor(Color.WHITE); textSize = 12f
                background = pillBg(bgColor, 8); setPadding(dp(10), dp(6), dp(10), dp(6))
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(6) }
                setOnClickListener { onClick() }
            }
        }

        topBar.addView(toolBtn(str.ovAddBtn, Color.rgb(45, 130, 230)) { startKeyCapture { addBind(it) } })
        topBar.addView(toolBtn(str.ovAddStick, Color.rgb(215, 55, 140)) { startKeyCapture { addExtraStick(it) } })
        topBar.addView(toolBtn(str.ovSticksMouse, Color.rgb(110, 75, 200)) { showTogglesPanel() })
        if (currentPkg.isNotBlank()) topBar.addView(toolBtn(str.ovSaveApp, Color.rgb(40, 165, 95)) { saveAndClose(currentPkg) })
        topBar.addView(toolBtn(str.ovSaveGlobal, Color.rgb(55, 145, 110)) { saveAndClose(null) })
        topBar.addView(toolBtn(str.ovCancel, Color.rgb(175, 55, 55)) { closeWithoutSave() })

        topScroll.addView(topBar)
        root.addView(topScroll, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL
        ).apply { topMargin = dp(10); marginStart = dp(8); marginEnd = dp(8) })

        val inspScroll = ScrollView(this)
        val insp = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; background = pillBg(theme.withAlpha(theme.surface, 240), 14)
            setPadding(dp(12), dp(8), dp(12), dp(10)); visibility = View.GONE
        }
        inspScroll.addView(insp)
        root.addView(inspScroll, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, dp(260), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        ).apply { bottomMargin = dp(10); marginStart = dp(12); marginEnd = dp(12) })

        val cap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            background = pillBg(theme.withAlpha(theme.surfaceHigh, 246), 16); setPadding(dp(18), dp(14), dp(18), dp(14)); visibility = View.GONE
        }
        root.addView(cap, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER))

        val winLp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply { layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES }

        editorRoot = root; editorCanvas = canvas; inspectorBox = insp; captureBanner = cap
        wm.addView(root, winLp)
    }

    private fun removeEditor() {
        stopCapturePolling()
        editorRoot?.let { runCatching { wm.removeView(it) } }
        editorRoot = null; editorCanvas = null; inspectorBox = null; captureBanner = null
    }

    private fun saveAndClose(pkg: String?) {
        val prof = editorCanvas?.profile ?: return
        ApiClient.saveProfile(prof, pkg) { ok ->
            mainHandler.post {
                Toast.makeText(this, if (ok) "Profile saved and applied!" else "Failed to save profile", Toast.LENGTH_SHORT).show()
                ApiClient.setEditorMode(false); removeEditor(); showBubble()
            }
        }
    }

    private fun closeWithoutSave() { ApiClient.setEditorMode(false); removeEditor(); showBubble() }

    private fun addBind(inputName: String) {
        val canvas = editorCanvas ?: return
        val binds = canvas.profile.optJSONArray("binds") ?: JSONArray().also { canvas.profile.put("binds", it) }
        binds.put(JSONObject().apply {
            put("input", inputName)
            put("pos", JSONArray().apply { put(0.5); put(0.5) })
            put("extra_pos", JSONArray()); put("multi_mode", "simultaneous")
            put("seq_delay_ms", 45); put("seq_hold_ms", 40)
            put("shift", false); put("turbo_ms", 0); put("mode", "hold")
        })
        canvas.selectBind(binds.length() - 1)
    }

    private fun addExtraStick(triggerName: String) {
        val canvas = editorCanvas ?: return
        val extras = canvas.profile.optJSONArray("extra_sticks") ?: JSONArray().also { canvas.profile.put("extra_sticks", it) }
        extras.put(JSONObject().apply {
            put("name", "Extra${extras.length() + 1}"); put("trigger", triggerName)
            put("target", "right"); put("mode", "hold")
            put("center", JSONArray().apply { put(0.75); put(0.75) })
            put("radius", 0.14); put("min_aim_radius", 0.38); put("shift", false)
        })
        canvas.selectExtraStick(extras.length() - 1)
    }

    private fun showTogglesPanel() {
        val box = inspectorBox ?: return
        val canvas = editorCanvas ?: return
        box.removeAllViews(); box.visibility = View.VISIBLE

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun addToggle(title: String, objKey: String, defVal: Boolean) {
            val obj = canvas.profile.optJSONObject(objKey) ?: JSONObject().also { canvas.profile.put(objKey, it) }
            row.addView(Switch(this).apply {
                text = "$title  "; setTextColor(Color.WHITE); isChecked = obj.optBoolean("enabled", defVal)
                setOnCheckedChangeListener { _, checked -> obj.put("enabled", checked); canvas.invalidate() }
            })
        }
        addToggle("Left stick", "left_stick", true)
        addToggle("Right stick", "right_stick_cam", true)
        addToggle("Physical mouse", "mouse_aim", true)
        box.addView(row)

        box.addView(headerText("Mouse cursor mode (right stick)"))
        val curObj = canvas.profile.optJSONObject("cursor") ?: JSONObject().also { canvas.profile.put("cursor", it) }

        box.addView(Switch(this).apply {
            text = "Enable cursor mode  "; setTextColor(Color.rgb(140, 240, 200))
            isChecked = curObj.optBoolean("enabled", true)
            setOnCheckedChangeListener { _, checked -> curObj.put("enabled", checked) }
        })
        box.addView(Button(this).apply {
            val m = curObj.optString("mode", "touch")
            text = if (m == "touch") "Type: Touch cursor (including in games)" else "Type: System mouse (uinput)"
            setOnClickListener {
                curObj.put("mode", if (curObj.optString("mode", "touch") == "touch") "native" else "touch")
                showTogglesPanel()
            }
        })

        fun keyPickBtn(title: String, field: String, defVal: String): Button {
            return Button(this).apply {
                text = "$title: ${curObj.optString(field, defVal)}"; textSize = 11f
                setOnClickListener { startKeyCapture { cap -> curObj.put(field, cap); showTogglesPanel() } }
            }
        }
        box.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(keyPickBtn("Toggle", "toggle_key", "R3"))
            addView(keyPickBtn("Click", "click_key", "BTN_A"))
        })
        box.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(keyPickBtn("Alt. click", "alt_click_key", "TRIGGER_R"))
            addView(keyPickBtn("Right-click/Back", "right_click_key", "BTN_B"))
        })

        box.addView(sliderRow("Speed", curObj.optDouble("speed", 0.0075), 0.002, 0.025) { curObj.put("speed", it) })
        box.addView(sliderRow("Deadzone", curObj.optDouble("deadzone", 0.14), 0.0, 0.45) { curObj.put("deadzone", it) })
        box.addView(sliderRow("Curve", curObj.optDouble("curve", 1.6), 0.5, 3.5) { curObj.put("curve", it) })
        box.addView(sliderRow("Smoothing", curObj.optDouble("smoothing", 0.20), 0.0, 0.85) { curObj.put("smoothing", it) })
        box.addView(Switch(this).apply {
            text = "Scroll with left stick  "; setTextColor(Color.WHITE)
            isChecked = curObj.optBoolean("scroll_with_left_stick", true)
            setOnCheckedChangeListener { _, checked -> curObj.put("scroll_with_left_stick", checked) }
        })
        box.addView(invertRow(curObj))
        box.addView(Button(this).apply { text = "Done"; setOnClickListener { box.visibility = View.GONE } })
    }

    private fun rebuildInspector(sel: SelectedItem) {
        val box = inspectorBox ?: return
        val canvas = editorCanvas ?: return
        box.removeAllViews()
        if (sel is SelectedItem.None) { box.visibility = View.GONE; return }
        box.visibility = View.VISIBLE

        when (sel) {
            is SelectedItem.LeftStick -> {
                val ls = canvas.profile.optJSONObject("left_stick") ?: return
                box.addView(headerText("Left stick (LS / WASD)"))
                box.addView(sliderRow("Radius", ls.optDouble("radius", 0.14), 0.06, 0.32) { ls.put("radius", it); canvas.invalidate() })
                box.addView(sliderRow("Deadzone", ls.optDouble("deadzone", 0.12), 0.0, 0.45) { ls.put("deadzone", it) })
                box.addView(sliderRow("Anti-DZ", ls.optDouble("anti_deadzone", 0.04), 0.0, 0.40) { ls.put("anti_deadzone", it) })
                box.addView(sliderRow("Curve", ls.optDouble("curve", 1.3), 0.5, 3.0) { ls.put("curve", it) })
                box.addView(sliderRow("Smoothing", ls.optDouble("smoothing", 0.15), 0.0, 0.85) { ls.put("smoothing", it) })
                box.addView(invertRow(ls))
            }
            is SelectedItem.RightStick -> {
                val rs = canvas.profile.optJSONObject("right_stick_cam") ?: return
                box.addView(headerText("Right stick (RS)"))
                box.addView(Button(this).apply {
                    val m = rs.optString("mode", "camera")
                    text = if (m == "camera") "Mode: Camera (Shooter)" else "Mode: Joystick (BS / MOBA)"
                    setOnClickListener {
                        rs.put("mode", if (rs.optString("mode", "camera") == "camera") "joystick" else "camera")
                        canvas.invalidate(); rebuildInspector(sel)
                    }
                })
                if (rs.optString("mode", "camera") == "joystick") {
                    box.addView(sliderRow("Radius", rs.optDouble("radius", 0.14), 0.06, 0.32) { rs.put("radius", it); canvas.invalidate() })
                    box.addView(sliderRow("Min. aim", rs.optDouble("min_aim_radius", 0.38), 0.0, 0.80) { rs.put("min_aim_radius", it) })
                    box.addView(sliderRow("Engage threshold", rs.optDouble("engage_deadzone", 0.22), 0.10, 0.50) { rs.put("engage_deadzone", it) })
                    box.addView(Switch(this).apply {
                        text = "Anti-springback (BS)  "; setTextColor(Color.WHITE)
                        isChecked = rs.optBoolean("anti_springback", true)
                        setOnCheckedChangeListener { _, checked -> rs.put("anti_springback", checked) }
                    })
                    box.addView(Button(this).apply {
                        text = "Cancel aim: ${rs.optString("cancel_key", "BTN_B")}"
                        setOnClickListener { startKeyCapture { cap -> rs.put("cancel_key", cap); rebuildInspector(sel) } }
                    })
                } else {
                    box.addView(sliderRow("Speed", rs.optDouble("speed", 0.0045), 0.001, 0.015) { rs.put("speed", it) })
                    box.addView(sliderRow("Zone X", rs.optDouble("box_x", 0.25), 0.10, 0.45) { rs.put("box_x", it); canvas.invalidate() })
                    box.addView(sliderRow("Zone Y", rs.optDouble("box_y", 0.36), 0.10, 0.45) { rs.put("box_y", it); canvas.invalidate() })
                }
                box.addView(sliderRow("Deadzone", rs.optDouble("deadzone", 0.14), 0.0, 0.45) { rs.put("deadzone", it) })
                box.addView(sliderRow("Anti-DZ", rs.optDouble("anti_deadzone", 0.05), 0.0, 0.40) { rs.put("anti_deadzone", it) })
                box.addView(sliderRow("Curve", rs.optDouble("curve", 1.6), 0.5, 3.5) { rs.put("curve", it) })
                box.addView(sliderRow("Smoothing", rs.optDouble("smoothing", 0.25), 0.0, 0.85) { rs.put("smoothing", it) })
                box.addView(invertRow(rs))
            }
            is SelectedItem.ExtraStick -> {
                val extras = canvas.profile.optJSONArray("extra_sticks") ?: return
                val es = extras.optJSONObject(sel.index) ?: return
                box.addView(headerText("Extra stick S${sel.index + 1} (${es.optString("trigger", "?")})"))
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                row.addView(Button(this).apply {
                    text = "Button: ${es.optString("trigger", "?")}"
                    setOnClickListener { startKeyCapture { cap -> es.put("trigger", cap); canvas.invalidate(); rebuildInspector(sel) } }
                })
                row.addView(Button(this).apply {
                    text = if (es.optString("mode", "hold") == "toggle") "Toggle" else "Hold"
                    setOnClickListener {
                        es.put("mode", if (es.optString("mode", "hold") == "hold") "toggle" else "hold")
                        rebuildInspector(sel)
                    }
                })
                row.addView(Button(this).apply {
                    text = if (es.optString("target", "right") == "left") "Left" else "Right"
                    setOnClickListener {
                        es.put("target", if (es.optString("target", "right") == "right") "left" else "right")
                        rebuildInspector(sel)
                    }
                })
                row.addView(Button(this).apply {
                    text = "Delete"; setTextColor(Color.rgb(255, 110, 110))
                    setOnClickListener { extras.remove(sel.index); canvas.clearSelection() }
                })
                box.addView(row)
                box.addView(sliderRow("Radius", es.optDouble("radius", 0.14), 0.06, 0.32) { es.put("radius", it); canvas.invalidate() })
                box.addView(sliderRow("Min. aim", es.optDouble("min_aim_radius", 0.38), 0.0, 0.80) { es.put("min_aim_radius", it) })
            }
            is SelectedItem.MouseAim -> {
                val ma = canvas.profile.optJSONObject("mouse_aim") ?: return
                box.addView(headerText("Physical mouse aim"))
                box.addView(sliderRow("Sensitivity X", ma.optDouble("sens_x", 0.0013), 0.0002, 0.0050) { ma.put("sens_x", it) })
                box.addView(sliderRow("Sensitivity Y", ma.optDouble("sens_y", 0.0013), 0.0002, 0.0050) { ma.put("sens_y", it) })
                box.addView(sliderRow("ADS multiplier", ma.optDouble("ads_mult", 0.6), 0.1, 1.5) { ma.put("ads_mult", it) })
            }
            is SelectedItem.Bind -> {
                val binds = canvas.profile.optJSONArray("binds") ?: return
                val b = binds.optJSONObject(sel.index) ?: return
                val extraArr = b.optJSONArray("extra_pos") ?: JSONArray().also { b.put("extra_pos", it) }
                box.addView(headerText("Button: ${b.optString("input", "?")} (points: ${1 + extraArr.length()})"))

                val row1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                row1.addView(Button(this).apply {
                    text = "Remap"
                    setOnClickListener { startKeyCapture { cap -> b.put("input", cap); canvas.invalidate(); rebuildInspector(sel) } }
                })
                row1.addView(Button(this).apply {
                    text = if (b.optString("mode", "hold") == "toggle") "Toggle" else "Hold"
                    setOnClickListener {
                        b.put("mode", if (b.optString("mode", "hold") == "hold") "toggle" else "hold")
                        canvas.invalidate(); rebuildInspector(sel)
                    }
                })
                row1.addView(Button(this).apply {
                    text = if (b.optBoolean("shift", false)) "Shift: YES" else "Shift: NO"
                    setOnClickListener {
                        b.put("shift", !b.optBoolean("shift", false))
                        canvas.invalidate(); rebuildInspector(sel)
                    }
                })
                row1.addView(Button(this).apply {
                    text = "Delete"; setTextColor(Color.rgb(255, 110, 110))
                    setOnClickListener { binds.remove(sel.index); canvas.clearSelection() }
                })
                box.addView(row1)

                val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                row2.addView(Button(this).apply {
                    text = "+ Point"
                    setOnClickListener {
                        val posArr = b.optJSONArray("pos")
                        val bx = posArr?.optDouble(0, 0.5) ?: 0.5
                        val by = posArr?.optDouble(1, 0.5) ?: 0.5
                        val off = 0.07 * (extraArr.length() + 1)
                        extraArr.put(JSONArray().apply { put((bx - off).coerceIn(0.05, 0.95)); put((by - 0.05).coerceIn(0.05, 0.95)) })
                        canvas.selectBind(sel.index, extraArr.length() - 1)
                    }
                })
                if (extraArr.length() > 0) {
                    row2.addView(Button(this).apply {
                        text = "- Point"
                        setOnClickListener {
                            extraArr.remove(if (sel.subPoint >= 0) sel.subPoint else extraArr.length() - 1)
                            canvas.selectBind(sel.index, -1)
                        }
                    })
                    row2.addView(Button(this).apply {
                        val mm = b.optString("multi_mode", "simultaneous")
                        text = if (mm == "sequence") "Tap: Sequential" else "Tap: Simultaneous"
                        setOnClickListener {
                            b.put("multi_mode", if (mm == "simultaneous") "sequence" else "simultaneous")
                            canvas.invalidate(); rebuildInspector(sel)
                        }
                    })
                }
                box.addView(row2)

                if (extraArr.length() > 0 && b.optString("multi_mode", "simultaneous") == "sequence") {
                    box.addView(sliderRow("Delay (ms)", b.optDouble("seq_delay_ms", 45.0), 0.0, 400.0) { b.put("seq_delay_ms", (it.toInt() / 5) * 5) })
                    box.addView(sliderRow("Hold duration (ms)", b.optDouble("seq_hold_ms", 40.0), 10.0, 200.0) { b.put("seq_hold_ms", (it.toInt() / 5) * 5) })
                }
                box.addView(sliderRow("Turbo (ms, 0=off)", b.optDouble("turbo_ms", 0.0), 0.0, 300.0) {
                    b.put("turbo_ms", (it.toInt() / 10) * 10); canvas.invalidate()
                })
            }
            SelectedItem.None -> {}
        }
    }

    private fun invertRow(obj: JSONObject): LinearLayout {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(Switch(this).apply {
            text = "Invert X  "; setTextColor(Color.WHITE); isChecked = obj.optBoolean("invert_x", false)
            setOnCheckedChangeListener { _, checked -> obj.put("invert_x", checked) }
        })
        row.addView(Switch(this).apply {
            text = "Invert Y  "; setTextColor(Color.WHITE); isChecked = obj.optBoolean("invert_y", false)
            setOnCheckedChangeListener { _, checked -> obj.put("invert_y", checked) }
        })
        return row
    }

    private fun headerText(txt: String): TextView {
        return TextView(this).apply { text = txt; setTextColor(Color.rgb(140, 220, 255)); textSize = 13f; setPadding(0, 0, 0, dp(4)) }
    }

    private fun sliderRow(label: String, cur: Double, minV: Double, maxV: Double, onChange: (Double) -> Unit): LinearLayout {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val tv = TextView(this).apply {
            text = "$label: ${String.format(Locale.US, "%.4f", cur).trimEnd("0"[0]).trimEnd("."[0])}"
            setTextColor(Color.WHITE); textSize = 11.5f; minWidth = dp(125)
        }
        val sb = SeekBar(this).apply {
            max = 100; progress = (((cur - minV) / (maxV - minV)).coerceIn(0.0, 1.0) * 100).toInt()
            layoutParams = LinearLayout.LayoutParams(dp(180), LinearLayout.LayoutParams.WRAP_CONTENT)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    val v = minV + (maxV - minV) * (p / 100.0)
                    tv.text = "$label: ${String.format(Locale.US, "%.4f", v).trimEnd("0"[0]).trimEnd("."[0])}"
                    onChange(v)
                }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        }
        row.addView(tv); row.addView(sb)
        return row
    }

    private fun startKeyCapture(onCaptured: (String) -> Unit) {
        stopCapturePolling()
        val cap = captureBanner ?: return
        cap.removeAllViews(); cap.visibility = View.VISIBLE
        var comboMode = false
        val comboList = mutableListOf<String>()

        val titleTv = TextView(this).apply {
            text = "Press a gamepad, keyboard, or mouse button..."
            setTextColor(Color.WHITE); textSize = 14f; gravity = Gravity.CENTER; setPadding(0, 0, 0, dp(8))
        }
        cap.addView(titleTv)

        val comboPreview = TextView(this).apply {
            text = ""; setTextColor(Color.rgb(130, 240, 180)); textSize = 15f
            gravity = Gravity.CENTER; visibility = View.GONE; setPadding(0, 0, 0, dp(8))
        }
        cap.addView(comboPreview)

        val modeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        val doneBtn = Button(this).apply {
            text = "Done"; visibility = View.GONE
            setOnClickListener {
                if (comboList.isNotEmpty()) {
                    stopCapturePolling(); cap.visibility = View.GONE; onCaptured(comboList.joinToString("+"))
                }
            }
        }
        val toggleComboBtn = Button(this).apply {
            text = "Combo (+): OFF"
            setOnClickListener {
                comboMode = !comboMode
                if (comboMode) {
                    text = "Combo (+): ON"; titleTv.text = "Press buttons one at a time (L1, then A)..."
                    comboPreview.visibility = View.VISIBLE; comboPreview.text = "Waiting..."; doneBtn.visibility = View.VISIBLE
                } else {
                    comboList.clear(); text = "Combo (+): OFF"; titleTv.text = "Press a gamepad, keyboard, or mouse button..."
                    comboPreview.visibility = View.GONE; doneBtn.visibility = View.GONE
                }
            }
        }
        modeRow.addView(toggleComboBtn); modeRow.addView(doneBtn); cap.addView(modeRow)

        val quickRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf("BTN_A", "BTN_B", "BTN_X", "BTN_Y", "BTN_LB", "BTN_RB", "TRIGGER_L", "TRIGGER_R", "R3", "L3").forEach { q ->
            quickRow.addView(TextView(this).apply {
                text = q.replace("BTN_", "").replace("TRIGGER_", "T_")
                setTextColor(Color.WHITE); textSize = 11f; background = pillBg(Color.rgb(55, 80, 130), 6)
                setPadding(dp(7), dp(5), dp(7), dp(5))
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(4) }
                setOnClickListener {
                    if (comboMode) {
                        if (!comboList.contains(q)) comboList.add(q); comboPreview.text = comboList.joinToString("+")
                    } else {
                        stopCapturePolling(); cap.visibility = View.GONE; onCaptured(q)
                    }
                }
            })
        }
        cap.addView(quickRow)
        cap.addView(Button(this).apply { text = str.ovCancel; setOnClickListener { stopCapturePolling(); cap.visibility = View.GONE } })

        ApiClient.getLastInput { initial ->
            lastCapturedSeq = initial?.second ?: 0L
            mainHandler.post {
                val r = object : Runnable {
                    override fun run() {
                        ApiClient.getLastInput { latest ->
                            if (latest != null && latest.second != lastCapturedSeq && latest.first.isNotBlank()) {
                                lastCapturedSeq = latest.second
                                val keyName = latest.first
                                mainHandler.post {
                                    if (comboMode) {
                                        if (!comboList.contains(keyName)) comboList.add(keyName)
                                        comboPreview.text = comboList.joinToString("+")
                                        mainHandler.postDelayed(this, 140)
                                    } else {
                                        stopCapturePolling(); cap.visibility = View.GONE; onCaptured(keyName)
                                    }
                                }
                            } else { mainHandler.postDelayed(this, 140) }
                        }
                    }
                }
                captureRunnable = r; mainHandler.postDelayed(r, 140)
            }
        }
    }

    private fun stopCapturePolling() {
        captureRunnable?.let { mainHandler.removeCallbacks(it) }
        captureRunnable = null
    }
}
