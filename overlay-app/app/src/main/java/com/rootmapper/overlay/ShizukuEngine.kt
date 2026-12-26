package com.rootmapper.overlay

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import org.json.JSONArray
import org.json.JSONObject
import rikka.shizuku.Shizuku
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.pow

object ShizukuEngine {

    @Volatile var injector: IShizukuInjector? = null
    @Volatile var grabEnabled = true
    @Volatile var editorMode = false
    @Volatile var cursorActive = false
    @Volatile var cursorX = 0.5f
    @Volatile var cursorY = 0.5f

    @Volatile var lastInputName = ""
    @Volatile var lastInputSeq = 0L

    @Volatile var currentPkg = ""
    @Volatile var currentProfilePath = "default"
    @Volatile var screenW = 1080
    @Volatile var screenH = 2412

    private var appCtx: Context? = null
    private var profile: JSONObject = defaultProfileJson()
    private var boundArgs: Shizuku.UserServiceArgs? = null

    private val lock = Any()
    private val exec = Executors.newSingleThreadScheduledExecutor()
    private var tickFuture: ScheduledFuture<*>? = null
    private var winPollCounter = 0

    // Multi-touch slots (0..9)
    private val activeSlots = LinkedHashMap<Int, Pair<Float, Float>>()
    private val reservedSlots = BooleanArray(10)
    private var touchDownTime = 0L

    // Input state
    private val heldTriggers = HashSet<String>()
    private var shiftHeld = false
    private var walkHeld = false
    private var adsHeld = false

    private var lsSlot: Int? = null
    private var lsRawX = 0f
    private var lsRawY = 0f
    private var lsSmoothX = 0f
    private var lsSmoothY = 0f
    private var wasdW = false
    private var wasdA = false
    private var wasdS = false
    private var wasdD = false

    private var rsSlot: Int? = null
    private var rsRawX = 0f
    private var rsRawY = 0f
    private var rsSmoothX = 0f
    private var rsSmoothY = 0f
    private var rsCurX = 0.68f
    private var rsCurY = 0.50f
    private var rsWaitTicks = 0
    private var rsCanceled = false
    private data class AimSample(val x: Float, val y: Float, val mag: Float, val t: Long)
    private val rsHistory = ArrayDeque<AimSample>()

    private var cursorSlot: Int? = null
    private var cursorSmoothX = 0f
    private var cursorSmoothY = 0f
    private var scrollSlot: Int? = null
    private var scrollY = 0.5f

    private var heldExtraRight: Int? = null
    private var heldExtraLeft: Int? = null
    private var toggledExtraRight: Int? = null
    private var toggledExtraLeft: Int? = null

