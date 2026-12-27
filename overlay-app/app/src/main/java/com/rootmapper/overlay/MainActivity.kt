package com.rootmapper.overlay

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.net.Uri
import android.os.*
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.*
import org.json.JSONObject
import rikka.shizuku.Shizuku
import java.io.File
import java.security.MessageDigest
import kotlin.concurrent.thread

class MainActivity : Activity() {

    private lateinit var theme: ThemeYou
    private lateinit var str: LangPack
    private lateinit var rootModePill: TextView
    private lateinit var shizukuModePill: TextView
    private lateinit var kbmModePill: TextView
    private lateinit var gamepadModePill: TextView
    private lateinit var binStatusTv: TextView
    private lateinit var statusTv: TextView
    private lateinit var logTv: TextView
    private lateinit var rootBox: LinearLayout
    private lateinit var shizukuBox: LinearLayout
    private lateinit var globalCard: LinearLayout
    private lateinit var appListBox: LinearLayout

    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var binaryUpToDate = false
    private var pendingImportPkg: String? = null
    private var askTargetAfterPick = false
    private var pendingExportJson: String? = null

    private val permListener = Shizuku.OnRequestPermissionResultListener { _, grantResult ->
        if (grantResult == PackageManager.PERMISSION_GRANTED) ShizukuEngine.bindService(this)
        handler.post { refreshStatus() }
    }

    private val pollTask = object : Runnable {
        override fun run() {
            refreshStatus()
            handler.postDelayed(this, 1400)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        theme = ThemeYou(this)
        str = AppStrings.of(this)
        BackendMode.init(this)
        ShizukuEngine.init(this)
        Shizuku.addRequestPermissionResultListener(permListener)

        if (Build.VERSION.SDK_INT < 35) {
            @Suppress("DEPRECATION")
            window.statusBarColor = theme.bg
            @Suppress("DEPRECATION")
            window.navigationBarColor = theme.bg
        }

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
        }

        val rootWrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(theme.bg)
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(theme.bg)
            setPadding(theme.dp(16), theme.dp(16), theme.dp(16), theme.dp(12))
        }
        header.addView(ImageView(this).apply {
            setImageResource(R.mipmap.ic_launcher)
            layoutParams = LinearLayout.LayoutParams(theme.dp(34), theme.dp(34)).apply { marginEnd = theme.dp(10) }
        })
        header.addView(TextView(this).apply {
            text = "OpenMapper"
            setTextColor(theme.onSurface)
            textSize = 25f
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        header.addView(TextView(this).apply {
            text = "⚙ ${str.settingsBtn}"
            setTextColor(theme.onSecondaryContainer)
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            background = theme.ripple(theme.secondaryContainer, 20)
            setPadding(theme.dp(14), theme.dp(9), theme.dp(14), theme.dp(9))
            setOnClickListener { showSettingsDialog() }
        })
        rootWrap.addView(header)

        rootWrap.addView(View(this).apply {
            setBackgroundColor(theme.withAlpha(theme.outline, 45))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1)
        })

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
            clipToPadding = false
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(theme.dp(16), theme.dp(12), theme.dp(16), theme.dp(24))
        }

