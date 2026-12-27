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
        path.moveTo(2f, 2f); path.lineTo(2f, s); path.lineTo(s * 0.36f, s * 0.72f)
        path.lineTo(s * 0.62f, s * 1.05f); path.lineTo(s * 0.76f, s * 0.96f)
        path.lineTo(s * 0.50f, s * 0.64f); path.lineTo(s * 0.85f, s * 0.62f); path.close()
        canvas.drawPath(path, fill); canvas.drawPath(path, stroke)
    }
}

class CrosshairView(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(190, 0, 0, 0); strokeWidth = 3.2f * density; style = Paint.Style.STROKE
    }
    private val inner = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(235, 0, 245, 220); strokeWidth = 1.6f * density; style = Paint.Style.STROKE
    }
    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f; val cy = height / 2f
        val gap = 4f * density; val len = 11f * density
        for (p in listOf(outline, inner)) {
            canvas.drawLine(cx - len, cy, cx - gap, cy, p)
            canvas.drawLine(cx + gap, cy, cx + len, cy, p)
            canvas.drawLine(cx, cy - len, cx, cy - gap, p)
            canvas.drawLine(cx, cy + gap, cx, cy + len, p)
        }
        canvas.drawCircle(cx, cy, 1.5f * density, inner)
    }
}

class OverlayService : Service() {

    private lateinit var wm: WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val theme: ThemeYou get() = ThemeYou(this)
    private val str: LangPack get() = AppStrings.of(this)

    private var bubbleView: View? = null
    private var cursorView: PointerArrowView? = null
    private var cursorParams: WindowManager.LayoutParams? = null
    private var crosshairView: CrosshairView? = null
    @Volatile private var cursorLoopAlive = false
    @Volatile private var crosshairEnabled = false

