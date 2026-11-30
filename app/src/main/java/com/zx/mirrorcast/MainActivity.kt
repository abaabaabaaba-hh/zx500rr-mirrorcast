package com.zx.mirrorcast

import android.Manifest
import android.app.Activity
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.text.method.ScrollingMovementMethod
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    companion object {
        private const val REQ_CAPTURE = 41
        private const val REQ_NOTIF = 42
    }

    private lateinit var hostEdit: EditText
    private lateinit var stateView: TextView
    private lateinit var logView: TextView
    private lateinit var startBtn: Button
    private lateinit var qualityView: TextView
    private var jpegQuality = 75
    private var pendingGatewayFound = false

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == "com.zx.mirrorcast.STATE") {
                stateView.text = intent.getStringExtra("state") ?: ""
                refreshButton()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        hostEdit = findViewById(R.id.host)
        stateView = findViewById(R.id.state)
        logView = findViewById(R.id.log)
        startBtn = findViewById(R.id.btn_start)
        qualityView = findViewById(R.id.quality_val)

        logView.movementMethod = ScrollingMovementMethod()
        ScreenCastService.onLog = { runOnUiThread { appendLog(it) } }

        // 预填当前 Wi-Fi 网关（连接 ZXMOTO 热点后通常为 192.168.21.1）
        val gw = currentGateway()
        hostEdit.setText(gw ?: "192.168.21.1")
        pendingGatewayFound = gw != null

        // 通知权限（Android 13+）
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
        }

        findViewById<SeekBar>(R.id.quality).apply {
            progress = jpegQuality - 40
            qualityView.text = "$jpegQuality%"
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    jpegQuality = p + 40
                    qualityView.text = "$jpegQuality%"
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }

        startBtn.setOnClickListener {
            if (ScreenCastService.running) {
                sendServiceIntent(stop = true)
            } else {
                if (hostEdit.text.isNullOrBlank()) {
                    toast("请先填写仪表地址"); return@setOnClickListener
                }
                requestCapture()
            }
        }

        refreshButton()
        registerReceiver(stateReceiver, IntentFilter("com.zx.mirrorcast.STATE"))
    }

    override fun onDestroy() {
        unregisterReceiver(stateReceiver)
        ScreenCastService.onLog = null
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        // 热点网关可能已变化，自动更新（用户手改过则不覆盖）
        if (!pendingGatewayFound) {
            currentGateway()?.let {
                hostEdit.setText(it)
                pendingGatewayFound = true
            }
        }
        refreshButton()
    }

    /** 申请录屏授权。 */
    private fun requestCapture() {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        @Suppress("DEPRECATION")
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_CAPTURE) return
        if (resultCode != RESULT_OK || data == null) {
            toast("未授权录屏，无法投屏")
            return
        }
        val svc = Intent(this, ScreenCastService::class.java)
            .putExtra(ScreenCastService.EXTRA_RESULT_CODE, resultCode)
            .putExtra(ScreenCastService.EXTRA_PROJECTION_DATA, data)
            .putExtra(ScreenCastService.EXTRA_HOST, hostEdit.text.toString().trim())
            .putExtra(ScreenCastService.EXTRA_QUALITY, jpegQuality)
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc) else startService(svc)
        stateView.text = getString(R.string.state_connecting)
        refreshButton()
    }

    private fun sendServiceIntent(stop: Boolean) {
        val svc = Intent(this, ScreenCastService::class.java).putExtra("stop", stop)
        startService(svc)
    }

    private fun refreshButton() {
        startBtn.text = if (ScreenCastService.running) getString(R.string.btn_stop) else getString(R.string.btn_start)
    }

    /** 当前 Wi-Fi 的网关地址（连仪表热点时即仪表 IP）。 */
    @Suppress("DEPRECATION")
    private fun currentGateway(): String? {
        return try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val ip = wm.dhcpInfo.gateway
            if (ip == 0) null
            else String.format(
                "%d.%d.%d.%d", ip and 0xFF, (ip shr 8) and 0xFF, (ip shr 16) and 0xFF, (ip shr 24) and 0xFF
            )
        } catch (e: Exception) {
            null
        }
    }

    private fun appendLog(line: String) {
        logView.append(if (logView.text.isEmpty()) line else "\n$line")
        val sb = (logView.parent.parent as? android.widget.ScrollView)
        sb?.post { sb.fullScroll(android.view.View.FOCUS_DOWN) }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
