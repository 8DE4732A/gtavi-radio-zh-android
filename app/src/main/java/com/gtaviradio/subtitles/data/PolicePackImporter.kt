package com.gtaviradio.subtitles.data

import android.content.Context
import android.net.Uri
import android.os.StatFs
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.zip.ZipException
import java.util.zip.ZipInputStream

data class ImportProgress(
    val bytesWritten: Long,
    val totalBytes: Long,
    val currentFile: String
)

class PolicePackImporter(private val context: Context) {
    private val packsRoot = File(context.filesDir, "packs")
    private val targetDir = File(packsRoot, "police")
    private val stagingDir = File(packsRoot, "police.tmp")

    companion object {
        private const val MIN_FREE_BYTES = 2_400_000_000L // ~2.24 GiB safety margin
        private const val MIN_EXPECTED_ZIP_BYTES = 1_500_000_000L // ~1.40 GiB sanity floor (full pack ~1.87 GiB)
        private val REQUIRED_FILES = setOf(
            "manifest.json",
            "fp_index.bin",
            "subtitles.sqlite",
            "dct.entries.bin",
            "dct.packets.bin"
        )
        private val ALLOWED_FILES = REQUIRED_FILES + setOf(
            "spectral.entries.bin",
            "spectral.packets.bin"
        )
    }

    fun isInstalled(): Boolean {
        return REQUIRED_FILES.all { File(targetDir, it).exists() }
    }

    suspend fun importFromZip(
        uri: Uri,
        onProgress: (ImportProgress) -> Unit
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val stat = StatFs(context.filesDir.absolutePath)
            if (stat.availableBytes < MIN_FREE_BYTES) {
                val availGb = stat.availableBytes / (1024.0 * 1024.0 * 1024.0)
                throw IllegalStateException("手机剩余空间不足（当前可用 %.2f GB，需要至少 2.3 GB）".format(availGb))
            }

            val zipSize = queryZipSize(uri)
            if (zipSize in 1 until MIN_EXPECTED_ZIP_BYTES) {
                val sizeGb = zipSize / (1024.0 * 1024.0 * 1024.0)
                throw IllegalStateException(
                    "所选文件体积异常（仅 %.2f GB），police_pack.zip 完整大小约为 1.87 GB，可能是下载未完成或选择了错误文件，请重新完整下载后再导入。".format(sizeGb)
                )
            }

            if (stagingDir.exists()) stagingDir.deleteRecursively()
            stagingDir.mkdirs()

            val expectedTotalBytes = 2_103_000_000L
            var totalWritten = 0L
            var lastReportBytes = -1L
            var entriesExtracted = 0
            val buf = ByteArray(1024 * 1024)

            val rawStream = context.contentResolver.openInputStream(uri)
                ?: throw IllegalStateException("无法打开所选 ZIP 文件")

            try {
                rawStream.use { raw ->
                    ZipInputStream(BufferedInputStream(raw, 1024 * 1024)).use { zis ->
                        while (true) {
                            val entry = zis.nextEntry ?: break
                            if (entry.isDirectory) {
                                zis.closeEntry()
                                continue
                            }
                            val name = entry.name.substringAfterLast('/')
                            if (name.contains("..") || name !in ALLOWED_FILES) {
                                zis.closeEntry()
                                continue
                            }
                            val outFile = File(stagingDir, name)
                            FileOutputStream(outFile).use { fos ->
                                while (true) {
                                    val n = zis.read(buf)
                                    if (n <= 0) break
                                    fos.write(buf, 0, n)
                                    totalWritten += n
                                    if (totalWritten - lastReportBytes >= 4 * 1024 * 1024) {
                                        lastReportBytes = totalWritten
                                        onProgress(ImportProgress(totalWritten, expectedTotalBytes, name))
                                    }
                                }
                            }
                            entriesExtracted++
                            zis.closeEntry()
                        }
                    }
                }
            } catch (e: Exception) {
                val msg = e.message.orEmpty()
                when (e) {
                    is ZipException, is EOFException, is IOException -> {
                        throw IllegalStateException(
                            "压缩包校验失败或下载不完整（${msg.ifBlank { e.javaClass.simpleName }}）。常见原因：文件未下载完整、从网盘在线预览/未落盘直接读取或传输中断。请先将 police_pack.zip（约 1.87 GB）完整下载到手机本地存储后重试。",
                            e
                        )
                    }
                    else -> throw e
                }
            }

            if (entriesExtracted == 0) {
                throw IllegalStateException("压缩包内未找到有效的警用电台数据文件，请确认选择的是正确的 police_pack.zip。")
            }

            for (req in REQUIRED_FILES) {
                if (!File(stagingDir, req).exists()) {
                    throw IllegalStateException("压缩包缺少必要文件: $req")
                }
            }
            val manifest = JSONObject(File(stagingDir, "manifest.json").readText())
            if (manifest.optString("id") != "police") {
                throw IllegalStateException("无效的警用电台扩展包 (id=${manifest.optString("id")})")
            }

            onProgress(ImportProgress(totalWritten, totalWritten, "正在完成安装..."))
            if (targetDir.exists()) targetDir.deleteRecursively()
            if (!stagingDir.renameTo(targetDir)) {
                throw IllegalStateException("移动扩展包目录失败")
            }
        }.onFailure {
            if (stagingDir.exists()) stagingDir.deleteRecursively()
        }
    }

    suspend fun remove(): Boolean = withContext(Dispatchers.IO) {
        if (stagingDir.exists()) stagingDir.deleteRecursively()
        if (targetDir.exists()) targetDir.deleteRecursively() else true
    }

    private fun queryZipSize(uri: Uri): Long {
        val fdLen = runCatching {
            context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
        }.getOrDefault(-1L)
        if (fdLen > 0L) return fdLen

        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
                val idx = c.getColumnIndex(OpenableColumns.SIZE)
                if (idx >= 0 && c.moveToFirst() && !c.isNull(idx)) c.getLong(idx) else -1L
            } ?: -1L
        }.getOrDefault(-1L)
    }
}
