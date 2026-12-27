package com.rootmapper.overlay

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

data class ProfileMeta(val pkg: String, val name: String, val description: String)

object BackendMode {
    private const val PREF = "rm_prefs"
    private const val KEY = "use_shizuku"
    @Volatile var cachedShizuku = true

    fun init(ctx: Context) {
        cachedShizuku = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getBoolean(KEY, true)
    }

    fun isShizuku(ctx: Context): Boolean {
        init(ctx)
        return cachedShizuku
    }

    fun setShizuku(ctx: Context, shizuku: Boolean) {
        cachedShizuku = shizuku
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putBoolean(KEY, shizuku).apply()
    }
}

object ApiClient {
    private const val BASE = "http://127.0.0.1:28420"

    private fun request(method: String, path: String, body: String? = null): Pair<Int, String> {
        val conn = (URL("$BASE$path").openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 1000
            readTimeout = 1500
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
        }
        return try {
            if (body != null) conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            code to (stream?.bufferedReader()?.readText() ?: "")
        } finally {
            conn.disconnect()
        }
    }

    fun setInputMode(ctx: Context, mode: String, cb: (() -> Unit)? = null) {
        if (BackendMode.isShizuku(ctx)) {
            ShizukuEngine.setInputMode(mode)
            cb?.invoke()
            return
        }
        thread {
            val path = if (mode == "kbm") "/input_mode/kbm" else "/input_mode/gamepad"
            try { request("POST", path) } catch (_: Exception) {}
            cb?.invoke()
        }
    }

    fun getStatus(cb: (JSONObject?) -> Unit) {
        if (BackendMode.cachedShizuku) {
            cb(if (ShizukuEngine.injector != null) ShizukuEngine.getStatusJson() else null)
            return
        }
        thread {
            val res = try {
                val (c, t) = request("GET", "/status")
                if (c == 200) JSONObject(t) else null
            } catch (_: Exception) { null }
            cb(res)
        }
    }

    fun getCursorSync(): JSONObject? {
        if (BackendMode.cachedShizuku) return ShizukuEngine.getCursorJson()
        return try {
            val (c, t) = request("GET", "/cursor")
            if (c == 200) JSONObject(t) else null
        } catch (_: Exception) { null }
    }

    fun getProfile(cb: (JSONObject?) -> Unit) {
        if (BackendMode.cachedShizuku) {
            cb(ShizukuEngine.getProfileCopy())
            return
        }
        thread {
            val res = try {
                val (c, t) = request("GET", "/profile")
                if (c == 200) JSONObject(t) else null
            } catch (_: Exception) { null }
            cb(res)
        }
    }

    fun getProfileForPkg(ctx: Context, pkg: String?, mode: String = AppPrefs.getInputMode(ctx), cb: (JSONObject?) -> Unit) {
        if (BackendMode.cachedShizuku) {
            ShizukuEngine.init(ctx)
            cb(ShizukuEngine.getProfileForPkg(pkg, mode))
            return
        }
        thread {
            val path = if (!pkg.isNullOrBlank()) "/profile?mode=$mode&pkg=$pkg" else "/profile?mode=$mode"
            val apiRes = try {
                val (c, t) = request("GET", path)
                if (c == 200) JSONObject(t)
                else if (c == 404 && !pkg.isNullOrBlank()) {
                    val (c2, t2) = request("GET", "/profile?mode=$mode")
                    if (c2 == 200) JSONObject(t2) else null
                } else null
            } catch (_: Exception) { null }
            if (apiRes != null) { cb(apiRes); return@thread }
            val suRes = runCatching {
                val file = if (!pkg.isNullOrBlank()) {
                    "/data/local/tmp/profiles/$mode/$pkg.toml"
                } else {
                    if (mode == "kbm") "/data/local/tmp/profile_kbm.toml" else "/data/local/tmp/profile.toml"
                }
                val p = Runtime.getRuntime().exec(arrayOf("su", "-c", "cat $file 2>/dev/null"))
                val txt = p.inputStream.bufferedReader().readText()
                p.waitFor()
                if (txt.isNotBlank()) SimpleTomlParser.parseToProfileJson(txt) else null
            }.getOrNull()
            cb(suRes)
        }
    }

    fun saveProfile(profile: JSONObject, pkg: String?, mode: String = "gamepad", cb: (Boolean) -> Unit) {
        if (BackendMode.cachedShizuku) {
            cb(ShizukuEngine.saveAndApplyProfile(profile, pkg, mode))
            return
        }
        thread {
            val path = if (!pkg.isNullOrBlank()) "/profile?mode=$mode&pkg=$pkg" else "/profile?mode=$mode&global=1"
            val ok = try {
                val (c, _) = request("POST", path, profile.toString())
                c == 200
            } catch (_: Exception) { false }
            cb(ok)
        }
    }

