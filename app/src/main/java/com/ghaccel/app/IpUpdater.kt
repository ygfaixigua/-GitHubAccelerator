package com.ghaccel.app

import android.content.Context
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/**
 * GitHub 加速节点（域名 -> IP）管理：
 * 1. 内置兜底静态表；
 * 2. 启动/手动时通过阿里 DoH（https://dns.alidns.com，国内可直连）批量刷新；
 * 3. VPN 运行中对命中 GitHub 后缀但不在缓存里的域名做按需解析并缓存。
 */
object IpUpdater {

    /** 启动时预取的核心域名 */
    val PREFETCH_DOMAINS = listOf(
        "github.com",
        "api.github.com",
        "codeload.github.com",
        "raw.githubusercontent.com",
        "gist.github.com",
        "gist.githubusercontent.com",
        "objects.githubusercontent.com",
        "avatars.githubusercontent.com",
        "github.githubassets.com"
    )

    /** 命中这些后缀的任意子域都会走按需 DoH 解析（如 xxx.github.io 用户主页） */
    private val GITHUB_SUFFIXES = listOf(
        ".github.com", ".githubusercontent.com",
        ".github.io", ".githubassets.com", ".github.dev"
    )

    private const val PREFS = "accel"
    private const val KEY_MAP = "ipmap"
    private const val KEY_TIME = "updtime"

    private val cache = ConcurrentHashMap<String, String>()

    // ---------- 兜底静态表（联网刷新后会覆盖） ----------
    private val FALLBACK = mapOf(
        "github.com" to "20.205.243.166",
        "api.github.com" to "20.205.243.168",
        "codeload.github.com" to "140.82.112.10",
        "raw.githubusercontent.com" to "185.199.108.133",
        "gist.github.com" to "140.82.112.4",
        "gist.githubusercontent.com" to "185.199.108.133",
        "objects.githubusercontent.com" to "185.199.108.133",
        "avatars.githubusercontent.com" to "185.199.108.133",
        "github.githubassets.com" to "185.199.108.153"
    )

    fun matchesGithub(domain: String): Boolean =
        GITHUB_SUFFIXES.any { domain.endsWith(it) } ||
            PREFETCH_DOMAINS.contains(domain)

    /** 查缓存（含兜底表），未命中返回 null */
    fun lookup(domain: String): String? =
        cache[domain] ?: FALLBACK[domain]

    /** 按需 DoH 解析并写入缓存；失败返回 null */
    fun resolveAndCache(domain: String): String? {
        val ip = dohResolve(domain)
        if (ip != null) cache[domain] = ip
        return ip
    }

    /** 批量刷新预取域名，返回成功的映射数 */
    fun fetchAll(context: Context): Map<String, String> {
        val result = HashMap<String, String>()
        for (d in PREFETCH_DOMAINS) {
            val ip = dohResolve(d)
            if (ip != null) {
                result[d] = ip
                cache[d] = ip
            }
        }
        if (result.isNotEmpty()) {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            prefs.edit()
                .putString(KEY_MAP, JSONObject(result as Map<Any?, Any?>).toString())
                .putLong(KEY_TIME, System.currentTimeMillis())
                .apply()
        }
        return result
    }

    /** 从本地缓存装载（App 重启后不必重新联网） */
    fun loadCached(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_MAP, null) ?: return
        try {
            val obj = JSONObject(raw)
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = obj.optString(k)
                if (isValidIp(v)) cache[k] = v
            }
        } catch (_: Exception) {
        }
    }

    fun lastUpdateTime(context: Context): Long =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(KEY_TIME, 0L)

    fun allMappings(context: Context): Map<String, String> {
        val m = HashMap<String, String>()
        loadCachedOnce(context)
        for (d in PREFETCH_DOMAINS) {
            lookup(d)?.let { m[d] = it }
        }
        return m
    }

    @Volatile private var cachedLoaded = false
    private fun loadCachedOnce(context: Context) {
        if (!cachedLoaded) {
            synchronized(this) {
                if (!cachedLoaded) {
                    loadCached(context)
                    cachedLoaded = true
                }
            }
        }
    }

    // ---------- DoH ----------
    private fun dohResolve(domain: String): String? {
        return try {
            val url = URL("https://dns.alidns.com/resolve?name=$domain&type=A")
            val conn = url.openConnection() as HttpURLConnection
            conn.connectTimeout = 5000
            conn.readTimeout = 5000
            conn.setRequestProperty("accept", "application/dns-json")
            conn.requestMethod = "GET"
            val code = conn.responseCode
            if (code != 200) { conn.disconnect(); return null }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()
            val obj = JSONObject(body)
            val answers = obj.optJSONArray("Answer") ?: return null
            for (i in 0 until answers.length()) {
                val a = answers.getJSONObject(i)
                if (a.optInt("type") == 1) {
                    val data = a.optString("data")
                    if (isValidIp(data)) return data
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    /** 过滤明显无效/被污染的记录 */
    private fun isValidIp(ip: String?): Boolean {
        if (ip == null) return false
        if (!Regex("^(\\d{1,3}\\.){3}\\d{1,3}$").matches(ip)) return false
        val p = ip.split(".")
        if (p.any { it.toInt() > 255 }) return false
        if (p[0] in listOf("0", "10", "127", "169", "172", "192", "224", "225", "226", "227", "228", "229", "230", "231", "232", "233", "234", "235", "236", "237", "238", "239", "240", "241", "242", "243", "244", "245", "246", "247", "248", "249", "250", "251", "252", "253", "254", "255")) return false
        if (p[0] == "100" && p[1].toInt() in 64..127) return false
        return true
    }
}
