package com.ghaccel.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.app.NotificationCompat
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.Executors

/**
 * 核心服务：建立一个只路由假 DNS 地址（10.111.222.3/32）的 VPN 隧道，
 * 系统所有 DNS 查询进入隧道后：
 *  - GitHub 相关域名 -> 回答当前最快节点 IP（本地直接连接，不经任何代理）
 *  - 其他域名        -> 通过受保护的 UDP socket 转发给上游 DNS（223.5.5.5）
 * 除 DNS 外的其他流量完全不经过本应用。
 */
class GhVpnService : VpnService() {

    companion object {
        const val ACTION_STATE = "com.ghaccel.app.VPN_STATE"
        const val ACTION_STOP = "com.ghaccel.app.VPN_STOP"
        const val EXTRA_RUNNING = "running"
        private const val TAG = "GhVpnService"
        private const val CHANNEL_ID = "accel_vpn"
        private const val NOTI_ID = 1

        @Volatile
        var isRunning = false
            private set
    }

    private var tun: ParcelFileDescriptor? = null
    private var readThread: Thread? = null
    private var pool: java.util.concurrent.ExecutorService = newPool()
    private val outputLock = Any()
    private val handler = Handler(Looper.getMainLooper())
    private var upstreamDns: InetAddress? = null

    private fun newPool() = Executors.newCachedThreadPool()

    private val refreshTask = object : Runnable {
        override fun run() {
            if (!isRunning) return
            Thread { IpUpdater.fetchAll(applicationContext) }.start()
            handler.postDelayed(this, 6 * 60 * 60 * 1000L) // 每 6 小时自动刷新
        }
    }

    override fun onCreate() {
        super.onCreate()
        upstreamDns = InetAddress.getByName("223.5.5.5")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopVpn()
            stopSelf()
            return START_NOT_STICKY
        }
        startVpn()
        return START_STICKY
    }

    override fun onRevoke() {
        stopVpn()
        stopSelf()
    }

    override fun onDestroy() {
        stopVpn()
        super.onDestroy()
    }

    private fun startVpn() {
        if (tun != null) return
        val fd = Builder()
            .setSession("GitHub 加速器")
            .setMtu(1500)
            .addAddress("10.111.222.1", 32)
            .addDnsServer(Dns.FAKE_DNS_IP)
            .addRoute(Dns.FAKE_DNS_IP, 32)   // 只把假 DNS 的流量引入隧道
            .establish()
        if (fd == null) {
            Log.e(TAG, "establish() 失败：无法建立 VPN 隧道")
            stopSelf()
            return
        }
        tun = fd
        isRunning = true
        startAsForeground()
        IpUpdater.loadCached(applicationContext)
        Thread { IpUpdater.fetchAll(applicationContext) }.start()
        handler.postDelayed(refreshTask, 6 * 60 * 60 * 1000L)

        readThread = Thread {
            readLoop(fd)
        }.also { it.start() }
        broadcastState()
    }

    private fun readLoop(fd: ParcelFileDescriptor) {
        val input = FileInputStream(fd.fileDescriptor)
        val output = FileOutputStream(fd.fileDescriptor)
        val buf = ByteArray(65535)
        try {
            while (isRunning) {
                val n = input.read(buf)
                if (n <= 0) break
                val q = Dns.parseQuery(buf, n) ?: continue
                val mapped = IpUpdater.lookup(q.domain)
                if (mapped != null && q.qType == 1) {
                    // A 查询 + 已有节点 -> 直接应答
                    val msg = Dns.buildAnswerMessage(q.dnsMessage, q.questionEnd, Dns.ipToBytes(mapped))
                    writeOut(output, Dns.wrapReply(q, msg))
                } else if (mapped != null) {
                    // 已知 GitHub 域名的 AAAA/其他类型查询 -> 空应答，客户端会回退 A
                    val msg = Dns.buildAnswerMessage(q.dnsMessage, q.questionEnd, null)
                    writeOut(output, Dns.wrapReply(q, msg))
                } else if (IpUpdater.matchesGithub(q.domain)) {
                    // GitHub 子域但缓存未命中 -> 按需 DoH 解析（客户端会重试，重试即命中缓存）
                    pool.execute {
                        val ip = IpUpdater.resolveAndCache(q.domain)
                        try {
                            if (ip != null) {
                                val msg = Dns.buildAnswerMessage(q.dnsMessage, q.questionEnd, Dns.ipToBytes(ip))
                                writeOut(output, Dns.wrapReply(q, msg))
                            } else {
                                forwardUpstream(q, output)
                            }
                        } catch (_: Exception) { }
                    }
                } else {
                    // 普通域名 -> 转发上游
                    pool.execute { forwardUpstream(q, output) }
                }
            }
        } catch (_: Exception) {
            // 隧道被关闭时 read 会抛异常，属正常退出
        }
    }

    private fun forwardUpstream(q: Dns.Query, output: FileOutputStream) {
        var socket: DatagramSocket? = null
        try {
            socket = DatagramSocket()
            protect(socket)
            socket.soTimeout = 4000
            val dns = upstreamDns ?: return
            socket.send(DatagramPacket(q.dnsMessage, q.dnsMessage.size, dns, 53))
            val resp = ByteArray(4096)
            val pkt = DatagramPacket(resp, resp.size)
            socket.receive(pkt)
            val reply = Dns.wrapReply(q, resp.copyOf(pkt.length))
            writeOut(output, reply)
        } catch (_: Exception) {
        } finally {
            socket?.close()
        }
    }

    private fun writeOut(output: FileOutputStream, packet: ByteArray) {
        synchronized(outputLock) {
            try {
                output.write(packet)
                output.flush()
            } catch (_: Exception) { }
        }
    }

    private fun stopVpn() {
        if (!isRunning && tun == null) return
        isRunning = false
        handler.removeCallbacks(refreshTask)
        try { tun?.close() } catch (_: Exception) { }
        tun = null
        readThread = null
        try { pool.shutdownNow() } catch (_: Exception) { }
        pool = newPool()
        stopForeground(true)
        broadcastState()
    }

    private fun startAsForeground() {
        val noti = buildNotification()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTI_ID, noti, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            @Suppress("DEPRECATION")
            startForeground(NOTI_ID, noti)
        }
    }

    private fun buildNotification(): Notification {
        val nm = if (Build.VERSION.SDK_INT >= 23) {
            getSystemService(NotificationManager::class.java)
        } else {
            @Suppress("DEPRECATION")
            getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        }
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "加速运行状态", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("GitHub 加速器运行中")
            .setContentText("正在接管 GitHub 相关域名解析")
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    private fun broadcastState() {
        sendBroadcast(
            Intent(ACTION_STATE).setPackage(packageName).putExtra(EXTRA_RUNNING, isRunning)
        )
    }
}
