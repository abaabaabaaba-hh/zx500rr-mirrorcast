package com.zx.mirrorcast

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.PatternMatcher
import android.text.method.ScrollingMovementMethod
import android.widget.Button
import android.widget.EditText
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject

class MainActivity : Activity() {

    companion object {
        private const val REQ_CAPTURE = 41
        private const val REQ_NOTIF = 42
    }

    private lateinit var qrEdit: EditText
    private lateinit var ssidEdit: EditText
    private lateinit var pwdEdit: EditText
    private lateinit var hostEdit: EditText
    private lateinit var stateView: TextView
    private lateinit var logView: TextView
    private lateinit var scroll: ScrollView
    private lateinit var startBtn: Button
    private lateinit var qualityView: TextView
    private var jpegQuality = 75
    private var pendingGatewayFound = false

    /** 配对成功后持有的专属网络（投屏走它，其余流量走蜂窝）。 */
    private var pairedNetwork: Network? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        qrEdit = findViewById(R.id.qr_text)
        ssidEdit = findViewById(R.id.ssid)
        pwdEdit = findViewById(R.id.password)
        hostEdit = findViewById(R.id.host)
        stateView = findViewById(R.id.state)
        logView = findViewById(R.id.log)
        scroll = findViewById(R.id.scroll)
        startBtn = findViewById(R.id.btn_start)
        qualityView = findViewById(R.id.quality_val)

        logView.movementMethod = ScrollingMovementMethod()

        ScreenCastService.onLog = { line -> runOnUiThread { appendLog(line) } }
        ScreenCastService.onState = { s -> runOnUiThread { stateView.text = s; refreshButton() } }

        val gw = currentGateway()
        hostEdit.setText(gw ?: "192.168.21.1")
        pendingGatewayFound = gw != null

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

        // 解析二维码文本
        findViewById<Button>(R.id.btn_parse).setOnClickListener {
            val text = qrEdit.text.toString().trim()
            if (text.isEmpty()) { toast("先粘贴二维码识别出的文本"); return@setOnClickListener }
            val (ssid, pwd, ip) = parseQrContent(text)
            ssid?.let { ssidEdit.setText(it) }
            pwd?.let { pwdEdit.setText(it) }
            ip?.let { hostEdit.setText(it) }
            if (ssid != null && pwd != null) {
                toast("解析成功：SSID 与密码已填入")
                appendLog("[配对] 解析到 SSID=$ssid 密码长度=${pwd.length}" + (ip?.let { " IP=$it" } ?: ""))
            } else {
                toast("未从文本中识别出 SSID/密码，请手动填写")
                appendLog("[配对] 文本未能解析（长度=${text.length}），请把内容发给开发者")
            }
        }

        // 连接仪表 Wi-Fi（专属网络：不弹系统密码框，连上即用）
        findViewById<Button>(R.id.btn_connect).setOnClickListener {
            val ssid = ssidEdit.text.toString().trim()
            val pwd = pwdEdit.text.toString()
            if (ssid.isEmpty() || pwd.isEmpty()) { toast("请先填 SSID 和密码"); return@setOnClickListener }
            connectDashboard(ssid, pwd)
        }

        startBtn.setOnClickListener {
            if (ScreenCastService.running) {
                startService(Intent(this, ScreenCastService::class.java).putExtra("stop", true))
            } else {
                if (hostEdit.text.isNullOrBlank()) { toast("请先填写仪表地址"); return@setOnClickListener }
                requestCapture()
            }
        }

