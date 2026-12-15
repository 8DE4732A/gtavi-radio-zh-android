package com.gtaviradio.subtitles.network

import android.util.Log
import com.gtaviradio.subtitles.audio.EngineState
import com.gtaviradio.subtitles.audio.SubtitleUiState
import com.gtaviradio.subtitles.data.LanguageMode
import com.gtaviradio.subtitles.data.SubtitleSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList

data class LanWebServerState(
    val running: Boolean = false,
    val port: Int = LanWebSubtitleServer.DEFAULT_PORT,
    val urls: List<String> = emptyList(),
    val clientCount: Int = 0,
    val error: String? = null
)

class LanWebSubtitleServer {
    companion object {
        private const val TAG = "LanWebSubtitles"
        const val DEFAULT_PORT = 18766
        private val FALLBACK_PORTS = intArrayOf(18766, 18767, 18768, 18769, 18770)
    }

    private val _state = MutableStateFlow(LanWebServerState())
    val state: StateFlow<LanWebServerState> = _state.asStateFlow()

    private val lock = Any()
    private var serverJob: Job? = null
    private var collectorJob: Job? = null
    private var heartbeatJob: Job? = null
    private var serverSocket: ServerSocket? = null
    private val sseClients = CopyOnWriteArrayList<SseClient>()

    @Volatile
    private var latestPayloadJson: String = buildPayloadJson(SubtitleUiState(), SubtitleSettings())

    private class SseClient(val socket: Socket, val out: OutputStream) {
        @Synchronized
        fun writeEvent(text: String): Boolean {
            return try {
                out.write(text.toByteArray(Charsets.UTF_8))
                out.flush()
                true
            } catch (_: Throwable) {
                false
            }
        }

        fun closeQuietly() {
            runCatching { out.close() }
            runCatching { socket.close() }
        }
    }

    fun start(
        scope: CoroutineScope,
        uiStates: Flow<SubtitleUiState>,
        settingsFlow: Flow<SubtitleSettings>
    ) {
        synchronized(lock) {
            stopLocked()
            val sock = bindAvailableSocket()
            if (sock == null) {
                _state.value = LanWebServerState(
                    running = false,
                    error = "无法绑定局域网端口 (${FALLBACK_PORTS.joinToString()})"
                )
                return
            }
            serverSocket = sock
            val port = sock.localPort
            val urls = discoverLocalUrls(port)
            _state.value = LanWebServerState(
                running = true,
                port = port,
                urls = urls,
                clientCount = 0,
                error = null
            )

            collectorJob = scope.launch(Dispatchers.Default) {
                combine(uiStates, settingsFlow) { ui, cfg ->
                    buildPayloadJson(ui, cfg)
                }.collect { json ->
                    if (json != latestPayloadJson) {
                        latestPayloadJson = json
                        broadcastEvent("data: $json\n\n")
                    }
                }
            }

            heartbeatJob = scope.launch(Dispatchers.IO) {
                while (isActive) {
                    delay(5000L)
                    if (sseClients.isNotEmpty()) {
                        broadcastEvent(": ping\n\n")
                    }
                    // Refresh local URLs periodically in case Wi-Fi changes
                    val currentUrls = discoverLocalUrls(port)
                    val cur = _state.value
                    if (cur.running && cur.urls != currentUrls) {
                        _state.value = cur.copy(urls = currentUrls)
                    }
                }
            }

            serverJob = scope.launch(Dispatchers.IO) {
                Log.i(TAG, "LAN web subtitle server listening on port $port: $urls")
                while (isActive && !sock.isClosed) {
                    try {
                        val client = sock.accept()
                        launch(Dispatchers.IO) { handleClient(client) }
                    } catch (e: Throwable) {
                        if (isActive && !sock.isClosed) {
                            Log.w(TAG, "Accept error: ${e.message}")
                        }
                        break
                    }
                }
            }
        }
    }

    fun stop() {
        synchronized(lock) {
            stopLocked()
        }
    }

    private fun stopLocked() {
        collectorJob?.cancel()
        collectorJob = null
        heartbeatJob?.cancel()
        heartbeatJob = null
        serverJob?.cancel()
        serverJob = null
        runCatching { serverSocket?.close() }
        serverSocket = null
        for (c in sseClients) {
            c.closeQuietly()
        }
        sseClients.clear()
        _state.value = LanWebServerState(running = false)
    }

