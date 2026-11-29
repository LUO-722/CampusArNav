package com.campus.arnav.core

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File

/**
 * 把应用私有文件（导出的 .ics 给日历、.json 给文件管理 / 聊天）通过系统分享面板交出去。
 *
 * 只开放 `cacheDir/exports/`（见 `res/xml/file_paths.xml`），所以待分享文件必须写在那里；
 * 分享失败时文件仍留在应用目录，提示里带上路径，用户不会「点了没反应又找不到文件」。
 */
object FileShare {

    /** FileProvider 的 authority 后缀，与 AndroidManifest 里的 `${applicationId}.fileprovider` 对应。 */
    private const val AUTHORITY_SUFFIX = ".fileprovider"

    /** 失败兜底：文件还在本机应用目录，把绝对路径告诉用户。 */
    private fun fallback(ctx: Context, file: File) {
        Toast.makeText(
            ctx,
            "没有可用的分享应用，已保存到应用目录：" + file.absolutePath,
            Toast.LENGTH_LONG
        ).show()
    }

    /**
     * 分享一个应用私有文件。
     *
     * @return true 表示已拉起系统分享面板；false 表示没有可用应用或 URI 无法生成（已 toast 提示）。
     */
    fun share(ctx: Context, file: File, mime: String, subject: String, chooserTitle: String): Boolean {
        val uri = try {
            FileProvider.getUriForFile(ctx, ctx.packageName + AUTHORITY_SUFFIX, file)
        } catch (e: IllegalArgumentException) {
            // 文件不在 file_paths.xml 允许的目录里，或 provider 未正确合并
            fallback(ctx, file)
            return false
        }
        val send = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, subject)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(send, chooserTitle)
        // Context 不是 Activity 时（如从 Tabs 内部拿的 applicationContext）必须新开任务栈
        if (ctx !is Activity) chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            ctx.startActivity(chooser)
            true
        } catch (e: ActivityNotFoundException) {
            fallback(ctx, file)
            false
        } catch (e: IllegalArgumentException) {
            fallback(ctx, file)
            false
        }
    }
}