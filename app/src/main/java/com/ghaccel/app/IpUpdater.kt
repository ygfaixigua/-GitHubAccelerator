package com.ghaccel.app

import android.content.Context
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * GitHub 加速节点（域名 -> IP）管理：
 * 1. 内置兜底静态表；
 * 2. 刷新时先 DoH 拿基准 IP，再对候选 IP 池逐个做 TCP 443 测速，选实际最快的；
 * 3. VPN 运行中对命中 GitHub 后缀但不在缓存里的域名做按需解析+测速并缓存。
 */
object IpUpdater {

    private val probePool = Executors.newFixedThreadPool(8)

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

    /** 按需解析（DoH + 测速选优）并写入缓存；失败返回 null */
    fun resolveAndCache(domain: String): String? {
        val doh = dohResolve(domain)
        val best = probeBest(domain, doh)
        val ip = best?.first ?: doh
        if (ip != null) cache[domain] = ip
        return ip
    }

    /** 批量刷新预取域名：DoH 拿基准 -> 候选池测速选最快，返回成功的映射数 */
    fun fetchAll(context: Context): Map<String, String> {
        val result = HashMap<String, String>()
        for (d in PREFETCH_DOMAINS) {
            val doh = dohResolve(d)
            val best = probeBest(d, doh)
            val ip = best?.first ?: doh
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

    // ---------- 候选池 + TCP 测速 ----------

    /** 按域名类别生成候选 IP 池（已知 Fastly / 微软边缘段 + DoH 基准 IP） */
    private fun candidates(domain: String, dohIp: String?): List<String> {
        val set = LinkedHashSet<String>()
        dohIp?.let { set.add(it) }
        when {
            domain.endsWith("githubusercontent.com") ->
                set.addAll(listOf("185.199.108.133", "185.199.109.133", "185.199.110.133", "185.199.111.133"))
            domain.endsWith("githubassets.com") || domain.endsWith(".github.io") ->
                set.addAll(listOf("185.199.108.153", "185.199.109.153", "185.199.110.153", "185.199.111.153"))
            domain == "api.github.com" ->
                set.addAll(listOf("140.82.112.6", "140.82.113.6", "140.82.114.6", "140.82.116.6", "20.205.243.168"))
            domain == "codeload.github.com" ->
                set.addAll(listOf("140.82.112.10", "140.82.113.10", "140.82.114.10", "140.82.116.10"))
            domain == "github.com" || domain == "gist.github.com" ->
                set.addAll(listOf(
                    "140.82.112.3", "140.82.112.4", "140.82.113.3", "140.82.113.4",
                    "140.82.114.3", "140.82.114.4", "140.82.116.3", "140.82.116.4", "20.205.243.166"))
        }
        return set.filter { isValidIp(it) }
    }

    /** 测试某 IP 的 TCP 443 连接耗时，失败返回 null */
    private fun probeIp(ip: String, timeoutMs: Int = 900): Long? = try {
        val addr = InetAddress.getByName(ip)   // 字面量 IP，不触发 DNS
        val start = System.nanoTime()
        Socket().use { it.connect(InetSocketAddress(addr, 443), timeoutMs) }
        (System.nanoTime() - start) / 1_000_000
    } catch (_: Exception) {
        null
    }

    /** 对候选池并发测速，返回 (最快IP, 耗时ms)；全部不通返回 null */
    private fun probeBest(domain: String, dohIp: String?): Pair<String, Long>? {
        val cands = candidates(domain, dohIp)
        if (cands.isEmpty()) return null
        val futures = cands.map { ip ->
            probePool.submit(Callable { ip to probeIp(ip) })
        }
        val results = futures.mapNotNull { f ->
            try { f.get(4, TimeUnit.SECONDS) } catch (_: Exception) { null }
        }.filter { it.second != null }
        return results.minByOrNull { it.second!! }?.let { it.first to it.second!! }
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
