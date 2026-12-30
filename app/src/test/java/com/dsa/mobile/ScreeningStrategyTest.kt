package com.dsa.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v2.1.0 GitHub 选股策略引擎 JVM 单测
 * 验证 4 个新策略：参数注册、过滤边界、评分档位与权重分支（不依赖网络）
 */
class ScreeningStrategyTest {

    private fun stock(
        code: String = "600000", name: String = "测试",
        price: Double = 10.0, changePct: Double = 2.0,
        volumeRatio: Double = 2.0, turnoverRate: Double = 5.0,
        pe: Double = 20.0, pb: Double = 2.0,
        totalMv: Double = 100.0, amount: Double = 5e8, change60d: Double = 15.0
    ) = ScreenStock(code, name, price, changePct, volumeRatio, turnoverRate, pe, pb, totalMv, amount, change60d)

    private fun strategy(name: String) = Screening.STRATEGIES.first { it.name == name }

    @Test
    fun `策略列表包含4个GitHub新策略`() {
        val names = Screening.STRATEGIES.map { it.name }
        assertTrue("小市值精选", names.contains("小市值精选"))
        assertTrue("涨停捕手", names.contains("涨停捕手"))
        assertTrue("低价动量", names.contains("低价动量"))
        assertTrue("多维量能", names.contains("多维量能"))
        assertEquals(29, Screening.STRATEGIES.size) // 28 内置 + 自定义
    }

    @Test
    fun `小市值精选过滤生效`() {
        val s = strategy("小市值精选")
        // 市值超上限（>80亿）应被过滤
        val big = stock(totalMv = 200.0)
        val small = stock(code = "000001", totalMv = 50.0, pe = 12.0, pb = 1.5, amount = 8e7)
        val kept = Screening.applyFilters(listOf(big, small), s)
        assertEquals(1, kept.size)
        assertEquals("000001", kept[0].code)
        // 亏损股（pe<0）应被过滤（peMin=0）
        val loss = stock(code = "000002", totalMv = 30.0, pe = -5.0)
        assertEquals(1, Screening.applyFilters(listOf(small, loss), s).size)
    }

    @Test
    fun `涨停捕手过滤生效`() {
        val s = strategy("涨停捕手")
        // 涨幅 5-9.5 保留；涨幅 3%（不够强）与 10%（已涨停）过滤
        val strong = stock(code = "600001", changePct = 7.5, volumeRatio = 3.0, turnoverRate = 8.0, pe = 30.0, amount = 2e8)
        val weak = stock(code = "600002", changePct = 3.0, volumeRatio = 1.0, turnoverRate = 2.0, pe = 30.0, amount = 2e8)
        val limitUp = stock(code = "600003", changePct = 10.0, volumeRatio = 4.0, turnoverRate = 9.0, pe = 30.0, amount = 2e8)
        // 亏损股（pe=-2）过滤
        val loss = stock(code = "600004", changePct = 7.0, volumeRatio = 3.0, turnoverRate = 8.0, pe = -2.0, amount = 2e8)
        val kept = Screening.applyFilters(listOf(strong, weak, limitUp, loss), s)
        assertEquals(1, kept.size)
        assertEquals("600001", kept[0].code)
    }

    @Test
    fun `低价动量过滤生效`() {
        val s = strategy("低价动量")
        // 价格 3-15 保留；高价（>15）过滤
        val low = stock(code = "600010", price = 8.0, changePct = 3.0, volumeRatio = 1.5, amount = 1e8, change60d = 25.0)
        val high = stock(code = "600011", price = 30.0, changePct = 3.0, volumeRatio = 1.5, amount = 1e8, change60d = 25.0)
        val kept = Screening.applyFilters(listOf(low, high), s)
        assertEquals(1, kept.size)
        assertEquals("600010", kept[0].code)
    }

