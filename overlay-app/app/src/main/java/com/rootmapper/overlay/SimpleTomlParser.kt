package com.rootmapper.overlay

import org.json.JSONArray
import org.json.JSONObject

object SimpleTomlParser {
    fun parseToProfileJson(raw: String): JSONObject {
        val trimmed = raw.trim()
        if (trimmed.startsWith("{")) {
            return JSONObject(trimmed)
        }
        val root = JSONObject()
        var curObj: JSONObject = root
        var curStepParent: JSONObject? = null

        for (rawLine in trimmed.lines()) {
            val line = stripComment(rawLine).trim()
            if (line.isEmpty()) continue

            if (line.startsWith("[[") && line.endsWith("]]")) {
                val arrName = line.substring(2, line.length - 2).trim()
                if (arrName == "macros.steps" && curStepParent != null) {
                    val steps = curStepParent.optJSONArray("steps") ?: JSONArray().also { curStepParent!!.put("steps", it) }
                    curObj = JSONObject().also { steps.put(it) }
                } else {
                    val arr = root.optJSONArray(arrName) ?: JSONArray().also { root.put(arrName, it) }
                    curObj = JSONObject().also { arr.put(it) }
                    curStepParent = if (arrName == "macros") curObj else null
                }
                continue
            }

            if (line.startsWith("[") && line.endsWith("]")) {
                val sec = line.substring(1, line.length - 1).trim()
                curObj = root.optJSONObject(sec) ?: JSONObject().also { root.put(sec, it) }
                curStepParent = null
                continue
            }

            val eq = line.indexOf("=")
            if (eq > 0) {
                val k = line.substring(0, eq).trim()
                val v = line.substring(eq + 1).trim()
                curObj.put(k, parseValue(v))
            }
        }
        return root
    }

    private fun stripComment(line: String): String {
        var inQ = false
        for (i in line.indices) {
            val c = line[i]
            if (c == "\""[0]) inQ = !inQ
            if (c == "#"[0] && !inQ) return line.substring(0, i)
        }
        return line
    }

    private fun parseValue(v: String): Any {
        if (v.startsWith("\"") && v.endsWith("\"") && v.length >= 2) {
            return v.substring(1, v.length - 1)
        }
        if (v == "true") return true
        if (v == "false") return false
        if (v.startsWith("[") && v.endsWith("]")) {
            return parseArray(v.substring(1, v.length - 1))
        }
        return if (v.contains(".")) v.toDoubleOrNull() ?: v else v.toLongOrNull() ?: v
    }

    private fun parseArray(inner: String): JSONArray {
        val arr = JSONArray()
        var depth = 0
        var inQ = false
        var start = 0
        for (i in inner.indices) {
            val c = inner[i]
            if (c == "\""[0]) inQ = !inQ
            if (!inQ) {
                if (c == "["[0]) depth++
                else if (c == "]"[0]) depth--
                else if (c == ","[0] && depth == 0) {
                    val tok = inner.substring(start, i).trim()
                    if (tok.isNotEmpty()) arr.put(parseValue(tok))
                    start = i + 1
                }
            }
        }
        val last = inner.substring(start).trim()
        if (last.isNotEmpty()) arr.put(parseValue(last))
        return arr
    }
}
