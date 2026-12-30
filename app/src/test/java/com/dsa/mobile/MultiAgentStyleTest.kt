package com.dsa.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v2.12.99 多智能体右侧交易 / 左侧交易口径单测（纯 JVM，不依赖网络与大模型）
 * 覆盖：风格键归一与旧存档兼容、标签文案、左右侧结构条件判定的边界。
 */
class MultiAgentStyleTest {

    /** 拼一份与 Analyzer.buildAnalysisSummary 关键行一致的摘要 */
    private fun summary(
        price: Double = 10.0,
        pct: Double = 1.0,
        ma5: Double = 0.0,
        ma10: Double = 0.0,
        ma20: Double = 0.0,
        bias20: Double = 0.0,
        vr: Double = 1.0,
        macdText: String = "空头",
        dif: Double = -0.05,
        dea: Double = -0.02,
        rsi12: Double = 55.0,
        rsiZh: String = "中性",
        score: Int = 60
    ): String = buildString {
        appendLine("最新价：$price 元")
        appendLine("涨跌幅：$pct%")
        appendLine("市盈率(TTM)：20.0，市净率：2.0，总市值：100.0 亿")
        appendLine("换手率：5.0%，量比：$vr")
        appendLine("现价 $price，MA5=$ma5（乖离 0.00%），MA10=$ma10（乖离 0.00%），MA20=$ma20（乖离 $bias20%）")
        appendLine("MACD：$macdText，DIF=$dif，DEA=$dea，柱=0.01；")
        appendLine("RSI：RSI6=60.0，RSI12=$rsi12，RSI24=50.0（$rsiZh）；")
        appendLine("综合评分：$score/100，信号：观望")
    }

    // ---------------- 风格键归一 / 旧存档兼容 ----------------

    @Test
    fun `新口径键原样保留`() {
        assertEquals(MultiAgent.STYLE_RIGHT, MultiAgent.normalizeStyle("right"))
        assertEquals(MultiAgent.STYLE_LEFT, MultiAgent.normalizeStyle("left"))
        assertEquals(MultiAgent.STYLE_OVERNIGHT, MultiAgent.normalizeStyle("overnight"))
    }

    @Test
    fun `旧存档 conservative aggressive 归一为右侧左侧`() {
        assertEquals(MultiAgent.STYLE_RIGHT, MultiAgent.normalizeStyle("conservative"))
        assertEquals(MultiAgent.STYLE_LEFT, MultiAgent.normalizeStyle("aggressive"))
    }

    @Test
    fun `空值与未知值回落自动分析`() {
        // v2.12.102：默认口径由「右侧」改为「自动分析」
        assertEquals(MultiAgent.STYLE_AUTO, MultiAgent.normalizeStyle(null))
        assertEquals(MultiAgent.STYLE_AUTO, MultiAgent.normalizeStyle(""))
        assertEquals(MultiAgent.STYLE_AUTO, MultiAgent.normalizeStyle("whatever"))
    }

    @Test
    fun `大小写与空格不影响归一`() {
        assertEquals(MultiAgent.STYLE_LEFT, MultiAgent.normalizeStyle(" LEFT "))
        assertEquals(MultiAgent.STYLE_LEFT, MultiAgent.normalizeStyle("Aggressive"))
    }

    @Test
    fun `标签与标题文案`() {
        assertEquals(" · 右侧", MultiAgent.styleTag(MultiAgent.STYLE_RIGHT))
        assertEquals(" · 左侧", MultiAgent.styleTag(MultiAgent.STYLE_LEFT))
        assertEquals(" · 隔夜", MultiAgent.styleTag(MultiAgent.STYLE_OVERNIGHT))
        // 旧存档也要显示成新标签
        assertEquals(" · 右侧", MultiAgent.styleTag("conservative"))
        assertEquals(" · 左侧", MultiAgent.styleTag("aggressive"))

        assertEquals("右侧交易 · 趋势跟随", MultiAgent.styleTitle("right"))
        assertEquals("左侧交易 · 逆势分批", MultiAgent.styleTitle("aggressive"))
        assertEquals("隔夜套利 · 杨永兴战法", MultiAgent.styleTitle("overnight"))
    }

