package com.dsa.mobile

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/**
 * v2.12.83：触感震动工具。
 *
 * - [vibrateDone]：多智能体分析完成提醒，受「主题外观 · 分析完成震动提醒」开关控制；
 *   关闭、设备无震动器或调用异常时静默返回，不阻断分析主流程。
 * - [feedback]：开关切换等即时交互反馈，不受提醒开关约束（用于设置页内预览）。
 */
object Haptic {

    private fun vibrator(ctx: Context): Vibrator? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val mgr = ctx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                mgr?.defaultVibrator?.takeIf { it.hasVibrator() }
            } else {
                @Suppress("DEPRECATION")
                val v = ctx.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                v?.takeIf { it.hasVibrator() }
            }
        } catch (e: Exception) {
            null
        }
    }

    /** 分析完成：两段短震（起振 0ms → 70ms → 停 60ms → 70ms），不循环 */
    fun vibrateDone(ctx: Context) {
        if (!Prefs.notifyVibrate(ctx)) return
        play(ctx, longArrayOf(0, 70, 60, 70))
    }

    /** 设置页开关切换的轻反馈，不读提醒开关 */
    fun feedback(ctx: Context) {
        play(ctx, longArrayOf(0, 30))
    }

    private fun play(ctx: Context, pattern: LongArray) {
        val v = vibrator(ctx) ?: return
        try {
            val effect = VibrationEffect.createWaveform(pattern, -1)
            v.vibrate(effect)
        } catch (e: Exception) {
            // 震动失败不影响主流程
        }
    }
}
