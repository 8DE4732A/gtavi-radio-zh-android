package com.gtaviradio.subtitles.data

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipInputStream

/** Installs user-supplied base packs without extracting arbitrary archive paths. */
class BasePackImporter(private val context: Context) {
    suspend fun importFromZip(uri: Uri): Result<Unit> = withContext(Dispatchers.IO) {
        val packsRoot = File(context.filesDir, "packs")
        var staging: File? = null
        val installed = mutableListOf<File>()
        try {
            check(packsRoot.isDirectory || packsRoot.mkdirs()) { "无法创建资源目录" }
            val workDir = Files.createTempDirectory(packsRoot.toPath(), ".base-").toFile()
            staging = workDir
            val kinds = ResourcePackManager.BUNDLED_PACK_IDS
            val required = setOf("manifest.json", "fp_index.bin", "subtitles.sqlite")
            val limits = mapOf(
                "manifest.json" to 128L * 1024,
                "fp_index.bin" to 1_000_000_000L,
                "subtitles.sqlite" to 800_000_000L,
                "conversations.bin" to 256_000_000L,
            )
            val seen = mutableSetOf<Pair<String, String>>()
            var total = 0L
            var entries = 0
            val input = context.contentResolver.openInputStream(uri) ?: error("无法打开 ZIP")
            ZipInputStream(BufferedInputStream(input)).use { zip ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    ensureActive()
                    val entry = zip.nextEntry ?: break
                    require(++entries <= 64) { "ZIP 包含过多文件" }
                    val parts = entry.name.trimEnd('/').split('/')
                    require(parts.none { it.isEmpty() || it == "." || it == ".." || '\\' in it }) {
                        "ZIP 含非法路径"
                    }
                    if (entry.isDirectory) {
                        require(zip.read() == -1) { "ZIP 目录项含有意外数据" }
                        continue
                    }
                    val name = parts.last()
                    val kind = parts.getOrNull(parts.lastIndex - 1)
                    require(kind != null && kind in kinds && name in limits) { "ZIP 含非基础资源文件" }
                    require(seen.add(kind to name)) { "ZIP 含重复资源文件" }
                    val dir = File(workDir, kind)
                    check(dir.isDirectory || dir.mkdir())
                    val out = File(dir, name)
                    out.outputStream().buffered().use { writer ->
                        var count = 0L
                        while (true) {
                            ensureActive()
                            val n = zip.read(buffer)
                            if (n < 0) break
                            count += n
                            total += n
                            require(count <= limits.getValue(name) && total <= 2_000_000_000L) {
                                "ZIP 解压大小超出上限"
                            }
                            writer.write(buffer, 0, n)
                        }
                        require(count > 0L) { "ZIP 含空资源文件" }
                    }
                    zip.closeEntry()
                }
            }

            for (kind in kinds) {
                require(required.all { (kind to it) in seen }) { "ZIP 缺少 $kind 必需资源" }
                val manifest = JSONObject(File(workDir, "$kind/manifest.json").readText())
                require(manifest.optString("id") == kind && manifest.optString("format") == "GSFPIDX1") {
                    "$kind 资源格式不正确"
                }
            }
            ensureActive()
            for (kind in kinds) {
                val target = File(packsRoot, kind)
                // Keep pre-existing (including APK-bundled) resources unchanged.
                if (target.exists()) continue
                Files.move(File(workDir, kind).toPath(), target.toPath())
                installed.add(target)
            }
            Result.success(Unit)
        } catch (e: Exception) {
            installed.forEach { it.deleteRecursively() }
            if (e is CancellationException) throw e
            Result.failure(e)
        } finally {
            staging?.deleteRecursively()
        }
    }
}
