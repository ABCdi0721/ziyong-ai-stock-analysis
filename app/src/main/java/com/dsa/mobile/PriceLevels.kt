package com.dsa.mobile

import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * 详情页「支撑 / 压力」位（v2.12.103）
 *
 * 取法：现价下方最近的「技术位」当支撑，上方最近的当压力。
 * 候选位 = MA5 / MA10 / MA20 / MA60 + 布林上轨 / 下轨 + 近 20 日高低 + 近 60 日高低。
 * - 偏离现价 >15% 的候选不参与（太远没有参考意义）
 * - 偏离 <0.5% 的候选也不参与（几乎等于现价本身，容易来回误报）
 * 某一侧一个候选都没有时（连板创新高 / 一路新低），用 1.5 倍 ATR(14) 推算，basis 标注「ATR推算」。
 *
 * 纯技术位参考，不参与买卖信号，也不改变 Analyzer 的评分。
 */
object PriceLevels {

    data class Levels(
        val support: Double,
        val resistance: Double,
        val supportBasis: String,
        val resistanceBasis: String
    )

    /** 候选位与现价的最大偏离 */
    private const val MAX_DIST = 0.15

    /** 候选位与现价的最小偏离（低于此视为贴在现价上） */
    private const val MIN_DIST = 0.005

    fun compute(bars: List<KLineBar>, price: Double): Levels? {
        if (price <= 0 || bars.size < 5) return null
        val n = bars.size
        val close = DoubleArray(n) { bars[it].close }
        val high = DoubleArray(n) { bars[it].high }
        val low = DoubleArray(n) { bars[it].low }

        val supports = ArrayList<Pair<Double, String>>()
        val resistances = ArrayList<Pair<Double, String>>()

        fun add(v: Double, tag: String) {
            if (v.isNaN() || v.isInfinite() || v <= 0) return
            val dist = (v - price) / price
            val absDist = abs(dist)
            if (absDist < MIN_DIST || absDist > MAX_DIST) return
            if (dist < 0) supports.add(v to tag) else resistances.add(v to tag)
        }

        // 均线
        add(Indicators.sma(close, 5).last(), "MA5")
        add(Indicators.sma(close, 10).last(), "MA10")
        if (n >= 20) add(Indicators.sma(close, 20).last(), "MA20")
        if (n >= 60) add(Indicators.sma(close, 60).last(), "MA60")

        // 布林通道
        if (n >= 20) {
            val (_, up, lo) = Indicators.boll(close)
            add(up.last(), "布林上轨")
            add(lo.last(), "布林下轨")
        }

        // 近 20 / 60 日高低点
        val w20 = bars.takeLast(minOf(20, n))
        add(w20.maxOf { it.high }, "20日高点")
        add(w20.minOf { it.low }, "20日低点")
        if (n >= 40) {
            val w60 = bars.takeLast(minOf(60, n))
            add(w60.maxOf { it.high }, "60日高点")
            add(w60.minOf { it.low }, "60日低点")
        }

        var support = supports.maxByOrNull { it.first }
        var resistance = resistances.minByOrNull { it.first }

        // 一侧无候选时按 ATR 推算
        val atr = if (n >= 15) Indicators.atr(high, low, close, 14).last() else Double.NaN
        val step = if (!atr.isNaN() && atr > 0) atr * 1.5 else price * 0.03
        if (support == null) support = (price - step) to "ATR推算"
        if (resistance == null) resistance = (price + step) to "ATR推算"

        val s = support.first
        val r = resistance.first
        if (s <= 0 || s >= price || r <= price || s >= r) return null
        return Levels(round2(s), round2(r), support.second, resistance.second)
    }

    private fun round2(v: Double): Double = (v * 100).roundToLong() / 100.0
}