    @Test
    fun `多维量能过滤生效`() {
        val s = strategy("多维量能")
        // 低开（-5%~+1.5%）保留；高开（+3%）过滤
        val openLow = stock(code = "600020", changePct = -1.0, volumeRatio = 2.0, turnoverRate = 3.0, amount = 2e8)
        val openHigh = stock(code = "600021", changePct = 3.0, volumeRatio = 2.0, turnoverRate = 3.0, amount = 2e8)
        val kept = Screening.applyFilters(listOf(openLow, openHigh), s)
        assertEquals(1, kept.size)
        assertEquals("600020", kept[0].code)
    }

    @Test
    fun `新策略评分与权重分支正常且排序稳定`() {
        val names = listOf("小市值精选", "涨停捕手", "低价动量", "多维量能")
        val pool = listOf(
            stock("600001", changePct = 7.5, volumeRatio = 3.0, turnoverRate = 8.0, pe = 30.0, pb = 2.5, totalMv = 60.0, amount = 2e8, change60d = 40.0),
            stock("600002", changePct = 1.0, volumeRatio = 1.2, turnoverRate = 2.0, pe = 15.0, pb = 1.2, totalMv = 30.0, amount = 6e7, change60d = 5.0),
            stock("600003", changePct = -2.0, volumeRatio = 2.4, turnoverRate = 3.0, pe = 25.0, pb = 2.0, totalMv = 45.0, amount = 1.5e8, change60d = -8.0)
        )
        for (name in names) {
            val s = strategy(name)
            val filtered = Screening.applyFilters(pool, s)
            val scored = Screening.score(filtered, s)
            assertTrue("$name 评分未崩溃", scored.isNotEmpty())
            // 分数按降序
            for (i in 1 until scored.size) {
                assertTrue("$name 排序异常", scored[i - 1].second >= scored[i].second)
            }
        }
    }

    @Test
    fun `默认策略评分不回归`() {
        val s = strategy("双低选股")
        val pool = listOf(
            stock("600100", price = 8.0, pe = 10.0, pb = 1.0, totalMv = 100.0, amount = 1e8, changePct = 1.0),
            stock("600101", price = 50.0, pe = 60.0, pb = 6.0, totalMv = 500.0, amount = 2e8, changePct = 3.0)
        )
        val scored = Screening.score(Screening.applyFilters(pool, s), s)
        assertEquals(1, scored.size)
        assertEquals("600100", scored[0].first.code)
    }

    @Test
    fun `TickFlow symbol 转换正确`() {
        assertEquals("600519.SH", TickFlowApi.tickSymbol("600519"))
        assertEquals("000001.SZ", TickFlowApi.tickSymbol("000001"))
        assertEquals("300750.SZ", TickFlowApi.tickSymbol("300750"))
        assertEquals("688981.SH", TickFlowApi.tickSymbol("688981"))
        assertEquals("830799.BJ", TickFlowApi.tickSymbol("830799"))
        assertEquals("430047.BJ", TickFlowApi.tickSymbol("430047"))
    }

    @Test
    fun `TickFlow 粗筛忽略量比后完整过滤仍生效`() {
        val s = strategy("涨停捕手")
        // 粗筛（忽略量比）：涨幅达标即可进入候选
        val pool = listOf(
            stock("600001", changePct = 7.5, volumeRatio = 0.0, turnoverRate = 8.0, pe = 30.0, amount = 2e8),
            stock("600002", changePct = 7.0, volumeRatio = 3.0, turnoverRate = 8.0, pe = 30.0, amount = 2e8)
        )
        val pre = Screening.applyFilters(pool, s.copy(vrMin = null, vrMax = null))
        assertEquals(2, pre.size)
        // 完整过滤（补算量比后）：量比不足者剔除
        val final = Screening.applyFilters(pre, s)
        assertEquals(1, final.size)
        assertEquals("600002", final[0].code)
    }

    // ===== v2.12.84 布林突破·MA60多头公式规则 =====

    private fun klineBars(closes: List<Double>): List<KLineBar> =
        closes.mapIndexed { i, c -> KLineBar("2026-${i % 12 + 1}", c, c, c, c, 1000L) }