        refreshButton()
    }

    override fun onDestroy() {
        ScreenCastService.onLog = null
        ScreenCastService.onState = null
        // 释放配对网络请求（投屏中不释放：服务正在用该网络）
        if (!ScreenCastService.running) releasePairing()
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        if (!pendingGatewayFound) {
            currentGateway()?.let {
                hostEdit.setText(it)
                pendingGatewayFound = true
            }
        }
        refreshButton()
    }

    // ---------------- 配对解析 ----------------

    /**
     * 解析仪表二维码文本。
     * 兼容：顶层/嵌套 JSON（ssid/pwd/password/ip）、WIFI: 标准格式、散乱键值对、裸 IP。
     */
    private fun parseQrContent(text: String): Triple<String?, String?, String?> {
        var ssid: String? = null; var pwd: String? = null; var ip: String? = null

        // 1. JSON（顶层或 data 嵌套）
        for (candidate in jsonCandidates(text)) {
            try {
                val jo = JSONObject(candidate)
                val holder = if (jo.optJSONObject("data")?.has("ssid") == true) jo.getJSONObject("data") else jo
                ssid = pickFirst(holder, "ssid", "SSID", "wifiName", "name")
                pwd = pickFirst(holder, "pwd", "password", "pass", "pw", "wifiPwd")
                ip = pickFirst(holder, "ip", "IP", "host")
                if (ssid != null) break
            } catch (_: Exception) { /* try next */ }
        }

        // 2. WIFI: 标准格式
        if (ssid == null) {
            Regex("WIFI:[^;]*;S:([^;]*);P:([^;]*)").find(text)?.let {
                ssid = it.groupValues[1]; pwd = it.groupValues[2]
            }
        }

        // 3. 散乱键值对
        if (ssid == null) {
            ssid = Regex("(?i)[\"']?ssid[\"']?\\s*[:=]\\s*[\"']?([A-Za-z0-9_\\-.]+)").find(text)?.groupValues?.get(1)
            pwd = Regex("(?i)[\"']?(?:pwd|password|pass|pw)[\"']?\\s*[:=]\\s*[\"']?([^\\s,;}\"']+)")
                .find(text)?.groupValues?.get(1)?.trim('\'', '"')
        }

        // 4. SSID 直接出现（ZXMOTO-xxx 字样）
        if (ssid == null) {
            ssid = Regex("ZXMOTO[-_A-Za-z0-9]+").find(text)?.value
        }

        // 密码兜底：常见纯数字码
        if (pwd == null) {
            Regex("(?<![0-9A-Za-z])([0-9]{6,10})(?![0-9A-Za-z])").find(text)?.let { m ->
                if (m.groupValues[1] != ip) pwd = m.groupValues[1]
            }
        }

        // 5. IP 任意位置
        if (ip == null) {
            ip = Regex("((?:192\\.168|10\\.|172\\.(?:1[6-9]|2[0-9]|3[01]))\\.[0-9]{1,3}\\.[0-9]{1,3})")
                .find(text)?.groupValues?.get(1)
        }
        return Triple(ssid, pwd, ip)
    }

    /** 截取文本中的 JSON 片段尝试（顶层失败时找 {...} 子串与 data 嵌套）。 */
    private fun jsonCandidates(text: String): List<String> {
        val t = text.trim()
        val list = ArrayList<String>()
        if (t.startsWith("{")) list.add(t)
        Regex("\\{[^{}]*\\}").findAll(text).forEach { list.add(it.value) }
        return list
    }

    private fun pickFirst(jo: JSONObject, vararg keys: String): String? {
        for (k in keys) {
            val v = jo.optString(k, "")
            if (v.isNotEmpty()) return v
        }
        return null
    }

    // ---------------- 专属网络连接 ----------------

    /**
     * 用 WifiNetworkSpecifier 连仪表热点：不弹系统输码框、不需要断开移动数据；
     * 连接是本 App 专属的，成功后投屏 socket 绑定它，其余流量继续走蜂窝。
     */
    private fun connectDashboard(ssid: String, pwd: String) {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        appendLog("[配对] 正在连接 $ssid（专属网络请求）…")
        try {
            val specifier = android.net.wifi.WifiNetworkSpecifier.Builder()
                .setSsidPattern(PatternMatcher(ssid, PatternMatcher.PATTERN_PREFIX))
                .setWpa2Passphrase(pwd)
                .build()
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .setNetworkSpecifier(specifier)
                .build()
            releasePairing()
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    pairedNetwork = network
                    runOnUiThread {
                        appendLog("[配对] 仪表 Wi-Fi 已连接（专属网络），可以开始投屏了")
                        toast("仪表 Wi-Fi 已连接")
                        // 网关更新（专属网络下 dhcpInfo 不可靠，保留默认 192.168.21.1）
                    }
                }
                override fun onUnavailable() {
                    runOnUiThread {
                        appendLog("[配对] 连接失败：密码错误或信号不可达。请核对二维码文本/密码")
                        toast("连接失败：核对 SSID 与密码")
                    }
                }
            }
            networkCallback = cb
            cm.requestNetwork(request, cb)
        } catch (e: Exception) {
            appendLog("[配对] 请求失败：${e.message}")
            toast("连接请求失败：${e.message}")
        }
    }

    private fun releasePairing() {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        networkCallback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        networkCallback = null
    }

    // ---------------- 投屏启动 ----------------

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
        // 网络选择：配对的专属网络优先；否则找系统 Wi-Fi 网络
        val net = pairedNetwork ?: findWifiNetwork()
        if (net == null) {
            appendLog("[提示] 未连接仪表 Wi-Fi（先在上方完成配对），仍按默认网络尝试连接")
        }
        val svc = Intent(this, ScreenCastService::class.java)
            .putExtra(ScreenCastService.EXTRA_RESULT_CODE, resultCode)
            .putExtra(ScreenCastService.EXTRA_PROJECTION_DATA, data)
            .putExtra(ScreenCastService.EXTRA_HOST, hostEdit.text.toString().trim())
            .putExtra(ScreenCastService.EXTRA_QUALITY, jpegQuality)
        net?.let { svc.putExtra(ScreenCastService.EXTRA_NETWORK, it) }
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc) else startService(svc)
        stateView.text = getString(R.string.state_connecting)
        refreshButton()
    }

    /** 找系统 Wi-Fi 网络（已手动连过热点时的路径）。 */
    private fun findWifiNetwork(): Network? {
        return try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            cm.allNetworks.firstOrNull { net ->
                runCatching {
                    cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                }.getOrDefault(false) == true
            }
        } catch (e: Exception) { null }
    }

    private fun refreshButton() {
        startBtn.text = if (ScreenCastService.running) getString(R.string.btn_stop) else getString(R.string.btn_start)
    }

    @Suppress("DEPRECATION")
    private fun currentGateway(): String? {
        return try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val ip = wm.dhcpInfo.gateway
            if (ip == 0) null
            else String.format(
                "%d.%d.%d.%d", ip and 0xFF, (ip shr 8) and 0xFF, (ip shr 16) and 0xFF, (ip shr 24) and 0xFF
            )
        } catch (e: Exception) { null }
    }

    private fun appendLog(line: String) {
        logView.append(if (logView.text.isEmpty()) line else "\n$line")
        scroll.post { scroll.fullScroll(android.view.View.FOCUS_DOWN) }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
