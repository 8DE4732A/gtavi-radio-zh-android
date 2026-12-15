package com.gtaviradio.subtitles.ui

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.gtaviradio.subtitles.network.LanSubtitleSender
import com.gtaviradio.subtitles.network.LanWebServerState
import kotlinx.coroutines.launch
import java.net.InetAddress

@Composable
fun LanSubtitleDialog(
    initialAddress: String?,
    webServerEnabled: Boolean,
    webServerState: LanWebServerState,
    onToggleWebServer: (Boolean) -> Unit,
    sendTest: suspend (InetAddress) -> Boolean,
    onSave: (String?) -> Unit,
    onDismiss: () -> Unit
) {
    var address by remember { mutableStateOf(initialAddress.orEmpty()) }
    var result by remember { mutableStateOf("") }
    var sending by remember { mutableStateOf(false) }
    val target = LanSubtitleSender.parseAddress(address)
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    val dialogBtnColors = ButtonDefaults.textButtonColors(
        contentColor = Color(0xFF60D5FF),
        disabledContentColor = Color.White.copy(alpha = 0.30f)
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF141821),
        titleContentColor = Color.White,
        textContentColor = Color.White,
        title = { Text("局域网字幕输出") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("网页字幕服务（浏览器直连）", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                        Text(
                            "开启后，同局域网电脑 / 平板 / 电视浏览器打开下方网址即可同步看字幕。",
                            fontSize = 12.sp,
                            color = Color.White.copy(alpha = 0.70f)
                        )
                    }
                    Switch(
                        checked = webServerEnabled,
                        onCheckedChange = onToggleWebServer
                    )
                }

                if (webServerEnabled) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color.White.copy(alpha = 0.06f))
                            .padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        if (webServerState.error != null) {
                            Text(webServerState.error, color = Color(0xFFFF8A80), fontSize = 12.sp)
                        } else if (!webServerState.running) {
                            Text("正在启动网页服务...", fontSize = 12.sp, color = Color.White.copy(alpha = 0.7f))
                        } else if (webServerState.urls.isEmpty()) {
                            Text(
                                "已监听端口 ${webServerState.port}，但未检测到局域网 Wi-Fi IP，请确认手机已连接 Wi-Fi。",
                                fontSize = 12.sp,
                                color = Color(0xFFFBBF24)
                            )
                        } else {
                            Text(
                                "服务运行中 · 在线浏览器: ${webServerState.clientCount}",
                                fontSize = 12.sp,
                                color = Color(0xFF34D399),
                                fontWeight = FontWeight.Medium
                            )
                            SelectionContainer {
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    webServerState.urls.forEach { url ->
                                        Text(
                                            text = url,
                                            fontFamily = FontFamily.Monospace,
                                            fontSize = 13.sp,
                                            color = Color(0xFF60D5FF)
                                        )
                                    }
                                }
                            }
                            Text(
                                "提示：网址末尾加 ?transparent=1 可透明背景，适合 OBS 浏览器源叠加。",
                                fontSize = 11.sp,
                                color = Color.White.copy(alpha = 0.6f)
                            )
                            OutlinedButton(
                                onClick = {
                                    val firstUrl = webServerState.urls.first()
                                    clipboard.setText(AnnotatedString(firstUrl))
                                    Toast.makeText(context, "已复制: $firstUrl", Toast.LENGTH_SHORT).show()
                                }
                            ) { Text("复制网址") }
                        }
                    }
                }

                Spacer(Modifier.height(2.dp))
                HorizontalDivider(color = Color.White.copy(alpha = 0.14f))
                Spacer(Modifier.height(2.dp))

                Text("Android TV / 桌面 UDP 推送", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                Text("请先启动电视端或电脑接收器，将两台设备连接到同一局域网。", fontSize = 12.sp, color = Color.White.copy(alpha = 0.70f))
                OutlinedTextField(
                    value = address,
                    onValueChange = {
                        address = it.take(15)
                        result = ""
                    },
                    label = { Text("接收端 IPv4") },
                    placeholder = { Text("192.168.1.20") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                TextButton(
                    enabled = target != null && !sending,
                    colors = dialogBtnColors,
                    onClick = {
                        val recipient = target ?: return@TextButton
                        sending = true
                        scope.launch {
                            try {
                                result = if (sendTest(recipient)) "测试字幕已发出，请在接收端确认。"
                                else "无法发送，请检查当前网络。"
                            } finally {
                                sending = false
                            }
                        }
                    }
                ) { Text("发送测试") }
                if (result.isNotEmpty()) Text(result, fontSize = 12.sp)
                if (initialAddress != null) {
                    TextButton(enabled = !sending, colors = dialogBtnColors, onClick = { onSave(null) }) { Text("关闭 UDP 推送") }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = target != null && !sending,
                colors = dialogBtnColors,
                onClick = { target?.hostAddress?.let(onSave) }
            ) { Text("保存 UDP 地址") }
        },
        dismissButton = { TextButton(colors = dialogBtnColors, onClick = onDismiss) { Text("关闭") } }
    )
}