    fun importProfileText(ctx: Context, rawText: String, pkg: String?, mode: String = AppPrefs.getInputMode(ctx), cb: (Boolean) -> Unit) {
        val json = runCatching { SimpleTomlParser.parseToProfileJson(rawText) }.getOrNull()
        if (json == null) { cb(false); return }
        val gen = json.optJSONObject("general") ?: JSONObject().also { json.put("general", it) }
        gen.put("input_mode", mode)

        if (BackendMode.cachedShizuku) {
            ShizukuEngine.init(ctx)
            cb(ShizukuEngine.saveAndApplyProfile(json, pkg, mode))
            return
        }
        thread {
            val path = if (!pkg.isNullOrBlank()) "/profile?mode=$mode&pkg=$pkg" else "/profile?mode=$mode&global=1"
            val okApi = try {
                val (c, _) = request("POST", path, json.toString())
                c == 200
            } catch (_: Exception) { false }
            if (okApi) { cb(true); return@thread }
            if (!rawText.trim().startsWith("{")) {
                val okSu = runCatching {
                    val tmp = File(ctx.cacheDir, "import_prof.toml")
                    tmp.writeText(rawText)
                    val dst = if (!pkg.isNullOrBlank()) {
                        "/data/local/tmp/profiles/$mode/$pkg.toml"
                    } else {
                        if (mode == "kbm") "/data/local/tmp/profile_kbm.toml" else "/data/local/tmp/profile.toml"
                    }
                    val p = Runtime.getRuntime().exec(arrayOf(
                        "su", "-c", "mkdir -p /data/local/tmp/profiles/$mode && cp ${tmp.absolutePath} $dst && chmod 644 $dst && rm -f ${tmp.absolutePath}"
                    ))
                    p.waitFor() == 0
                }.getOrDefault(false)
                cb(okSu)
            } else { cb(false) }
        }
    }


    fun listCustomProfilesMeta(ctx: Context, mode: String = AppPrefs.getInputMode(ctx), cb: (List<ProfileMeta>) -> Unit) {
        if (BackendMode.cachedShizuku) {
            ShizukuEngine.init(ctx)
            cb(ShizukuEngine.listCustomProfilesMeta(mode))
            return
        }
        thread {
            val apiRes = try {
                val (c, t) = request("GET", "/profiles_meta?mode=$mode")
                if (c == 200) {
                    val arr = JSONArray(t)
                    (0 until arr.length()).map { i ->
                        val o = arr.getJSONObject(i)
                        ProfileMeta(
                            o.optString("pkg"),
                            o.optString("name", ""),
                            o.optString("description", "")
                        )
                    }
                } else null
            } catch (_: Exception) { null }
            if (apiRes != null) { cb(apiRes); return@thread }
            listCustomPackages(ctx, mode) { pkgs ->
                cb(pkgs.map { ProfileMeta(it, "", "") })
            }
        }
    }

    fun listCustomPackages(ctx: Context, mode: String = AppPrefs.getInputMode(ctx), cb: (List<String>) -> Unit) {
        if (BackendMode.cachedShizuku) {
            ShizukuEngine.init(ctx)
            cb(ShizukuEngine.listCustomPackages(mode))
            return
        }
        thread {
            val apiList = try {
                val (c, t) = request("GET", "/profiles?mode=$mode")
                if (c == 200) {
                    val arr = JSONArray(t)
                    (0 until arr.length()).map { arr.getString(it) }
                } else null
            } catch (_: Exception) { null }
            if (apiList != null) { cb(apiList); return@thread }

            val suList = runCatching {
                val cmd = if (mode == "gamepad") {
                    "ls /data/local/tmp/profiles/gamepad 2>/dev/null; ls -p /data/local/tmp/profiles 2>/dev/null | grep -v /"
                } else {
                    "ls /data/local/tmp/profiles/kbm 2>/dev/null"
                }
                val p = Runtime.getRuntime().exec(arrayOf("su", "-c", cmd))
                val txt = p.inputStream.bufferedReader().readText()
                p.waitFor()
                txt.lines().map { it.trim() }.filter { it.endsWith(".toml") }.map { it.removeSuffix(".toml") }.distinct().sorted()
            }.getOrDefault(emptyList())
            cb(suList)
        }
    }

    fun deleteCustomPackage(pkg: String, mode: String, cb: (Boolean) -> Unit) {
        if (BackendMode.cachedShizuku) {
            cb(ShizukuEngine.deleteProfileForPkg(pkg, mode))
            return
        }
        thread {
            val okApi = try {
                val (c, _) = request("DELETE", "/profile?mode=$mode&pkg=$pkg")
                c == 200
            } catch (_: Exception) { false }
            if (okApi) { cb(true); return@thread }
            val okSu = runCatching {
                val extra = if (mode == "gamepad") " /data/local/tmp/profiles/$pkg.toml" else ""
                val p = Runtime.getRuntime().exec(arrayOf("su", "-c", "rm -f /data/local/tmp/profiles/$mode/$pkg.toml$extra"))
                p.waitFor() == 0
            }.getOrDefault(false)
            cb(okSu)
        }
    }

    fun getLastInput(cb: (Pair<String, Long>?) -> Unit) {
        if (BackendMode.cachedShizuku) {
            cb(ShizukuEngine.lastInputName to ShizukuEngine.lastInputSeq)
            return
        }
        thread {
            val res = try {
                val (c, t) = request("GET", "/last_input")
                if (c == 200) {
                    val j = JSONObject(t)
                    j.optString("name", "") to j.optLong("seq", 0L)
                } else null
            } catch (_: Exception) { null }
            cb(res)
        }
    }

    fun setEditorMode(on: Boolean, cb: (() -> Unit)? = null) {
        if (BackendMode.cachedShizuku) {
            ShizukuEngine.updateEditorMode(on)
            cb?.invoke()
            return
        }
        thread {
            try { request("POST", if (on) "/editor/on" else "/editor/off") } catch (_: Exception) {}
            cb?.invoke()
        }
    }
}