        // 1. Переключатель бэкенда ROOT / SHIZUKU
        val modeBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = theme.shape(theme.surface, 22)
            val mp = theme.dp(4); setPadding(mp, mp, mp, mp)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = theme.dp(10) }
        }
        rootModePill = TextView(this).apply {
            text = str.modeRoot; textSize = 13f; typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER
            setPadding(theme.dp(10), theme.dp(10), theme.dp(10), theme.dp(10))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                if (BackendMode.isShizuku(this@MainActivity)) {
                    BackendMode.setShizuku(this@MainActivity, false)
                    updateModeUi(); refreshStatus(); refreshProfilesList()
                }
            }
        }
        shizukuModePill = TextView(this).apply {
            text = str.modeShizuku; textSize = 13f; typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER
            setPadding(theme.dp(10), theme.dp(10), theme.dp(10), theme.dp(10))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                if (!BackendMode.isShizuku(this@MainActivity)) {
                    BackendMode.setShizuku(this@MainActivity, true)
                    if (ShizukuEngine.isShizukuReady()) ShizukuEngine.bindService(this@MainActivity)
                    updateModeUi(); refreshStatus(); refreshProfilesList()
                }
            }
        }
        modeBar.addView(rootModePill); modeBar.addView(shizukuModePill)
        root.addView(modeBar)

        // 2. Переключатель ввода: Клава+Мышь СЛЕВА, Геймпад СПРАВА
        val inputBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = theme.shape(theme.surface, 22)
            val mp = theme.dp(4); setPadding(mp, mp, mp, mp)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = theme.dp(12) }
        }
        kbmModePill = TextView(this).apply {
            text = str.modeKbm; textSize = 13f; typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER
            setPadding(theme.dp(10), theme.dp(9), theme.dp(10), theme.dp(9))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                AppPrefs.setInputMode(this@MainActivity, "kbm")
                ApiClient.setInputMode(this@MainActivity, "kbm") { handler.post { refreshStatus() } }
                updateInputModeUi(); buildGlobalCard(); refreshProfilesList()
            }
        }
        gamepadModePill = TextView(this).apply {
            text = str.modeGamepad; textSize = 13f; typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER
            setPadding(theme.dp(10), theme.dp(9), theme.dp(10), theme.dp(9))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                AppPrefs.setInputMode(this@MainActivity, "gamepad")
                ApiClient.setInputMode(this@MainActivity, "gamepad") { handler.post { refreshStatus() } }
                updateInputModeUi(); buildGlobalCard(); refreshProfilesList()
            }
        }
        inputBar.addView(kbmModePill); inputBar.addView(gamepadModePill)
        root.addView(inputBar)

        // 3. Карточка статуса и управления запуском
        val statusCard = makeCard(theme.surface)
        binStatusTv = TextView(this).apply { text = ""; textSize = 13f; typeface = Typeface.DEFAULT_BOLD; setPadding(0, 0, 0, theme.dp(6)) }
        statusCard.addView(binStatusTv)
        statusTv = TextView(this).apply { text = "..."; setTextColor(theme.onSurfaceVariant); textSize = 13.5f; setPadding(0, 0, 0, theme.dp(12)) }
        statusCard.addView(statusTv)

        rootBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val rRow1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        rRow1.addView(pillBtn(str.startBtn, theme.primary, theme.onPrimary, 1f) {
            logTv.text = "..."
            thread {
                val prep = if (!binaryUpToDate) installBinaryFromAssets(restartIfRunning = false) + " | " else ""
                val out = runCatching {
                    val p = Runtime.getRuntime().exec(arrayOf(
                        "su", "-c",
                        "killall rootmapper >/dev/null 2>&1; sleep 0.2; setsid /data/local/tmp/rootmapper </dev/null >/data/local/tmp/rootmapper.log 2>&1 &"
                    ))
                    "${prep}exit=${p.waitFor()}"
                }.getOrElse { it.toString() }
                handler.postDelayed({
                    ApiClient.setInputMode(this@MainActivity, AppPrefs.getInputMode(this@MainActivity))
                    logTv.text = out; checkBinaryStatus(); refreshStatus(); refreshProfilesList()
                }, 800)
            }
        })
        rRow1.addView(spaceW(8))
        rRow1.addView(pillBtn(str.stopBtn, theme.errorBg, theme.errorFg, 0.55f) {
            thread {
                runCatching { Runtime.getRuntime().exec(arrayOf("su", "-c", "killall rootmapper")).waitFor() }
                handler.postDelayed({ refreshStatus() }, 400)
            }
        })
        rootBox.addView(rRow1)
        rootBox.addView(spaceH(8))
        rootBox.addView(pillBtn(str.updateDaemonBtn, theme.secondaryContainer, theme.onSecondaryContainer, 0f) {
            logTv.text = "..."
            thread {
                val msg = installBinaryFromAssets(restartIfRunning = true)
                handler.postDelayed({ logTv.text = msg; checkBinaryStatus(); refreshStatus() }, 400)
            }
        })
        statusCard.addView(rootBox)

        shizukuBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        shizukuBox.addView(pillBtn(str.shizukuPermBtn, theme.primary, theme.onPrimary, 0f) {
            if (!runCatching { Shizuku.pingBinder() }.getOrDefault(false)) {
                Toast.makeText(this, "Shizuku offline", Toast.LENGTH_SHORT).show()
            } else if (!ShizukuEngine.isShizukuReady()) {
                Shizuku.requestPermission(100)
            } else {
                ShizukuEngine.bindService(this)
                handler.postDelayed({ refreshStatus() }, 500)
            }
        })
        shizukuBox.addView(spaceH(8))
        val sRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        sRow.addView(pillBtn(str.shizukuAccBtn, theme.secondaryContainer, theme.onSecondaryContainer, 1f) {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        })
        sRow.addView(spaceW(8))
        sRow.addView(pillBtn(str.disconnectBtn, theme.errorBg, theme.errorFg, 0.45f) {
            ShizukuEngine.unbindService(); refreshStatus()
        })
        shizukuBox.addView(sRow)
        statusCard.addView(shizukuBox)

        statusCard.addView(spaceH(10))
        val ovRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        ovRow.addView(pillBtn(str.startOverlayBtn, theme.tertiaryContainer, theme.onTertiaryContainer, 1f) {
            if (!Settings.canDrawOverlays(this)) {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            } else {
                startForegroundService(Intent(this, OverlayService::class.java))
                Toast.makeText(this, str.overlayStartedToast, Toast.LENGTH_SHORT).show()
            }
        })
        ovRow.addView(spaceW(8))
        ovRow.addView(pillBtn(str.closeOverlayBtn, theme.surfaceHigh, theme.onSurface, 0.75f) {
            stopService(Intent(this, OverlayService::class.java))
        })
        statusCard.addView(ovRow)

        logTv = TextView(this).apply { text = ""; setTextColor(theme.onSurfaceVariant); textSize = 11.5f; setPadding(0, theme.dp(8), 0, 0) }
        statusCard.addView(logTv)
        root.addView(statusCard)
        root.addView(spaceH(16))

        // 4. Профили (раздельные для Клава+Мышь и Геймпада)
        root.addView(TextView(this).apply {
            text = str.profilesHeader; setTextColor(theme.onSurface); textSize = 18f; typeface = Typeface.DEFAULT_BOLD
            setPadding(theme.dp(4), 0, 0, theme.dp(10))
        })
        root.addView(pillBtn(str.loadConfigBtn, theme.primary, theme.onPrimary, 0f) {
            askTargetAfterPick = true; pendingImportPkg = null; openFilePicker()
        })
        root.addView(spaceH(12))

        globalCard = makeCard(theme.primaryContainer)
        root.addView(globalCard)
        root.addView(spaceH(12))

        root.addView(TextView(this).apply {
            text = str.appConfigsHeader; setTextColor(theme.onSurfaceVariant); textSize = 13f; typeface = Typeface.DEFAULT_BOLD
            setPadding(theme.dp(4), 0, 0, theme.dp(8))
        })
        appListBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(appListBox)

        scroll.addView(root)
        rootWrap.addView(scroll)

        if (Build.VERSION.SDK_INT >= 30) {
            rootWrap.setOnApplyWindowInsetsListener { _, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                header.setPadding(theme.dp(16) + bars.left, bars.top + theme.dp(10), theme.dp(16) + bars.right, theme.dp(10))
                root.setPadding(theme.dp(16) + bars.left, theme.dp(10), theme.dp(16) + bars.right, bars.bottom + theme.dp(24))
                insets
            }
        }

        setContentView(rootWrap)

        if (Build.VERSION.SDK_INT >= 30) {
            window.decorView.post {
                runCatching {
                    val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                    window.insetsController?.setSystemBarsAppearance(if (theme.isDark) 0 else mask, mask)
                }
            }
        }

        updateModeUi()
        updateInputModeUi()
        buildGlobalCard()
        refreshProfilesList()
        if (!BackendMode.isShizuku(this)) thread { checkBinaryStatus() }
    }

    override fun onDestroy() { Shizuku.removeRequestPermissionResultListener(permListener); super.onDestroy() }
    override fun onResume() { super.onResume(); handler.post(pollTask); refreshProfilesList() }
    override fun onPause() { super.onPause(); handler.removeCallbacks(pollTask) }

    private fun showSettingsDialog() {
        val wrap = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; val p = theme.dp(20); setPadding(p, p, p, p) }
        wrap.addView(TextView(this).apply { text = str.settingsTitle; setTextColor(theme.onSurface); textSize = 20f; typeface = Typeface.DEFAULT_BOLD; setPadding(0, 0, 0, theme.dp(14)) })

        val dlg = AlertDialog.Builder(this).setView(ScrollView(this).apply { addView(wrap) }).create()
        dlg.window?.setBackgroundDrawable(theme.shape(theme.surfaceHigh, 26))

        wrap.addView(TextView(this).apply { text = str.themeLabel; setTextColor(theme.onSurfaceVariant); textSize = 12.5f; typeface = Typeface.DEFAULT_BOLD; setPadding(0, 0, 0, theme.dp(6)) })
        val curTheme = AppPrefs.getThemeMode(this)
        val tRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun tBtn(lbl: String, id: String): TextView {
            val active = curTheme == id
            return pillBtn(lbl, if (active) theme.primary else theme.surface, if (active) theme.onPrimary else theme.onSurface, 1f) {
                AppPrefs.setThemeMode(this, id); dlg.dismiss(); recreate()
            }
        }
        tRow.addView(tBtn(str.themeSystem, "system")); tRow.addView(spaceW(6))
        tRow.addView(tBtn(str.themeLight, "light")); tRow.addView(spaceW(6))
        tRow.addView(tBtn(str.themeDark, "dark"))
        wrap.addView(tRow); wrap.addView(spaceH(8))

        val amoledOn = AppPrefs.isAmoled(this)
        wrap.addView(pillBtn("${str.amoledLabel}: ${if (amoledOn) "ON" else "OFF"}", if (amoledOn) theme.primaryContainer else theme.surface, if (amoledOn) theme.onPrimaryContainer else theme.onSurface, 0f) {
            AppPrefs.setAmoled(this, !amoledOn); dlg.dismiss(); recreate()
        })
        wrap.addView(spaceH(16))

        wrap.addView(TextView(this).apply { text = str.langLabel; setTextColor(theme.onSurfaceVariant); textSize = 12.5f; typeface = Typeface.DEFAULT_BOLD; setPadding(0, 0, 0, theme.dp(6)) })
        val curLang = AppPrefs.getLang(this)
        fun lBtn(lbl: String, code: String): TextView {
            val active = curLang == code
            return pillBtn(lbl, if (active) theme.primary else theme.surface, if (active) theme.onPrimary else theme.onSurface, 1f) {
                AppPrefs.setLang(this, code); dlg.dismiss(); recreate()
            }
        }
        val lRow1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        lRow1.addView(lBtn("Русский", "ru")); lRow1.addView(spaceW(6)); lRow1.addView(lBtn("English", "en"))
        wrap.addView(lRow1); wrap.addView(spaceH(6))
        val lRow2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        lRow2.addView(lBtn("Polski", "pl")); lRow2.addView(spaceW(6)); lRow2.addView(lBtn("Deutsch", "de"))
        wrap.addView(lRow2); wrap.addView(spaceH(16))

        wrap.addView(TextView(this).apply { text = str.extraLabel; setTextColor(theme.onSurfaceVariant); textSize = 12.5f; typeface = Typeface.DEFAULT_BOLD; setPadding(0, 0, 0, theme.dp(6)) })
        wrap.addView(pillBtn(str.viewLogBtn, theme.secondaryContainer, theme.onSecondaryContainer, 0f) { showLogDialog() })
        wrap.addView(spaceH(8))
        wrap.addView(pillBtn(str.appInfoBtn, theme.surface, theme.onSurface, 0f) {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        })
        wrap.addView(spaceH(8))
        wrap.addView(pillBtn(str.resetGlobalBtn, theme.errorBg, theme.errorFg, 0f) { resetGlobalConfig(); dlg.dismiss() })
        wrap.addView(spaceH(16))

        wrap.addView(TextView(this).apply { text = str.aboutLabel; setTextColor(theme.onSurfaceVariant); textSize = 12.5f; typeface = Typeface.DEFAULT_BOLD; setPadding(0, 0, 0, theme.dp(4)) })
        val badge = makeCard(theme.tertiaryContainer)
        badge.addView(TextView(this).apply { text = str.testBuildNote; setTextColor(theme.onTertiaryContainer); textSize = 12f })
        wrap.addView(badge); wrap.addView(spaceH(10))
        wrap.addView(TextView(this).apply {
            text = str.versionLine + System.lineSeparator() + str.authorLine
            setTextColor(theme.onSurface); textSize = 12.5f; setPadding(0, 0, 0, theme.dp(10))
        })
        val ghRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        ghRow.addView(pillBtn(str.authorGhBtn, theme.primaryContainer, theme.onPrimaryContainer, 1f) {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/xnstk")))
        })
        ghRow.addView(spaceW(8))
        ghRow.addView(pillBtn(str.projectGhBtn, theme.secondaryContainer, theme.onSecondaryContainer, 1f) {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/xnstk/OpenMapper")))
        })
        wrap.addView(ghRow); wrap.addView(spaceH(12))
        wrap.addView(pillBtn(str.closeWord, theme.primaryContainer, theme.onPrimaryContainer, 0f) { dlg.dismiss() })
        dlg.show()
    }

    private fun showLogDialog() {
        val tv = TextView(this).apply { text = "..."; setTextColor(theme.onSurface); textSize = 11.5f; val p = theme.dp(16); setPadding(p, p, p, p) }
        val dlg = AlertDialog.Builder(this).setView(ScrollView(this).apply { addView(tv) }).create()
        dlg.window?.setBackgroundDrawable(theme.shape(theme.surfaceHigh, 22)); dlg.show()
        thread {
            val txt = runCatching {
                val p = Runtime.getRuntime().exec(arrayOf("su", "-c", "tail -n 60 /data/local/tmp/rootmapper.log 2>/dev/null"))
                val out = p.inputStream.bufferedReader().readText().trim(); p.waitFor()
                if (out.isEmpty()) "(empty)" else out
            }.getOrElse { it.toString() }
            handler.post { tv.text = txt }
        }
    }

    private fun resetGlobalConfig() {
        val m = AppPrefs.getInputMode(this)
        if (BackendMode.isShizuku(this)) {
            File(filesDir, "shizuku_profiles/$m/default.json").delete()
            ShizukuEngine.saveAndApplyProfile(ShizukuEngine.getProfileForPkg(null, m), null, m)
            Toast.makeText(this, str.resetConfirm, Toast.LENGTH_SHORT).show()
            return
        }
        thread {
            runCatching {
                val tmp = File(cacheDir, "def.toml")
                assets.open("default_profile.toml").use { i -> tmp.outputStream().use { o -> i.copyTo(o) } }
                val raw = tmp.readText(); tmp.delete()
                ApiClient.importProfileText(this, raw, null, m) { ok ->
                    handler.post { Toast.makeText(this, if (ok) str.resetConfirm else "Error", Toast.LENGTH_SHORT).show() }
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun openFilePicker() {
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = "*/*" }, 201)
    }

    @Suppress("DEPRECATION")
    private fun exportConfigToFile(pkg: String?, suggestedName: String) {
        val mode = AppPrefs.getInputMode(this)
        ApiClient.getProfileForPkg(this, pkg, mode) { json ->
            handler.post {
                if (json == null) { Toast.makeText(this, "Error", Toast.LENGTH_SHORT).show(); return@post }
                pendingExportJson = json.toString(2)
                val i = Intent(Intent.ACTION_CREATE_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = "application/json"; putExtra(Intent.EXTRA_TITLE, "$suggestedName.json") }
                startActivityForResult(i, 202)
            }
        }
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK || data?.data == null) return
        val uri: Uri = data.data!!
        if (requestCode == 201) {
            val raw = runCatching { contentResolver.openInputStream(uri)?.bufferedReader()?.readText() }.getOrNull()
            if (raw.isNullOrBlank()) return
            if (askTargetAfterPick) showImportTargetDialog(raw) else applyImportedText(raw, pendingImportPkg)
        } else if (requestCode == 202) {
            val txt = pendingExportJson ?: return; pendingExportJson = null
            val ok = runCatching { contentResolver.openOutputStream(uri)?.use { it.write(txt.toByteArray(Charsets.UTF_8)) }; true }.getOrDefault(false)
            Toast.makeText(this, if (ok) "OK" else "Error", Toast.LENGTH_SHORT).show()
        }
    }

    private fun applyImportedText(raw: String, pkg: String?) {
        val mode = AppPrefs.getInputMode(this)
        val parsed = runCatching { SimpleTomlParser.parseToProfileJson(raw) }.getOrNull()
        val desc = parsed?.optString("description", "")?.trim() ?: ""
        if (parsed == null || desc.isEmpty()) {
            ApiClient.importProfileText(this, raw, pkg, mode) { ok ->
                handler.post {
                    Toast.makeText(this, if (ok) "OK" else "Error", Toast.LENGTH_SHORT).show()
                    buildGlobalCard(); refreshProfilesList()
                }
            }
            return
        }
        showDescriptionChoiceDialog(raw, parsed, desc, pkg, mode)
    }

    private fun showDescriptionChoiceDialog(raw: String, json: JSONObject, desc: String, pkg: String?, mode: String) {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; val pd = theme.dp(20); setPadding(pd, pd, pd, pd) }
        box.addView(TextView(this).apply {
            text = str.descTitle; setTextColor(theme.onSurface); textSize = 18f; typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, theme.dp(8))
        })
        val previewCard = makeCard(theme.surface)
        previewCard.addView(TextView(this).apply { text = desc; setTextColor(theme.onSurfaceVariant); textSize = 13f })
        box.addView(previewCard); box.addView(spaceH(10))

        val editBox = EditText(this).apply {
            setText(desc); hint = str.descHint
            setTextColor(theme.onSurface); setHintTextColor(theme.onSurfaceVariant)
            background = theme.shape(theme.surface, 14, theme.outline, 1)
            setPadding(theme.dp(12), theme.dp(10), theme.dp(12), theme.dp(10))
            visibility = View.GONE
        }
        box.addView(editBox); box.addView(spaceH(10))

        val dlg = AlertDialog.Builder(this).setView(ScrollView(this).apply { addView(box) }).create()
        dlg.window?.setBackgroundDrawable(theme.shape(theme.surfaceHigh, 26))

        val applyEditedBtn = pillBtn(str.applyBtn, theme.primary, theme.onPrimary, 0f) {
            json.put("description", editBox.text.toString().trim())
            dlg.dismiss()
            ApiClient.saveProfile(json, pkg, mode) { ok ->
                handler.post { Toast.makeText(this, if (ok) "OK" else "Error", Toast.LENGTH_SHORT).show(); buildGlobalCard(); refreshProfilesList() }
            }
        }
        applyEditedBtn.visibility = View.GONE

        val keepBtn = pillBtn(str.descKeep, theme.primary, theme.onPrimary, 0f) {
            dlg.dismiss()
            ApiClient.importProfileText(this, raw, pkg, mode) { ok ->
                handler.post { Toast.makeText(this, if (ok) "OK" else "Error", Toast.LENGTH_SHORT).show(); buildGlobalCard(); refreshProfilesList() }
            }
        }
        val editBtn = pillBtn(str.descEdit, theme.secondaryContainer, theme.onSecondaryContainer, 0f) {
            editBox.visibility = View.VISIBLE
            applyEditedBtn.visibility = View.VISIBLE
            keepBtn.visibility = View.GONE
        }
        val removeBtn = pillBtn(str.descRemove, theme.errorBg, theme.errorFg, 0f) {
            json.put("description", "")
            dlg.dismiss()
            ApiClient.saveProfile(json, pkg, mode) { ok ->
                handler.post { Toast.makeText(this, if (ok) "OK" else "Error", Toast.LENGTH_SHORT).show(); buildGlobalCard(); refreshProfilesList() }
            }
        }
        box.addView(applyEditedBtn); box.addView(spaceH(8))
        box.addView(keepBtn); box.addView(spaceH(8))
        box.addView(editBtn); box.addView(spaceH(8))
        box.addView(removeBtn)
        dlg.show()
    }

    private fun showImportTargetDialog(raw: String) {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; val p = theme.dp(20); setPadding(p, p, p, p) }
        box.addView(TextView(this).apply { text = str.applyTargetTitle; setTextColor(theme.onSurface); textSize = 18f; typeface = Typeface.DEFAULT_BOLD; setPadding(0, 0, 0, theme.dp(12)) })
        val dlg = AlertDialog.Builder(this).setView(box).create()
        dlg.window?.setBackgroundDrawable(theme.shape(theme.surfaceHigh, 26))
        box.addView(pillBtn(str.applyGlobalBtn, theme.primary, theme.onPrimary, 0f) { dlg.dismiss(); applyImportedText(raw, null) })
        box.addView(spaceH(10))
        box.addView(pillBtn(str.applyAppBtn, theme.secondaryContainer, theme.onSecondaryContainer, 0f) { dlg.dismiss(); showAppPicker { pkg, _ -> applyImportedText(raw, pkg) } })
        dlg.show()
    }

    private fun showAppPicker(onPicked: (String, String) -> Unit) {
        val pm = packageManager
        val allApps = pm.getInstalledApplications(PackageManager.GET_META_DATA)
            .filter { it.packageName != packageName }
            .map { info ->
                val isSys = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                val label = runCatching { pm.getApplicationLabel(info).toString() }.getOrDefault(info.packageName)
                Triple(label, info.packageName, isSys)
            }.sortedBy { it.first.lowercase() }

        var showSystem = false; var query = ""
        val wrap = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; val p = theme.dp(16); setPadding(p, p, p, p) }
        wrap.addView(TextView(this).apply { text = str.pickAppTitle; setTextColor(theme.onSurface); textSize = 18f; typeface = Typeface.DEFAULT_BOLD; setPadding(0, 0, 0, theme.dp(10)) })
        val searchEt = EditText(this).apply {
            hint = str.searchHint; setTextColor(theme.onSurface); setHintTextColor(theme.onSurfaceVariant)
            background = theme.shape(theme.surface, 14, theme.outline, 1); setPadding(theme.dp(12), theme.dp(10), theme.dp(12), theme.dp(10))
        }
        wrap.addView(searchEt); wrap.addView(spaceH(8))
        val sysBtn = TextView(this).apply {
            text = str.showSysOff; setTextColor(theme.onSecondaryContainer); textSize = 12.5f; typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER
            background = theme.ripple(theme.secondaryContainer, 14); setPadding(theme.dp(12), theme.dp(8), theme.dp(12), theme.dp(8))
        }
        wrap.addView(sysBtn); wrap.addView(spaceH(8))
        val scrollList = ScrollView(this).apply { layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, theme.dp(360)) }
        val listCont = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scrollList.addView(listCont); wrap.addView(scrollList)

        val dlg = AlertDialog.Builder(this).setView(wrap).create()
        dlg.window?.setBackgroundDrawable(theme.shape(theme.surfaceHigh, 26))

        fun rebuildList() {
            listCont.removeAllViews()
            val q = query.trim().lowercase()
            val filtered = allApps.filter { (lbl, pkg, isSys) -> (showSystem || !isSys) && (q.isEmpty() || lbl.lowercase().contains(q) || pkg.lowercase().contains(q)) }
            if (filtered.isEmpty()) {
                listCont.addView(TextView(this).apply { text = str.nothingFound; setTextColor(theme.onSurfaceVariant); setPadding(theme.dp(8), theme.dp(12), theme.dp(8), theme.dp(12)) })
                return
            }
            for ((lbl, pkg, isSys) in filtered.take(120)) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; background = theme.ripple(theme.surface, 14)
                    setPadding(theme.dp(10), theme.dp(8), theme.dp(10), theme.dp(8))
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = theme.dp(6) }
                    setOnClickListener { dlg.dismiss(); onPicked(pkg, lbl) }
                }
                val icon = runCatching { pm.getApplicationIcon(pkg) }.getOrNull()
                if (icon != null) row.addView(ImageView(this).apply { setImageDrawable(icon); layoutParams = LinearLayout.LayoutParams(theme.dp(34), theme.dp(34)).apply { marginEnd = theme.dp(10) } })
                val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                col.addView(TextView(this).apply { text = if (isSys) "$lbl ${str.sysTag}" else lbl; setTextColor(theme.onSurface); textSize = 14f; typeface = Typeface.DEFAULT_BOLD })
                col.addView(TextView(this).apply { text = pkg; setTextColor(theme.onSurfaceVariant); textSize = 11f })
                row.addView(col); listCont.addView(row)
            }
        }
        sysBtn.setOnClickListener {
            showSystem = !showSystem; sysBtn.text = if (showSystem) str.showSysOn else str.showSysOff
            sysBtn.background = theme.ripple(if (showSystem) theme.tertiaryContainer else theme.secondaryContainer, 14); rebuildList()
        }
        searchEt.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) { query = s?.toString() ?: ""; rebuildList() }
            override fun afterTextChanged(s: Editable?) {}
        })
        rebuildList(); dlg.show()
    }

    private fun showEditMetaDialog(pkg: String?, mode: String) {
        ApiClient.getProfileForPkg(this, pkg, mode) { json ->
            handler.post {
                val prof = json ?: run { Toast.makeText(this, "Error", Toast.LENGTH_SHORT).show(); return@post }
                val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; val pd = theme.dp(20); setPadding(pd, pd, pd, pd) }
                box.addView(TextView(this).apply {
                    text = if (pkg.isNullOrBlank()) str.globalTitle else pkg.substringAfterLast(".")
                    setTextColor(theme.onSurface); textSize = 18f; typeface = Typeface.DEFAULT_BOLD
                    setPadding(0, 0, 0, theme.dp(10))
                })
                val nameEt = EditText(this).apply {
                    hint = "Название конфига"
                    setText(prof.optString("name", ""))
                    setTextColor(theme.onSurface); setHintTextColor(theme.onSurfaceVariant)
                    background = theme.shape(theme.surface, 14, theme.outline, 1)
                    setPadding(theme.dp(12), theme.dp(10), theme.dp(12), theme.dp(10))
                }
                val descEt = EditText(this).apply {
                    hint = str.descHint
                    setText(prof.optString("description", ""))
                    minLines = 2
                    setTextColor(theme.onSurface); setHintTextColor(theme.onSurfaceVariant)
                    background = theme.shape(theme.surface, 14, theme.outline, 1)
                    setPadding(theme.dp(12), theme.dp(10), theme.dp(12), theme.dp(10))
                }
                box.addView(nameEt); box.addView(spaceH(8)); box.addView(descEt); box.addView(spaceH(12))

                val dlg = AlertDialog.Builder(this).setView(ScrollView(this).apply { addView(box) }).create()
                dlg.window?.setBackgroundDrawable(theme.shape(theme.surfaceHigh, 26))

                box.addView(pillBtn(str.applyBtn, theme.primary, theme.onPrimary, 0f) {
                    prof.put("name", nameEt.text.toString().trim())
                    prof.put("description", descEt.text.toString().trim())
                    dlg.dismiss()
                    ApiClient.saveProfile(prof, pkg, mode) { ok ->
                        handler.post {
                            Toast.makeText(this, if (ok) "OK" else "Error", Toast.LENGTH_SHORT).show()
                            buildGlobalCard(); refreshProfilesList()
                        }
                    }
                })
                box.addView(spaceH(8))
                box.addView(pillBtn(str.descRemove, theme.errorBg, theme.errorFg, 0f) {
                    prof.put("name", nameEt.text.toString().trim())
                    prof.put("description", "")
                    dlg.dismiss()
                    ApiClient.saveProfile(prof, pkg, mode) { ok ->
                        handler.post {
                            Toast.makeText(this, if (ok) "OK" else "Error", Toast.LENGTH_SHORT).show()
                            buildGlobalCard(); refreshProfilesList()
                        }
                    }
                })
                dlg.show()
            }
        }
    }

    private fun buildGlobalCard() {
        val mode = AppPrefs.getInputMode(this)
        val tag = if (mode == "kbm") str.globalKbmTag else str.globalGamepadTag
        globalCard.removeAllViews()

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val infoCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f) }
        val titleTv = TextView(this).apply {
            text = "${str.globalTitle} · $tag"
            setTextColor(theme.onPrimaryContainer); textSize = 14.5f; typeface = Typeface.DEFAULT_BOLD
        }
        val subTv = TextView(this).apply {
            text = str.globalSub; setTextColor(theme.onPrimaryContainer); textSize = 11.5f
        }
        infoCol.addView(titleTv); infoCol.addView(subTv)
        row.addView(infoCol)

        val arrowTv = TextView(this).apply {
            text = "▾"; setTextColor(theme.onPrimaryContainer); textSize = 18f; typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER; visibility = View.GONE
            background = theme.ripple(theme.withAlpha(theme.surface, 90), 14)
            setPadding(theme.dp(10), theme.dp(4), theme.dp(10), theme.dp(4))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = theme.dp(6) }
        }
        row.addView(arrowTv)
        globalCard.addView(row)

        val descTv = TextView(this).apply {
            text = ""; setTextColor(theme.onPrimaryContainer); textSize = 12.5f
            background = theme.shape(theme.withAlpha(theme.surface, 95), 14)
            setPadding(theme.dp(12), theme.dp(8), theme.dp(12), theme.dp(8))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = theme.dp(8) }
        }
        globalCard.addView(descTv); globalCard.addView(spaceH(8))

        val btns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        btns.addView(pillBtn(str.descEdit, theme.withAlpha(theme.surface, 180), theme.onSurface, 1f) { showEditMetaDialog(null, mode) })
        btns.addView(spaceW(8))
        btns.addView(pillBtn(str.exportBtn, theme.surface, theme.onSurface, 1f) { exportConfigToFile(null, "openmapper_$mode") })
        globalCard.addView(btns)

        arrowTv.setOnClickListener {
            val open = descTv.visibility == View.VISIBLE
            descTv.visibility = if (open) View.GONE else View.VISIBLE
            arrowTv.text = if (open) "▾" else "▴"
        }

        ApiClient.getProfileForPkg(this, null, mode) { json ->
            val cname = json?.optString("name", "")?.trim() ?: ""
            val d = json?.optString("description", "")?.trim() ?: ""
            handler.post {
                if (cname.isNotEmpty()) { titleTv.text = "$cname · $tag"; subTv.text = str.globalTitle }
                if (d.isNotEmpty()) { descTv.text = d; arrowTv.visibility = View.VISIBLE }
            }
        }
    }

    private fun refreshProfilesList() {
        val mode = AppPrefs.getInputMode(this)
        ApiClient.listCustomProfilesMeta(this, mode) { items ->
            handler.post {
                appListBox.removeAllViews()
                if (items.isEmpty()) {
                    val emptyCard = makeCard(theme.surface)
                    emptyCard.addView(TextView(this).apply { text = str.noAppConfigs; setTextColor(theme.onSurfaceVariant); textSize = 13f })
                    appListBox.addView(emptyCard)
                    return@post
                }
                val pm = packageManager
                for (meta in items) {
                    val pkg = meta.pkg
                    val cname = meta.name.trim()
                    val desc = meta.description.trim()
                    val card = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL; background = theme.shape(theme.surface, 18)
                        setPadding(theme.dp(12), theme.dp(10), theme.dp(12), theme.dp(10))
                    }
                    val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
                    val icon = runCatching { pm.getApplicationIcon(pkg) }.getOrNull()
                    if (icon != null) top.addView(ImageView(this).apply { setImageDrawable(icon); layoutParams = LinearLayout.LayoutParams(theme.dp(32), theme.dp(32)).apply { marginEnd = theme.dp(10) } })
                    val appLabel = runCatching { pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString() }.getOrDefault(pkg)
                    val infoCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f) }
                    infoCol.addView(TextView(this).apply {
                        text = if (cname.isNotEmpty()) cname else appLabel
                        setTextColor(theme.onSurface); textSize = 14f; typeface = Typeface.DEFAULT_BOLD
                    })
                    infoCol.addView(TextView(this).apply {
                        text = if (cname.isNotEmpty()) "$appLabel · $pkg" else pkg
                        setTextColor(theme.onSurfaceVariant); textSize = 10.5f
                    })
                    top.addView(infoCol)

                    val descBox = TextView(this).apply {
                        text = desc; setTextColor(theme.onSurfaceVariant); textSize = 12f
                        background = theme.shape(theme.surfaceHigh, 12)
                        setPadding(theme.dp(10), theme.dp(8), theme.dp(10), theme.dp(8))
                        visibility = View.GONE
                        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = theme.dp(8) }
                    }
                    if (desc.isNotEmpty()) {
                        val arrow = TextView(this).apply {
                            text = "▾"; setTextColor(theme.primary); textSize = 18f; typeface = Typeface.DEFAULT_BOLD
                            gravity = Gravity.CENTER; minWidth = theme.dp(56)
                            background = theme.ripple(theme.surfaceHigh, 12)
                            setPadding(theme.dp(8), theme.dp(2), theme.dp(8), theme.dp(2))
                        }
                        arrow.setOnClickListener {
                            val open = descBox.visibility == View.VISIBLE
                            descBox.visibility = if (open) View.GONE else View.VISIBLE
                            arrow.text = if (open) "▾" else "▴"
                        }
                        top.addView(arrow)
                    }
                    card.addView(top)
                    if (desc.isNotEmpty()) card.addView(descBox)
                    card.addView(spaceH(8))

                    val btns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                    fun slimBtn(t: String, bg: Int, fg: Int, w: Float, cb: () -> Unit): TextView = TextView(this).apply {
                        text = t; setTextColor(fg); textSize = 11f; typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER
                        background = theme.ripple(bg, 14); setPadding(theme.dp(6), theme.dp(7), theme.dp(6), theme.dp(7))
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, w)
                        setOnClickListener { cb() }
                    }
                    btns.addView(slimBtn(str.descEdit, theme.primaryContainer, theme.onPrimaryContainer, 0.85f) { showEditMetaDialog(pkg, mode) })
                    btns.addView(spaceW(5))
                    btns.addView(slimBtn(str.replaceBtn, theme.secondaryContainer, theme.onSecondaryContainer, 1f) { askTargetAfterPick = false; pendingImportPkg = pkg; openFilePicker() })
                    btns.addView(spaceW(5))
                    btns.addView(slimBtn(str.exportBtn, theme.surfaceHigh, theme.onSurface, 0.9f) { exportConfigToFile(pkg, "${pkg.substringAfterLast(".")}_$mode") })
                    btns.addView(spaceW(5))
                    btns.addView(slimBtn(str.deleteBtn, theme.errorBg, theme.errorFg, 0.85f) { ApiClient.deleteCustomPackage(pkg, mode) { ok -> handler.post { if (ok) refreshProfilesList() } } })
                    card.addView(btns)
                    appListBox.addView(card); appListBox.addView(spaceH(8))
                }
            }
        }
    }

    private fun makeCard(bgColor: Int): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; background = theme.shape(bgColor, 22); val p = theme.dp(16); setPadding(p, p, p, p)
    }

    private fun pillBtn(title: String, bg: Int, fg: Int, weight: Float, onClick: () -> Unit): TextView = TextView(this).apply {
        text = title; setTextColor(fg); textSize = 12.5f; typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER
        background = theme.ripple(bg, 18); setPadding(theme.dp(10), theme.dp(10), theme.dp(10), theme.dp(10))
        layoutParams = if (weight > 0f) LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, weight) else LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        setOnClickListener { onClick() }
    }

    private fun spaceH(dpVal: Int): View = View(this).apply { layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, theme.dp(dpVal)) }
    private fun spaceW(dpVal: Int): View = View(this).apply { layoutParams = LinearLayout.LayoutParams(theme.dp(dpVal), 1) }

    private fun updateInputModeUi() {
        val kbm = AppPrefs.getInputMode(this) == "kbm"
        if (kbm) {
            kbmModePill.background = theme.shape(theme.primaryContainer, 18); kbmModePill.setTextColor(theme.onPrimaryContainer)
            gamepadModePill.background = null; gamepadModePill.setTextColor(theme.onSurfaceVariant)
        } else {
            kbmModePill.background = null; kbmModePill.setTextColor(theme.onSurfaceVariant)
            gamepadModePill.background = theme.shape(theme.primaryContainer, 18); gamepadModePill.setTextColor(theme.onPrimaryContainer)
        }
    }

    private fun updateModeUi() {
        val shizuku = BackendMode.isShizuku(this)
        if (shizuku) {
            rootModePill.background = null; rootModePill.setTextColor(theme.onSurfaceVariant)
            shizukuModePill.background = theme.shape(theme.tertiaryContainer, 18); shizukuModePill.setTextColor(theme.onTertiaryContainer)
            rootBox.visibility = View.GONE; shizukuBox.visibility = View.VISIBLE; binStatusTv.visibility = View.GONE
        } else {
            rootModePill.background = theme.shape(theme.primary, 18); rootModePill.setTextColor(theme.onPrimary)
            shizukuModePill.background = null; shizukuModePill.setTextColor(theme.onSurfaceVariant)
            rootBox.visibility = View.VISIBLE; shizukuBox.visibility = View.GONE; binStatusTv.visibility = View.VISIBLE
            thread { checkBinaryStatus() }
        }
    }

    private fun assetSha256(name: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        assets.open(name).use { inp -> val buf = ByteArray(16384); while (true) { val n = inp.read(buf); if (n <= 0) break; md.update(buf, 0, n) } }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun checkBinaryStatus() {
        val expected = runCatching { assetSha256("rootmapper") }.getOrNull()
        val res = runCatching {
            val p = Runtime.getRuntime().exec(arrayOf("su", "-c", "if [ -x /data/local/tmp/rootmapper ]; then sha256sum /data/local/tmp/rootmapper; else echo MISSING; fi"))
            val out = p.inputStream.bufferedReader().readText().trim(); p.waitFor(); out
        }.getOrElse { "ERR: $it" }
        val installedHash = res.split(" ").firstOrNull()?.trim() ?: ""
        handler.post {
            when {
                expected == null -> { binaryUpToDate = false; binStatusTv.text = str.binNoAsset; binStatusTv.setTextColor(theme.errorFg) }
                res == "MISSING" || installedHash.isEmpty() -> { binaryUpToDate = false; binStatusTv.text = str.binMissing; binStatusTv.setTextColor(theme.primary) }
                res.startsWith("ERR") -> { binaryUpToDate = false; binStatusTv.text = str.binNoSu; binStatusTv.setTextColor(theme.errorFg) }
                installedHash == expected -> { binaryUpToDate = true; binStatusTv.text = "${str.binOk} (${expected.take(8)})"; binStatusTv.setTextColor(theme.okFg) }
                else -> { binaryUpToDate = false; binStatusTv.text = str.binOutdated; binStatusTv.setTextColor(theme.primary) }
            }
        }
    }

    private fun installBinaryFromAssets(restartIfRunning: Boolean): String {
        return runCatching {
            val tmpBin = File(cacheDir, "rootmapper_bin")
            assets.open("rootmapper").use { inp -> tmpBin.outputStream().use { out -> inp.copyTo(out) } }
            val tmpProf = File(cacheDir, "default_profile.toml")
            val hasProf = runCatching { assets.open("default_profile.toml").use { inp -> tmpProf.outputStream().use { out -> inp.copyTo(out) } }; true }.getOrDefault(false)
            val profCmd = if (hasProf) {
                " && if [ ! -f /data/local/tmp/profile.toml ]; then cp ${tmpProf.absolutePath} /data/local/tmp/profile.toml && chmod 644 /data/local/tmp/profile.toml; fi; rm -f ${tmpProf.absolutePath}"
            } else ""
            val wasRunning = if (restartIfRunning) {
                runCatching { Runtime.getRuntime().exec(arrayOf("su", "-c", "pidof rootmapper")).waitFor() == 0 }.getOrDefault(false)
            } else false
            val cmd = "killall rootmapper >/dev/null 2>&1; cp ${tmpBin.absolutePath} /data/local/tmp/rootmapper && chmod 755 /data/local/tmp/rootmapper && rm -f ${tmpBin.absolutePath}$profCmd"
            val p = Runtime.getRuntime().exec(arrayOf("su", "-c", cmd))
            val code = p.waitFor()
            if (code == 0 && wasRunning) {
                Runtime.getRuntime().exec(arrayOf("su", "-c", "sleep 0.2; setsid /data/local/tmp/rootmapper </dev/null >/data/local/tmp/rootmapper.log 2>&1 &")).waitFor()
            }
            if (code == 0) "OK" else "Error $code"
        }.getOrElse { "Error: $it" }
    }

    private fun refreshStatus() {
        if (BackendMode.isShizuku(this)) {
            val ping = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
            val perm = ShizukuEngine.isShizukuReady()
            val inj = ShizukuEngine.injector != null
            val acc = ShizukuAccessibilityService.instance != null
            statusTv.text = "${str.shizukuStatus} [${ShizukuEngine.currentInputMode.uppercase()}]: ${if (ping) "ON" else "OFF"} | Auth: ${if (perm) "OK" else "NO"}\nInjector: ${if (inj) "ONLINE" else "OFFLINE"} | Input: ${if (acc) "ON" else "OFF"}"
            statusTv.setTextColor(if (inj && acc) theme.okFg else theme.onSurfaceVariant)
            return
        }
        ApiClient.getStatus { st ->
            handler.post {
                if (st == null) {
                    statusTv.text = str.daemonOffline
                    statusTv.setTextColor(theme.onSurfaceVariant)
                } else {
                    val devArr = st.optJSONArray("devices")
                    val devStr = if (devArr != null && devArr.length() > 0) (0 until devArr.length()).joinToString(", ") { devArr.optString(it) } else str.noDevices
                    val pkg = st.optString("pkg", "").ifBlank { "-" }
                    val grab = if (st.optBoolean("grab", false)) "ON" else "OFF"
                    val imode = st.optString("input_mode", "gamepad").uppercase()
                    statusTv.text = "${str.daemonOnline} | $imode | Grab: $grab\n${str.devicesLabel}: $devStr\n${str.windowLabel}: $pkg"
                    statusTv.setTextColor(theme.okFg)
                }
            }
        }
    }
}
