package io.github.yuxiximyxx.wetypeinline

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import java.io.File

/**
 * 总开关配置的跨进程通道（沿用 QuickGesture/HonorShadeClock 在
 * 小乐真机验过的落盘通道）：设置应用把配置写成小文件
 * /sdcard/Download/WeTypeInline/config.txt（经 MediaStore 写入，
 * 普通应用对公共 Download 目录的合规写路径）；系统框架
 * （system_server）里的闸门 hook 用普通文件 IO 读，决定是否给
 * 微信输入法放行内联建议。
 *
 * 为什么只在 system_server 侧读配置：内联会话的生杀大权在
 * 系统侧——闸门不开，填充框架根本不会向输入法要内联请求，
 * 输入法侧的 hook 只是被动等请求，天然无事可做。所以一处
 * 配置读取点就够，输入法进程不需要读文件（微信输入法是普通
 * 应用、scoped storage 下也读不了别人写在 Download 的文件）。
 *
 * config.txt 格式（一行一键）：
 *   enabled=1   总开关（1=开、0=关）
 *
 * 缺失/读不到一律按「开」处理：刚装好模块还没打开过设置页时
 * 功能必须直接可用，不能重蹈 WeType-Tool 那种静默不生效。
 * 副本收敛（与 QuickGesture 同口径）：MediaStore 写入在卸载
 * 重装后可能产生「config (n).txt」副本；写侧先删尽本安装拥有
 * 的全部候选再写一份、写后回读校验；读侧把正本与全部副本都
 * 当候选、取 mtime 最新的一份。
 */
data class InlineConfig(
    val enabled: Boolean = true,
)

object ConfigStore {

    const val CONFIG_REL_DIR = "Download/WeTypeInline"
    const val CONFIG_NAME = "config.txt"

    val BASE_DIR = File("/sdcard/Download/WeTypeInline")
    val CONFIG_FILE = File(BASE_DIR, CONFIG_NAME)

    private val CONFIG_CANDIDATE_NAME = Regex("""config( \(\d+\))?\.txt""")

    fun format(config: InlineConfig): String =
        "enabled=${if (config.enabled) 1 else 0}\n"

    fun parse(text: String): InlineConfig {
        var enabled = true
        for (rawLine in text.split('\n')) {
            val line = rawLine.trim()
            val eq = line.indexOf('=')
            if (eq <= 0) continue
            val key = line.substring(0, eq).trim()
            val value = line.substring(eq + 1).trim()
            if (key == "enabled") {
                enabled = value == "1" || value.equals("true", true)
            }
        }
        return InlineConfig(enabled)
    }

    /**
     * hook 侧读取（普通文件 IO）：正本与全部「config (n).txt」
     * 副本都是候选，取 mtime 最新的一份。无任何可读候选返回
     * null（调用方按默认开处理）。
     */
    fun readConfig(): InlineConfig? {
        val files = try {
            BASE_DIR.listFiles() ?: emptyArray()
        } catch (t: Throwable) {
            emptyArray()
        }
        var best: File? = null
        for (f in files) {
            if (!f.isFile || !CONFIG_CANDIDATE_NAME.matches(f.name)) continue
            if (best == null || f.lastModified() > best.lastModified()) best = f
        }
        val file = best ?: return null
        return try {
            parse(file.readText())
        } catch (t: Throwable) {
            null
        }
    }
}

/**
 * 设置侧写入（MediaStore）：普通应用对 /sdcard/Download 无直接
 * 文件写权限，经 MediaStore.Files 创建的自有文件可免权限写入/
 * 覆写/删除。写法与 QuickGesture 的 ConfigWriter 同源。
 */
object ConfigWriter {

    private val FILES_URI: Uri = MediaStore.Files.getContentUri("external")
    private val CONFIG_FILE_NAME = Regex("""config( \(\d+\))?\.txt""")

    /**
     * 写入配置（调用方需在 IO 线程执行）；返回是否经回读校验
     * 确认落盘。口径：先删尽本安装拥有的全部 config 候选，
     * 再写一份，最后回读校验内容一致才算成功。
     */
    fun writeConfig(context: Context, config: InlineConfig): Boolean {
        val bytes = ConfigStore.format(config).toByteArray(Charsets.UTF_8)
        deleteOwnCandidates(context)
        if (!writeFile(context, ConfigStore.CONFIG_NAME, bytes)) return false
        return verifyOwnContent(context, bytes)
    }

    private fun ownCandidates(context: Context): List<Uri> {
        val cr = context.contentResolver
        val out = ArrayList<Uri>()
        try {
            cr.query(
                FILES_URI,
                arrayOf(
                    MediaStore.MediaColumns._ID,
                    MediaStore.MediaColumns.RELATIVE_PATH,
                    MediaStore.MediaColumns.DISPLAY_NAME,
                ),
                "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?",
                arrayOf(ConfigStore.CONFIG_REL_DIR + "/%"),
                null,
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndex(MediaStore.MediaColumns._ID)
                val relIdx = cursor.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
                val nameIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                while (cursor.moveToNext()) {
                    val rel = cursor.getString(relIdx) ?: continue
                    val name = cursor.getString(nameIdx) ?: continue
                    if (rel.trim('/') != ConfigStore.CONFIG_REL_DIR) continue
                    if (!CONFIG_FILE_NAME.matches(name)) continue
                    out.add(ContentUris.withAppendedId(FILES_URI, cursor.getLong(idIdx)))
                }
            }
        } catch (t: Throwable) {
            // 尽力而为
        }
        return out
    }

    private fun deleteOwnCandidates(context: Context) {
        val cr = context.contentResolver
        for (uri in ownCandidates(context)) {
            try {
                cr.delete(uri, null, null)
            } catch (t: Throwable) {
                // 尽力而为
            }
        }
    }

    private fun verifyOwnContent(context: Context, expect: ByteArray): Boolean {
        val cr = context.contentResolver
        for (uri in ownCandidates(context)) {
            try {
                val data = cr.openInputStream(uri)?.use { it.readBytes() } ?: continue
                if (data.contentEquals(expect)) return true
            } catch (t: Throwable) {
                // 读不出的候选跳过
            }
        }
        return false
    }

    private fun writeFile(context: Context, name: String, data: ByteArray): Boolean {
        val cr = context.contentResolver
        val rel = ConfigStore.CONFIG_REL_DIR + "/"
        return try {
            val uri = queryUri(cr, rel, name) ?: insertFile(cr, rel, name) ?: return false
            val out = cr.openOutputStream(uri, "wt") ?: return false
            out.use { it.write(data) }
            true
        } catch (t: Throwable) {
            false
        }
    }

    private fun queryUri(
        cr: android.content.ContentResolver,
        rel: String,
        name: String,
    ): Uri? {
        return try {
            cr.query(
                FILES_URI,
                arrayOf(MediaStore.MediaColumns._ID),
                "${MediaStore.MediaColumns.RELATIVE_PATH}=? AND ${MediaStore.MediaColumns.DISPLAY_NAME}=?",
                arrayOf(rel, name),
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    ContentUris.withAppendedId(FILES_URI, cursor.getLong(0))
                } else {
                    null
                }
            }
        } catch (t: Throwable) {
            null
        }
    }

    private fun insertFile(
        cr: android.content.ContentResolver,
        rel: String,
        name: String,
    ): Uri? {
        return try {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.RELATIVE_PATH, rel)
                put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
            }
            cr.insert(FILES_URI, values)
        } catch (t: Throwable) {
            null
        }
    }
}