    // ---------------- 右侧：必须站上 MA20 且至少 3 项 ----------------

    @Test
    fun `右侧四项全满足即确认`() {
        val s = summary(
            price = 10.5, ma5 = 10.4, ma10 = 10.2, ma20 = 10.0, bias20 = 5.0,
            vr = 1.3, macdText = "多头", dif = 0.10, dea = 0.05
        )
        val c = MultiAgent.evalSideCheck(MultiAgent.STYLE_RIGHT, s)
        assertTrue(c.ok)
        assertEquals(4, c.matched)
    }

    @Test
    fun `右侧站上MA20但只有2项不确认`() {
        // 站上 MA20 + 均线多头，但 MACD 空头、量比不足
        val s = summary(
            price = 10.5, ma5 = 10.4, ma10 = 10.2, ma20 = 10.0, bias20 = 5.0,
            vr = 0.8, macdText = "空头", dif = -0.10, dea = -0.05
        )
        val c = MultiAgent.evalSideCheck(MultiAgent.STYLE_RIGHT, s)
        assertFalse(c.ok)
        assertEquals(2, c.matched)
    }

    @Test
    fun `右侧缺失MA20时不确认即使其余三项成立`() {
        val s = summary(
            price = 10.5, ma5 = 10.4, ma10 = 10.2, ma20 = 0.0, bias20 = 0.0,
            vr = 1.5, macdText = "多头", dif = 0.10, dea = 0.05
        )
        val c = MultiAgent.evalSideCheck(MultiAgent.STYLE_RIGHT, s)
        assertFalse(c.ok)
    }

    @Test
    fun `右侧跌破MA20即使MACD多头量比足也不确认`() {
        val s = summary(
            price = 9.5, ma5 = 9.6, ma10 = 9.8, ma20 = 10.0, bias20 = -5.0,
            vr = 1.4, macdText = "多头", dif = 0.10, dea = 0.05
        )
        val c = MultiAgent.evalSideCheck(MultiAgent.STYLE_RIGHT, s)
        assertFalse(c.ok)
    }

    // ---------------- 左侧：必须在 MA20 下方且至少 2 项 ----------------

    @Test
    fun `左侧超跌缩量RSI弱势即确认`() {
        val s = summary(
            price = 9.0, ma5 = 9.4, ma10 = 9.7, ma20 = 10.0, bias20 = -10.0,
            vr = 0.7, pct = -1.5, rsi12 = 32.0, rsiZh = "弱势"
        )
        val c = MultiAgent.evalSideCheck(MultiAgent.STYLE_LEFT, s)
        assertTrue(c.ok)
        assertTrue(c.matched >= 2)
    }

    @Test
    fun `左侧在MA20上方不确认`() {
        val s = summary(
            price = 10.8, ma5 = 10.6, ma10 = 10.4, ma20 = 10.0, bias20 = 8.0,
            vr = 0.7, pct = 2.0, rsi12 = 30.0
        )
        val c = MultiAgent.evalSideCheck(MultiAgent.STYLE_LEFT, s)
        assertFalse(c.ok)
    }

    @Test
    fun `左侧放量破位不接`() {
        // 跌 6% 且量比 2.0：属于放量破位，即便超跌也不算企稳
        val s = summary(
            price = 9.0, ma5 = 9.3, ma10 = 9.6, ma20 = 10.0, bias20 = -10.0,
            vr = 2.0, pct = -6.0, rsi12 = 30.0, rsiZh = "超卖"
        )
        val c = MultiAgent.evalSideCheck(MultiAgent.STYLE_LEFT, s)
        assertFalse(c.ok)
    }

