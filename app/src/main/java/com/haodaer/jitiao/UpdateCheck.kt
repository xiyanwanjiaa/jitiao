package com.haodaer.jitiao

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.net.HttpURLConnection
import java.net.URL

/**
 * 更新渠道（照极播/极清定版口径）：启动时静默查一次 GitHub
 * Releases 订阅（releases.atom）。真有新版才在设置「关于 · 极系列」
 * 提一行，点它跳浏览器去发布页下载——不弹窗、不挂红点、不强制、
 * 不自动下载。任何失败（离线/超时/解析不了）一律吞掉：不提示、
 * 不报错、不改状态，坏网络绝不误报新版。
 *
 * 版本比较按数字段逐段比（0.3.10 > 0.3.9），不按字符串。
 * 「忽略这个版本」记下该 tag，该版不再提，更新的版本重新出声。
 *
 * 联网面：启动时连一次 GitHub 查发布页，不带任何标识、不上传
 * 任何东西；除此之外极调只有用户点「一键反馈」发送时才联网。
 * 状态存独立 SharedPreferences（jitiao_update），不进备份。
 */
object UpdateCheck {
    private const val FEED_URL =
        "https://github.com/xiyanwanjiaa/jitiao/releases.atom"
    const val REPO_URL = "https://github.com/xiyanwanjiaa/jitiao"
    private const val PREF = "jitiao_update"
    private const val KEY_TAG = "latest_tag"
    private const val KEY_TITLE = "latest_title"
    private const val KEY_IGNORED = "ignored_tag"

    private val running = java.util.concurrent.atomic.AtomicBoolean(false)

    fun releaseUrl(tag: String): String =
        "$REPO_URL/releases/tag/" +
            java.net.URLEncoder.encode(tag, "UTF-8").replace("+", "%20")

    fun checkAtStartup(context: Context) {
        if (!running.compareAndSet(false, true)) return
        val appContext = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val conn = URL(FEED_URL).openConnection() as HttpURLConnection
                conn.connectTimeout = 8_000
                conn.readTimeout = 8_000
                conn.instanceFollowRedirects = true
                conn.setRequestProperty("User-Agent", "Jitiao-UpdateCheck")
                // 限量读：坏订阅/恶意响应撑不爆内存。
                val text = conn.inputStream.use { input ->
                    val buf = ByteArray(256 * 1024)
                    var total = 0
                    while (total < buf.size) {
                        val n = input.read(buf, total, buf.size - total)
                        if (n < 0) break
                        total += n
                    }
                    String(buf, 0, total, Charsets.UTF_8)
                }
                conn.disconnect()
                val parsed = parseLatest(text)
                if (parsed != null) {
                    appContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                        .edit()
                        .putString(KEY_TAG, parsed.first)
                        .putString(KEY_TITLE, parsed.second)
                        .apply()
                }
            } catch (_: Exception) {
                // 静默是设计——见类注释。
            } finally {
                running.set(false)
            }
        }
    }

    /** 上次成功查到的最新 (tag, 标题)，没查到过为 null。 */
    fun latestFound(context: Context): Pair<String, String>? {
        val p = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val tag = p.getString(KEY_TAG, null)?.takeIf { it.isNotEmpty() } ?: return null
        return tag to (p.getString(KEY_TITLE, null)?.takeIf { it.isNotEmpty() } ?: tag)
    }

    fun ignoredTag(context: Context): String? =
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .getString(KEY_IGNORED, null)

    fun setIgnoredTag(context: Context, tag: String) {
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .edit().putString(KEY_IGNORED, tag).apply()
    }

    /** atom 订阅里最新一条的 (tag, 标题)；条目新→旧，tag 取自
     * 条目的发布页链接。没有发布条目返回 null。 */
    fun parseLatest(atom: String): Pair<String, String>? {
        val entryStart = atom.indexOf("<entry>")
        if (entryStart < 0) return null
        val entry = atom.substring(entryStart)
        val tagMarker = "/releases/tag/"
        val tagAt = entry.indexOf(tagMarker)
        if (tagAt < 0) return null
        val tagStart = tagAt + tagMarker.length
        val tagEnd = entry.indexOf('"', tagStart)
        if (tagEnd <= tagStart) return null
        val tag = entry.substring(tagStart, tagEnd).trim()
        if (tag.isEmpty()) return null
        val titleAt = entry.indexOf("<title>")
        val title = if (titleAt >= 0) {
            val tEnd = entry.indexOf("</title>", titleAt)
            if (tEnd > titleAt) {
                entry.substring(titleAt + "<title>".length, tEnd)
                    .replace("&amp;", "&").trim()
            } else tag
        } else tag
        return tag to title.ifEmpty { tag }
    }

    /** 数字段：去前导 v，按点切，每段取开头数字。 */
    fun segments(version: String): List<Int> {
        val v = version.trim().removePrefix("v").removePrefix("V")
        return v.split('.').map { seg ->
            seg.takeWhile { it.isDigit() }.toIntOrNull() ?: 0
        }
    }

    /** remote 是否严格新于 local（逐段比，缺段算 0）。 */
    fun isNewer(remote: String, local: String): Boolean {
        val r = segments(remote)
        val l = segments(local)
        for (i in 0 until maxOf(r.size, l.size)) {
            val rv = r.getOrElse(i) { 0 }
            val lv = l.getOrElse(i) { 0 }
            if (rv != lv) return rv > lv
        }
        return false
    }
}
