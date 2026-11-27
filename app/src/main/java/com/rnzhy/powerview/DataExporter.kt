package com.rnzhy.powerview

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 把记录导出为 CSV，保存到系统下载文件夹。
 *
 * - Android 10+：走 `MediaStore.Downloads`，无需任何存储权限；
 * - Android 7~9：写公共 Download 目录，需要 `WRITE_EXTERNAL_STORAGE`
 *   运行时权限（manifest 已按 maxSdkVersion=28 声明）。
 *
 * 数值与界面一致：电压 / 电流 / 功率按当前的双电芯与 mA 设置换算，
 * 时间为设备本地时间，充电状态用 1/0 表示。
 */
object DataExporter {

    /** 导出结果：count ≤ 0 表示没有数据或失败，message 供 Toast 直接展示。 */
    data class Result(val count: Int, val fileName: String, val message: String)

    private const val HEADER =
        "time,power_w,voltage_v,current_a,temperature_c,level_percent,charging"

    private const val MIME_CSV = "text/csv"

    suspend fun exportToDownloads(context: Context, scale: DisplayScale): Result =
        withContext(Dispatchers.IO) {
            val samples = PowerRecorder.all()
            if (samples.isEmpty()) {
                return@withContext Result(0, "", "没有可导出的记录")
            }

            val stampFmt = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
            val timeFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
            // 文件名的时间区间 = 导出数据的首尾采样时刻
            val fileName = "powerView_" +
                stampFmt.format(Date(samples.first().timestamp)) + "-" +
                stampFmt.format(Date(samples.last().timestamp)) + "_data.csv"

            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    writeViaMediaStore(context, fileName, samples, scale, timeFmt)
                } else {
                    writeViaLegacyFile(fileName, samples, scale, timeFmt)
                }
                Result(samples.size, fileName, "已导出 ${samples.size} 条记录到下载文件夹")
            }.getOrElse {
                Result(-1, fileName, "导出失败：${it.message ?: "未知错误"}")
            }
        }

    private fun writeViaMediaStore(
        context: Context,
        fileName: String,
        samples: List<PowerSample>,
        scale: DisplayScale,
        timeFmt: SimpleDateFormat,
    ) {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, MIME_CSV)
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
        }
        val uri = context.contentResolver
            .insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("无法在下载文件夹创建文件")
        context.contentResolver.openOutputStream(uri)?.use { stream ->
            BufferedWriter(OutputStreamWriter(stream, Charsets.UTF_8)).use { writer ->
                writeCsv(writer, samples, scale, timeFmt)
            }
        } ?: throw IllegalStateException("无法写入文件")
    }

    private fun writeViaLegacyFile(
        fileName: String,
        samples: List<PowerSample>,
        scale: DisplayScale,
        timeFmt: SimpleDateFormat,
    ) {
        val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (!dir.exists()) dir.mkdirs()
        val file = File(dir, fileName)
        FileOutputStream(file).use { stream ->
            BufferedWriter(OutputStreamWriter(stream, Charsets.UTF_8)).use { writer ->
                writeCsv(writer, samples, scale, timeFmt)
            }
        }
    }

    private fun writeCsv(
        writer: BufferedWriter,
        samples: List<PowerSample>,
        scale: DisplayScale,
        timeFmt: SimpleDateFormat,
    ) {
        writer.appendLine(HEADER)
        for (s in samples) {
            writer.appendLine(
                buildString {
                    append(timeFmt.format(Date(s.timestamp))).append(',')
                    append(String.format(Locale.US, "%.3f", s.powerW(scale))).append(',')
                    append(String.format(Locale.US, "%.3f", s.voltageMv(scale) / 1000f)).append(',')
                    append(String.format(Locale.US, "%.4f", s.absCurrentUa(scale) / 1_000_000f)).append(',')
                    if (s.temperatureC.isNaN()) append("") else append(String.format(Locale.US, "%.1f", s.temperatureC))
                    append(',')
                    if (s.levelPercent < 0) append("") else append(s.levelPercent.toString())
                    append(',')
                    append(if (s.charging) 1 else 0)
                }
            )
        }
    }
}
