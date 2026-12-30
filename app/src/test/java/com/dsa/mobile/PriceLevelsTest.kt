package com.dsa.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v2.12.103 详情页「支撑 / 压力」位单测（纯 JVM，不依赖网络）
 * 覆盖：就近取值、贴价与过远候选剔除、创新高/创新低时 ATR 兜底、数据不足降级。
 */
class PriceLevelsTest {

    private fun bars(closes: List<Double>, swing: Double = 0.01): List<KLineBar> =
        closes.mapIndexed { i, c ->
            KLineBar(
                date = "2026-01-%02d".format(i % 28 + 1),
                open = c,
                high = c * (1 + swing),
                low = c * (1 - swing),
                close = c,
                volume = 100_000L
            )
        }

    /** 平盘 40 根：MA5/10/20/60 都在现价下方 0.79%，支撑应取均线，压力走 ATR 兜底 */
    @Test
    fun 平盘时支撑取最近均线_压力走ATR兜底() {
        val list = bars(List(40) { 15.10 })
        val lv = PriceLevels.compute(list, 15.22)
        assertNotNull(lv)
        lv!!
        assertEquals(15.10, lv.support, 0.001)
        assertEquals("MA5", lv.supportBasis)
        assertTrue("压力应高于现价", lv.resistance > 15.22)
        assertEquals("ATR推算", lv.resistanceBasis)
    }

    /** 阶梯上行、现价站上近期所有高价：上方无技术位，压力必须靠 ATR 推算且高于现价 */
    @Test
    fun 创新高时压力用ATR推算() {
        val closes = (0 until 60).map { 12.0 + it * 0.05 }
        val list = bars(closes)
        val price = 15.12          // 高于最后一根的最高价 14.95×1.01
        val lv = PriceLevels.compute(list, price)
        assertNotNull(lv)
        lv!!
        assertTrue(lv.support < price)
        assertTrue(lv.resistance > price)
        assertTrue("上方已无技术位，压力应走 ATR 推算", lv.resistanceBasis == "ATR推算")
    }

    /** 阶梯下行、现价跌破全部均线与低点：支撑靠 ATR 推算 */
    @Test
    fun 创新低时支撑用ATR推算() {
        val closes = (0 until 60).map { 15.0 - it * 0.05 }
        val list = bars(closes)
        val price = closes.last() - 0.5
        val lv = PriceLevels.compute(list, price)
        assertNotNull(lv)
        lv!!
        assertTrue(lv.support < price)
        assertTrue(lv.resistance > price)
        assertEquals("ATR推算", lv.supportBasis)
    }

    /** 压力取上方最近的技术位：布林上轨 15.39 比 20 日高点 15.76 更近，应取前者 */
    @Test
    fun 压力取上方最近技术位() {
        val closes = ArrayList<Double>()
        repeat(20) { closes.add(15.0) }
        closes.add(15.60)          // 拉升出 20 日高
        repeat(19) { closes.add(15.20) }
        val list = bars(closes)
        val lv = PriceLevels.compute(list, 15.21)
        assertNotNull(lv)
        lv!!
        assertTrue("压力应在现价上方", lv.resistance > 15.21)
        assertEquals("布林上轨", lv.resistanceBasis)
        assertEquals(15.39, lv.resistance, 0.02)
        assertTrue("支撑应在现价下方", lv.support < 15.21)
    }

    /** K 线不足 5 根时返回 null，UI 该行隐藏 */
    @Test
    fun 数据不足时返回空() {
        assertNull(PriceLevels.compute(bars(List(4) { 10.0 }), 10.0))
        assertNull(PriceLevels.compute(emptyList(), 10.0))
    }

    /** 价格非法时返回 null */
    @Test
    fun 价格非法时返回空() {
        assertNull(PriceLevels.compute(bars(List(40) { 10.0 }), 0.0))
        assertNull(PriceLevels.compute(bars(List(40) { 10.0 }), -1.0))
    }
}