    private var editorRoot: FrameLayout? = null
    private var editorCanvas: EditorOverlayView? = null
    private var inspectorBox: LinearLayout? = null
    private var captureBanner: LinearLayout? = null
    private var layerBar: LinearLayout? = null
    private var saveDialogRoot: View? = null
    private var maxKnownLayer: Int = 1
    private var lastBubbleLayer: Int = -1
    private var currentPkg: String = ""
    private var captureRunnable: Runnable? = null
    private var lastCapturedSeq: Long = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        BackendMode.init(this)
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        startForegroundNotif()
        showBubble()
        startCursorLoop()
        syncCrosshairFromProfile()
    }

    override fun onDestroy() {
        cursorLoopAlive = false
        stopCapturePolling()
        removeCrosshair()
        removeCursor()
        removeEditor()
        removeBubble()
        ApiClient.setEditorMode(false)
        super.onDestroy()
    }

    private fun startForegroundNotif() {
        val chId = "rm_overlay"
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(chId, "OpenMapper Overlay", NotificationManager.IMPORTANCE_LOW))
        val notif = Notification.Builder(this, chId)
            .setContentTitle("OpenMapper")
            .setContentText("Оверлей и тач-курсор активны")
            .setSmallIcon(android.R.drawable.ic_menu_manage)
            .build()
        if (Build.VERSION.SDK_INT >= 34) startForeground(1, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(1, notif)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
    private fun pillBg(color: Int, radiusDp: Int = 12): GradientDrawable =
        GradientDrawable().apply { setColor(color); cornerRadius = dp(radiusDp).toFloat() }

    private fun syncCrosshairFromProfile() {
        ApiClient.getProfile { prof ->
            val ch = prof?.optJSONObject("mouse_aim")?.optBoolean("crosshair", false) == true &&
                AppPrefs.getInputMode(this) == "kbm"
            crosshairEnabled = ch
            mainHandler.post { updateCrosshairOverlay() }
        }
    }

    private fun updateCrosshairOverlay() {
        val show = crosshairEnabled && editorRoot == null && AppPrefs.getInputMode(this) == "kbm"
        if (!show) { removeCrosshair(); return }
        if (crosshairView == null) {
            val v = CrosshairView(this)
            val lp = WindowManager.LayoutParams(
                dp(36), dp(36), WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.CENTER
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            crosshairView = v
            runCatching { wm.addView(v, lp) }
        }
    }

    private fun removeCrosshair() {
        crosshairView?.let { runCatching { wm.removeView(it) } }
        crosshairView = null
    }

    private fun startCursorLoop() {
        cursorLoopAlive = true
        thread {
            while (cursorLoopAlive) {
                val c = ApiClient.getCursorSync()
                val curLayer = c?.optInt("active_layer", 0) ?: 0
                if (curLayer != lastBubbleLayer) {
                    lastBubbleLayer = curLayer
                    mainHandler.post { updateBubbleLayerBadge(curLayer) }
                }
                val active = c?.optBoolean("active", false) == true &&
                    c.optString("mode", "touch") == "touch" && editorRoot == null
                if (active && c != null) {
                    val nx = c.optDouble("x", 0.5).toFloat(); val ny = c.optDouble("y", 0.5).toFloat()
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
        val px = (nx * metrics.widthPixels).toInt(); val py = (ny * metrics.heightPixels).toInt()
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
            cursorView = v; cursorParams = lp; runCatching { wm.addView(v, lp) }
        } else {
            val lp = cursorParams ?: return
            if (lp.x != px || lp.y != py) { lp.x = px; lp.y = py; runCatching { wm.updateViewLayout(cursorView, lp) } }
        }
    }

    private fun removeCursor() { cursorView?.let { runCatching { wm.removeView(it) } }; cursorView = null; cursorParams = null }

    private fun showBubble() {
        if (bubbleView != null) return
        val btn = TextView(this).apply {
            text = "OM"; setTextColor(theme.onPrimary); textSize = 14f; gravity = Gravity.CENTER
            background = pillBg(theme.primary, 24); setPadding(dp(12), dp(12), dp(12), dp(12)); alpha = 0.78f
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
        bubbleView = btn; wm.addView(btn, lp)
    }

    private fun updateBubbleLayerBadge(layer: Int) {
        val tv = bubbleView as? TextView ?: return
        if (layer <= 0) {
            tv.text = "OM"
            tv.setTextColor(theme.onPrimary)
            tv.background = pillBg(theme.primary, 24)
        } else {
            tv.text = "OM·$layer"
            tv.setTextColor(theme.onTertiaryContainer)
            tv.background = pillBg(theme.tertiaryContainer, 24)
        }
    }

    private fun removeBubble() { bubbleView?.let { runCatching { wm.removeView(it) } }; bubbleView = null }

    private fun openEditor() {
        removeBubble(); removeCursor(); removeCrosshair()
        ApiClient.setEditorMode(true)
        val mode = AppPrefs.getInputMode(this)
        ApiClient.getStatus { st ->
            if (st == null) {
                mainHandler.post {
                    Toast.makeText(this, "Демон не запущен!", Toast.LENGTH_SHORT).show()
                    ApiClient.setEditorMode(false); showBubble()
                }
                return@getStatus
            }
            ApiClient.getProfileForPkg(this, st.optString("pkg", ""), mode) { prof ->
                mainHandler.post {
                    currentPkg = st.optString("pkg", "")
                    buildEditorUi(prof ?: JSONObject())
                }
            }
        }
    }

    private fun buildEditorUi(prof: JSONObject) {
        removeEditor()
        val inputMode = AppPrefs.getInputMode(this)
        val genObj = prof.optJSONObject("general") ?: JSONObject().also { prof.put("general", it) }
        genObj.put("input_mode", inputMode)
        val isKbm = inputMode == "kbm"

        val root = FrameLayout(this)
        val canvas = EditorOverlayView(this) { sel -> rebuildInspector(sel) }
        canvas.overrideMode = inputMode
        canvas.profile = prof
        root.addView(canvas, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        val topScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = pillBg(theme.withAlpha(theme.surface, 232), 14); setPadding(dp(8), dp(6), dp(8), dp(6))
        }
        topBar.addView(TextView(this).apply {
            val pkgShort = if (currentPkg.isNotBlank()) currentPkg.substringAfterLast(".") else "Global"
            text = "[$pkgShort · ${if (isKbm) "KBM" else "PAD"}]"
            setTextColor(Color.rgb(120, 220, 255)); textSize = 11.5f; setPadding(dp(4), 0, dp(8), 0)
        })

        fun toolBtn(label: String, bgColor: Int, onClick: () -> Unit): TextView {
            return TextView(this).apply {
                text = label; setTextColor(Color.WHITE); textSize = 12f
                background = pillBg(bgColor, 8); setPadding(dp(10), dp(6), dp(10), dp(6))
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(6) }
                setOnClickListener { onClick() }
            }
        }

        if (isKbm) {
            topBar.addView(toolBtn(str.ovAddKey, Color.rgb(45, 130, 230)) { startKeyCapture { addBind(it) } })
            topBar.addView(toolBtn(str.ovMouseWasd, Color.rgb(110, 75, 200)) { showKbmPanel() })
        } else {
            topBar.addView(toolBtn(str.ovAddBtn, Color.rgb(45, 130, 230)) { startKeyCapture { addBind(it) } })
            topBar.addView(toolBtn(str.ovAddStick, Color.rgb(215, 55, 140)) { startKeyCapture { addExtraStick(it) } })
            topBar.addView(toolBtn(str.ovSticksMouse, Color.rgb(110, 75, 200)) { showTogglesPanel() })
        }
        if (currentPkg.isNotBlank()) topBar.addView(toolBtn(str.ovSaveApp, Color.rgb(40, 165, 95)) { saveAndClose(currentPkg) })
        topBar.addView(toolBtn(str.ovSaveGlobal, Color.rgb(55, 145, 110)) { saveAndClose(null) })
        topBar.addView(toolBtn(str.ovCancel, Color.rgb(175, 55, 55)) { closeWithoutSave() })

        topScroll.addView(topBar)
        root.addView(topScroll, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL
        ).apply { topMargin = dp(10); marginStart = dp(8); marginEnd = dp(8) })

        var ml = 1
        prof.optJSONArray("binds")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val l = o.optInt("layer", 0)
                val tl = o.optInt("switch_to_layer", -1)
                if (l > ml) ml = l
                if (tl > ml) ml = tl
            }
        }
        maxKnownLayer = ml

        val lScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        val lBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = pillBg(theme.withAlpha(theme.surfaceHigh, 228), 12); setPadding(dp(6), dp(4), dp(6), dp(4))
        }
        lScroll.addView(lBar)
        layerBar = lBar
        root.addView(lScroll, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL
        ).apply { topMargin = dp(52); marginStart = dp(8); marginEnd = dp(8) })

        val inspScroll = ScrollView(this)
        val insp = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; background = pillBg(theme.withAlpha(theme.surface, 240), 14)
            setPadding(dp(12), dp(8), dp(12), dp(10)); visibility = View.GONE
        }
        inspScroll.addView(insp)
        root.addView(inspScroll, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, dp(270), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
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
        rebuildLayerBar()
        wm.addView(root, winLp)
    }

    private fun removeEditor() {
        removeSaveDialog()
        stopCapturePolling()
        editorRoot?.let { runCatching { wm.removeView(it) } }
        editorRoot = null; editorCanvas = null; inspectorBox = null; captureBanner = null; layerBar = null
    }

    private fun removeSaveDialog() {
        saveDialogRoot?.let { runCatching { wm.removeView(it) } }
        saveDialogRoot = null
    }

    private fun doSaveProfile(prof: JSONObject, pkg: String?) {
        val mode = AppPrefs.getInputMode(this)
        crosshairEnabled = prof.optJSONObject("mouse_aim")?.optBoolean("crosshair", false) == true && mode == "kbm"
        ApiClient.saveProfile(prof, pkg, mode) { ok ->
            mainHandler.post {
                Toast.makeText(this, if (ok) "Сохранено!" else "Ошибка", Toast.LENGTH_SHORT).show()
                removeSaveDialog()
                ApiClient.setEditorMode(false); removeEditor(); showBubble(); updateCrosshairOverlay()
            }
        }
    }

    private fun saveAndClose(pkg: String?) {
        val prof = editorCanvas?.profile ?: return
        removeSaveDialog()

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = pillBg(theme.surfaceHigh, 20)
            setPadding(dp(18), dp(16), dp(18), dp(16))
        }
        card.addView(TextView(this).apply {
            text = if (pkg.isNullOrBlank()) "Сохранение (Глобальный)" else "Сохранение: ${pkg.substringAfterLast(".")}"
            setTextColor(theme.onSurface); textSize = 16f
            setPadding(0, 0, 0, dp(10))
        })
        val nameEt = EditText(this).apply {
            hint = "Название конфига (необязательно)"
            setText(prof.optString("name", ""))
            setTextColor(theme.onSurface); setHintTextColor(theme.onSurfaceVariant)
            background = pillBg(theme.surface, 12)
            setPadding(dp(12), dp(9), dp(12), dp(9))
        }
        val descEt = EditText(this).apply {
            hint = "Описание конфига (необязательно)"
            setText(prof.optString("description", ""))
            setTextColor(theme.onSurface); setHintTextColor(theme.onSurfaceVariant)
            minLines = 2
            background = pillBg(theme.surface, 12)
            setPadding(dp(12), dp(9), dp(12), dp(9))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
        }
        card.addView(nameEt)
        card.addView(descEt)

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) }
        }
        row.addView(Button(this).apply {
            text = "Сохранить"
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                prof.put("name", nameEt.text.toString().trim())
                prof.put("description", descEt.text.toString().trim())
                doSaveProfile(prof, pkg)
            }
        })
        row.addView(Button(this).apply {
            text = "Без опис."
            setOnClickListener {
                prof.put("name", nameEt.text.toString().trim())
                prof.put("description", "")
                doSaveProfile(prof, pkg)
            }
        })
        row.addView(Button(this).apply {
            text = "Отмена"
            setOnClickListener { removeSaveDialog() }
        })
        card.addView(row)

        val lp = WindowManager.LayoutParams(
            dp(330), WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_DIM_BEHIND,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
            dimAmount = 0.55f
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }
        saveDialogRoot = card
        wm.addView(card, lp)
    }

    private fun closeWithoutSave() { ApiClient.setEditorMode(false); removeEditor(); showBubble(); updateCrosshairOverlay() }

    private fun addBind(inputName: String) {
        val canvas = editorCanvas ?: return
        val binds = canvas.profile.optJSONArray("binds") ?: JSONArray().also { canvas.profile.put("binds", it) }
        binds.put(JSONObject().apply {
            put("input", inputName); put("layer", canvas.editingLayer); put("pos", JSONArray().apply { put(0.5); put(0.5) })
            put("extra_pos", JSONArray()); put("multi_mode", "simultaneous")
            put("seq_delay_ms", 45); put("seq_hold_ms", 40); put("swipe_ms", 120)
            put("on_release", false); put("shift", false); put("turbo_ms", 0); put("mode", "hold")
        })
        canvas.selectBind(binds.length() - 1)
    }

    private fun addExtraStick(triggerName: String) {
        val canvas = editorCanvas ?: return
        val extras = canvas.profile.optJSONArray("extra_sticks") ?: JSONArray().also { canvas.profile.put("extra_sticks", it) }
        extras.put(JSONObject().apply {
            put("name", "Extra${extras.length() + 1}"); put("trigger", triggerName)
            put("target", "right"); put("mode", "hold"); put("center", JSONArray().apply { put(0.75); put(0.75) })
            put("radius", 0.14); put("min_aim_radius", 0.38); put("shift", false)
        })
        canvas.selectExtraStick(extras.length() - 1)
    }


    private fun rebuildLayerBar() {
        val bar = layerBar ?: return
        val canvas = editorCanvas ?: return
        bar.removeAllViews()
        for (l in 0..maxKnownLayer) {
            val active = canvas.editingLayer == l
            bar.addView(TextView(this).apply {
                text = if (l == 0) "Слой 0" else "Слой $l"
                setTextColor(if (active) theme.onPrimary else Color.WHITE)
                textSize = 11.5f
                background = pillBg(if (active) theme.primary else Color.argb(120, 60, 65, 80), 8)
                setPadding(dp(10), dp(4), dp(10), dp(4))
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(5) }
                setOnClickListener {
                    canvas.editingLayer = l
                    canvas.clearSelection()
                    rebuildLayerBar()
                }
            })
        }
        bar.addView(TextView(this).apply {
            text = "+ Слой"; setTextColor(Color.WHITE); textSize = 11.5f
            background = pillBg(Color.rgb(55, 130, 100), 8); setPadding(dp(9), dp(4), dp(9), dp(4))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(5) }
            setOnClickListener {
                maxKnownLayer += 1
                canvas.editingLayer = maxKnownLayer
                canvas.clearSelection()
                rebuildLayerBar()
            }
        })
        bar.addView(TextView(this).apply {
            text = "Переключатели"; setTextColor(Color.WHITE); textSize = 11.5f
            background = pillBg(Color.rgb(155, 80, 195), 8); setPadding(dp(9), dp(4), dp(9), dp(4))
            setOnClickListener { showLayerSwitchesPanel() }
        })
    }

    private fun showLayerSwitchesPanel() {
        val box = inspectorBox ?: return
        val canvas = editorCanvas ?: return
        box.removeAllViews(); box.visibility = View.VISIBLE
        box.addView(headerText("Переключатели слоёв (текущий: Слой ${canvas.editingLayer})"))

        val gen = canvas.profile.optJSONObject("general") ?: JSONObject().also { canvas.profile.put("general", it) }
        box.addView(Switch(this).apply {
            text = "Наследовать Слой 0 (не перезаписанные кнопки)  "
            setTextColor(Color.WHITE)
            isChecked = gen.optBoolean("layer_inherit", true)
            setOnCheckedChangeListener { _, ch -> gen.put("layer_inherit", ch) }
        })

        val binds = canvas.profile.optJSONArray("binds") ?: JSONArray().also { canvas.profile.put("binds", it) }
        val targetForNew = if (canvas.editingLayer > 0) canvas.editingLayer else 1
        box.addView(Button(this).apply {
            text = "+ Перекл. на Слой $targetForNew (нажми кнопку/сочетание)"
            setOnClickListener {
                startKeyCapture { cap ->
                    binds.put(JSONObject().apply {
                        put("input", cap)
                        put("layer", 0)
                        put("switch_to_layer", targetForNew)
                        put("mode", "toggle")
                        put("pos", JSONArray().apply { put(0.0); put(0.0) })
                        put("extra_pos", JSONArray())
                    })
                    if (targetForNew > maxKnownLayer) maxKnownLayer = targetForNew
                    rebuildLayerBar()
                    showLayerSwitchesPanel()
                }
            }
        })

        for (i in 0 until binds.length()) {
            val b = binds.optJSONObject(i) ?: continue
            val tl = b.optInt("switch_to_layer", -1)
            if (tl < 0) continue
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            row.addView(TextView(this).apply {
                text = "${b.optString("input")} -> Слой $tl  "
                setTextColor(Color.rgb(220, 200, 255)); textSize = 12f
            })
            row.addView(Button(this).apply {
                text = "Слой:$tl"; textSize = 10.5f
                setOnClickListener {
                    val next = if (tl >= maxKnownLayer) 1 else tl + 1
                    b.put("switch_to_layer", next)
                    showLayerSwitchesPanel()
                }
            })
            row.addView(Button(this).apply {
                val m = b.optString("mode", "toggle")
                text = if (m == "hold") "Hold" else "Toggle"; textSize = 10.5f
                setOnClickListener {
                    b.put("mode", if (m == "toggle") "hold" else "toggle")
                    showLayerSwitchesPanel()
                }
            })
            row.addView(Button(this).apply {
                text = "X"; textSize = 10.5f; setTextColor(Color.rgb(255, 110, 110))
                setOnClickListener {
                    binds.remove(i)
                    showLayerSwitchesPanel()
                }
            })
            box.addView(row)
        }

        box.addView(Button(this).apply { text = "Готово"; setOnClickListener { box.visibility = View.GONE } })
    }

    private fun showKbmPanel() {
        val box = inspectorBox ?: return
        val canvas = editorCanvas ?: return
        box.removeAllViews(); box.visibility = View.VISIBLE
        box.addView(headerText("Эмулятор: Клава + Мышь"))
        val ls = canvas.profile.optJSONObject("left_stick") ?: JSONObject().also { canvas.profile.put("left_stick", it) }
        val ma = canvas.profile.optJSONObject("mouse_aim") ?: JSONObject().also { canvas.profile.put("mouse_aim", it) }
        val gen = canvas.profile.optJSONObject("general") ?: JSONObject().also { canvas.profile.put("general", it) }

        box.addView(Switch(this).apply {
            text = "Движение (WASD)  "; setTextColor(Color.WHITE); isChecked = ls.optBoolean("wasd", true)
            setOnCheckedChangeListener { _, ch -> ls.put("wasd", ch); ls.put("enabled", ch); canvas.invalidate() }
        })
        box.addView(Switch(this).apply {
            text = "Камера мышью (AIM)  "; setTextColor(Color.WHITE); isChecked = ma.optBoolean("enabled", true)
            setOnCheckedChangeListener { _, ch -> ma.put("enabled", ch); canvas.invalidate() }
        })
        box.addView(Switch(this).apply {
            text = "Прицел по центру экрана (Crosshair)  "; setTextColor(Color.rgb(120, 245, 220)); isChecked = ma.optBoolean("crosshair", false)
            setOnCheckedChangeListener { _, ch -> ma.put("crosshair", ch) }
        })
        box.addView(Button(this).apply {
            text = "Курсор/Лут: ${gen.optString("kbm_cursor_key", "KEY_LEFTALT")}"
            setOnClickListener { startKeyCapture { cap -> gen.put("kbm_cursor_key", cap); showKbmPanel() } }
        })
        box.addView(Button(this).apply { text = "Готово"; setOnClickListener { box.visibility = View.GONE } })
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
        addToggle("Левый стик", "left_stick", true); addToggle("Правый стик", "right_stick_cam", true)
        box.addView(row)

        box.addView(headerText("Режим курсора-мыши (с правого стика)"))
        val curObj = canvas.profile.optJSONObject("cursor") ?: JSONObject().also { canvas.profile.put("cursor", it) }
        box.addView(Switch(this).apply {
            text = "Включить режим курсора  "; setTextColor(Color.rgb(140, 240, 200))
            isChecked = curObj.optBoolean("enabled", true); setOnCheckedChangeListener { _, ch -> curObj.put("enabled", ch) }
        })
        box.addView(Button(this).apply {
            val m = curObj.optString("mode", "touch")
            text = if (m == "touch") "Тип: Тач-курсор (везде, в т.ч. в играх)" else "Тип: Системная мышь (uinput)"
            setOnClickListener { curObj.put("mode", if (m == "touch") "native" else "touch"); showTogglesPanel() }
        })
        fun keyPickBtn(title: String, field: String, defVal: String): Button = Button(this).apply {
            text = "$title: ${curObj.optString(field, defVal)}"; textSize = 11f
            setOnClickListener { startKeyCapture { cap -> curObj.put(field, cap); showTogglesPanel() } }
        }
        box.addView(LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; addView(keyPickBtn("Вкл/Выкл", "toggle_key", "R3")); addView(keyPickBtn("Клик", "click_key", "BTN_A")) })
        box.addView(LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; addView(keyPickBtn("Доп. клик", "alt_click_key", "TRIGGER_R")); addView(keyPickBtn("ПКМ/Назад", "right_click_key", "BTN_B")) })
        box.addView(sliderRow("Скорость", curObj.optDouble("speed", 0.0075), 0.002, 0.025) { curObj.put("speed", it) })
        box.addView(sliderRow("Deadzone", curObj.optDouble("deadzone", 0.14), 0.0, 0.45) { curObj.put("deadzone", it) })
        box.addView(sliderRow("Кривая", curObj.optDouble("curve", 1.6), 0.5, 3.5) { curObj.put("curve", it) })
        box.addView(sliderRow("Плавность", curObj.optDouble("smoothing", 0.20), 0.0, 0.85) { curObj.put("smoothing", it) })
        box.addView(Switch(this).apply {
            text = "Скролл левым стиком  "; setTextColor(Color.WHITE); isChecked = curObj.optBoolean("scroll_with_left_stick", true)
            setOnCheckedChangeListener { _, ch -> curObj.put("scroll_with_left_stick", ch) }
        })
        box.addView(invertRow(curObj))
        box.addView(Button(this).apply { text = "Готово"; setOnClickListener { box.visibility = View.GONE } })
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
                if (canvas.isKbmMode()) {
                    box.addView(headerText("Движение 4 клавишами (WASD / Стрелки)"))
                    val wk = ls.optJSONArray("wasd_keys") ?: JSONArray().apply { put("KEY_W"); put("KEY_A"); put("KEY_S"); put("KEY_D"); ls.put("wasd_keys", this) }
                    val kRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                    listOf("Вверх" to 0, "Влево" to 1, "Вниз" to 2, "Вправо" to 3).forEach { (lbl, idx) ->
                        kRow.addView(Button(this).apply {
                            text = "$lbl:${wk.optString(idx).replace("KEY_", "")}"; textSize = 10.5f
                            setOnClickListener { startKeyCapture { cap -> wk.put(idx, cap); rebuildInspector(sel) } }
                        })
                    }
                    box.addView(kRow)
                    box.addView(sliderRow("Радиус", ls.optDouble("radius", 0.14), 0.06, 0.32) { ls.put("radius", it); canvas.invalidate() })
                    box.addView(sliderRow("Базовый ход", ls.optDouble("base_scale", 1.0), 0.40, 1.0) { ls.put("base_scale", it) })
                    val modRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                    modRow.addView(Button(this).apply {
                        text = "Шаг: ${ls.optString("walk_key", "KEY_LEFTSHIFT").replace("KEY_", "")}"; textSize = 11f
                        setOnClickListener { startKeyCapture { cap -> ls.put("walk_key", cap); rebuildInspector(sel) } }
                    })
                    modRow.addView(Button(this).apply {
                        val sk = ls.optString("sprint_key", "")
                        text = "Спринт: ${if (sk.isEmpty()) "НЕТ" else sk.replace("KEY_", "")}"; textSize = 11f
                        setOnClickListener { startKeyCapture { cap -> ls.put("sprint_key", cap); rebuildInspector(sel) } }
                    })
                    box.addView(modRow)
                    box.addView(sliderRow("Шаг масштаб", ls.optDouble("walk_scale", 0.45), 0.15, 0.90) { ls.put("walk_scale", it) })
                    box.addView(sliderRow("Спринт масштаб", ls.optDouble("sprint_scale", 1.0), 0.70, 1.50) { ls.put("sprint_scale", it) })
                } else {
                    box.addView(headerText("Левый стик (LS)"))
                    box.addView(sliderRow("Радиус", ls.optDouble("radius", 0.14), 0.06, 0.32) { ls.put("radius", it); canvas.invalidate() })
                    box.addView(sliderRow("Deadzone", ls.optDouble("deadzone", 0.12), 0.0, 0.45) { ls.put("deadzone", it) })
                    box.addView(sliderRow("Anti-DZ", ls.optDouble("anti_deadzone", 0.04), 0.0, 0.40) { ls.put("anti_deadzone", it) })
                    box.addView(sliderRow("Кривая", ls.optDouble("curve", 1.3), 0.5, 3.0) { ls.put("curve", it) })
                    box.addView(sliderRow("Плавность", ls.optDouble("smoothing", 0.15), 0.0, 0.85) { ls.put("smoothing", it) })
                    box.addView(invertRow(ls))
                }
            }
            is SelectedItem.RightStick -> {
                val rs = canvas.profile.optJSONObject("right_stick_cam") ?: return
                box.addView(headerText("Правый стик (RS)"))
                box.addView(Button(this).apply {
                    val m = rs.optString("mode", "camera")
                    text = if (m == "camera") "Режим: Камера (Шутер)" else "Режим: Джойстик (BS / MOBA)"
                    setOnClickListener { rs.put("mode", if (m == "camera") "joystick" else "camera"); canvas.invalidate(); rebuildInspector(sel) }
                })
                if (rs.optString("mode", "camera") == "joystick") {
                    box.addView(sliderRow("Радиус", rs.optDouble("radius", 0.14), 0.06, 0.32) { rs.put("radius", it); canvas.invalidate() })
                    box.addView(sliderRow("Мин. прицел", rs.optDouble("min_aim_radius", 0.38), 0.0, 0.80) { rs.put("min_aim_radius", it) })
                    box.addView(sliderRow("Порог старта", rs.optDouble("engage_deadzone", 0.22), 0.10, 0.50) { rs.put("engage_deadzone", it) })
                    box.addView(Switch(this).apply {
                        text = "Анти-отскок пружины (BS)  "; setTextColor(Color.WHITE); isChecked = rs.optBoolean("anti_springback", true)
                        setOnCheckedChangeListener { _, ch -> rs.put("anti_springback", ch) }
                    })
                    box.addView(Button(this).apply {
                        text = "Отмена прицела: ${rs.optString("cancel_key", "BTN_B")}"
                        setOnClickListener { startKeyCapture { cap -> rs.put("cancel_key", cap); rebuildInspector(sel) } }
                    })
                } else {
                    box.addView(sliderRow("Скорость", rs.optDouble("speed", 0.0045), 0.001, 0.015) { rs.put("speed", it) })
                    box.addView(sliderRow("Зона X", rs.optDouble("box_x", 0.25), 0.10, 0.45) { rs.put("box_x", it); canvas.invalidate() })
                    box.addView(sliderRow("Зона Y", rs.optDouble("box_y", 0.36), 0.10, 0.45) { rs.put("box_y", it); canvas.invalidate() })
                }
                box.addView(sliderRow("Deadzone", rs.optDouble("deadzone", 0.14), 0.0, 0.45) { rs.put("deadzone", it) })
                box.addView(sliderRow("Anti-DZ", rs.optDouble("anti_deadzone", 0.05), 0.0, 0.40) { rs.put("anti_deadzone", it) })
                box.addView(sliderRow("Кривая", rs.optDouble("curve", 1.6), 0.5, 3.5) { rs.put("curve", it) })
                box.addView(sliderRow("Плавность", rs.optDouble("smoothing", 0.25), 0.0, 0.85) { rs.put("smoothing", it) })
                box.addView(invertRow(rs))
            }
            is SelectedItem.ExtraStick -> {
                val extras = canvas.profile.optJSONArray("extra_sticks") ?: return
                val es = extras.optJSONObject(sel.index) ?: return
                box.addView(headerText("Доп. стик S${sel.index + 1} (${es.optString("trigger", "?")})"))
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                row.addView(Button(this).apply { text = "Кнопка: ${es.optString("trigger", "?")}"; setOnClickListener { startKeyCapture { cap -> es.put("trigger", cap); canvas.invalidate(); rebuildInspector(sel) } } })
                row.addView(Button(this).apply { text = if (es.optString("mode", "hold") == "toggle") "Toggle" else "Hold"; setOnClickListener { es.put("mode", if (es.optString("mode", "hold") == "hold") "toggle" else "hold"); rebuildInspector(sel) } })
                row.addView(Button(this).apply { text = if (es.optString("target", "right") == "left") "Левый" else "Правый"; setOnClickListener { es.put("target", if (es.optString("target", "right") == "right") "left" else "right"); rebuildInspector(sel) } })
                row.addView(Button(this).apply { text = "Удалить"; setTextColor(Color.rgb(255, 110, 110)); setOnClickListener { extras.remove(sel.index); canvas.clearSelection() } })
                box.addView(row)
                box.addView(sliderRow("Радиус", es.optDouble("radius", 0.14), 0.06, 0.32) { es.put("radius", it); canvas.invalidate() })
                box.addView(sliderRow("Мин. прицел", es.optDouble("min_aim_radius", 0.38), 0.0, 0.80) { es.put("min_aim_radius", it) })
            }
            is SelectedItem.MouseAim -> {
                val ma = canvas.profile.optJSONObject("mouse_aim") ?: return
                val gen = canvas.profile.optJSONObject("general") ?: JSONObject().also { canvas.profile.put("general", it) }
                box.addView(headerText("Прицел мышью + Лут-курсор"))
                val rowBtns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                rowBtns.addView(Button(this).apply { text = "ADS: ${ma.optString("ads_key", "RMB")}"; setOnClickListener { startKeyCapture { cap -> ma.put("ads_key", cap); rebuildInspector(sel) } } })
                rowBtns.addView(Button(this).apply { text = "Курсор: ${gen.optString("kbm_cursor_key", "KEY_LEFTALT")}"; setOnClickListener { startKeyCapture { cap -> gen.put("kbm_cursor_key", cap); rebuildInspector(sel) } } })
                box.addView(rowBtns)
                box.addView(Switch(this).apply {
                    text = "Прицел по центру экрана (Crosshair)  "; setTextColor(Color.rgb(120, 245, 220))
                    isChecked = ma.optBoolean("crosshair", false); setOnCheckedChangeListener { _, ch -> ma.put("crosshair", ch) }
                })
                box.addView(sliderRow("Сенса X", ma.optDouble("sens_x", 0.0013), 0.0002, 0.0050) { ma.put("sens_x", it) })
                box.addView(sliderRow("Сенса Y", ma.optDouble("sens_y", 0.0013), 0.0002, 0.0050) { ma.put("sens_y", it) })
                box.addView(sliderRow("ADS множ.", ma.optDouble("ads_mult", 0.6), 0.1, 1.5) { ma.put("ads_mult", it) })
                box.addView(sliderRow("Плавность", ma.optDouble("smoothing", 0.0), 0.0, 0.85) { ma.put("smoothing", it) })
                box.addView(sliderRow("Ускорение", ma.optDouble("accel", 1.0), 0.7, 2.0) { ma.put("accel", it) })
                box.addView(sliderRow("Джиттер px", ma.optDouble("jitter", 0.0), 0.0, 3.0) { ma.put("jitter", it.toInt()) })
                box.addView(sliderRow("Зона сброса", ma.optDouble("box_radius", 0.26), 0.10, 0.45) { ma.put("box_radius", it); canvas.invalidate() })
                box.addView(sliderRow("Пауза сброса", ma.optDouble("reset_idle_ms", 220.0), 50.0, 600.0) { ma.put("reset_idle_ms", (it.toInt() / 10) * 10) })
                box.addView(invertRow(ma))
            }
            is SelectedItem.Bind -> {
                val binds = canvas.profile.optJSONArray("binds") ?: return
                val b = binds.optJSONObject(sel.index) ?: return
                val extraArr = b.optJSONArray("extra_pos") ?: JSONArray().also { b.put("extra_pos", it) }
                val hasSwipe = b.optJSONArray("swipe_to")?.let { it.length() >= 2 } == true
                box.addView(headerText("Кнопка: ${b.optString("input", "?")} (точек: ${1 + extraArr.length()})"))

                val row1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                row1.addView(Button(this).apply { text = "Переназначить"; setOnClickListener { startKeyCapture { cap -> b.put("input", cap); canvas.invalidate(); rebuildInspector(sel) } } })
                row1.addView(Button(this).apply { text = if (b.optString("mode", "hold") == "toggle") "Toggle" else "Hold"; setOnClickListener { b.put("mode", if (b.optString("mode", "hold") == "hold") "toggle" else "hold"); canvas.invalidate(); rebuildInspector(sel) } })
                row1.addView(Button(this).apply { text = if (b.optBoolean("shift", false)) "Shift: ДА" else "Shift: НЕТ"; setOnClickListener { b.put("shift", !b.optBoolean("shift", false)); canvas.invalidate(); rebuildInspector(sel) } })
                row1.addView(Button(this).apply { text = "Удалить"; setTextColor(Color.rgb(255, 110, 110)); setOnClickListener { binds.remove(sel.index); canvas.clearSelection() } })
                box.addView(row1)

                val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                row2.addView(Button(this).apply {
                    text = if (hasSwipe) "Свайп: ДА" else "+ Свайп"
                    setOnClickListener {
                        if (hasSwipe) b.remove("swipe_to") else {
                            val p = b.optJSONArray("pos")
                            val bx = p?.optDouble(0, 0.5) ?: 0.5; val by = p?.optDouble(1, 0.5) ?: 0.5
                            b.put("swipe_to", JSONArray().apply { put((bx + 0.14).coerceIn(0.05, 0.95)); put(by) })
                        }
                        canvas.selectBind(sel.index, if (hasSwipe) -1 else -2)
                    }
                })
                row2.addView(Button(this).apply {
                    text = if (b.optBoolean("on_release", false)) "Отпуск: ДА" else "Отпуск: НЕТ"
                    setOnClickListener { b.put("on_release", !b.optBoolean("on_release", false)); canvas.invalidate(); rebuildInspector(sel) }
                })
                row2.addView(Button(this).apply {
                    text = "+ Точка"
                    setOnClickListener {
                        val posArr = b.optJSONArray("pos"); val bx = posArr?.optDouble(0, 0.5) ?: 0.5; val by = posArr?.optDouble(1, 0.5) ?: 0.5
                        val off = 0.07 * (extraArr.length() + 1)
                        extraArr.put(JSONArray().apply { put((bx - off).coerceIn(0.05, 0.95)); put((by - 0.05).coerceIn(0.05, 0.95)) })
                        canvas.selectBind(sel.index, extraArr.length() - 1)
                    }
                })
                box.addView(row2)

                if (hasSwipe) {
                    box.addView(sliderRow("Время свайпа мс", b.optDouble("swipe_ms", 120.0), 30.0, 500.0) { b.put("swipe_ms", (it.toInt() / 10) * 10) })
                }
                if (extraArr.length() > 0) {
                    val row3 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                    row3.addView(Button(this).apply { text = "- Точка"; setOnClickListener { extraArr.remove(if (sel.subPoint >= 0) sel.subPoint else extraArr.length() - 1); canvas.selectBind(sel.index, -1) } })
                    row3.addView(Button(this).apply {
                        val mm = b.optString("multi_mode", "simultaneous")
                        text = if (mm == "sequence") "Клик: По очереди" else "Клик: Одновременно"
                        setOnClickListener { b.put("multi_mode", if (mm == "simultaneous") "sequence" else "simultaneous"); canvas.invalidate(); rebuildInspector(sel) }
                    })
                    box.addView(row3)
                    if (b.optString("multi_mode", "simultaneous") == "sequence") {
                        box.addView(sliderRow("Пауза мс", b.optDouble("seq_delay_ms", 45.0), 0.0, 400.0) { b.put("seq_delay_ms", (it.toInt() / 5) * 5) })
                        box.addView(sliderRow("Длит. нажатия", b.optDouble("seq_hold_ms", 40.0), 10.0, 200.0) { b.put("seq_hold_ms", (it.toInt() / 5) * 5) })
                    }
                }
                box.addView(sliderRow("Turbo мс (0=выкл)", b.optDouble("turbo_ms", 0.0), 0.0, 300.0) { b.put("turbo_ms", (it.toInt() / 10) * 10); canvas.invalidate() })
            }
            SelectedItem.None -> {}
        }
    }

    private fun invertRow(obj: JSONObject): LinearLayout {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(Switch(this).apply { text = "Инверт X  "; setTextColor(Color.WHITE); isChecked = obj.optBoolean("invert_x", false); setOnCheckedChangeListener { _, ch -> obj.put("invert_x", ch) } })
        row.addView(Switch(this).apply { text = "Инверт Y  "; setTextColor(Color.WHITE); isChecked = obj.optBoolean("invert_y", false); setOnCheckedChangeListener { _, ch -> obj.put("invert_y", ch) } })
        return row
    }

    private fun headerText(txt: String): TextView = TextView(this).apply { text = txt; setTextColor(Color.rgb(140, 220, 255)); textSize = 13f; setPadding(0, 0, 0, dp(4)) }

    private fun sliderRow(label: String, cur: Double, minV: Double, maxV: Double, onChange: (Double) -> Unit): LinearLayout {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val tv = TextView(this).apply { text = "$label: ${String.format(Locale.US, "%.4f", cur).trimEnd("0"[0]).trimEnd("."[0])}"; setTextColor(Color.WHITE); textSize = 11.5f; minWidth = dp(125) }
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
        row.addView(tv); row.addView(sb); return row
    }

    private fun startKeyCapture(onCaptured: (String) -> Unit) {
        stopCapturePolling()
        val cap = captureBanner ?: return
        cap.removeAllViews(); cap.visibility = View.VISIBLE
        var comboMode = false; val comboList = mutableListOf<String>()

        val titleTv = TextView(this).apply { text = "Нажми кнопку на геймпаде / клаве / мыши..."; setTextColor(Color.WHITE); textSize = 14f; gravity = Gravity.CENTER; setPadding(0, 0, 0, dp(8)) }
        cap.addView(titleTv)
        val comboPreview = TextView(this).apply { text = ""; setTextColor(Color.rgb(130, 240, 180)); textSize = 15f; gravity = Gravity.CENTER; visibility = View.GONE; setPadding(0, 0, 0, dp(8)) }
        cap.addView(comboPreview)

        val modeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        val doneBtn = Button(this).apply {
            text = "Готово"; visibility = View.GONE
            setOnClickListener { if (comboList.isNotEmpty()) { stopCapturePolling(); cap.visibility = View.GONE; onCaptured(comboList.joinToString("+")) } }
        }
        modeRow.addView(Button(this).apply {
            text = "Сочетание (+): ВЫКЛ"
            setOnClickListener {
                comboMode = !comboMode
                if (comboMode) { text = "Сочетание (+): ВКЛ"; titleTv.text = "Нажимай кнопки по очереди..."; comboPreview.visibility = View.VISIBLE; comboPreview.text = "Ожидание..."; doneBtn.visibility = View.VISIBLE }
                else { comboList.clear(); text = "Сочетание (+): ВЫКЛ"; titleTv.text = "Нажми кнопку..."; comboPreview.visibility = View.GONE; doneBtn.visibility = View.GONE }
            }
        })
        modeRow.addView(doneBtn); cap.addView(modeRow)

        val quickRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val qList = if (AppPrefs.getInputMode(this) == "kbm") listOf("LMB", "RMB", "MMB", "MB4", "MB5", "WHEEL_UP", "WHEEL_DOWN", "KEY_SPACE", "KEY_E", "KEY_R", "KEY_LEFTALT") else listOf("BTN_A", "BTN_B", "BTN_X", "BTN_Y", "BTN_LB", "BTN_RB", "TRIGGER_L", "TRIGGER_R", "R3", "L3")
        qList.forEach { q ->
            quickRow.addView(TextView(this).apply {
                text = q.replace("BTN_", "").replace("TRIGGER_", "T_").replace("KEY_", "")
                setTextColor(Color.WHITE); textSize = 11f; background = pillBg(Color.rgb(55, 80, 130), 6); setPadding(dp(7), dp(5), dp(7), dp(5))
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(4) }
                setOnClickListener {
                    if (comboMode) { if (!comboList.contains(q)) comboList.add(q); comboPreview.text = comboList.joinToString("+") }
                    else { stopCapturePolling(); cap.visibility = View.GONE; onCaptured(q) }
                }
            })
        }
        cap.addView(quickRow)
        cap.addView(Button(this).apply { text = "Отмена"; setOnClickListener { stopCapturePolling(); cap.visibility = View.GONE } })

        ApiClient.getLastInput { initial ->
            lastCapturedSeq = initial?.second ?: 0L
            mainHandler.post {
                val r = object : Runnable {
                    override fun run() {
                        ApiClient.getLastInput { latest ->
                            if (latest != null && latest.second != lastCapturedSeq && latest.first.isNotBlank()) {
                                lastCapturedSeq = latest.second; val keyName = latest.first
                                mainHandler.post {
                                    if (comboMode) { if (!comboList.contains(keyName)) comboList.add(keyName); comboPreview.text = comboList.joinToString("+"); mainHandler.postDelayed(this, 140) }
                                    else { stopCapturePolling(); cap.visibility = View.GONE; onCaptured(keyName) }
                                }
                            } else mainHandler.postDelayed(this, 140)
                        }
                    }
                }
                captureRunnable = r; mainHandler.postDelayed(r, 140)
            }
        }
    }

    private fun stopCapturePolling() { captureRunnable?.let { mainHandler.removeCallbacks(it) }; captureRunnable = null }
}