    private fun bindAvailableSocket(): ServerSocket? {
        for (p in FALLBACK_PORTS) {
            val s = runCatching {
                ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(p))
                }
            }.getOrNull()
            if (s != null) return s
        }
        return null
    }

    private fun handleClient(socket: Socket) {
        var keepOpen = false
        try {
            socket.soTimeout = 5000
            socket.tcpNoDelay = true
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
            val requestLine = reader.readLine() ?: return
            // Drain HTTP headers
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
            }
            val parts = requestLine.split(' ')
            val method = parts.getOrNull(0)?.uppercase() ?: "GET"
            val rawTarget = parts.getOrNull(1) ?: "/"
            val path = rawTarget.substringBefore('?')

            val out = socket.getOutputStream()
            if (method != "GET" && method != "HEAD") {
                sendSimpleResponse(out, "405 Method Not Allowed", "text/plain; charset=utf-8", "Method Not Allowed")
                return
            }

            when (path) {
                "/", "/index.html" -> {
                    val body = if (method == "HEAD") "" else INDEX_HTML
                    sendSimpleResponse(out, "200 OK", "text/html; charset=utf-8", body)
                }
                "/api/state" -> {
                    val body = if (method == "HEAD") "" else latestPayloadJson
                    sendSimpleResponse(out, "200 OK", "application/json; charset=utf-8", body)
                }
                "/events" -> {
                    socket.soTimeout = 0
                    val headers = buildString {
                        append("HTTP/1.1 200 OK\r\n")
                        append("Content-Type: text/event-stream; charset=utf-8\r\n")
                        append("Cache-Control: no-cache, no-store\r\n")
                        append("Connection: keep-alive\r\n")
                        append("Access-Control-Allow-Origin: *\r\n")
                        append("\r\n")
                    }
                    out.write(headers.toByteArray(Charsets.UTF_8))
                    out.flush()
                    val client = SseClient(socket, out)
                    if (client.writeEvent("retry: 2000\ndata: $latestPayloadJson\n\n")) {
                        sseClients.add(client)
                        updateClientCount()
                        keepOpen = true
                    } else {
                        client.closeQuietly()
                    }
                }
                "/favicon.ico" -> {
                    sendSimpleResponse(out, "204 No Content", "text/plain", "")
                }
                else -> {
                    sendSimpleResponse(out, "404 Not Found", "text/plain; charset=utf-8", "Not Found")
                }
            }
        } catch (_: Throwable) {
            // Client closed or timed out
        } finally {
            if (!keepOpen) {
                runCatching { socket.close() }
            }
        }
    }

    private fun broadcastEvent(payload: String) {
        var removed = false
        for (client in sseClients) {
            if (!client.writeEvent(payload)) {
                sseClients.remove(client)
                client.closeQuietly()
                removed = true
            }
        }
        if (removed) updateClientCount()
    }

    private fun updateClientCount() {
        val cur = _state.value
        val n = sseClients.size
        if (cur.clientCount != n) {
            _state.value = cur.copy(clientCount = n)
        }
    }

    private fun sendSimpleResponse(out: OutputStream, status: String, contentType: String, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val headers = buildString {
            append("HTTP/1.1 $status\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${bytes.size}\r\n")
            append("Cache-Control: no-store\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Connection: close\r\n")
            append("\r\n")
        }
        out.write(headers.toByteArray(Charsets.UTF_8))
        if (bytes.isNotEmpty()) {
            out.write(bytes)
        }
        out.flush()
    }

    private fun discoverLocalUrls(port: Int): List<String> {
        val list = ArrayList<Pair<Int, String>>()
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
                val ifName = iface.name.lowercase()
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                        val ip = addr.hostAddress ?: continue
                        val priority = when {
                            ifName.startsWith("wlan") && ip.startsWith("192.168.") -> 0
                            ifName.startsWith("wlan") -> 1
                            ip.startsWith("192.168.") -> 2
                            else -> 3
                        }
                        list.add(priority to "http://$ip:$port")
                    }
                }
            }
        }
        return list.sortedBy { it.first }.map { it.second }.distinct()
    }

    private fun buildPayloadJson(ui: SubtitleUiState, settings: SubtitleSettings): String {
        val running = ui.isRunning
        val locked = running && ui.engineState == EngineState.LOCKED
        val zh = if (!locked) "" else when (settings.languageMode) {
            LanguageMode.BILINGUAL, LanguageMode.ZH_ONLY -> ui.zhText
            LanguageMode.EN_ONLY -> ui.srcText
        }
        val src = if (!locked) "" else when (settings.languageMode) {
            LanguageMode.BILINGUAL -> ui.srcText
            LanguageMode.ZH_ONLY, LanguageMode.EN_ONLY -> ""
        }
        val colorHex = resolveColorHex(ui.packId, settings)
        val typeLabel = when (ui.packId) {
            "radio" -> "电台"
            "music" -> "音乐"
            "npc" -> "NPC"
            "police" -> "警用"
            else -> ""
        }
        return JSONObject()
            .put("running", running)
            .put("engineState", ui.engineState.name)
            .put("status", ui.statusMessage)
            .put("packId", ui.packId)
            .put("typeLabel", typeLabel)
            .put("station", ui.stationName)
            .put("speaker", if (locked) ui.speaker else "")
            .put("zh", zh)
            .put("src", src)
            .put("color", colorHex)
            .put("stroke", settings.strokeEnabled)
            .toString()
    }

    private fun resolveColorHex(packId: String, settings: SubtitleSettings): String {
        if (!settings.enableTypeColors) {
            val rgb = (settings.textColorArgb and 0xFFFFFFL).toInt()
            return String.format("#%06X", rgb)
        }
        return when (packId) {
            "radio" -> "#FFFFFF"
            "music" -> "#FFE082"
            "npc" -> "#80F2C2"
            "police" -> "#60D5FF"
            else -> String.format("#%06X", (settings.textColorArgb and 0xFFFFFFL).toInt())
        }
    }
}