    @Test
    fun `左侧跌破八个点过深且无缩量不确认`() {
        // 乖离 -12%：超出 -8% 回踩区间，且量比 1.0 不缩量、RSI12 中性，仅超跌 1 项
        val s = summary(
            price = 8.8, ma5 = 9.3, ma10 = 9.6, ma20 = 10.0, bias20 = -12.0,
            vr = 1.0, pct = -1.0, rsi12 = 55.0, rsiZh = "中性"
        )
        val c = MultiAgent.evalSideCheck(MultiAgent.STYLE_LEFT, s)
        assertFalse(c.ok)
        assertEquals(1, c.matched)
    }

    @Test
    fun `旧存档 aggressive 走左侧判定 conservative 走右侧判定`() {
        val leftFriendly = summary(
            price = 9.0, ma5 = 9.4, ma10 = 9.7, ma20 = 10.0, bias20 = -10.0,
            vr = 0.7, pct = -1.0, rsi12 = 30.0, rsiZh = "超卖"
        )
        assertTrue(MultiAgent.evalSideCheck("aggressive", leftFriendly).ok)
        assertFalse(MultiAgent.evalSideCheck("conservative", leftFriendly).ok)

        val rightFriendly = summary(
            price = 10.5, ma5 = 10.4, ma10 = 10.2, ma20 = 10.0, bias20 = 5.0,
            vr = 1.3, macdText = "多头", dif = 0.10, dea = 0.05
        )
        assertTrue(MultiAgent.evalSideCheck("conservative", rightFriendly).ok)
        assertFalse(MultiAgent.evalSideCheck("aggressive", rightFriendly).ok)
    }

    // ---------------- v2.12.102 自动分析：按行情自动选边 ----------------

    @Test
    fun `自动键归一与文案`() {
        assertEquals(MultiAgent.STYLE_AUTO, MultiAgent.normalizeStyle("auto"))
        assertEquals(MultiAgent.STYLE_AUTO, MultiAgent.normalizeStyle("AUTO"))
        // 空值与未知值回落自动分析（不再默认右侧）
        assertEquals(MultiAgent.STYLE_AUTO, MultiAgent.normalizeStyle(null))
        assertEquals(MultiAgent.STYLE_AUTO, MultiAgent.normalizeStyle(""))
        assertEquals(MultiAgent.STYLE_AUTO, MultiAgent.normalizeStyle("whatever"))

        assertEquals(" · 自动", MultiAgent.styleTag(MultiAgent.STYLE_AUTO))
        assertEquals("自动分析 · 智能选边", MultiAgent.styleTitle("auto"))
    }

    @Test
    fun `自动选边_趋势确认走右侧`() {
        val s = summary(
            price = 10.5, ma5 = 10.4, ma10 = 10.2, ma20 = 10.0, bias20 = 5.0,
            vr = 1.3, macdText = "多头", dif = 0.10, dea = 0.05, score = 72
        )
        val d = MultiAgent.decideSide(s)
        assertEquals(MultiAgent.STYLE_RIGHT, d.style)
        assertTrue(d.rightOk)
        assertEquals(4, d.rightMatched)
        assertTrue(d.rightScore >= d.leftScore)
        assertEquals("高", d.level)
    }

    @Test
    fun `自动选边_超跌缩量走左侧`() {
        val s = summary(
            price = 9.0, ma5 = 9.4, ma10 = 9.7, ma20 = 10.0, bias20 = -10.0,
            vr = 0.7, pct = -1.5, rsi12 = 32.0, rsiZh = "弱势", score = 52
        )
        val d = MultiAgent.decideSide(s)
        assertEquals(MultiAgent.STYLE_LEFT, d.style)
        assertTrue(d.left)
        assertTrue(d.leftOk)
        assertTrue(d.leftScore > d.rightScore)
    }

