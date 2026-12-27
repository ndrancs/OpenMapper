package com.rootmapper.overlay

import android.content.Context
import android.graphics.*
import android.view.MotionEvent
import android.view.View
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

sealed class SelectedItem {
    object None : SelectedItem()
    object LeftStick : SelectedItem()
    object RightStick : SelectedItem()
    object MouseAim : SelectedItem()
    data class ExtraStick(val index: Int) : SelectedItem()
    // subPoint: -1 = основная точка, -2 = конец свайпа (swipe_to), >=0 = extra_pos
    data class Bind(val index: Int, val subPoint: Int = -1) : SelectedItem()
}

class EditorOverlayView(
    context: Context,
    private val onSelect: (SelectedItem) -> Unit
) : View(context) {

    var overrideMode: String? = null
    var editingLayer: Int = 0
    var profile: JSONObject = JSONObject()
        set(value) { field = value; invalidate() }

    var selected: SelectedItem = SelectedItem.None
        private set

    private val density = resources.displayMetrics.density
    private val btnRadiusPx = 28f * density
    private val subRadiusPx = 20f * density
    private val stickCenterRadiusPx = 26f * density

    private val bgPaint = Paint().apply { color = Color.argb(85, 10, 12, 18) }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textSize = 11.5f * density; textAlign = Paint.Align.CENTER; typeface = Typeface.DEFAULT_BOLD
    }
    private val subTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(230, 220, 240, 255); textSize = 9.5f * density; textAlign = Paint.Align.CENTER
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(190, 255, 220, 110); strokeWidth = 2.2f * density; style = Paint.Style.STROKE
    }
    private val swipePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(60, 235, 215); strokeWidth = 3.0f * density; style = Paint.Style.STROKE
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2.5f * density }
    private val selPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = Color.WHITE; strokeWidth = 3.5f * density }

    private var dragItem: SelectedItem = SelectedItem.None
    private var dragOffsetX = 0f
    private var dragOffsetY = 0f

    fun isKbmMode(): Boolean {
        val m = overrideMode ?: profile.optJSONObject("general")?.optString("input_mode", "gamepad") ?: "gamepad"
        return m == "kbm"
    }

    fun clearSelection() { selected = SelectedItem.None; onSelect(selected); invalidate() }
    fun selectBind(index: Int, subPoint: Int = -1) { selected = SelectedItem.Bind(index, subPoint); onSelect(selected); invalidate() }
    fun selectExtraStick(index: Int) { selected = SelectedItem.ExtraStick(index); onSelect(selected); invalidate() }

    private fun getArr(obj: JSONObject, key: String, dx: Double, dy: Double): Pair<Float, Float> {
        val arr = obj.optJSONArray(key)
        return (arr?.optDouble(0, dx)?.toFloat() ?: dx.toFloat()) to (arr?.optDouble(1, dy)?.toFloat() ?: dy.toFloat())
    }

    private fun setArr(obj: JSONObject, key: String, x: Float, y: Float) {
        obj.put(key, JSONArray().apply { put(x.coerceIn(0.02f, 0.98f).toDouble()); put(y.coerceIn(0.02f, 0.98f).toDouble()) })
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat(); val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        canvas.drawRect(0f, 0f, w, h, bgPaint)
        val shortSide = min(w, h)
        val kbm = isKbmMode()

        profile.optJSONObject("left_stick")?.let { ls ->
            if (ls.optBoolean("enabled", true)) {
                val (nx, ny) = getArr(ls, "center", 0.16, 0.72)
                val cx = nx * w; val cy = ny * h
                val rPx = ls.optDouble("radius", 0.14).toFloat() * shortSide
                fillPaint.color = Color.argb(60, 45, 140, 255); strokePaint.color = Color.rgb(65, 165, 255)
                canvas.drawCircle(cx, cy, rPx, fillPaint); canvas.drawCircle(cx, cy, rPx, strokePaint)
                fillPaint.color = Color.argb(190, 45, 140, 255)
                canvas.drawCircle(cx, cy, stickCenterRadiusPx, fillPaint)
                if (selected is SelectedItem.LeftStick) canvas.drawCircle(cx, cy, stickCenterRadiusPx + 4f * density, selPaint)
                canvas.drawText(if (kbm) "WASD" else "LS", cx, cy + 4f * density, textPaint)
            }
        }

        if (!kbm) {
            profile.optJSONObject("right_stick_cam")?.let { rs ->
                if (rs.optBoolean("enabled", true)) {
                    val (nx, ny) = getArr(rs, "center", 0.68, 0.50)
                    val cx = nx * w; val cy = ny * h
                    fillPaint.color = Color.argb(45, 170, 85, 255); strokePaint.color = Color.rgb(185, 105, 255)
                    if (rs.optString("mode", "camera") == "joystick") {
                        val rPx = rs.optDouble("radius", 0.14).toFloat() * shortSide
                        canvas.drawCircle(cx, cy, rPx, fillPaint); canvas.drawCircle(cx, cy, rPx, strokePaint)
                    } else {
                        val bx = rs.optDouble("box_x", 0.25).toFloat() * w; val by = rs.optDouble("box_y", 0.36).toFloat() * h
                        val rect = RectF(cx - bx, cy - by, cx + bx, cy + by)
                        canvas.drawRoundRect(rect, 14f * density, 14f * density, fillPaint)
                        canvas.drawRoundRect(rect, 14f * density, 14f * density, strokePaint)
                    }
                    fillPaint.color = Color.argb(190, 170, 85, 255)
                    canvas.drawCircle(cx, cy, stickCenterRadiusPx, fillPaint)
                    if (selected is SelectedItem.RightStick) canvas.drawCircle(cx, cy, stickCenterRadiusPx + 4f * density, selPaint)
                    canvas.drawText("RS", cx, cy + 4f * density, textPaint)
                }
            }
            val extras = profile.optJSONArray("extra_sticks")
            if (extras != null) {
                for (i in 0 until extras.length()) {
                    val es = extras.optJSONObject(i) ?: continue
                    val (nx, ny) = getArr(es, "center", 0.75, 0.75)
                    val cx = nx * w; val cy = ny * h
                    val rPx = es.optDouble("radius", 0.14).toFloat() * shortSide
                    fillPaint.color = Color.argb(50, 255, 65, 165); strokePaint.color = Color.rgb(255, 105, 195)
                    canvas.drawCircle(cx, cy, rPx, fillPaint); canvas.drawCircle(cx, cy, rPx, strokePaint)
                    fillPaint.color = Color.argb(200, 225, 55, 145)
                    canvas.drawCircle(cx, cy, stickCenterRadiusPx, fillPaint)
                    if ((selected as? SelectedItem.ExtraStick)?.index == i) canvas.drawCircle(cx, cy, stickCenterRadiusPx + 4f * density, selPaint)
                    canvas.drawText("S${i + 1}", cx, cy + 3f * density, textPaint)
                    canvas.drawText(shortLabel(es.optString("trigger", "?")), cx, cy + stickCenterRadiusPx + 12f * density, subTextPaint)
                }
            }
        } else {
            profile.optJSONObject("mouse_aim")?.let { ma ->
                if (ma.optBoolean("enabled", true)) {
                    val (nx, ny) = getArr(ma, "center", 0.68, 0.50)
                    val cx = nx * w; val cy = ny * h
                    val bx = ma.optDouble("box_radius", 0.26).toFloat() * w
                    val by = ma.optDouble("box_radius", 0.26).toFloat() * h
                    strokePaint.color = Color.rgb(0, 215, 215); fillPaint.color = Color.argb(30, 0, 215, 215)
                    val rect = RectF(cx - bx, cy - by, cx + bx, cy + by)
                    canvas.drawRoundRect(rect, 14f * density, 14f * density, fillPaint)
                    canvas.drawRoundRect(rect, 14f * density, 14f * density, strokePaint)
                    fillPaint.color = Color.argb(195, 0, 185, 195)
                    canvas.drawCircle(cx, cy, stickCenterRadiusPx, fillPaint)
                    if (selected is SelectedItem.MouseAim) canvas.drawCircle(cx, cy, stickCenterRadiusPx + 4f * density, selPaint)
                    canvas.drawText("AIM", cx, cy + 4f * density, textPaint)
                }
            }
        }

        val binds = profile.optJSONArray("binds") ?: return
        for (i in 0 until binds.length()) {
            val b = binds.optJSONObject(i) ?: continue
            if (!b.optString("system", "").isNullOrEmpty() && b.optString("system") != "null") continue
            if (b.optInt("switch_to_layer", -1) >= 0 || b.optInt("layer", 0) != editingLayer) continue
            val (nx, ny) = getArr(b, "pos", 0.5, 0.5)
            val cx = nx * w; val cy = ny * h
            val isShift = b.optBoolean("shift", false)
            val isToggle = b.optString("mode", "hold") == "toggle"
            val isSeq = b.optString("multi_mode", "simultaneous") == "sequence"
            val isRel = b.optBoolean("on_release", false)
            val turbo = b.optLong("turbo_ms", 0L)
            val label = shortLabel(b.optString("input", "?"))

            // Отрисовка стрелки Свайпа (swipe_to)
            val swArr = b.optJSONArray("swipe_to")
            if (swArr != null && swArr.length() >= 2) {
                val ex = swArr.optDouble(0, 0.6).toFloat() * w
                val ey = swArr.optDouble(1, 0.4).toFloat() * h
                canvas.drawLine(cx, cy, ex, ey, swipePaint)
                val ang = atan2((ey - cy).toDouble(), (ex - cx).toDouble())
                val aLen = 14f * density
                canvas.drawLine(ex, ey, (ex - aLen * cos(ang - 0.5)).toFloat(), (ey - aLen * sin(ang - 0.5)).toFloat(), swipePaint)
                canvas.drawLine(ex, ey, (ex - aLen * cos(ang + 0.5)).toFloat(), (ey - aLen * sin(ang + 0.5)).toFloat(), swipePaint)

                fillPaint.color = Color.argb(200, 35, 210, 195); strokePaint.color = Color.WHITE
                canvas.drawCircle(ex, ey, subRadiusPx, fillPaint); canvas.drawCircle(ex, ey, subRadiusPx, strokePaint)
                val selBind = selected as? SelectedItem.Bind
                if (selBind?.index == i && selBind.subPoint == -2) canvas.drawCircle(ex, ey, subRadiusPx + 4f * density, selPaint)
                canvas.drawText("END", ex, ey + 3f * density, subTextPaint)
            }

            val extraArr = b.optJSONArray("extra_pos")
            if (extraArr != null) {
                var prevX = cx; var prevY = cy
                for (j in 0 until extraArr.length()) {
                    val pt = extraArr.optJSONArray(j) ?: continue
                    val px = pt.optDouble(0, 0.5).toFloat() * w; val py = pt.optDouble(1, 0.5).toFloat() * h
                    canvas.drawLine(prevX, prevY, px, py, linePaint)
                    fillPaint.color = if (isSeq) Color.argb(195, 50, 180, 220) else Color.argb(195, 255, 175, 50)
                    strokePaint.color = Color.WHITE
                    canvas.drawCircle(px, py, subRadiusPx, fillPaint); canvas.drawCircle(px, py, subRadiusPx, strokePaint)
                    val selBind = selected as? SelectedItem.Bind
                    if (selBind?.index == i && selBind.subPoint == j) canvas.drawCircle(px, py, subRadiusPx + 4f * density, selPaint)
                    canvas.drawText("$label·${j + 2}", px, py + 3f * density, subTextPaint)
                    prevX = px; prevY = py
                }
            }

            fillPaint.color = if (isShift) Color.argb(195, 40, 185, 115) else Color.argb(195, 245, 130, 35)
            strokePaint.color = if (isToggle) Color.YELLOW else Color.argb(220, 255, 255, 255)
            canvas.drawCircle(cx, cy, btnRadiusPx, fillPaint); canvas.drawCircle(cx, cy, btnRadiusPx, strokePaint)

            val selBind = selected as? SelectedItem.Bind
            if (selBind?.index == i && selBind.subPoint == -1) canvas.drawCircle(cx, cy, btnRadiusPx + 5f * density, selPaint)

            textPaint.textSize = if (label.length > 6) 9.5f * density else 11.5f * density
            canvas.drawText(label, cx, cy + 3f * density, textPaint)

            val tags = buildString {
                if (isToggle) append("T ")
                if (isShift) append("S ")
                if (isRel) append("REL ")
                if (swArr != null && swArr.length() >= 2) append("SWIPE ")
                if (turbo > 0) append("${turbo}ms ")
                if (extraArr != null && extraArr.length() > 0) append(if (isSeq) "SEQ" else "MULTI")
            }.trim()
            if (tags.isNotEmpty()) canvas.drawText(tags, cx, cy + btnRadiusPx + 12f * density, subTextPaint)
        }
        textPaint.textSize = 11.5f * density
    }

    private fun shortLabel(raw: String): String =
        raw.replace("BTN_", "").replace("KEY_", "").replace("TRIGGER_", "T_").replace("DPAD_", "D_").take(11)

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val w = width.toFloat().coerceAtLeast(1f); val h = height.toFloat().coerceAtLeast(1f)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragItem = hitTest(event.x, event.y, w, h)
                if (dragItem !is SelectedItem.None) {
                    val (cx, cy) = itemCenterPx(dragItem, w, h)
                    dragOffsetX = cx - event.x; dragOffsetY = cy - event.y
                }
                selected = dragItem; onSelect(selected); invalidate(); return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (dragItem !is SelectedItem.None) {
                    moveItem(dragItem, (event.x + dragOffsetX) / w, (event.y + dragOffsetY) / h)
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { dragItem = SelectedItem.None; return true }
        }
        return super.onTouchEvent(event)
    }

    private fun hitTest(x: Float, y: Float, w: Float, h: Float): SelectedItem {
        val hitR = btnRadiusPx + 12f * density
        val kbm = isKbmMode()
        val binds = profile.optJSONArray("binds")
        if (binds != null) {
            for (i in binds.length() - 1 downTo 0) {
                val b = binds.optJSONObject(i) ?: continue
                if (!b.optString("system", "").isNullOrEmpty() && b.optString("system") != "null") continue
                if (b.optInt("switch_to_layer", -1) >= 0 || b.optInt("layer", 0) != editingLayer) continue
            if (b.optInt("switch_to_layer", -1) >= 0 || b.optInt("layer", 0) != editingLayer) continue
                val swArr = b.optJSONArray("swipe_to")
                if (swArr != null && swArr.length() >= 2) {
                    val ex = swArr.optDouble(0, 0.6).toFloat() * w; val ey = swArr.optDouble(1, 0.4).toFloat() * h
                    if (hypot(x - ex, y - ey) <= subRadiusPx + 10f * density) return SelectedItem.Bind(i, -2)
                }
                val extraArr = b.optJSONArray("extra_pos")
                if (extraArr != null) {
                    for (j in extraArr.length() - 1 downTo 0) {
                        val pt = extraArr.optJSONArray(j) ?: continue
                        if (hypot(x - pt.optDouble(0, 0.5).toFloat() * w, y - pt.optDouble(1, 0.5).toFloat() * h) <= subRadiusPx + 10f * density) {
                            return SelectedItem.Bind(i, j)
                        }
                    }
                }
                val (nx, ny) = getArr(b, "pos", 0.5, 0.5)
                if (hypot(x - nx * w, y - ny * h) <= hitR) return SelectedItem.Bind(i, -1)
            }
        }
        if (!kbm) {
            val extras = profile.optJSONArray("extra_sticks")
            if (extras != null) {
                for (i in extras.length() - 1 downTo 0) {
                    val es = extras.optJSONObject(i) ?: continue
                    val (nx, ny) = getArr(es, "center", 0.75, 0.75)
                    if (hypot(x - nx * w, y - ny * h) <= hitR) return SelectedItem.ExtraStick(i)
                }
            }
            profile.optJSONObject("right_stick_cam")?.let { rs ->
                if (rs.optBoolean("enabled", true)) {
                    val (nx, ny) = getArr(rs, "center", 0.68, 0.50)
                    if (hypot(x - nx * w, y - ny * h) <= hitR) return SelectedItem.RightStick
                }
            }
        } else {
            profile.optJSONObject("mouse_aim")?.let { ma ->
                if (ma.optBoolean("enabled", true)) {
                    val (nx, ny) = getArr(ma, "center", 0.68, 0.50)
                    if (hypot(x - nx * w, y - ny * h) <= hitR) return SelectedItem.MouseAim
                }
            }
        }
        profile.optJSONObject("left_stick")?.let { ls ->
            if (ls.optBoolean("enabled", true)) {
                val (nx, ny) = getArr(ls, "center", 0.16, 0.72)
                if (hypot(x - nx * w, y - ny * h) <= hitR) return SelectedItem.LeftStick
            }
        }
        return SelectedItem.None
    }

    private fun itemCenterPx(item: SelectedItem, w: Float, h: Float): Pair<Float, Float> {
        return when (item) {
            is SelectedItem.LeftStick -> { val (nx, ny) = getArr(profile.optJSONObject("left_stick") ?: JSONObject(), "center", 0.16, 0.72); nx * w to ny * h }
            is SelectedItem.RightStick -> { val (nx, ny) = getArr(profile.optJSONObject("right_stick_cam") ?: JSONObject(), "center", 0.68, 0.50); nx * w to ny * h }
            is SelectedItem.MouseAim -> { val (nx, ny) = getArr(profile.optJSONObject("mouse_aim") ?: JSONObject(), "center", 0.68, 0.50); nx * w to ny * h }
            is SelectedItem.ExtraStick -> { val (nx, ny) = getArr(profile.optJSONArray("extra_sticks")?.optJSONObject(item.index) ?: JSONObject(), "center", 0.75, 0.75); nx * w to ny * h }
            is SelectedItem.Bind -> {
                val b = profile.optJSONArray("binds")?.optJSONObject(item.index) ?: JSONObject()
                when {
                    item.subPoint == -2 -> {
                        val pt = b.optJSONArray("swipe_to")
                        (pt?.optDouble(0, 0.6)?.toFloat() ?: 0.6f) * w to (pt?.optDouble(1, 0.4)?.toFloat() ?: 0.4f) * h
                    }
                    item.subPoint >= 0 -> {
                        val pt = b.optJSONArray("extra_pos")?.optJSONArray(item.subPoint)
                        (pt?.optDouble(0, 0.5)?.toFloat() ?: 0.5f) * w to (pt?.optDouble(1, 0.5)?.toFloat() ?: 0.5f) * h
                    }
                    else -> { val (nx, ny) = getArr(b, "pos", 0.5, 0.5); nx * w to ny * h }
                }
            }
            SelectedItem.None -> 0f to 0f
        }
    }

    private fun moveItem(item: SelectedItem, nx: Float, ny: Float) {
        when (item) {
            is SelectedItem.LeftStick -> profile.optJSONObject("left_stick")?.let { setArr(it, "center", nx, ny) }
            is SelectedItem.RightStick -> profile.optJSONObject("right_stick_cam")?.let { setArr(it, "center", nx, ny) }
            is SelectedItem.MouseAim -> profile.optJSONObject("mouse_aim")?.let { setArr(it, "center", nx, ny) }
            is SelectedItem.ExtraStick -> profile.optJSONArray("extra_sticks")?.optJSONObject(item.index)?.let { setArr(it, "center", nx, ny) }
            is SelectedItem.Bind -> {
                val b = profile.optJSONArray("binds")?.optJSONObject(item.index) ?: return
                when {
                    item.subPoint == -2 -> setArr(b, "swipe_to", nx, ny)
                    item.subPoint >= 0 -> {
                        val arr = b.optJSONArray("extra_pos") ?: return
                        arr.put(item.subPoint, JSONArray().apply { put(nx.coerceIn(0.02f, 0.98f).toDouble()); put(ny.coerceIn(0.02f, 0.98f).toDouble()) })
                    }
                    else -> setArr(b, "pos", nx, ny)
                }
            }
            SelectedItem.None -> {}
        }
    }
}