private const val INDEX_HTML = """<!doctype html>
<html lang="zh-CN">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no" />
<title>GTA VI 实时字幕 · 局域网网页端</title>
<style>
  :root { --bg: #000000; --size: 36px; --sub: 24px; --fg: #ffffff; }
  * { box-sizing: border-box; }
  html, body {
    margin: 0; padding: 0; width: 100%; height: 100%;
    background: var(--bg); color: var(--fg);
    font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", "PingFang SC", "Microsoft YaHei", sans-serif;
    overflow: hidden; user-select: none;
  }
  body.transparent { background: transparent !important; }
  .wrap {
    width: 100%; height: 100%; display: flex; flex-direction: column;
    align-items: center; justify-content: center; text-align: center;
    padding: 4vh 6vw;
  }
  .meta {
    display: inline-flex; align-items: center; gap: 8px;
    font-size: 14px; color: rgba(255,255,255,0.65); margin-bottom: 14px;
    min-height: 22px;
  }
  .badge {
    display: inline-block; padding: 2px 9px; border-radius: 999px;
    font-size: 12px; font-weight: 700; color: #0b0f17; background: var(--fg);
  }
  .badge:empty { display: none; }
  .speaker { font-size: calc(var(--size) * 0.56); color: #ff85b3; font-weight: 600; margin-bottom: 8px; }
  .speaker:empty { display: none; }
  .zh {
    font-size: var(--size); font-weight: 700; line-height: 1.32;
    color: var(--fg); max-width: 92vw; word-break: break-word;
  }
  .src {
    font-size: var(--sub); line-height: 1.35; margin-top: 10px;
    color: var(--fg); opacity: 0.82; max-width: 92vw; word-break: break-word;
  }
  .src:empty { display: none; }
  .stroke { text-shadow: 0 2px 8px rgba(0,0,0,0.95), 0 0 3px #000, 1px 1px 0 #000, -1px -1px 0 #000; }
  .idle {
    font-size: 18px; color: rgba(255,255,255,0.28); margin-top: 8px;
    transition: opacity .6s ease;
  }
  .hud {
    position: fixed; top: 14px; right: 16px; display: flex; align-items: center; gap: 8px;
    background: rgba(20, 24, 33, 0.78); border: 1px solid rgba(255,255,255,0.14);
    padding: 6px 10px; border-radius: 999px; backdrop-filter: blur(8px);
    transition: opacity .45s ease;
  }
  .hud.hidden { opacity: 0; pointer-events: none; }
  .dot { width: 8px; height: 8px; border-radius: 50%; background: #fbbf24; }
  .dot.ok { background: #34d399; }
  .dot.err { background: #f87171; }
  .btn {
    border: 0; background: rgba(255,255,255,0.12); color: #fff;
    padding: 4px 10px; border-radius: 999px; font-size: 12px; cursor: pointer;
  }
  .btn:hover { background: rgba(255,255,255,0.22); }
</style>
</head>
<body>
<div class="hud" id="hud">
  <span class="dot" id="dot"></span>
  <span id="conn" style="font-size:12px;color:#cbd5e1;">连接中</span>
  <button class="btn" onclick="adjSize(-4)">A-</button>
  <button class="btn" onclick="adjSize(4)">A+</button>
  <button class="btn" onclick="toggleTrans()">透明背景</button>
  <button class="btn" onclick="toggleFs()">全屏</button>
</div>
<div class="wrap" id="wrap">
  <div class="meta"><span class="badge" id="badge"></span><span id="station"></span></div>
  <div class="speaker" id="speaker"></div>
  <div class="zh stroke" id="zh"></div>
  <div class="src stroke" id="src"></div>
  <div class="idle" id="idle">等待手机端字幕识别...</div>
</div>
<script>
const $ = id => document.getElementById(id);
let fontSize = parseInt(localStorage.getItem('gs_size') || '38', 10);
if (isNaN(fontSize) || fontSize < 18 || fontSize > 84) fontSize = 38;
function applySize() {
  document.documentElement.style.setProperty('--size', fontSize + 'px');
  document.documentElement.style.setProperty('--sub', Math.round(fontSize * 0.68) + 'px');
}
function adjSize(d) {
  fontSize = Math.max(18, Math.min(84, fontSize + d));
  localStorage.setItem('gs_size', String(fontSize));
  applySize(); bumpHud();
}
function toggleTrans() {
  document.body.classList.toggle('transparent');
  bumpHud();
}
function toggleFs() {
  if (!document.fullscreenElement) document.documentElement.requestFullscreen?.().catch(()=>{});
  else document.exitFullscreen?.().catch(()=>{});
  bumpHud();
}
if (new URLSearchParams(location.search).get('transparent') === '1') {
  document.body.classList.add('transparent');
}
applySize();

let hudTimer = null;
function bumpHud() {
  $('hud').classList.remove('hidden');
  clearTimeout(hudTimer);
  hudTimer = setTimeout(() => $('hud').classList.add('hidden'), 3500);
}
window.addEventListener('mousemove', bumpHud);
window.addEventListener('touchstart', bumpHud);
window.addEventListener('click', bumpHud);
bumpHud();

navigator.wakeLock?.request('screen').catch(()=>{});

function render(d) {
  const color = d.color || '#FFFFFF';
  document.documentElement.style.setProperty('--fg', color);
  $('badge').textContent = d.typeLabel || '';
  $('badge').style.background = color;
  $('station').textContent = d.station || '';
  $('speaker').textContent = d.speaker || '';
  $('zh').textContent = d.zh || '';
  $('src').textContent = d.src || '';
  const hasSub = Boolean((d.zh && d.zh.trim()) || (d.src && d.src.trim()));
  $('idle').style.display = hasSub ? 'none' : 'block';
  if (!hasSub) {
    $('idle').textContent = d.running ? (d.status || '监听中...') : '手机端识别已暂停';
  }
  $('zh').classList.toggle('stroke', d.stroke !== false);
  $('src').classList.toggle('stroke', d.stroke !== false);
}

function connectSse() {
  const es = new EventSource('/events');
  es.onopen = () => { $('dot').className = 'dot ok'; $('conn').textContent = '已连接'; };
  es.onmessage = ev => {
    try { render(JSON.parse(ev.data)); } catch (_) {}
  };
  es.onerror = () => {
    $('dot').className = 'dot err';
    $('conn').textContent = '重连中';
  };
}
fetch('/api/state').then(r => r.json()).then(render).catch(()=>{});
connectSse();
</script>
</body>
</html>
"""
