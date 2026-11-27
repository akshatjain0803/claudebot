package com.akshat.claudebot

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/** Checks GitHub Releases for a newer build (tags are v<versionCode>). */
object Updater {
    data class Info(val code: Int, val name: String, val url: String, val notes: String)

    fun check(client: OkHttpClient, repo: String, currentCode: Int): Info? {
        val req = Request.Builder()
            .url("https://api.github.com/repos/$repo/releases/latest")
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "ClaudeBot-App")
            .build()
        return try {
            client.newCall(req).execute().use { r ->
                if (!r.isSuccessful) return null
                val o = JSONObject(r.body?.string() ?: return null)
                val code = o.optString("tag_name").removePrefix("v").toIntOrNull() ?: return null
                if (code <= currentCode) return null
                var url = o.optString("html_url")
                val assets = o.optJSONArray("assets")
                if (assets != null) {
                    for (i in 0 until assets.length()) {
                        val a = assets.getJSONObject(i)
                        if (a.optString("name").endsWith(".apk")) {
                            url = a.optString("browser_download_url")
                            break
                        }
                    }
                }
                Info(code, o.optString("name", "v$code"), url, o.optString("body"))
            }
        } catch (e: Exception) {
            null
        }
    }
}