    private data class ActiveBind(
        val inputs: List<String>,
        val slots: List<Int>,
        val points: List<Pair<Float, Float>>,
        val turboMs: Long,
        val mode: String,
        var down: Boolean,
        var lastToggle: Long
    )
    private val activeBinds = HashMap<Int, ActiveBind>()

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            injector = IShizukuInjector.Stub.asInterface(service)
        }
        override fun onServiceDisconnected(name: ComponentName?) {
            injector = null
        }
    }

    fun init(ctx: Context) {
        if (appCtx != null) return
        appCtx = ctx.applicationContext
        val dm = ctx.resources.displayMetrics
        screenW = dm.widthPixels
        screenH = dm.heightPixels
        loadProfileFor("default")
        startLoop()
    }

    fun isShizukuReady(): Boolean {
        return runCatching {
            Shizuku.pingBinder() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
    }

    fun bindService(ctx: Context) {
        init(ctx)
        if (!isShizukuReady() || injector != null) return
        val args = Shizuku.UserServiceArgs(ComponentName(ctx, ShizukuUserService::class.java))
            .daemon(false)
            .processNameSuffix("shizuku_injector")
            .debuggable(false)
            .version(1)
        boundArgs = args
        runCatching { Shizuku.bindUserService(args, conn) }
    }

    fun unbindService() {
        synchronized(lock) { clearAllLocked() }
        boundArgs?.let { runCatching { Shizuku.unbindUserService(it, conn, true) } }
        injector = null
    }

    private fun profilesDir(): File {
        val dir = File(appCtx!!.filesDir, "shizuku_profiles")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun getProfileCopy(): JSONObject {
        synchronized(lock) {
            return JSONObject(profile.toString())
        }
    }


    fun listCustomPackages(): List<String> {
        val dir = profilesDir()
        return dir.listFiles()
            ?.filter { it.isFile && it.extension == "json" && it.nameWithoutExtension != "default" }
            ?.map { it.nameWithoutExtension }
            ?.sorted()
            ?: emptyList()
    }

    fun getProfileForPkg(pkg: String?): JSONObject {
        if (pkg.isNullOrBlank()) {
            val f = File(profilesDir(), "default.json")
            if (!f.exists()) f.writeText(defaultProfileJson().toString(2))
            return runCatching { JSONObject(f.readText()) }.getOrDefault(defaultProfileJson())
        }
        val f = File(profilesDir(), "$pkg.json")
        return if (f.exists()) runCatching { JSONObject(f.readText()) }.getOrDefault(defaultProfileJson()) else getProfileCopy()
    }

    fun deleteProfileForPkg(pkg: String): Boolean {
        val f = File(profilesDir(), "$pkg.json")
        val ok = if (f.exists()) f.delete() else false
        if (currentProfilePath == "$pkg.json") {
            loadProfileFor("default")
        }
        return ok
    }

    fun saveAndApplyProfile(newProf: JSONObject, pkg: String?): Boolean {
        return runCatching {
            val fileName = if (!pkg.isNullOrBlank()) "$pkg.json" else "default.json"
            val f = File(profilesDir(), fileName)
            f.writeText(newProf.toString(2))
            synchronized(lock) {
                clearAllLocked()
                profile = JSONObject(newProf.toString())
                currentProfilePath = fileName
            }
            true
        }.getOrDefault(false)
    }

    private fun loadProfileFor(pkg: String) {
        val dir = profilesDir()
        val pkgFile = if (pkg.isNotBlank() && pkg != "default") File(dir, "$pkg.json") else null
        val defFile = File(dir, "default.json")
        if (!defFile.exists()) {
            defFile.writeText(defaultProfileJson().toString(2))
        }
        val target = if (pkgFile != null && pkgFile.exists()) pkgFile else defFile
        if (target.name == currentProfilePath && profile.length() > 0) return
        runCatching {
            val loaded = JSONObject(target.readText())
            synchronized(lock) {
                clearAllLocked()
                profile = loaded
                currentProfilePath = target.name
            }
        }
    }

    fun getStatusJson(): JSONObject {
        val devs = JSONArray()
        if (ShizukuAccessibilityService.instance != null) devs.put("Accessibility Input")
        if (injector != null) devs.put("Shizuku Injector")
        return JSONObject().apply {
            put("pkg", currentPkg)
            put("profile_path", "shizuku:$currentProfilePath")
            put("width", screenW)
            put("height", screenH)
            put("orientation", 0)
            put("grab", grabEnabled)
            put("editor_mode", editorMode)
            put("devices", devs)
        }
    }

    fun getCursorJson(): JSONObject {
        return JSONObject().apply {
            put("active", cursorActive)
            put("x", cursorX.toDouble())
            put("y", cursorY.toDouble())
            put("mode", "touch")
        }
    }

    fun updateEditorMode(on: Boolean) {
        synchronized(lock) {
            editorMode = on
            if (on) clearAllLocked()
        }
    }

    fun isConsumingInput(): Boolean {
        return injector != null && grabEnabled && !editorMode
    }

    private fun startLoop() {
        if (tickFuture != null) return
        tickFuture = exec.scheduleAtFixedRate({
            runCatching {
                appCtx?.let {
                    val dm = it.resources.displayMetrics
                    screenW = dm.widthPixels
                    screenH = dm.heightPixels
                }
                winPollCounter++
                if (winPollCounter >= 85) {
                    winPollCounter = 0
                    injector?.getWindowState()?.let { state ->
                        val pkg = state.substringAfter("|", "")
                        if (pkg.isNotEmpty() && pkg != currentPkg) {
                            currentPkg = pkg
                            loadProfileFor(pkg)
                        }
                    }
                }
                synchronized(lock) { onTickLocked() }
            }
        }, 8, 8, TimeUnit.MILLISECONDS)
    }

    // --- Touch Injection (MotionEvent Multi-Touch) ---
    private fun allocSlot(): Int? {
        for (i in 0 until 10) {
            if (!reservedSlots[i] && !activeSlots.containsKey(i)) {
                reservedSlots[i] = true
                return i
            }
        }
        return null
    }

    private fun freeSlot(slot: Int) {
        touchUp(slot)
        if (slot in 0..9) reservedSlots[slot] = false
    }

    private fun touchNorm(slot: Int, nx: Float, ny: Float) {
        val inj = injector ?: return
        val px = nx.coerceIn(0.0f, 1.0f) * screenW.toFloat()
        val py = ny.coerceIn(0.0f, 1.0f) * screenH.toFloat()
        val now = SystemClock.uptimeMillis()
        val isNew = !activeSlots.containsKey(slot)
        val wasEmpty = activeSlots.isEmpty()

        if (!isNew) {
            val prev = activeSlots[slot]!!
            if (kotlin.math.abs(prev.first - px) < 0.5f && kotlin.math.abs(prev.second - py) < 0.5f) return
        }

        activeSlots[slot] = px to py
        if (wasEmpty) touchDownTime = now

        val keys = activeSlots.keys.toList()
        val count = keys.size
        val ids = IntArray(count)
        val xs = FloatArray(count)
        val ys = FloatArray(count)
        for (i in 0 until count) {
            val k = keys[i]
            val p = activeSlots[k]!!
            ids[i] = k
            xs[i] = p.first
            ys[i] = p.second
        }

        val action = when {
            wasEmpty -> MotionEvent.ACTION_DOWN
            isNew -> {
                val idx = keys.indexOf(slot)
                MotionEvent.ACTION_POINTER_DOWN or (idx shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
            }
            else -> MotionEvent.ACTION_MOVE
        }
        inj.injectTouch(touchDownTime, now, action, count, ids, xs, ys)
    }

    private fun touchUp(slot: Int) {
        if (!activeSlots.containsKey(slot)) return
        val inj = injector
        val keys = activeSlots.keys.toList()
        val count = keys.size
        val idx = keys.indexOf(slot)
        if (inj != null && count > 0) {
            val now = SystemClock.uptimeMillis()
            val ids = IntArray(count)
            val xs = FloatArray(count)
            val ys = FloatArray(count)
            for (i in 0 until count) {
                val p = activeSlots[keys[i]]!!
                ids[i] = keys[i]
                xs[i] = p.first
                ys[i] = p.second
            }
            val action = if (count == 1) {
                MotionEvent.ACTION_UP
            } else {
                MotionEvent.ACTION_POINTER_UP or (idx shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
            }
            inj.injectTouch(touchDownTime, now, action, count, ids, xs, ys)
        }
        activeSlots.remove(slot)
    }

    private fun clearAllLocked() {
        activeBinds.clear()
        heldTriggers.clear()
        lsSlot = null; rsSlot = null; cursorSlot = null; scrollSlot = null
        heldExtraRight = null; heldExtraLeft = null
        toggledExtraRight = null; toggledExtraLeft = null
        wasdW = false; wasdA = false; wasdS = false; wasdD = false
        walkHeld = false; adsHeld = false; shiftHeld = false
        cursorActive = false; rsCanceled = false; rsHistory.clear()
        for (s in activeSlots.keys.toList()) touchUp(s)
        reservedSlots.fill(false)
    }

    private fun recordLast(name: String) {
        lastInputName = name
        lastInputSeq++
    }

    fun onKeyInput(name: String, pressed: Boolean): Boolean {
        if (pressed) recordLast(name)
        synchronized(lock) {
            val gen = profile.optJSONObject("general")
            val inspectKey = gen?.optString("inspect_key", "KEY_F11") ?: "KEY_F11"
            if (name == inspectKey) return false

            if (pressed) heldTriggers.add(name) else heldTriggers.remove(name)

            val chordArr = gen?.optJSONArray("toggle_grab_chord")
            val chordList = mutableListOf<String>()
            if (chordArr != null) {
                for (i in 0 until chordArr.length()) chordList.add(chordArr.optString(i))
            }
            if (pressed && chordList.isNotEmpty() && chordList.contains(name) && chordList.all { heldTriggers.contains(it) }) {
                grabEnabled = !grabEnabled
                if (!grabEnabled) clearAllLocked()
                return true
            }

            if (!grabEnabled || editorMode || injector == null) return false

            val curCfg = profile.optJSONObject("cursor")
            if (curCfg?.optBoolean("enabled", true) == true && pressed && curCfg.optString("toggle_key", "R3") == name) {
                toggleCursorLocked()
                return true
            }
            if (cursorActive) {
                handleCursorBtnLocked(name, pressed)
                return true
            }

            val rsCfg = profile.optJSONObject("right_stick_cam")
            if (pressed && rsCfg?.optString("cancel_key", "BTN_B") == name && rsSlot != null) {
                val s = rsSlot!!
                rsSlot = null
                val (c, _, _) = activeRightParamsLocked()
                touchNorm(s, c.first, c.second)
                freeSlot(s)
                rsCanceled = true
                rsHistory.clear()
                return true
            }

            val shiftKey = gen?.optString("shift_key", "BTN_LB") ?: "BTN_LB"
            if (name == shiftKey) shiftHeld = pressed
            val lsCfg = profile.optJSONObject("left_stick")
            if (name == (lsCfg?.optString("walk_key", "KEY_LEFTSHIFT") ?: "KEY_LEFTSHIFT")) walkHeld = pressed

            if (lsCfg?.optBoolean("enabled", true) == true && lsCfg.optBoolean("wasd", true)) {
                var ch = false
                when (name) {
                    "KEY_W" -> { wasdW = pressed; ch = true }
                    "KEY_A" -> { wasdA = pressed; ch = true }
                    "KEY_S" -> { wasdS = pressed; ch = true }
                    "KEY_D" -> { wasdD = pressed; ch = true }
                }
                if (ch) updateLeftStickLocked()
            }

            handleTriggerLocked(name, pressed)
            return true
        }
    }

    fun onStickAxis(lx: Float, ly: Float, rx: Float, ry: Float, lt: Float, rt: Float, hatX: Float, hatY: Float) {
        synchronized(lock) {
            val gen = profile.optJSONObject("general")
            val trigTh = gen?.optDouble("trigger_threshold", 0.25)?.toFloat() ?: 0.25f

            val lTrig = lt >= trigTh
            val rTrig = rt >= trigTh
            if (lTrig != heldTriggers.contains("TRIGGER_L")) onKeyLockedInternal("TRIGGER_L", lTrig)
            if (rTrig != heldTriggers.contains("TRIGGER_R")) onKeyLockedInternal("TRIGGER_R", rTrig)

            val dLeft = hatX < -0.5f
            val dRight = hatX > 0.5f
            val dUp = hatY < -0.5f
            val dDown = hatY > 0.5f
            if (dLeft != heldTriggers.contains("DPAD_LEFT")) onKeyLockedInternal("DPAD_LEFT", dLeft)
            if (dRight != heldTriggers.contains("DPAD_RIGHT")) onKeyLockedInternal("DPAD_RIGHT", dRight)
            if (dUp != heldTriggers.contains("DPAD_UP")) onKeyLockedInternal("DPAD_UP", dUp)
            if (dDown != heldTriggers.contains("DPAD_DOWN")) onKeyLockedInternal("DPAD_DOWN", dDown)

            if (!grabEnabled || editorMode) return

            val ls = profile.optJSONObject("left_stick")
            lsRawX = if (ls?.optBoolean("invert_x", false) == true) -lx else lx
            lsRawY = if (ls?.optBoolean("invert_y", false) == true) -ly else ly

            val rs = profile.optJSONObject("right_stick_cam")
            rsRawX = if (rs?.optBoolean("invert_x", false) == true) -rx else rx
            rsRawY = if (rs?.optBoolean("invert_y", false) == true) -ry else ry
        }
    }

    private fun onKeyLockedInternal(name: String, pressed: Boolean) {
        if (pressed) recordLast(name)
        if (pressed) heldTriggers.add(name) else heldTriggers.remove(name)
        if (!grabEnabled || editorMode || injector == null) return
        val curCfg = profile.optJSONObject("cursor")
        if (curCfg?.optBoolean("enabled", true) == true && pressed && curCfg.optString("toggle_key", "R3") == name) {
            toggleCursorLocked()
            return
        }
        if (cursorActive) {
            handleCursorBtnLocked(name, pressed)
            return
        }
        handleTriggerLocked(name, pressed)
    }

    private fun toggleCursorLocked() {
        cursorActive = !cursorActive
        if (cursorActive) {
            lsSlot?.let { freeSlot(it); lsSlot = null }
            rsSlot?.let { freeSlot(it); rsSlot = null }
            rsHistory.clear()
            cursorX = 0.5f; cursorY = 0.5f
        } else {
            cursorSlot?.let { freeSlot(it); cursorSlot = null }
            scrollSlot?.let { freeSlot(it); scrollSlot = null }
        }
    }

    private fun handleCursorBtnLocked(name: String, pressed: Boolean) {
        val cur = profile.optJSONObject("cursor") ?: return
        val c1 = cur.optString("click_key", "BTN_A")
        val c2 = cur.optString("alt_click_key", "TRIGGER_R")
        val rc = cur.optString("right_click_key", "BTN_B")
        if (name == c1 || name == c2) {
            if (pressed) {
                if (cursorSlot == null) {
                    allocSlot()?.let { s ->
                        cursorSlot = s
                        touchNorm(s, cursorX, cursorY)
                    }
                }
            } else {
                cursorSlot?.let { freeSlot(it); cursorSlot = null }
            }
        } else if (name == rc && pressed) {
            injector?.injectKey(KeyEvent.KEYCODE_BACK, KeyEvent.ACTION_DOWN)
            injector?.injectKey(KeyEvent.KEYCODE_BACK, KeyEvent.ACTION_UP)
        }
    }

    private fun shapeStick(x: Float, y: Float, dz: Float, adz: Float, curve: Float): Pair<Float, Float> {
        val mag = hypot(x, y)
        if (mag <= dz || mag < 1e-5f) return 0f to 0f
        val clamped = mag.coerceAtMost(1f)
        val norm = ((clamped - dz) / (1f - dz)).coerceIn(0f, 1f)
        val curved = norm.pow(curve)
        val finalMag = adz + curved * (1f - adz)
        val scale = finalMag / mag
        return (x * scale) to (y * scale)
    }

    private fun activeLeftParamsLocked(): Pair<Pair<Float, Float>, Float> {
        val idx = heldExtraLeft ?: toggledExtraLeft
        if (idx != null) {
            val es = profile.optJSONArray("extra_sticks")?.optJSONObject(idx)
            if (es != null) {
                val c = es.optJSONArray("center")
                val cx = c?.optDouble(0, 0.16)?.toFloat() ?: 0.16f
                val cy = c?.optDouble(1, 0.72)?.toFloat() ?: 0.72f
                return (cx to cy) to es.optDouble("radius", 0.14).toFloat()
            }
        }
        val ls = profile.optJSONObject("left_stick")
        val c = ls?.optJSONArray("center")
        val cx = c?.optDouble(0, 0.16)?.toFloat() ?: 0.16f
        val cy = c?.optDouble(1, 0.72)?.toFloat() ?: 0.72f
        return (cx to cy) to (ls?.optDouble("radius", 0.14)?.toFloat() ?: 0.14f)
    }

    private fun activeRightParamsLocked(): Triple<Pair<Float, Float>, Float, Float> {
        val idx = heldExtraRight ?: toggledExtraRight
        if (idx != null) {
            val es = profile.optJSONArray("extra_sticks")?.optJSONObject(idx)
            if (es != null) {
                val c = es.optJSONArray("center")
                val cx = c?.optDouble(0, 0.75)?.toFloat() ?: 0.75f
                val cy = c?.optDouble(1, 0.75)?.toFloat() ?: 0.75f
                return Triple(cx to cy, es.optDouble("radius", 0.14).toFloat(), es.optDouble("min_aim_radius", 0.38).toFloat())
            }
        }
        val rs = profile.optJSONObject("right_stick_cam")
        val c = rs?.optJSONArray("center")
        val cx = c?.optDouble(0, 0.68)?.toFloat() ?: 0.68f
        val cy = c?.optDouble(1, 0.50)?.toFloat() ?: 0.50f
        return Triple(cx to cy, rs?.optDouble("radius", 0.14)?.toFloat() ?: 0.14f, rs?.optDouble("min_aim_radius", 0.38)?.toFloat() ?: 0.38f)
    }

    private fun onTickLocked() {
        if (!grabEnabled || editorMode || injector == null) return
        val now = System.currentTimeMillis()

        if (cursorActive) {
            val cur = profile.optJSONObject("cursor") ?: return
            val alpha = cur.optDouble("smoothing", 0.20).toFloat().coerceIn(0f, 0.9f)
            cursorSmoothX = cursorSmoothX * alpha + rsRawX * (1f - alpha)
            cursorSmoothY = cursorSmoothY * alpha + rsRawY * (1f - alpha)
            var rx = cursorSmoothX; var ry = cursorSmoothY
            if (cur.optBoolean("invert_x", false)) rx = -rx
            if (cur.optBoolean("invert_y", false)) ry = -ry
            val (sx, sy) = shapeStick(rx, ry, cur.optDouble("deadzone", 0.14).toFloat(), 0f, cur.optDouble("curve", 1.6).toFloat())
            if (kotlin.math.abs(sx) > 0.001f || kotlin.math.abs(sy) > 0.001f) {
                val aspect = screenW.toFloat() / screenH.toFloat().coerceAtLeast(1f)
                val spd = cur.optDouble("speed", 0.0075).toFloat()
                val nSpd = if (spd > 0.5f) spd * 0.00045f else spd
                cursorX = (cursorX + sx * nSpd).coerceIn(0.01f, 0.99f)
                cursorY = (cursorY + sy * nSpd * aspect).coerceIn(0.01f, 0.99f)
                cursorSlot?.let { touchNorm(it, cursorX, cursorY) }
            }
            if (cur.optBoolean("scroll_with_left_stick", true)) {
                if (kotlin.math.abs(lsRawY) > 0.30f) {
                    val s = scrollSlot ?: allocSlot()?.also { scrollSlot = it; scrollY = 0.5f; touchNorm(it, 0.5f, 0.5f) }
                    if (s != null) {
                        scrollY -= lsRawY * 0.012f
                        if (scrollY < 0.2f || scrollY > 0.8f) { freeSlot(s); scrollSlot = null } else touchNorm(s, 0.5f, scrollY)
                    }
                } else {
                    scrollSlot?.let { freeSlot(it); scrollSlot = null }
                }
            }
            return
        }

        val ls = profile.optJSONObject("left_stick")
        if (ls?.optBoolean("enabled", true) == true) {
            val alpha = ls.optDouble("smoothing", 0.15).toFloat().coerceIn(0f, 0.9f)
            lsSmoothX = lsSmoothX * alpha + lsRawX * (1f - alpha)
            lsSmoothY = lsSmoothY * alpha + lsRawY * (1f - alpha)
            updateLeftStickLocked()
        }

        val rs = profile.optJSONObject("right_stick_cam")
        if (rs?.optBoolean("enabled", true) == true) {
            val alpha = rs.optDouble("smoothing", 0.25).toFloat().coerceIn(0f, 0.9f)
            rsSmoothX = rsSmoothX * alpha + rsRawX * (1f - alpha)
            rsSmoothY = rsSmoothY * alpha + rsRawY * (1f - alpha)
            val mode = rs.optString("mode", "camera")
            if (mode == "camera" && heldExtraRight == null && toggledExtraRight == null) {
                tickRightCameraLocked(rs)
            } else {
                tickRightMobaLocked(rs, now)
            }
        }

        for (b in activeBinds.values) {
            if (b.turboMs > 0 && now - b.lastToggle >= b.turboMs) {
                b.lastToggle = now
                b.down = !b.down
                for (i in b.slots.indices) {
                    if (b.down) touchNorm(b.slots[i], b.points[i].first, b.points[i].second) else touchUp(b.slots[i])
                }
            }
        }
    }

    private fun updateLeftStickLocked() {
        val ls = profile.optJSONObject("left_stick") ?: return
        val (ax, ay) = shapeStick(
            lsSmoothX, lsSmoothY,
            ls.optDouble("deadzone", 0.12).toFloat(),
            ls.optDouble("anti_deadzone", 0.04).toFloat(),
            ls.optDouble("curve", 1.3).toFloat()
        )
        var wx = ((if (wasdD) 1 else 0) - (if (wasdA) 1 else 0)).toFloat()
        var wy = ((if (wasdS) 1 else 0) - (if (wasdW) 1 else 0)).toFloat()
        val wmag = hypot(wx, wy)
        if (wmag > 1f) { wx /= wmag; wy /= wmag }
        if (walkHeld) {
            val ws = ls.optDouble("walk_scale", 0.45).toFloat()
            wx *= ws; wy *= ws
        }
        var fx = ax + wx; var fy = ay + wy
        val fmag = hypot(fx, fy)
        if (fmag > 1f) { fx /= fmag; fy /= fmag }

        if (fmag > 0.01f) {
            val (center, radius) = activeLeftParamsLocked()
            val short = min(screenW, screenH).toFloat()
            val rx = radius * (short / screenW)
            val ry = radius * (short / screenH)
            val s = lsSlot ?: allocSlot()?.also { lsSlot = it } ?: return
            touchNorm(s, center.first + fx * rx, center.second + fy * ry)
        } else {
            lsSlot?.let { freeSlot(it); lsSlot = null }
        }
    }

    private fun tickRightCameraLocked(rs: JSONObject) {
        val (sx, sy) = shapeStick(
            rsSmoothX, rsSmoothY,
            rs.optDouble("deadzone", 0.14).toFloat(),
            rs.optDouble("anti_deadzone", 0.05).toFloat(),
            rs.optDouble("curve", 1.6).toFloat()
        )
        val cArr = rs.optJSONArray("center")
        val cx = cArr?.optDouble(0, 0.68)?.toFloat() ?: 0.68f
        val cy = cArr?.optDouble(1, 0.50)?.toFloat() ?: 0.50f

        if (kotlin.math.abs(sx) > 0.001f || kotlin.math.abs(sy) > 0.001f) {
            if (rsWaitTicks > 0) {
                rsWaitTicks--
            } else if (rsSlot == null) {
                rsCurX = cx; rsCurY = cy
                allocSlot()?.let { rsSlot = it; touchNorm(it, rsCurX, rsCurY) }
            } else {
                val aspect = screenW.toFloat() / screenH.toFloat().coerceAtLeast(1f)
                val spd = rs.optDouble("speed", 0.0045).toFloat()
                rsCurX += sx * spd
                rsCurY += sy * spd * aspect
                val bx = rs.optDouble("box_x", 0.25).toFloat()
                val by = rs.optDouble("box_y", 0.36).toFloat()
                if (kotlin.math.abs(rsCurX - cx) > bx || kotlin.math.abs(rsCurY - cy) > by) {
                    rsSlot?.let { freeSlot(it); rsSlot = null }
                    rsWaitTicks = rs.optInt("recenter_pause_ticks", 3)
                } else {
                    rsSlot?.let { touchNorm(it, rsCurX, rsCurY) }
                }
            }
        } else {
            rsSlot?.let { freeSlot(it); rsSlot = null }
            rsCurX = cx; rsCurY = cy; rsWaitTicks = 0
        }
    }

    private fun tickRightMobaLocked(rs: JSONObject, now: Long) {
        val rawMag = hypot(rsRawX, rsRawY)
        val dz = rs.optDouble("deadzone", 0.14).toFloat()
        val engageDz = rs.optDouble("engage_deadzone", 0.22).toFloat().coerceAtLeast(dz)

        if (rsCanceled) {
            if (rawMag < dz) rsCanceled = false
            return
        }

        val (center, radius, minRCfg) = activeRightParamsLocked()
        val short = min(screenW, screenH).toFloat()
        val rx = radius * (short / screenW)
        val ry = radius * (short / screenH)
        val cx = center.first; val cy = center.second
        val antiSpring = rs.optBoolean("anti_springback", true)

        if (rawMag >= engageDz) {
            val (sx, sy) = shapeStick(rsSmoothX, rsSmoothY, dz, rs.optDouble("anti_deadzone", 0.05).toFloat(), rs.optDouble("curve", 1.6).toFloat())
            val mag = hypot(sx, sy)
            if (mag > 0.01f) {
                val minR = minRCfg.coerceIn(0f, 0.9f)
                val scaledMag = minR + mag * (1f - minR)
                val fx = (sx / mag) * scaledMag
                val fy = (sy / mag) * scaledMag

                while (rsHistory.isNotEmpty() && now - rsHistory.first().t > 120L) rsHistory.removeFirst()
                rsHistory.addLast(AimSample(fx, fy, scaledMag, now))

                var drawX = fx; var drawY = fy
                if (antiSpring) {
                    val peak = rsHistory.lastOrNull { now - it.t >= 35L && it.mag > 0.45f }
                    if (peak != null && peak.mag - scaledMag > 0.20f) {
                        drawX = peak.x; drawY = peak.y
                    }
                }
                val s = rsSlot
                if (s == null) {
                    allocSlot()?.let { rsSlot = it; touchNorm(it, cx, cy) }
                    return
                }
                touchNorm(s, cx + drawX * rx, cy + drawY * ry)
            }
        } else {
            val s = rsSlot ?: return
            rsSlot = null
            if (antiSpring) {
                val peak = rsHistory.firstOrNull { now - it.t <= 95L && it.mag >= 0.42f }
                if (peak != null) touchNorm(s, cx + peak.x * rx, cy + peak.y * ry)
            }
            freeSlot(s)
            rsHistory.clear()
        }
    }

    private fun parseChord(raw: String): List<String> = raw.split("+").map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    private fun chordReady(inputs: List<String>, cur: String): Boolean = inputs.contains(cur) && inputs.all { heldTriggers.contains(it) }

    private fun handleTriggerLocked(input: String, pressed: Boolean) {
        val extras = profile.optJSONArray("extra_sticks")
        val binds = profile.optJSONArray("binds")

        if (pressed) {
            if (extras != null) {
                val parsed = (0 until extras.length()).map { i ->
                    val o = extras.getJSONObject(i)
                    Triple(i, o, parseChord(o.optString("trigger", "")))
                }
                val hasShift = shiftHeld && parsed.any { it.second.optBoolean("shift", false) && chordReady(it.third, input) }
                val hasChord = parsed.any { it.second.optBoolean("shift", false) == hasShift && it.third.size > 1 && chordReady(it.third, input) }
                for ((idx, es, trigs) in parsed) {
                    if (es.optBoolean("shift", false) == hasShift && chordReady(trigs, input) && (trigs.size > 1 || !hasChord)) {
                        val left = es.optString("target", "right") == "left"
                        val toggle = es.optString("mode", "hold") == "toggle"
                        if (left) {
                            lsSlot?.let { freeSlot(it); lsSlot = null }
                            if (toggle) toggledExtraLeft = if (toggledExtraLeft == idx) null else idx else heldExtraLeft = idx
                        } else {
                            rsSlot?.let { freeSlot(it); rsSlot = null; rsHistory.clear() }
                            if (toggle) toggledExtraRight = if (toggledExtraRight == idx) null else idx else heldExtraRight = idx
                        }
                    }
                }
            }

            if (binds != null) {
                val parsed = (0 until binds.length()).map { i ->
                    val o = binds.getJSONObject(i)
                    Triple(i, o, parseChord(o.optString("input", "")))
                }
                val hasShift = shiftHeld && parsed.any { it.second.optBoolean("shift", false) && chordReady(it.third, input) }
                val hasChord = parsed.any { it.second.optBoolean("shift", false) == hasShift && it.third.size > 1 && chordReady(it.third, input) }
                for ((idx, b, inputs) in parsed) {
                    if (b.optBoolean("shift", false) == hasShift && chordReady(inputs, input) && (inputs.size > 1 || !hasChord)) {
                        val sys = b.optString("system", "")
                        if (sys.isNotEmpty() && sys != "null") {
                            val kc = when (sys) {
                                "home" -> KeyEvent.KEYCODE_HOME
                                "back" -> KeyEvent.KEYCODE_BACK
                                "recents" -> KeyEvent.KEYCODE_APP_SWITCH
                                else -> 0
                            }
                            if (kc != 0) {
                                injector?.injectKey(kc, KeyEvent.ACTION_DOWN)
                                injector?.injectKey(kc, KeyEvent.ACTION_UP)
                            }
                            continue
                        }

                        val pts = mutableListOf<Pair<Float, Float>>()
                        val p0 = b.optJSONArray("pos")
                        pts.add((p0?.optDouble(0, 0.5)?.toFloat() ?: 0.5f) to (p0?.optDouble(1, 0.5)?.toFloat() ?: 0.5f))
                        val ex = b.optJSONArray("extra_pos")
                        if (ex != null) {
                            for (j in 0 until ex.length()) {
                                val pj = ex.optJSONArray(j) ?: continue
                                pts.add(pj.optDouble(0, 0.5).toFloat() to pj.optDouble(1, 0.5).toFloat())
                            }
                        }

                        if (pts.size > 1 && b.optString("multi_mode", "simultaneous") == "sequence") {
                            val holdMs = b.optLong("seq_hold_ms", 40L).coerceAtLeast(10L)
                            val delayMs = b.optLong("seq_delay_ms", 45L)
                            exec.execute {
                                for (pt in pts) {
                                    var s: Int? = null
                                    synchronized(lock) { s = allocSlot()?.also { touchNorm(it, pt.first, pt.second) } }
                                    Thread.sleep(holdMs)
                                    synchronized(lock) { s?.let { freeSlot(it) } }
                                    if (delayMs > 0) Thread.sleep(delayMs)
                                }
                            }
                            continue
                        }

                        val mode = b.optString("mode", "hold")
                        if (mode == "toggle" && activeBinds.containsKey(idx)) {
                            activeBinds.remove(idx)?.slots?.forEach { freeSlot(it) }
                            continue
                        }
                        if (!activeBinds.containsKey(idx)) {
                            val slots = mutableListOf<Int>()
                            val used = mutableListOf<Pair<Float, Float>>()
                            for (pt in pts) {
                                allocSlot()?.let { s ->
                                    touchNorm(s, pt.first, pt.second)
                                    slots.add(s); used.add(pt)
                                }
                            }
                            if (slots.isNotEmpty()) {
                                activeBinds[idx] = ActiveBind(
                                    inputs, slots, used, b.optLong("turbo_ms", 0L),
                                    mode, true, System.currentTimeMillis()
                                )
                            }
                        }
                    }
                }
            }
        } else {
            if (extras != null) {
                heldExtraRight?.let { idx ->
                    val tr = parseChord(extras.optJSONObject(idx)?.optString("trigger", "") ?: "")
                    if (tr.contains(input)) { rsSlot?.let { freeSlot(it); rsSlot = null; rsHistory.clear() }; heldExtraRight = null }
                }
                heldExtraLeft?.let { idx ->
                    val tr = parseChord(extras.optJSONObject(idx)?.optString("trigger", "") ?: "")
                    if (tr.contains(input)) { lsSlot?.let { freeSlot(it); lsSlot = null }; heldExtraLeft = null }
                }
            }
            val toRm = activeBinds.filter { (_, ab) -> ab.mode == "hold" && ab.inputs.contains(input) }.keys.toList()
            for (k in toRm) activeBinds.remove(k)?.slots?.forEach { freeSlot(it) }
        }
    }

    private fun defaultProfileJson(): JSONObject {
        return JSONObject().apply {
            put("general", JSONObject().apply {
                put("toggle_grab_chord", JSONArray().apply { put("BTN_SELECT"); put("BTN_START") })
                put("shift_key", "BTN_LB")
                put("trigger_threshold", 0.25)
            })
            put("left_stick", JSONObject().apply {
                put("enabled", true); put("center", JSONArray().apply { put(0.16); put(0.72) })
                put("radius", 0.14); put("deadzone", 0.12); put("anti_deadzone", 0.04)
                put("curve", 1.3); put("smoothing", 0.15); put("wasd", true)
                put("walk_key", "KEY_LEFTSHIFT"); put("walk_scale", 0.45)
            })
            put("right_stick_cam", JSONObject().apply {
                put("enabled", true); put("mode", "joystick"); put("center", JSONArray().apply { put(0.84); put(0.74) })
                put("radius", 0.14); put("min_aim_radius", 0.38); put("engage_deadzone", 0.22)
                put("anti_springback", true); put("cancel_key", "BTN_B")
                put("deadzone", 0.14); put("anti_deadzone", 0.05); put("curve", 1.6); put("smoothing", 0.25)
                put("box_x", 0.25); put("box_y", 0.36); put("speed", 0.0045)
            })
            put("mouse_aim", JSONObject().apply { put("enabled", false); put("center", JSONArray().apply { put(0.68); put(0.50) }) })
            put("cursor", JSONObject().apply {
                put("enabled", true); put("mode", "touch"); put("toggle_key", "R3")
                put("click_key", "BTN_A"); put("alt_click_key", "TRIGGER_R"); put("right_click_key", "BTN_B")
                put("scroll_with_left_stick", true); put("speed", 0.0075); put("deadzone", 0.14); put("curve", 1.6); put("smoothing", 0.20)
            })
            put("extra_sticks", JSONArray())
            put("binds", JSONArray().apply {
                put(JSONObject().apply { put("input", "HOME"); put("system", "home") })
            })
        }
    }
}