    /** 缓坡上行后昨日回踩下轨、今日反包：五项条件同时满足 */
    private fun closesBullish(): List<Double> {
        val v = MutableList(60) { 10.0 }
        for (i in 60..115) v.add(10.0 + (i - 59) * 0.015)
        v += listOf(10.70, 10.75, 10.55, 11.00)
        return v
    }

    @Test
    fun `布林MA60规则已注册为内置策略`() {
        assertTrue(Screening.STRATEGIES.any { it.name == "布林突破·MA60多头" })
    }

    @Test
    fun `布林MA60规则：K线不足返回null不兜底放行`() {
        val short = closesBullish().take(40)
        assertTrue(BollMa60Rule.evaluate(klineBars(short)) == null)
    }

    @Test
    fun `布林MA60规则：缓坡反包场景五项条件通过`() {
        val v = klineBars(closesBullish())
        val verdict = BollMa60Rule.evaluate(v)
        assertTrue(verdict != null && verdict.passed)
    }

    @Test
    fun `布林MA60规则：持续下行未站上MA60被拒绝`() {
        val closes = (0 until 120).map { 20.0 - it * 0.08 }
        val verdict = BollMa60Rule.evaluate(klineBars(closes))
        assertTrue(verdict != null && !verdict.passed)
    }

    @Test
    fun `布林MA60规则：前两日连续下跌被拒绝`() {
        val v = closesBullish().toMutableList()
        v[v.size - 4] = 10.85
        v[v.size - 3] = 10.75
        v[v.size - 2] = 10.65
        v[v.size - 1] = 10.80
        val verdict = BollMa60Rule.evaluate(klineBars(v))
        assertTrue(verdict != null && !verdict.passed)
    }

    // ===== v2.12.85 通达信公式引擎 =====

    private fun barsRising(n: Int = 120) =
        klineBars((0 until n).map { 10.0 + it * 0.015 })

    private fun barsFalling(n: Int = 120) =
        klineBars((0 until n).map { 20.0 - it * 0.015 })

    @Test
    fun `公式引擎：内置示例公式离线校验通过`() {
        assertEquals(null, FormulaEngine.dryRun(FormulaEngine.SAMPLE_FORMULA))
        assertTrue(FormulaEngine.check(FormulaEngine.SAMPLE_FORMULA).ok)
    }

    @Test
    fun `公式引擎：未知函数报错并给出位置`() {
        val r = FormulaEngine.check("XG:FOO(C,5);")
        assertTrue(!r.ok && r.detail.contains("FOO") && r.start >= 0)
    }

    @Test
    fun `公式引擎：未定义变量报错并给出位置`() {
        val r = FormulaEngine.check("XG:XYZ>0;")
        assertTrue(!r.ok && r.detail.contains("XYZ") && r.start >= 0)
    }

    @Test
    fun `公式引擎：函数参数个数不符报错`() {
        val r = FormulaEngine.check("XG:MA(C,5,1);")
        assertTrue(!r.ok && r.detail.contains("参数"))
    }

    @Test
    fun `公式引擎：缺少选股输出报错`() {
        val r = FormulaEngine.check("MID:=MA(C,20);")
        assertTrue(!r.ok && r.detail.contains("输出"))
    }

    @Test
    fun `公式引擎：非法字符报错`() {
        val r = FormulaEngine.check("XG:C@0;")
        assertTrue(!r.ok && r.detail.contains("无法识别"))
    }

    @Test
    fun `公式引擎：语法残缺报错`() {
        assertTrue(FormulaEngine.dryRun("XG:MA(C,") != null)
        assertTrue(!FormulaEngine.check("XG:MA(C,").ok)
    }

    @Test
    fun `公式引擎：上涨收盘价站上MA5判为真`() {
        val ok = FormulaEngine.evaluate(barsRising(), "XG:C>MA(C,5);")
        assertEquals(true, ok)
    }

