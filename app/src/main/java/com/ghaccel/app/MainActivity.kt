package com.ghaccel.app

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var statusText: TextView
    private lateinit var toggleBtn: Button
    private lateinit var updateBtn: Button
    private lateinit var lastUpdateText: TextView
    private lateinit var mappingsText: TextView

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            refreshUi()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusText = findViewById(R.id.statusText)
        toggleBtn = findViewById(R.id.toggleBtn)
        updateBtn = findViewById(R.id.updateBtn)
        lastUpdateText = findViewById(R.id.lastUpdateText)
        mappingsText = findViewById(R.id.mappingsText)

        toggleBtn.setOnClickListener {
            if (GhVpnService.isRunning) {
                stopAccelerator()
            } else {
                val intent = VpnService.prepare(this)
                if (intent != null) {
                    @Suppress("DEPRECATION")
                    startActivityForResult(intent, REQ_VPN)
                } else {
                    startAccelerator()
                }
            }
        }

        updateBtn.setOnClickListener { updateNodes() }

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
            != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 200)
        }
    }

    override fun onStart() {
        super.onStart()
        ContextCompat.registerReceiver(
            this, stateReceiver, IntentFilter(GhVpnService.ACTION_STATE),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    override fun onResume() {
        super.onResume()
        refreshUi()
        showMappings()
    }

    override fun onStop() {
        super.onStop()
        unregisterReceiver(stateReceiver)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_VPN && resultCode == Activity.RESULT_OK) {
            startAccelerator()
        } else if (requestCode == REQ_VPN) {
            Toast.makeText(this, "未授予 VPN 权限，无法加速", Toast.LENGTH_SHORT).show()
        }
    }

    private fun startAccelerator() {
        ContextCompat.startForegroundService(this, Intent(this, GhVpnService::class.java))
        refreshUi()
    }

    private fun stopAccelerator() {
        // 发送显式 STOP 指令，由服务自身关闭隧道、移除通知并广播状态
        val stop = Intent(this, GhVpnService::class.java).setAction(GhVpnService.ACTION_STOP)
        try {
            startService(stop)
        } catch (_: Exception) {
            stopService(Intent(this, GhVpnService::class.java))
        }
        toggleBtn.isEnabled = false
        refreshUi()
    }

    private fun updateNodes() {
        updateBtn.isEnabled = false
        updateBtn.text = "正在更新…"
        Thread {
            val map = IpUpdater.fetchAll(this)
            runOnUiThread {
                updateBtn.isEnabled = true
                updateBtn.text = "立即更新加速节点"
                if (map.isEmpty()) {
                    Toast.makeText(this, "更新失败，请检查网络后重试", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "已更新 ${map.size} 个节点", Toast.LENGTH_SHORT).show()
                    showMappings()
                }
            }
        }.start()
    }

    private fun refreshUi() {
        val running = GhVpnService.isRunning
        toggleBtn.isEnabled = true
        toggleBtn.text = if (running) "停止加速" else "开启加速"
        statusText.text = if (running) "● 加速运行中 — GitHub 相关域名已接管" else "未运行"
    }

    private fun showMappings() {
        val map = IpUpdater.allMappings(this)
        if (map.isEmpty()) {
            mappingsText.text = "（尚未获取，点击上方按钮更新）"
        } else {
            mappingsText.text = map.entries.joinToString("\n") { "${it.key}\n    -> ${it.value}" }
        }
        val t = IpUpdater.lastUpdateTime(this)
        lastUpdateText.text = if (t > 0) {
            "节点数据：" + SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA).format(Date(t)) + " 更新"
        } else {
            "节点数据：尚未获取"
        }
    }

    companion object {
        private const val REQ_VPN = 100
    }
}
