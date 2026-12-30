package com.dsa.mobile

/**
 * v2.12.84 「布林突破·MA60多头」通达信选股公式复刻（日K 顺序：旧 → 新）。
 *
 * 公式原文：
 * ```
 * MID:=MA(CLOSE,20);
 * TMP:=STD(CLOSE,20);
 * TOP:=MID+2*TMP;
 * BOTTOM:=MID-2*TMP;
 * BOLLB:=(CLOSE-BOTTOM)/(TOP-BOTTOM);
 * WIDTH:=0.6*(TOP-BOTTOM)/MID;
 * DIF:=EMA(CLOSE,12)-EMA(CLOSE,26);
 * DEA:=EMA(DIF,9);
 * MACD:=2*(DIF-DEA);
 * SD:=REF(C,1)<REF(C,2) AND REF(C,2)<REF(C,3);
 * MA60:=MA(C,60);
 * B条件:=CROSS(BOLLB,WIDTH) AND MACD>=REF(MACD,1) AND NOT(SD)
 *         AND C>MA60 AND MA60>REF(MA60,1);
 * XG:B条件;
 * ```
 * 口径对齐工程内 [Indicators]：MA 为简单移动平均；STD 为总体标准差（ddof=0）；
 * EMA 为 ewm(span, adjust=false)；MACD 柱 = (DIF−DEA)×2。
 * CROSS(A,B)：今日 A>B 且昨日 A≤B。
 */
object BollMa60Rule {

    data class Verdict(val passed: Boolean, val reasons: List<String> = emptyList())

    /**
     * 复核最近一根日K 是否满足公式。返回 null 表示数据不足 / 指标无效，不据此放行。
     */
    fun evaluate(bars: List<KLineBar>): Verdict? {
        val n = bars.size
        // MA60 及其昨日值 + SD 所需前三日收盘，至少 61 根；取 62 留余量
        if (n < 62) return null

        val close = DoubleArray(n) { bars[it].close }
        val mid20 = Indicators.sma(close, 20)
        val boll = Indicators.boll(close, 20, 2.0) // Triple(mid, up, low)
        val macdTriple = Indicators.macd(close)
        val macd = macdTriple.third
        val ma60 = Indicators.sma(close, 60)

        val i = n - 1
        val p = i - 1
        if (mid20[i].isNaN() || mid20[p].isNaN() ||
            boll.second[i].isNaN() || boll.third[i].isNaN() ||
            boll.second[p].isNaN() || boll.third[p].isNaN() ||
            ma60[i].isNaN() || ma60[p].isNaN() ||
            macd[i].isNaN() || macd[p].isNaN()
        ) return null

        fun bandAt(idx: Int): Pair<Double, Double> {
            val up = boll.second[idx]
            val low = boll.third[idx]
            val m = mid20[idx]
            val bollb = if (up > low) (close[idx] - low) / (up - low) else Double.NaN
            val width = if (m > 0) 0.6 * (up - low) / m else Double.NaN
            return bollb to width
        }

        val (bollbNow, widthNow) = bandAt(i)
        val (bollbPrev, widthPrev) = bandAt(p)
        if (bollbNow.isNaN() || widthNow.isNaN() || bollbPrev.isNaN() || widthPrev.isNaN()) return null

        // ① BOLLB 上穿 WIDTH
        val crossUp = bollbNow > widthNow && bollbPrev <= widthPrev
        // ② MACD 柱今日 ≥ 昨日
        val macdUp = macd[i] >= macd[p]
        // ③ 前两日不是连续两天下跌（SD：昨日 < 前日 且 前日 < 三日前）
        val sd = close[p] < close[p - 1] && close[p - 1] < close[p - 2]
        // ④ 现价站上 MA60
        val aboveMa60 = close[i] > ma60[i]
        // ⑤ MA60 今日 > 昨日（60 日线多头向上）
        val ma60Up = ma60[i] > ma60[p]

        val reasons = mutableListOf<String>()
        if (crossUp) reasons.add("BOLLB 上穿带宽阈值")
        if (macdUp) reasons.add("MACD 柱未走弱")
        if (!sd) reasons.add("前两日非连续下跌")
        if (aboveMa60) reasons.add("站上 MA60")
        if (ma60Up) reasons.add("MA60 向上")

        return Verdict(crossUp && macdUp && !sd && aboveMa60 && ma60Up, reasons)
    }
}