    @Test
    fun `自动选边_放量破位强制右侧`() {
        // 跌 6%、量比 2.0：形态上超跌，但不能抄下跌中继
        val s = summary(
            price = 9.0, ma5 = 9.3, ma10 = 9.6, ma20 = 10.0, bias20 = -10.0,
            vr = 2.0, pct = -6.0, rsi12 = 30.0, rsiZh = "超卖"
        )
        val d = MultiAgent.decideSide(s)
        assertEquals(MultiAgent.STYLE_RIGHT, d.style)
        assertEquals("高", d.level)
        assertTrue(d.reason.contains("破位"))
    }

    @Test
    fun `自动选边_接近跌停强制右侧`() {
        val s = summary(
            price = 9.0, ma5 = 9.4, ma10 = 9.7, ma20 = 10.0, bias20 = -10.0,
            vr = 1.1, pct = -9.8, rsi12 = 28.0, rsiZh = "超卖"
        )
        assertEquals(MultiAgent.STYLE_RIGHT, MultiAgent.decideSide(s).style)
    }

    @Test
    fun `自动选边_连板妖股即使超跌也走右侧`() {
        val s = summary(
            price = 9.0, ma5 = 9.4, ma10 = 9.7, ma20 = 10.0, bias20 = -10.0,
            vr = 0.7, pct = -1.5, rsi12 = 32.0, rsiZh = "弱势"
        )
        // speculative = true 模拟连板≥3 / 近20日涨停≥4
        val d = MultiAgent.decideSide(s, speculative = true)
        assertEquals(MultiAgent.STYLE_RIGHT, d.style)
        assertTrue(d.reason.contains("妖股"))
    }

    @Test
    fun `自动选边_两侧都不成立时按得分给低置信度倾向`() {
        // 现价刚过 MA20、均线空头、MACD 空头、缩量：右侧只拿到站上 MA20 一项
        val s = summary(
            price = 10.1, ma5 = 9.9, ma10 = 9.95, ma20 = 10.0, bias20 = 1.0,
            vr = 0.8, pct = 0.5, rsi12 = 55.0, macdText = "空头", dif = -0.05, dea = -0.02
        )
        val d = MultiAgent.decideSide(s)
        assertFalse(d.rightOk)
        assertFalse(d.leftOk)
        assertEquals(MultiAgent.STYLE_RIGHT, d.style)
        assertEquals("低", d.level)
        assertTrue(d.reason.contains("观望"))
    }

    @Test
    fun `自动选边_MA20 缺失时不崩并回落右侧`() {
        val s = summary(
            price = 10.0, ma5 = 0.0, ma10 = 0.0, ma20 = 0.0, bias20 = 0.0,
            vr = 1.0, pct = 0.0, rsi12 = 50.0, macdText = "空头", dif = -0.05, dea = -0.02
        )
        val d = MultiAgent.decideSide(s)
        assertEquals(MultiAgent.STYLE_RIGHT, d.style)
        assertEquals("低", d.level)
    }

    @Test
    fun `自动选边的条件核对走自动判定出的那一侧`() {
        val rightFriendly = summary(
            price = 10.5, ma5 = 10.4, ma10 = 10.2, ma20 = 10.0, bias20 = 5.0,
            vr = 1.3, macdText = "多头", dif = 0.10, dea = 0.05
        )
        val leftFriendly = summary(
            price = 9.0, ma5 = 9.4, ma10 = 9.7, ma20 = 10.0, bias20 = -10.0,
            vr = 0.7, pct = -1.0, rsi12 = 30.0, rsiZh = "超卖"
        )
        // auto 键：右侧形态 → 返回右侧四项核对；左侧形态 → 返回左侧核对
        assertTrue(MultiAgent.evalSideCheck("auto", rightFriendly).ok)
        assertEquals(4, MultiAgent.evalSideCheck("auto", rightFriendly).matched)
        assertTrue(MultiAgent.evalSideCheck("auto", leftFriendly).ok)
    }
}