    @Test
    fun `公式引擎：下跌收盘价低于MA5判为假`() {
        val ok = FormulaEngine.evaluate(barsFalling(), "XG:C>MA(C,5);")
        assertEquals(false, ok)
    }

    @Test
    fun `公式引擎：赋值变量可被后续引用`() {
        val ok = FormulaEngine.evaluate(barsRising(), "MID:=MA(C,5); XG:C>MID;")
        assertEquals(true, ok)
    }

    @Test
    fun `公式引擎：CROSS 上穿语义成立`() {
        // 前 62 根横盘，最后一根放量跳涨：今日上穿 MA3，昨日仍在 MA3 下方
        val closes = MutableList(60) { 10.0 }
        closes.addAll(listOf(10.0, 10.0, 10.8))
        val ok = FormulaEngine.evaluate(klineBars(closes), "XG:CROSS(C,MA(C,3));")
        assertEquals(true, ok)
    }

    @Test
    fun `公式引擎：NOT 与 AND 组合判定`() {
        val formula = "XG:C>MA(C,5) AND NOT(REF(C,1)<REF(C,2));"
        val ok = FormulaEngine.evaluate(barsRising(), formula)
        assertTrue(ok != null)
    }

    // ---- v2.12.100：自定义策略补齐能力（成交额上限 / 排除板块 / 技术权重 / 筛选口径） ----

    @Test
    fun `自定义策略成交额上限过滤生效`() {
        val s = ScreenStrategy(
            name = "自定义策略1", techWeight = 0.35,
            amountMin = 5e7, amountMax = 3e8
        )
        val small = stock(code = "600001", amount = 1e8)   // 区间内
        val tooBig = stock(code = "600002", amount = 9e8)  // 超上限剔除
        val tooSmall = stock(code = "600003", amount = 1e7) // 低于下限剔除
        val kept = Screening.applyFilters(listOf(small, tooBig, tooSmall), s)
        assertEquals(1, kept.size)
        assertEquals("600001", kept[0].code)
    }

    @Test
    fun `自定义策略成交额上限为空时不限`() {
        val s = ScreenStrategy(name = "自定义策略1", techWeight = 0.35)
        val huge = stock(code = "600004", amount = 2e10)
        assertEquals(1, Screening.applyFilters(listOf(huge), s).size)
    }

    @Test
    fun `自定义策略排除板块生效`() {
        val s = ScreenStrategy(
            name = "自定义策略1", techWeight = 0.35,
            excludeBoards = setOf("CHINEXT", "STAR", "BSE")
        )
        val main = stock(code = "600010")
        val gem = stock(code = "300750")
        val star = stock(code = "688981")
        val bse = stock(code = "830799")
        val kept = Screening.applyFilters(listOf(main, gem, star, bse), s)
        assertEquals(1, kept.size)
        assertEquals("600010", kept[0].code)
    }

    @Test
    fun `自定义策略默认口径为截面且默认技术权重035`() {
        val s = ScreenStrategy(name = "自定义策略1", techWeight = 0.35)
        assertEquals("cross", s.pipeline)
        assertEquals(null, s.amountMax)
        assertTrue(s.excludeBoards.isEmpty())
    }

    @Test
    fun `自定义策略技术权重参与评分`() {
        val stocks = listOf(
            stock(code = "600011", change60d = 30.0),
            stock(code = "600012", change60d = 2.0)
        )
        val low = ScreenStrategy(name = "低技术权重", techWeight = 0.0)
        val high = ScreenStrategy(name = "高技术权重", techWeight = 1.0)
        val a = Screening.score(stocks, low, 1.0, 0.0)
        val b = Screening.score(stocks, high, 1.0, 0.0)
        // 两种权重下均能给出排序结果，且技术权重确实改变了分值（不因字段新增而失效）
        assertEquals(stocks.size, a.size)
        assertEquals(stocks.size, b.size)
        assertTrue(a.first().second != b.first().second || a.last().second != b.last().second)
    }
}
