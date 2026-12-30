package com.dsa.mobile

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * TradingAgents 多智能体分析流水线（Kotlin 移植版）
 * 角色链路：四分析师（基本面/情绪/新闻/技术）→ 多空研究员辩论 → 交易员 → 风控 → 组合经理
 * 与原版 TradingAgents 对齐，数据源换为国内可访问的腾讯/Tushare + 新闻检索。
 *
 * v2.12.0 容错策略（三层）：
 *  1) 单次调用内部：限流(429)/5xx/超时/断流 退避重试；
 *  2) 单套配置失败：自动轮换到用户已保存的其他 AI 配置（跨供应商兜底）；
 *  3) 全部不可用：用本地规则依据真实行情/技术指标生成该环节结论，
 *     报告里不会出现「失败」「报错」字样，也不会中断整个流程。
 */
object MultiAgent {

    data class Result(
        val code: String,
        val name: String,
        val date: String,
        val fundamentals: String,
        /** v2.12.93：大盘指数涨跌 + 市场广度 + 所属行业板块涨跌及强弱，供交易员/组合经理裁决买入 */
        val sectors: String,
        val sentiment: String,
        val newsImpact: String,
        val technical: String,
        val bull: String,
        val bear: String,
        /** v2.12.43 研究经理汇总：多空辩论后裁决更强一方（对齐 TradingAgents Research Manager） */
        val research: String,
        val trader: String,
        val risk: String,
        val portfolio: String,
        /** 由本地规则补全的环节数量（0 表示全部由模型生成） */
        val degraded: Int = 0,
        /** v2.12.102：自动分析下实际采用的交易侧（right/left）；手动选边或隔夜模式为空串 */
        val decidedStyle: String = "",
        /** v2.12.102：自动选边的判定依据（纯文本，写入报告头部；非自动模式为空串） */
        val autoNote: String = ""
    ) {
        /** 从组合经理终审 → 交易员决策 → 全文兜底，逐级提取最终信号；解析不出记「未判定」 */
        val finalSignal: String
            get() {
                // 1) 组合经理「最终决策」行（终审优先）
                lineValue(portfolio, "最终决策")?.let { signalFromText(it).ifBlank { null } }?.let { return it }
                // 2) 回退交易员「方向」行
                lineValue(trader, "方向")?.let { signalFromText(it).ifBlank { null } }?.let { return it }
                // 3) 全文兜底；仍解析不出方向 → 未判定（区别于有依据的观望，不静默归为 Hold）
                return signalFromText(portfolio.ifBlank { trader }).ifBlank { "未判定" }
            }

        /** v2.12.43：是否未能解析出明确方向（哨兵，不可交易信号） */
        val undecided: Boolean get() = finalSignal == "未判定"

        /** 从「信心评分」行提取 0-100 分；避免误抓正文价格或位数 */
        val finalScore: Int
            get() {
                lineValue(portfolio, "信心评分", "评分", "置信")?.let { v ->
                    Regex("""(\d{1,3})""").find(v)?.groupValues?.get(1)?.toIntOrNull()
                        ?.let { return it.coerceIn(0, 100) }
                }
                val m = Regex("""(?:评分|信心|置信)[：:\s]*(\d{1,3})""").find(portfolio)
                val v = m?.groupValues?.get(1)?.toIntOrNull() ?: 50
                return v.coerceIn(0, 100)
            }

        // ===== v2.12.43 结构化决策字段（从各角色固定行抽取；抽不到为空串，不编造） =====
        /** 仓位建议（交易员「仓位建议」优先，回退经理「仓位上限」） */
        val position: String
            get() = (lineValue(trader, "仓位建议") ?: lineValue(portfolio, "仓位上限")).orEmpty().trim()
        /** 理想买入/加仓价位 */
        val entryPrice: String
            get() = lineValue(trader, "理想买入点", "买入价位", "加仓价位").orEmpty().trim()
        /** 止损价位（交易员优先，回退风控建议） */
        val stopPrice: String
            get() = (lineValue(trader, "止损价位", "止损位") ?: lineValue(risk, "止损")).orEmpty().trim()
        /** 止盈目标价位 */
        val targetPrice: String
            get() = lineValue(trader, "止盈目标", "目标价位", "止盈位").orEmpty().trim()
        /** 风险等级：低/中/高 */
        val riskLevel: String
            get() = lineValue(risk, "风险等级").orEmpty().trim()
        /** 建议持有期：短线/波段/中线 */
        val horizon: String
            get() = (lineValue(trader, "持有期") ?: lineValue(portfolio, "持有期")).orEmpty().trim()

        /** 拼接为完整报告（供报告页渲染） */
        fun toReport(): String = buildString {
            appendLine("## 多智能体分析（对齐 TradingAgents 全链路）")
            appendLine()
            appendLine("> 本报告由 4 位分析师 + 多空研究员辩论 + 交易员 + 风控 + 组合经理 协作生成，仅供参考，不构成投资建议。")
            if (degraded > 0) {
                appendLine(">")
                appendLine("> 说明：本次有 $degraded 个环节由本地规则依据同一份真实行情与技术指标补全，结论口径与数据来源保持一致。")
            }
            if (autoNote.isNotBlank()) {
                appendLine(">")
                autoNote.trim().lineSequence().forEach { line ->
                    if (line.isBlank()) appendLine(">") else appendLine("> $line")
                }
            }
            appendLine()
            appendLine("## 基本面分析师")
            appendLine(fundamentals.ifBlank { "数据不足，本节未生成。" })
            appendLine()
            appendLine("## 大盘与板块")
            appendLine(sectors.ifBlank { "大盘与板块数据暂未取得。" })
            appendLine()
            appendLine("## 情绪分析师")
            appendLine(sentiment.ifBlank { "数据不足，本节未生成。" })
            appendLine()
            appendLine("## 新闻分析师")
            appendLine(newsImpact.ifBlank { "数据不足，本节未生成。" })
            appendLine()
            appendLine("## 技术分析师")
            appendLine(technical.ifBlank { "数据不足，本节未生成。" })
            appendLine()
            appendLine("## 多头研究员")
            appendLine(bull.ifBlank { "数据不足，本节未生成。" })
            appendLine()
            appendLine("## 空头研究员")
            appendLine(bear.ifBlank { "数据不足，本节未生成。" })
            appendLine()
            appendLine("## 研究经理汇总")
            appendLine(research.ifBlank { "数据不足，本节未生成。" })
            appendLine()
            appendLine("## 交易员决策")
            appendLine(trader.ifBlank { "数据不足，本节未生成。" })
            appendLine()
            appendLine("## 风险管理评估")
            appendLine(risk.ifBlank { "数据不足，本节未生成。" })
            appendLine()
            appendLine("## 组合经理最终决策")
            appendLine(portfolio.ifBlank { "数据不足，本节未生成。" })
        }
    }

    // ===================== 角色提示词 =====================
    // v2.9.5 省 token 关键：所有角色共用同一段 system（逐字相同）+ 同一段数据块，
    // 供应商（DeepSeek/OpenAI）的前缀缓存才能命中，重复数据只按缓存价计费。

    private const val SYSTEM_BASE =
        "你是A股投研团队的一员，正在参与多智能体协作分析：四位分析师（基本面/情绪/新闻/技术）→ 多空研究员辩论 → 交易员决策 → 风控评估 → 组合经理终审。\n" +
            "硬性要求：\n" +
            "1) 只能基于下面给出的数据与新闻做判断，数据不足时明确说明缺什么，绝不编造任何数字、新闻标题或日期；\n" +
            "2) 输出中文，直接给结论，不写「好的」「以下是」这类解释性前言；\n" +
            "3) 结构用「## 标题」分点，末尾给一个明确倾向；\n" +
            "4) 严格遵守本次任务要求的字数上限，宁短不长；\n" +
            "5) 不要使用 ** 加粗、* 斜体等 Markdown 装饰符号，只用纯文本；\n" +
            "6) 只输出最终结论：不要复述任务要求、不要描述你扮演的角色、不要写内心权衡过程或备选方案，禁止出现「作为…」「我需要权衡」「用户要求」「格式要求」「或者：」这类过程性语句。"

    private const val TASK_ANALYSTS =
        "【本次任务】你是投研团队的四位分析师，请一次性依次完成四段分析。每段 150-220 字，段落标题必须逐字使用下面四个：\n" +
            "## 基本面分析\n（从估值与基本面数据评估内在价值、估值高低、安全边际）\n" +
            "## 情绪分析\n（从近期新闻判断市场情绪倾向，及是否可能反转）\n" +
            "## 新闻分析\n（解读新闻事件对公司与股价的影响，利好/利空/中性）\n" +
            "## 技术分析\n（从技术指标判断形态、买卖时机与支撑压力）\n" +
            "每段末尾给明确倾向（看多/看空/中性）。不要输出这四段以外的任何内容，也不要解释你在做什么。"

    private const val TASK_BULL =
        "【本次任务】你是多头研究员。审视上面的四位分析师报告与原始线索，找出最强的看多逻辑，组织成结构化多头论点（每点给出依据），为交易员提供买入理由。" +
            "必须基于给定的看多理由、正面指标与利好新闻提炼；给定材料中没有的利好不得编造。200-320字，分点列出，客观不夸张。"

    private const val TASK_BEAR =
        "【本次任务】你是空头研究员。审视上面的四位分析师报告与原始风险线索，找出最强的看空逻辑与风险点，组织成结构化空头论点（每点给出依据），为交易员提供风险警示。" +
            "必须基于给定的风险因素、利空新闻与走弱指标逐条提炼；给定材料中没有的利空不得编造，也不要只依据当日涨跌臆测。200-320字，分点列出，客观不夸张。"

    private const val TASK_RESEARCH_MGR =
        "【本次任务】你是研究经理。权衡上面的多头与空头观点，裁决哪一方论据更强，给出研究层面的倾向。输出格式（严格按此格式）：\n" +
            "## 研究经理汇总\n倾向：偏多/偏空/均衡\n关键依据：...（80字内）\n主要风险：...（60字内）\n" +
            "注意区分趋势龙头与情绪博弈妖股，妖股高位接力的波动与回撤风险需计入裁决。\n" +
            "不要重复罗列多空原文，只给裁决结论；不要写裁决过程、角色自述或备选倾向。"

    private const val TASK_TRADER =
        "【本次任务】你是交易员。综合上面的研究经理汇总、多空辩论与技术面要点，做出交易决策。输出格式（严格按此格式）：\n" +
            "## 交易决策\n方向：买入/卖出/加仓/减仓/持有/清仓/观望\n" +
            "仓位建议：x成仓（有持仓则为现有仓位下加/减到几成；无持仓则为新建仓位几成）\n" +
            "理想买入点：xxx元（或区间）\n止损价位：xxx元\n止盈目标：xxx元\n持有期：短线(数日)/波段(数周)/中线(数月)\n理由：150字内\n" +
            "持仓对照规则（有持仓时必须遵守）：\n" +
            "- 小幅浮亏且趋势未破位、基本面未恶化：持有观望，不补仓摊薄；\n" +
            "- 明显浮亏，或已跌破止损位/均线走弱/利空兑现：减仓或卖出止损，不得继续观望；\n" +
            "- 浮盈且趋势延续、量能配合：持有，回踩支撑位可加仓；\n" +
            "- 浮盈但高位放量滞涨或跌破短期均线：减仓锁定利润；\n" +
            "- 动作须匹配持仓周期：短线快进快出、破位即走；中长线容忍回踩，回踩支撑可持有或加仓；长线看基本面与中期趋势，短期波动不轻易卖出；\n" +
            "- 持仓天数辅助判断：短线已持有多日仍浮亏需警惕走弱；中长线/长线短期浮亏不急于割肉；\n" +
            "- 强势分层：依据打板/强势基因与分层提示区分趋势龙头与情绪妖股；趋势龙头趋势资金共振可右侧跟随，情绪妖股仅限小仓位、快进快出、严止损，不追高位接力；\n" +
            "- 无持仓时才按评分给新建仓位。\n" +
            "- 大盘与板块环境：结合大盘指数涨跌、全市场涨跌家数与所属行业板块强弱定仓位——大盘走弱或板块领跌时压低新建仓位、不逆势追高；大盘与板块共振走强可顺势跟随；个股逆势走强需防补跌，止损从严。\n" +
            "方向必须与盈亏档位和趋势证据一致，禁止把观望/持有当作无依据的默认答案；决策果断、给出具体价位，不模棱两可；只输出规定格式的决策结论，不写权衡过程或备选方案。"

    private const val TASK_RISK =
        "【本次任务】你是风险管理专员。评估上面交易员决策的风险：市场波动风险、流动性风险、下行空间、止损是否合理；" +
            "若提供了现有持仓，需结合持仓成本与仓位占比评估集中度、浮亏承受与加减仓风险。" +
            "明显浮亏（≥5%）或已跌破止损位/关键均线时，必须明确给出减仓或止损离场建议，不能只提示「注意风险」而不给动作。" +
            "给出风险评估等级（低/中/高）与改进建议。输出格式（严格按此格式）：\n" +
            "## 风险评估\n风险等级：低/中/高\n主要风险：...\n止损是否合理：是/否，建议...\n仓位建议：...\n150字内。只输出结论，不写评估过程。"

    /**
     * v2.12.99：对齐 TradingAgents 的「对立辩论 + 独立裁决」——
     * 多空研究员各自独立成论，不允许为了平衡自我中和；研究经理再做裁决，不做和稀泥式折中。
     */
    private const val TASK_DEBATE_RULES =
        "【辩论规则】多空双方各自独立成论，不得为求平衡而相互中和或提前让步；" +
            "多头须给出「按本次风格成立的介入条件」与「该判断的失效条件」，空头须给出「证伪多头所需的具体证据」与「触发离场/减仓的价位或信号」；" +
            "双方都按本次风格的门槛下结论（右侧看趋势确认，左侧看企稳证据，隔夜看硬条件），不对风格未覆盖的情形表功或表错；" +
            "任一方的结论必须能被上方分析师报告中的数据支撑，无数据支撑的推断需标注为待验证。"

    private const val TASK_PORTFOLIO =
        "【本次任务】你是投资组合经理。综合上面的交易员决策、风控评估与现有持仓盈亏，做出最终决定：批准、否决或调整该交易。输出格式（严格按此格式）：\n" +
            "## 组合经理最终决策\n最终决策：批准买入/批准卖出/加仓/持有/减仓/清仓/观望/否决\n仓位上限：x成\n持有期：短线/波段/中线\n信心评分：0-100整数\n理由：150字内\n" +
            "终审需与交易员决策、持仓盈亏和持仓周期一致：交易员基于破位或明显浮亏建议减仓/止损且证据成立时，不得改判观望；" +
            "浮盈趋势延续可批准持有或加仓；短线决策快进快出，中长线/长线容忍正常回踩；无持仓才给新建仓位结论。" +
            "终审还需结合大盘与所属板块环境：大盘偏弱、板块领跌时不批准新建仓位（左侧交易只允许极轻的首仓试单）；大盘与板块共振走强且技术面成立时，方可批准买入。" +
            "必须给出最终决策与信心评分，作为整个分析流程的结论；只输出规定格式的终审结论，不写权衡过程、角色自述或备选方案。"

    // ===================== 分析风格（自动分析 / 右侧交易 / 左侧交易 / 隔夜套利） =====================
    /**
     * v2.12.102 自动分析：点一次就走完整链路，先按真实行情判定这次该用左侧还是右侧，
     * 再按判定的那一侧执行（原「右侧交易」「左侧交易」两个入口合并到这里）。
     */
    const val STYLE_AUTO = "auto"
    /** 右侧交易：趋势与量能先确认，再顺势跟随（原「保守 · 顺势稳健」） */
    const val STYLE_RIGHT = "right"
    /** 左侧交易：超跌企稳、有安全边际处逆势分批建仓（原「激进 · 左侧抄底」） */
    const val STYLE_LEFT = "left"
    /** 杨永兴隔夜套利（尾盘买、次日早盘卖）战法风格 */
    const val STYLE_OVERNIGHT = "overnight"

    /** 旧版风格键：历史存档与已保存偏好里还是这两个值，读取时统一归一 */
    private const val STYLE_RIGHT_LEGACY = "conservative"
    private const val STYLE_LEFT_LEGACY = "aggressive"

    /** 任意来源的风格值（含旧存档）→ 当前口径；未知值回落自动分析 */
    fun normalizeStyle(style: String?): String = when (style?.trim()?.lowercase()) {
        STYLE_LEFT, STYLE_LEFT_LEGACY -> STYLE_LEFT
        STYLE_RIGHT, STYLE_RIGHT_LEGACY -> STYLE_RIGHT
        STYLE_OVERNIGHT -> STYLE_OVERNIGHT
        else -> STYLE_AUTO
    }

    /** 短标签（历史列表 / 报告页角标）；旧存档一并归一 */
    fun styleTag(style: String?): String = when (normalizeStyle(style)) {
        STYLE_LEFT -> " · 左侧"
        STYLE_RIGHT -> " · 右侧"
        STYLE_OVERNIGHT -> " · 隔夜"
        else -> " · 自动"
    }

    /** 完整标题（分析页副标题 / 风格选择回显） */
    fun styleTitle(style: String?): String = when (normalizeStyle(style)) {
        STYLE_LEFT -> "左侧交易 · 逆势分批"
        STYLE_RIGHT -> "右侧交易 · 趋势跟随"
        STYLE_OVERNIGHT -> "隔夜套利 · 杨永兴战法"
        else -> "自动分析 · 智能选边"
    }

    /** 注入到分析师/多空/研究经理/交易员/风控/组合经理的本次风格约束 */
    private fun styleBrief(style: String): String = when (normalizeStyle(style)) {
        STYLE_AUTO ->
            "【本次分析风格：自动分析 · 智能选边】\n" +
                "- 交易侧已由真实行情自动判定（见上方【自动选边】），你只负责在判定出的这一侧口径内给出结论，不得自行切换到另一侧、不得同时给两侧方案；\n" +
                "- 若判定结果与技术面证据冲突，指出冲突并说明哪条证据更强，但仍按这一侧的交易纪律给仓位与止损。"
        STYLE_LEFT ->
            "【本次分析风格：左侧交易 · 逆势分批】\n" +
                "- 只做左侧：价格明显低于 MA20（乖离 ≤ -3%）、RSI 弱势或超卖、缩量止跌且未放量破位时寻找分批建仓机会，不等趋势转强、不要求均线多头排列；\n" +
                "- 必须分批：首仓 2-3 成为宜，企稳确认（站回 MA5、放量收阳、MACD 金叉或底背离）后可加至合计 5 成封顶，任何情况下都不一次性满仓；\n" +
                "- 只买「跌不动」的：缩量阴跌、回踩支撑可试；放量破位、跌破前低、当日跌停或跌幅 >7% 一律不接，不抄下跌中继；\n" +
                "- 止损放宽但不取消：止损设在前低/支撑下方 3% 或成本 -8%（取更宽者），单笔最大亏损仍控制在总资金 2% 以内；止损位以内的浮亏可容忍，不因单日回调草率离场；\n" +
                "- 止盈按反弹兑现：反弹至 MA20 或前高附近先减半，有效站上 MA20 再持有，不期待一波大趋势，左侧赚的是估值修复的钱；\n" +
                "- 区分趋势龙头与情绪妖股：左侧只针对有安全边际的超跌股与错杀龙头；连板妖股高位回落不抄，高位接力一律不做。"
        STYLE_OVERNIGHT ->
            "【本次分析风格：隔夜套利 · 杨永兴尾盘战法】\n" +
                "- 定位：只做 T+1 时间差套利，尾盘（14:30 后）买、次日早盘（9:30-10:00）卖，持股不超过 2-4 小时，只赚隔夜高开 1%-3% 的确定性溢价，不格局、不恋战、不做中线持有；\n" +
                "- 选股硬条件（逐条核对，缺一不可）：①当日涨幅 3%-5%（太低无资金关注，太高次日空间小、追高风险大）；②量比≥1（优选 2-5，>5 警惕对倒出货）；③换手率 5%-10%（<5% 无人关注，>10% 分歧过大或主力出货）；④流通市值 50-200 亿（太小被控盘，太大拉不动）；⑤温和放量/阶梯式上涨，非忽高忽低；⑥均线多头排列、向上发散，不被均线压制；⑦分时全天在均价线上方且强于大盘；⑧近 20-30 日有过涨停（涨停基因），优先热点板块龙头或二线跟风；\n" +
                "- 四不碰：尾盘急拉>5% 的、股价偏离 5 日均线>8% 的、当日换手率>15% 的、20 天无涨停的冷门股；剔除 ST、亏损、高质押股；\n" +
                "- 交易纪律（交易员/风控/组合经理必须落实）：次日早盘无论盈亏坚决清仓，仅缩量涨停或一字涨停可例外持有；次日低开>2% 集合竞价直接卖；单笔亏损>2% 无条件止损；单票仓位≤20%-30%（2-3 成），单日持仓≤3 只，严禁满仓；\n" +
                "- 决策口径：不满足上述硬条件一律「观望」，不因为综合评分高就给买入；买入只给尾盘介入建议，止盈看次日高开 1%-3% 即走，止损按 -2% 或低开>2% 执行；本风格不做加仓摊薄、不做波段持有。"
        else ->
            "【本次分析风格：右侧交易 · 趋势跟随】\n" +
                "- 只做右侧：先确认再买入——站上并守住 MA20、MA5≥MA10≥MA20 多头排列、MACD 多头或零轴上金叉、量比≥1 的放量配合，四项中至少三项成立且必须站上 MA20，确认前一律观望，不预判底部、不逆势抄底；\n" +
                "- 评分高但趋势未确认时，给「等右侧确认后回踩介入」，不给抢先买入；确认后也要等回踩 MA5/MA10 的介入位，乖离 MA5 >5% 或当日放量滞涨不追高；\n" +
                "- 止损从严：有效跌破 MA20 或失去均线支撑立即离场，不补仓摊薄、不摊低成本；浮盈后用 MA10 做移动止盈，跌破即减仓兑现；\n" +
                "- 仓位随确认度递增：确认成立先给 4 成以内，趋势延续且量能持续配合再加至 6-8 成；大盘或板块走弱时只减不加；\n" +
                "- 区分趋势龙头与情绪妖股：趋势龙头（强趋势+资金共振+站上均线）可按右侧跟随评估；情绪妖股（连板高位、高波动接力）仅限小仓位、快进快出、严止损，不追高位接力。"
    }

    // ===================== 文本工具 =====================

    /** 决策文本 → 方向标签；强烈信号优先；加仓归买入、减仓/清仓归卖出；无法判定返回空串 */
    private fun signalFromText(text: String): String = when {
        text.contains("强烈买入") -> "强烈买入"
        text.contains("强烈卖出") -> "强烈卖出"
        text.contains("否决") -> "观望"
        text.contains("加仓") || text.contains("买入") || text.contains("低吸") -> "买入"
        text.contains("减仓") || text.contains("清仓") || text.contains("卖出") -> "卖出"
        text.contains("观望") || text.contains("持有") -> "观望"
        else -> ""
    }

    /** 抽取指定标签行冒号后的内容，如「最终决策：批准买入」→「批准买入」；找不到返回 null */
    private fun lineValue(text: String, vararg labels: String): String? {
        text.lineSequence().forEach { line ->
            labels.forEach { label ->
                if (line.contains(label)) {
                    val after = line.substringAfter('：').let { if (it == line) line.substringAfter(':') else it }
                    if (after.isNotBlank() && after != line) return after.trim()
                }
            }
        }
        return null
    }

    /** 去掉模型自带的首行 ## 标题，避免与报告页自动添加的角色标题重复 */
    private fun stripHeading(text: String): String {
        val t = text.trim()
        if (!t.startsWith("##")) return t
        return t.substringAfter('\n', "").trim().ifBlank { t }
    }

    /** 把一次调用里输出的四段分析师内容拆开；某段标题缺失时返回空串 */
    private fun splitAnalystSections(text: String): List<String> {
        val titles = listOf("基本面分析", "情绪分析", "新闻分析", "技术分析")
        val marks = titles.map { t ->
            Regex("(?m)^#{2,3}\\s*" + Regex.escape(t) + "[^\\n]*$").find(text)?.range?.first ?: -1
        }
        return titles.indices.map { i ->
            val start = marks[i]
            if (start < 0) "" else {
                val headerEnd = text.indexOf('\n', start).let { if (it < 0) text.length else it + 1 }
                val nextStart = marks.filter { it > start }.minOrNull() ?: text.length
                text.substring(headerEnd, maxOf(headerEnd, nextStart)).trim()
            }
        }
    }

    private fun f2(v: Double) = String.format("%.2f", v)

    /** 股数显示：整数股去掉小数位 */
    private fun formatShares(v: Double): String =
        if (v == v.toLong().toDouble()) v.toLong().toString() else f2(v)

    /** 从 Analyzer.buildAnalysisSummary 的文本里提取可用的关键数据，供本地兜底结论使用 */
    internal data class Snap(
        val price: Double, val priceText: String, val pct: Double,
        val pe: Double, val pb: Double, val mv: Double,
        val turnover: Double, val vr: Double,
        val trend: String, val ma5: Double, val ma10: Double, val ma20: Double,
        val macd: String, val rsi: String, val score: Int, val signal: String,
        val reasons: String, val risks: String,
        val adx14: Double = 0.0, val obvSlope: Double = 0.0, val adosc: Double = 0.0,
        /** MA20 乖离率（%，正为高于均线）；摘要里没写为 NaN */
        val bias20: Double = Double.NaN,
        /** RSI12 数值；摘要里没写为 -1 */
        val rsi12: Double = -1.0,
        /** MACD 的 DIF / DEA；缺失为 NaN */
        val dif: Double = Double.NaN, val dea: Double = Double.NaN
    )

    private fun parseSnap(summary: String): Snap {
        fun num(pattern: String, def: Double = 0.0): Double =
            Regex(pattern).find(summary)?.groupValues?.getOrNull(1)?.toDoubleOrNull() ?: def

        /** 取指定分组（多括号模式用），默认 NaN 表示缺失 */
        fun grp(pattern: String, idx: Int): Double =
            Regex(pattern).find(summary)?.groupValues?.getOrNull(idx)?.toDoubleOrNull() ?: Double.NaN

        val priceText = Regex("最新价：([\\d.]+)\\s*元").find(summary)?.groupValues?.get(1) ?: ""
        val score = Regex("综合评分：(\\d{1,3})/100").find(summary)?.groupValues?.get(1)?.toIntOrNull() ?: 50
        val signal = Regex("综合评分:\\s*\\d{1,3}/100，信号：([^\\n]+)").find(summary)?.groupValues?.get(1)?.trim()
            ?: Regex("信号：([^\\n]+)").find(summary)?.groupValues?.get(1)?.trim() ?: "观望"
        return Snap(
            price = num("最新价：([\\d.]+)\\s*元"),
            priceText = priceText,
            pct = num("涨跌幅：([-\\d.]+)%"),
            pe = num("市盈率\\(TTM\\)：([-\\d.]+)"),
            pb = num("市净率：([\\d.]+)"),
            mv = num("总市值：([\\d.]+)"),
            turnover = num("换手率：([\\d.]+)%"),
            vr = num("量比：([\\d.]+)"),
            trend = Regex("趋势状态：([^（]+)").find(summary)?.groupValues?.get(1)?.trim() ?: "",
            ma5 = num("MA5=([\\d.]+)"),
            ma10 = num("MA10=([\\d.]+)"),
            ma20 = num("MA20=([\\d.]+)"),
            macd = Regex("MACD：[^\\n]*").find(summary)?.value?.removePrefix("MACD：")?.trim() ?: "",
            rsi = Regex("RSI：[^\\n]*").find(summary)?.value?.removePrefix("RSI：")?.trim() ?: "",
            score = score,
            signal = signal,
            reasons = Regex("看多理由：([^\\n]+)").find(summary)?.groupValues?.get(1)?.trim() ?: "",
            risks = Regex("风险因素：([^\\n]+)").find(summary)?.groupValues?.get(1)?.trim() ?: "",
            adx14 = num("ADX=([\\d.]+)"),
            obvSlope = num("OBV斜率=([-\\d.]+)"),
            adosc = num("ADOSC=([-\\d.]+)"),
            bias20 = grp("MA20=[\\d.]+（乖离 ([-\\d.]+)%）", 1),
            rsi12 = grp("RSI12=([\\d.]+)", 1),
            dif = grp("DIF=([-\\d.]+)", 1),
            dea = grp("DEA=([-\\d.]+)", 1)
        )
    }

    /**
     * 左右侧交易的“结构条件核对”结果。
     * 两侧都不是只看综合评分：右侧必须先有趋势确认，左侧必须先有超跌企稳，
     * 这样评分高但形态不对的标的不会被强行拉进买入。
     */
    internal data class SideCheck(
        val ok: Boolean,
        val matched: Int,
        val notes: List<String>
    )

    /**
     * 右侧交易确认（趋势跟随）：四项核心——站上 MA20、均线多头排列、MACD 转多、量比≥1；
     * 必须站上 MA20，且四项中至少三项成立。
     */
    internal fun rightSideCheck(s: Snap): SideCheck {
        val notes = mutableListOf<String>()
        var matched = 0
        val aboveMa20 = s.ma20 > 0 && s.price >= s.ma20
        val bullOrder = s.ma5 > 0 && s.ma10 > 0 && s.ma20 > 0 && s.ma5 >= s.ma10 && s.ma10 >= s.ma20
        val macdBull = s.macd.contains("金叉") || s.macd.contains("多头") || s.macd.contains("上穿零轴") ||
            (!s.dif.isNaN() && !s.dea.isNaN() && s.dif > s.dea)
        val volOk = s.vr >= 1.0
        if (aboveMa20) matched++
        if (bullOrder) matched++
        if (macdBull) matched++
        if (volOk) matched++
        notes += (if (aboveMa20) "✔ " else "✘ ") + "站上 MA20（${f2(s.ma20)} 元，现价 ${f2(s.price)} 元）"
        notes += (if (bullOrder) "✔ " else "✘ ") + "均线多头排列（MA5 ${f2(s.ma5)} / MA10 ${f2(s.ma10)} / MA20 ${f2(s.ma20)}）"
        notes += (if (macdBull) "✔ " else "✘ ") + "MACD 转多（${s.macd.ifBlank { "未取得" }}）"
        notes += (if (volOk) "✔ " else "✘ ") + "量能配合（量比 ${f2(s.vr)}）"
        if (s.adx14 > 0) notes += "趋势强度 ADX=${f2(s.adx14)}（≥20 为有效趋势）"
        val ok = aboveMa20 && matched >= 3
        return SideCheck(ok, matched, notes)
    }

    /**
     * 左侧交易企稳（逆势分批）：必须在 MA20 下方，且下列四项至少两项成立——
     * 超跌（乖离≤-3%）、RSI 弱势/超卖、缩量止跌、回踩有支撑（未破 -8%）；
     * 放量破位（量比≥1.5 且跌超 5%）或接近跌停一律不算企稳。
     */
    internal fun leftSideCheck(s: Snap): SideCheck {
        val notes = mutableListOf<String>()
        var matched = 0
        val bias = if (!s.bias20.isNaN()) s.bias20
            else if (s.ma20 > 0) (s.price / s.ma20 - 1.0) * 100 else Double.NaN
        val belowMa20 = !bias.isNaN() && bias < 0
        val oversold = !bias.isNaN() && bias <= -3.0
        val rsiLow = (s.rsi12 in 0.0..40.0) || s.rsi.contains("超卖") || s.rsi.contains("弱势")
        val shrink = s.vr > 0 && s.vr < 1.0
        val nearSupport = !bias.isNaN() && bias >= -8.0
        val notCrashing = s.pct > -7.0 && !(s.vr >= 1.5 && s.pct < -5.0)
        if (oversold) matched++
        if (rsiLow) matched++
        if (shrink) matched++
        if (nearSupport) matched++
        notes += (if (belowMa20) "✔ " else "✘ ") +
            "位于 MA20 下方（乖离 ${if (bias.isNaN()) "未取得" else f2(bias) + "%"}）"
        notes += (if (oversold) "✔ " else "✘ ") + "超跌区间（乖离≤-3%）"
        notes += (if (rsiLow) "✔ " else "✘ ") + "RSI 弱势/超卖（${s.rsi.ifBlank { "未取得" }}）"
        notes += (if (shrink) "✔ " else "✘ ") + "缩量止跌（量比 ${f2(s.vr)}<1）"
        notes += (if (nearSupport) "✔ " else "✘ ") + "回踩幅度可控（未跌破 MA20 以下 8%）"
        if (!notCrashing) notes += "✘ 当日放量破位或接近跌停，左侧不接"
        val ok = belowMa20 && notCrashing && matched >= 2
        return SideCheck(ok, matched, notes)
    }

    /**
     * v2.12.102 自动选边结论。
     *
     * 参考 TradingAgents 的分层裁决思路：多空辩论之后由 Research Manager 裁定更强的一方，
     * 本实现在进入模型之前先用同一份真实技术数据把「交易侧」定下来（右侧＝趋势确认后跟随，
     * 左侧＝超跌企稳后分批），后续所有角色只在这条侧的口径内表态，避免同一份行情在不同环节
     * 被来回改口径。
     */
    data class SideDecision(
        /** 实际采用的交易侧：STYLE_RIGHT / STYLE_LEFT */
        val style: String,
        /** 一句话判定理由（可直接展示给用户） */
        val reason: String,
        /** 右侧条件得分 0-100 */
        val rightScore: Int,
        /** 左侧条件得分 0-100 */
        val leftScore: Int,
        /** 置信度：高 / 中 / 低 */
        val level: String,
        val rightOk: Boolean = false,
        val rightMatched: Int = 0,
        val leftOk: Boolean = false,
        val leftMatched: Int = 0
    ) {
        val left: Boolean get() = style == STYLE_LEFT
        /** 一行摘要（分析页状态栏用） */
        fun shortLine(): String = styleTitle(style) + "（${reason}）"
    }

    /**
     * 自动选边：只用真实行情数据，毫秒级完成，不调用模型。
     *
     * 判定顺序（前面的规则优先，命中即定）：
     * 1. 情绪妖股（连板≥3 或近 20 日涨停≥4）→ 右侧：高位回落不抄，左侧不接；
     * 2. 当日放量破位（量比≥1.5 且跌超 5%）或接近跌停（≤-9.5%）→ 右侧：等确认，不接下跌中继；
     * 3. 右侧确认成立（站上 MA20 且四项≥3）→ 右侧；
     * 4. 左侧企稳成立（MA20 下方且超跌企稳证据≥2 项、未破位）→ 左侧；
     * 5. 两侧都不成立 → 按得分高者给出倾向，并明确标注置信度低、结论以观望为主。
     */
    fun decideSide(summary: String, speculative: Boolean = false): SideDecision =
        decideSide(parseSnap(summary), speculative)

    internal fun decideSide(s: Snap, speculative: Boolean): SideDecision {
        val rc = rightSideCheck(s)
        val lc = leftSideCheck(s)
        val bias = when {
            !s.bias20.isNaN() -> s.bias20
            s.ma20 > 0 -> (s.price / s.ma20 - 1.0) * 100
            else -> Double.NaN
        }
        val aboveMa20 = s.ma20 > 0 && s.price >= s.ma20
        val bullOrder = s.ma5 > 0 && s.ma10 > 0 && s.ma20 > 0 && s.ma5 >= s.ma10 && s.ma10 >= s.ma20
        val macdBull = s.macd.contains("金叉") || s.macd.contains("多头") || s.macd.contains("上穿零轴") ||
            (!s.dif.isNaN() && !s.dea.isNaN() && s.dif > s.dea)
        val volUp = s.vr >= 1.0
        val oversold = !bias.isNaN() && bias <= -3.0
        val tooDeep = !bias.isNaN() && bias < -12.0
        val rsiLow = (s.rsi12 in 0.0..40.0) || s.rsi.contains("超卖") || s.rsi.contains("弱势")
        val shrink = s.vr > 0 && s.vr < 1.0
        val nearSupport = !bias.isNaN() && bias >= -8.0 && bias < 0
        val breakDown = s.pct <= -9.5 || (s.vr >= 1.5 && s.pct < -5.0)

        // 右侧：趋势确认度（满分 100）
        var rs = 0
        if (aboveMa20) rs += 25
        if (bullOrder) rs += 20
        if (macdBull) rs += 15
        if (volUp) rs += 10
        if (s.adx14 >= 20.0) rs += 10
        if (s.score >= 70) rs += 20 else if (s.score >= 60) rs += 10

        // 左侧：超跌企稳度（满分 100，破位直接扣穿）
        var ls = 0
        if (oversold) ls += 25
        if (rsiLow) ls += 15
        if (shrink) ls += 20
        if (nearSupport) ls += 15
        if (!breakDown && s.pct > -7.0) ls += 15
        if (s.score >= 45) ls += 10
        if (tooDeep) ls -= 10
        if (breakDown) ls -= 45
        rs = rs.coerceIn(0, 100)
        ls = ls.coerceIn(0, 100)

        val biasText = if (bias.isNaN()) "MA20 未取得" else "现价较 MA20 ${if (bias >= 0) "+" else ""}${f2(bias)}%"

        fun rightDecision(reason: String, level: String) = SideDecision(
            STYLE_RIGHT, reason, rs, ls, level, rc.ok, rc.matched, lc.ok, lc.matched
        )
        fun leftDecision(reason: String, level: String) = SideDecision(
            STYLE_LEFT, reason, rs, ls, level, rc.ok, rc.matched, lc.ok, lc.matched
        )

        return when {
            speculative -> rightDecision(
                "情绪妖股/连板接力（高位回落不抄），按右侧跟随或空仓对待", "高"
            )
            breakDown -> rightDecision(
                "当日放量破位或接近跌停（涨跌 ${f2(s.pct)}%、量比 ${f2(s.vr)}），左侧不接下跌中继，等右侧确认",
                "高"
            )
            rc.ok -> rightDecision(
                "已站上 MA20 且趋势四项中 ${rc.matched} 项成立（$biasText，量比 ${f2(s.vr)}），趋势确认后顺势跟随",
                if (rc.matched >= 4) "高" else "中"
            )
            lc.ok -> leftDecision(
                "位于 MA20 下方且超跌企稳证据 ${lc.matched} 项成立（$biasText，量比 ${f2(s.vr)}），逆势分批更优",
                if (lc.matched >= 3) "高" else "中"
            )
            // 现价在 MA20 上方（或 MA20 未取得）时，左侧逆势区间不成立：一律按右侧等确认，不转去抄底
            bias.isNaN() || bias >= 0.0 -> rightDecision(
                "现价未处于 MA20 下方（$biasText），左侧逆势区间不成立，按右侧等趋势确认、以观望为主",
                "低"
            )
            rs >= ls -> rightDecision(
                "两侧条件均未完全成立，右侧更接近确认（右侧得分 $rs / 左侧 $ls，$biasText），按右侧等确认、以观望为主",
                "低"
            )
            else -> leftDecision(
                "超跌企稳证据多于趋势确认（左侧得分 $ls / 右侧 $rs，$biasText），按左侧等企稳信号再分批",
                "低"
            )
        }
    }

    /** 自动选边的报告头说明（同时注入模型，锁定本次交易侧） */
    internal fun autoNoteText(d: SideDecision): String = buildString {
        appendLine("【自动选边】本次按行情自动判定为「${styleTitle(d.style)}」")
        appendLine("判定依据：${d.reason}")
        appendLine(
            "两侧条件对照：右侧 ${d.rightMatched}/4 项成立（${if (d.rightOk) "已确认" else "未确认"}，得分 ${d.rightScore}）" +
                "；左侧 ${d.leftMatched} 项成立（${if (d.leftOk) "已企稳" else "未企稳"}，得分 ${d.leftScore}）"
        )
        append("置信度：${d.level}。以下所有角色均按这一侧的交易纪律执行，不再自行切换交易侧。")
    }

    /**
     * 测试与外部核对入口：把 Analyzer 摘要文本按指定风格跑一遍结构条件判定。
     * style 允许传旧口径（conservative/aggressive），内部统一归一。
     */
    internal fun evalSideCheck(style: String?, summary: String): SideCheck {
        val s = parseSnap(summary)
        return when (normalizeStyle(style)) {
            STYLE_LEFT -> leftSideCheck(s)
            STYLE_OVERNIGHT -> SideCheck(true, 0, emptyList())
            STYLE_RIGHT -> rightSideCheck(s)
            // 自动分析：按自动判定出的那一侧给出条件核对
            else -> if (decideSide(s, false).left) leftSideCheck(s) else rightSideCheck(s)
        }
    }

    /** v2.12.82 打板/强势基因证据（BoardRateApi；取数失败按空证据，不阻断分析） */
    private data class BoardEvidence(
        val available: Boolean,
        val todayBoards: Int,
        val todayLimitUp: Boolean,
        val recentLimitUps: Int,
        val sealProbability: Double,
        val industry: String,
        val sameIndustryZt: Int,
        val sentimentLabel: String,
        val limitUpCount: Int,
        val brokenRate: Double
    ) {
        /** 妖股/情绪博弈：连板≥3，或近20日涨停≥4 */
        val isSpeculative: Boolean get() = todayBoards >= 3 || recentLimitUps >= 4
    }

    private fun fetchBoardEvidence(code: String, name: String, bars: List<KLineBar>, quote: Quote?): BoardEvidence {
        if (bars.isEmpty()) return BoardEvidence(false, 0, false, 0, 0.0, "", 0, "", 0, 0.0)
        return try {
            val market = BoardRateApi.fetchMarket()
            val pred = BoardRateApi.predict(code, name, bars, quote, market)
            val zt = market.limitUp.firstOrNull { it.code == code }
            val industry = zt?.industry ?: ""
            val sameInd = if (industry.isNotBlank()) market.limitUp.count { it.industry == industry } else 0
            BoardEvidence(
                available = true,
                todayBoards = pred.todayBoards,
                todayLimitUp = pred.todayLimitUp,
                recentLimitUps = pred.recentLimitUps,
                sealProbability = pred.probability,
                industry = industry,
                sameIndustryZt = sameInd,
                sentimentLabel = market.sentimentLabel(),
                limitUpCount = market.limitUpCount,
                brokenRate = market.brokenRate
            )
        } catch (e: Exception) {
            BoardEvidence(false, 0, false, 0, 0.0, "", 0, "", 0, 0.0)
        }
    }

    /** v2.12.82 强势分层：LEADER 趋势龙头 / SPECULATIVE 情绪妖股 / NORMAL 普通 */
    private fun classifyStrength(s: Snap, b: BoardEvidence?): String {
        if (b != null && b.available && b.isSpeculative) return "SPECULATIVE"
        val bull = s.trend == "强势多头" || s.trend == "多头"
        val money = s.obvSlope > 0.1 || s.adosc > 0.0
        if (bull && s.adx14 >= 18 && money) return "LEADER"
        return "NORMAL"
    }

    private fun strengthLabel(strength: String): String = when (strength) {
        "LEADER" -> "趋势龙头候选（趋势与资金共振，可按右侧跟随口径评估）"
        "SPECULATIVE" -> "情绪博弈型妖股（接力风险高，仅限小仓位、快进快出、严止损）"
        else -> ""
    }

    /** 打板/强势基因证据块，供分析师与多空研究员使用 */
    private fun boardBlock(b: BoardEvidence?): String {
        if (b == null || !b.available) return "【打板与强势基因】本次未取得当日涨停池数据，强势属性以技术指标为准。"
        val sb = StringBuilder("【打板与强势基因】\n")
        sb.append(if (b.todayLimitUp) "今日已涨停" else "今日未涨停")
        if (b.todayBoards > 0) sb.append("，${b.todayBoards} 连板")
        sb.append("；近20日涨停 ${b.recentLimitUps} 次；次日封板概率约 ${f2(b.sealProbability)}%")
        if (b.industry.isNotBlank()) sb.append("；所属行业「${b.industry}」同行业今日 ${b.sameIndustryZt} 家涨停")
        sb.append("；市场情绪「${b.sentimentLabel}」（涨停 ${b.limitUpCount} 家 / 炸板率 ${f2(b.brokenRate)}%）。")
        return sb.toString()
    }

    private fun moodWord(pct: Double): String = when {
        pct >= 3.0 -> "放量或跳空上行，短线情绪偏乐观"
        pct >= 0.0 -> "小幅波动，情绪中性偏暖"
        pct >= -3.0 -> "小幅回落，情绪中性偏谨慎"
        else -> "跌幅较大，短线情绪偏悲观"
    }

    private fun valuationWord(pe: Double): String = when {
        pe <= 0 -> "市盈率为负或缺失（亏损或数据缺失），暂不做估值高低判断"
        pe < 15 -> "市盈率处于偏低区间，估值上有一定安全边际"
        pe < 35 -> "市盈率处于合理区间"
        else -> "市盈率偏高，需警惕估值回调压力"
    }

    // ===================== 本地兜底结论（不调用模型） =====================

    private fun localFundamentals(s: Snap): String = buildString {
        if (s.price <= 0) {
            append("行情与估值数据本次未能取得，基本面判断暂以公开财报口径为准，未做主观推测。倾向：中性。")
            return@buildString
        }
        append("当前价 ${f2(s.price)} 元，当日涨跌 ${f2(s.pct)}%。")
        if (s.mv > 0) append("市盈率(TTM) ${f2(s.pe)}、市净率 ${f2(s.pb)}、总市值 ${f2(s.mv)} 亿元，")
        append("换手率 ${f2(s.turnover)}%、量比 ${f2(s.vr)}。")
        append(valuationWord(s.pe)).append("。")
        append("综合评分 ${s.score}/100，信号为「${s.signal}」。倾向：")
        append(
            when {
                s.score >= 70 -> "看多"
                s.score >= 45 -> "中性"
                else -> "看空"
            }
        )
        append("。")
    }

    private fun localSentiment(s: Snap): String = buildString {
        if (s.price <= 0) {
            append("行情数据本次未能取得，情绪面无法量化。倾向：中性。")
            return@buildString
        }
        append("当日涨跌 ${f2(s.pct)}%，换手率 ${f2(s.turnover)}%，量比 ${f2(s.vr)}，")
        append(moodWord(s.pct)).append("。")
        append("技术面综合评分 ${s.score}/100（${s.signal}），")
        append(
            when {
                s.score >= 70 -> "多头占优，情绪短期难以反转"
                s.score >= 45 -> "多空分歧，情绪可能随量能变化反复"
                else -> "空头占优，情绪修复需要放量确认"
            }
        )
        append("。倾向：")
        append(if (s.score >= 70) "看多" else if (s.score >= 45) "中性" else "看空")
        append("。")
    }

    private fun localNews(news: List<NewsApi.NewsItem>, status: String): String = buildString {
        if (news.isEmpty()) {
            append("本次未检索到该股近期新闻")
            if (status.isNotBlank()) append("（检索状态：$status）")
            append("，事件面暂无新增驱动，判断以技术面与估值面为主。倾向：中性。")
            return@buildString
        }
        append("本次检索到 ${news.size} 条相关新闻")
        if (status.isNotBlank()) append("（$status）")
        appendLine("，标题如下：")
        news.take(4).forEachIndexed { i, n -> appendLine("${i + 1}. [${n.source}] ${n.title}（${n.date}）") }
        append("以上为标题层面的事件线索，具体影响方向需以公告原文为准，不宜仅凭标题既定利好或利空。倾向：中性。")
    }

    private fun localTechnical(s: Snap): String = buildString {
        if (s.price <= 0) {
            append("技术指标本次未能计算，暂不对形态做判断。倾向：中性。")
            return@buildString
        }
        if (s.trend.isNotBlank()) append("趋势状态：${s.trend}。")
        append("现价 ${f2(s.price)} 元，MA5 ${f2(s.ma5)}、MA10 ${f2(s.ma10)}、MA20 ${f2(s.ma20)}。")
        if (s.macd.isNotBlank()) append("MACD：${s.macd}。")
        if (s.rsi.isNotBlank()) append("RSI：${s.rsi}。")
        append("综合评分 ${s.score}/100，信号「${s.signal}」。")
        if (s.reasons.isNotBlank()) append("看多理由：${s.reasons}。")
        if (s.risks.isNotBlank()) append("风险因素：${s.risks}。")
        append("倾向：")
        append(if (s.score >= 70) "看多" else if (s.score >= 45) "中性" else "看空")
        append("。")
    }

    private fun localBull(s: Snap): String = buildString {
        append("1) 综合评分 ${s.score}/100，当前信号为「${s.signal}」，技术面给出的方向偏")
        append(if (s.score >= 60) "积极" else "中性")
        appendLine("。")
        if (s.reasons.isNotBlank()) appendLine("2) 支撑看多的具体依据：${s.reasons}。")
        if (s.price > 0) {
            append("3) 均线结构：现价 ${f2(s.price)} 元，MA5 ${f2(s.ma5)}、MA10 ${f2(s.ma10)}、MA20 ${f2(s.ma20)}，")
            append(if (s.price >= s.ma20) "仍站在 20 日线之上，中期结构未破" else "已跌破 20 日线，需先修复中期结构")
            appendLine("。")
        }
        append("倾向：").append(if (s.score >= 60) "看多" else "中性").append("。")
    }

    private fun localBear(s: Snap): String = buildString {
        append("1) 主要风险点：")
        append(if (s.risks.isNotBlank()) s.risks else "量能与趋势信号偏弱，短线波动可能加大")
        appendLine("。")
        if (s.price > 0) {
            append("2) 若有效跌破 MA20（${f2(s.ma20)} 元），中期趋势转弱，需下移止损。")
            appendLine()
        }
        if (s.pe > 0) appendLine("3) 估值方面：市盈率(TTM) ${f2(s.pe)}，${valuationWord(s.pe)}。")
        append("倾向：").append(if (s.score < 50) "看空" else "中性").append("。")
    }

    /** v2.12.43 研究经理本地兜底：依据综合评分与强势分层裁决多空倾向 */
    /**
     * 杨永兴隔夜套利本地硬条件粗筛（尾盘候选）。
     * 返回 (是否达标, 命中/未命中条件说明)。本地无分时盘口，仅核对快照可得的量价/市值/均线/涨停基因。
     */
    private fun overnightFit(s: Snap, board: BoardEvidence?): Pair<Boolean, List<String>> {
        val notes = mutableListOf<String>()
        var fit = true
        fun check(ok: Boolean, label: String) {
            notes += (if (ok) "✓ " else "✗ ") + label
            if (!ok) fit = false
        }
        check(s.pct in 3.0..5.0, "当日涨幅 ${f2(s.pct)}%（要求3%-5%）")
        check(s.vr >= 1.0, "量比 ${f2(s.vr)}（要求≥1，优选2-5）")
        check(s.turnover in 5.0..10.0, "换手率 ${f2(s.turnover)}%（要求5%-10%）")
        check(s.mv in 50.0..200.0, "流通/总市值 ${f2(s.mv)}亿（要求50-200亿）")
        check(s.ma5 > 0 && s.ma10 > 0 && s.ma20 > 0 && s.ma5 > s.ma10 && s.ma10 > s.ma20,
            "均线多头排列（MA5>MA10>MA20）")
        check((board?.recentLimitUps ?: 0) >= 1, "近20-30日有涨停基因（近期涨停 ${board?.recentLimitUps ?: 0} 次）")
        // 四不碰硬剔除
        if (s.pct > 5.0) { fit = false; notes += "✗ 尾盘急拉>5%，不碰" }
        if (s.turnover > 15.0) { fit = false; notes += "✗ 换手率>15%，分歧过大不碰" }
        if (s.ma5 > 0 && s.price > 0 && (s.price / s.ma5 - 1.0) * 100 > 8.0) { fit = false; notes += "✗ 偏离5日线>8%，不碰" }
        return fit to notes
    }

    private fun localResearchManager(s: Snap, strength: String, left: Boolean = false, overnight: Boolean = false, board: BoardEvidence? = null): String = buildString {
        val leader = strength == "LEADER"
        val speculative = strength == "SPECULATIVE"
        val rc = if (!left && !overnight) rightSideCheck(s) else null
        val lc = if (left) leftSideCheck(s) else null
        val bias = when {
            overnight -> {
                val (fit) = overnightFit(s, board)
                if (fit && s.score >= 55) "偏多（隔夜候选）" else "观望（非隔夜候选）"
            }
            speculative -> when {
                s.score >= 55 -> "均衡"
                else -> "偏空"
            }
            left -> when {
                lc!!.ok && s.score >= 45 -> "偏多（左侧分批）"
                s.score >= 40 -> "均衡"
                else -> "偏空"
            }
            else -> when {
                rc!!.ok && s.score >= (if (leader) 55 else 60) -> "偏多（右侧确认）"
                rc.matched >= 2 && s.score >= 50 -> "均衡"
                else -> "偏空"
            }
        }
        appendLine("倾向：$bias")
        val sl = strengthLabel(strength)
        append("关键依据：综合评分 ${s.score}/100，信号「${s.signal}」")
        if (sl.isNotBlank()) append("；$sl")
        if (s.reasons.isNotBlank()) append("，${s.reasons}")
        appendLine("。")
        if (overnight) {
            val (fit, notes) = overnightFit(s, board)
            appendLine("隔夜条件核对：")
            notes.forEach { appendLine("  $it") }
            appendLine(if (fit) "结论：满足尾盘隔夜候选条件，可交交易员评估尾盘介入；次日早盘必清仓。"
                else "结论：未满足隔夜硬条件，按战法应观望，不做尾盘买入。")
        } else if (left) {
            appendLine("左侧交易条件核对：")
            lc!!.notes.forEach { appendLine("  $it") }
            appendLine(if (lc.ok) "结论：满足超跌企稳条件，可分批建仓（首仓≤3成），未确认前不加满。"
                else "结论：企稳证据不足，左侧应再等一等，不接下跌中继。")
        } else {
            appendLine("右侧交易条件核对：")
            rc!!.notes.forEach { appendLine("  $it") }
            appendLine(if (rc.ok) "结论：右侧确认成立，可按趋势跟随口径评估介入（等回踩，不追高）。"
                else "结论：右侧未确认（需站上 MA20 且四项中≥3项），确认前不建仓，不提前抄底。")
        }
        append("主要风险：")
        if (overnight) append("隔夜跳空低开风险，仅赚次日高开1%-3%溢价，不格局；")
        if (speculative) append("情绪接力高位博弈，波动与回撤风险高，")
        if (left) append("左侧逆势，可能长时间浮亏、需要分批与耐心；")
        if (!left && !overnight) append("右侧确认滞后，容易被假突破洗出、买在阶段高位；")
        append(if (s.risks.isNotBlank()) s.risks else "量能与趋势信号偏弱，短线波动可能加大")
        append("。")
    }

    private fun localTrader(s: Snap, strength: String, board: BoardEvidence?, holding: Holding? = null, days: Int? = null, left: Boolean = false, overnight: Boolean = false): String = buildString {
        val h = holding?.takeIf { it.valid }
        val pnlPct = if (h != null && s.price > 0 && h.cost > 0) (s.price / h.cost - 1.0) * 100 else Double.NaN
        val horizon = Holding.normalizeHorizon(h?.horizon)
        val leader = strength == "LEADER"
        val speculative = strength == "SPECULATIVE"
        // 隔夜套利：本地硬条件粗筛结果
        val (onFit, onNotes) = if (overnight) overnightFit(s, board) else false to emptyList()
        // 左右侧：先核对结构条件，再看评分；评分高但形态不对不给买入
        val rc = if (!left && !overnight) rightSideCheck(s) else null
        val lc = if (left) leftSideCheck(s) else null
        val buyGate = when {
            overnight -> if (onFit) 0 else Int.MAX_VALUE
            speculative -> Int.MAX_VALUE
            left -> if (leader) 45 else 48
            else -> if (leader) 60 else 65
        }
        val dir = when {
            overnight && h == null -> if (onFit) "尾盘买入(隔夜)" else "观望"
            overnight && h != null && !pnlPct.isNaN() && pnlPct <= -2.0 -> "止损卖出(单笔亏>2%)"
            overnight && h != null -> "次日早盘清仓"
            h == null -> when {
                speculative -> "观望"
                left -> if (lc!!.ok && s.score >= buyGate) "分批低吸" else "观望"
                else -> if (rc!!.ok && s.score >= buyGate) "买入" else "观望（待右侧确认）"
            }
            // ---- 有持仓：左侧容忍更深浮亏、右侧从严 ----
            left && !pnlPct.isNaN() && pnlPct <= -8.0 && s.score < 45 -> "减仓"
            left && !pnlPct.isNaN() && pnlPct <= -8.0 -> "持有"
            !left && !pnlPct.isNaN() && pnlPct <= -5.0 && s.score < 55 -> "减仓"
            !left && !pnlPct.isNaN() && pnlPct <= -5.0 ->
                if (horizon == Holding.HORIZON_SHORT) "卖出" else "减仓"
            !pnlPct.isNaN() && pnlPct > 5.0 && (speculative || s.score >= (if (left) 55 else 70)) ->
                if (speculative) "减仓" else "持有"
            !pnlPct.isNaN() && pnlPct < 0.0 ->
                if (horizon == Holding.HORIZON_SHORT && s.score < (if (left) 45 else 50)) "观望" else "持有"
            else -> when {
                speculative -> "观望"
                left -> if (lc!!.ok && s.score >= buyGate) "分批低吸" else "观望"
                else -> if (rc!!.ok && s.score >= buyGate) "买入" else "观望"
            }
        }
        val pos = when {
            overnight -> if (onFit) "3" else "0"
            speculative -> if (left && s.score >= 55) "3" else "2"
            left -> when {  // 左侧：首仓绝不超过 3 成，其余留作企稳后补仓
                s.score >= 70 -> "3"
                s.score >= 55 -> "3"
                s.score >= buyGate -> "2"
                else -> "0"
            }
            s.score >= 80 -> "8"
            s.score >= 70 -> "6"
            s.score >= buyGate -> "4"
            else -> "0"
        }
        appendLine("方向：$dir")
        val posNote = when {
            overnight -> "杨永兴隔夜套利：单票封顶3成，单日≤3只、严禁满仓，只赚次日高开1%-3%溢价"
            speculative -> "情绪博弈型妖股，仓位封顶${pos}成，仅限小仓位、快进快出"
            left -> "首仓${pos}成（≤3成），其余等企稳确认再补，合计不超过5成"
            leader -> "趋势龙头·右侧跟随：确认成立先给${pos}成，趋势延续再递增"
            else -> "右侧交易：确认成立先给${pos}成，不确认不建仓"
        }
        appendLine("仓位建议：${pos}成仓（$posNote）")
        if (s.price > 0) {
            val buy = when {
                overnight -> s.price
                left -> s.price
                s.ma5 > 0 && s.ma5 < s.price -> s.ma5
                else -> s.price
            }
            val buyNote = when {
                overnight -> "尾盘14:30后按现价介入，不追盘中急拉"
                left -> "首批按现价试仓；跌至 ${f2(s.price * 0.95)} 元附近且缩量止跌再补第二仓"
                buy == s.ma5 -> "回踩 MA5 确认位介入，乖离>5% 不追"
                else -> "按现价估算，等回踩 MA10 确认更佳"
            }
            val stop = when {
                overnight -> s.price * 0.98
                speculative -> if (s.ma10 > 0 && s.ma10 < s.price) s.ma10 else s.price * 0.95
                left -> s.price * 0.92
                s.ma20 > 0 && s.ma20 < s.price -> s.ma20 * 0.99
                else -> s.price * 0.94
            }
            appendLine("理想买入点：${f2(buy)} 元（$buyNote）")
            appendLine(
                "止损价位：${f2(stop)} 元" + when {
                    overnight -> "（单笔亏损>2%无条件止损；次日低开>2%集合竞价直接卖）"
                    left -> "（-8% 宽止损，单笔最大亏损控制在总资金 2% 以内；止损以内浮亏可容忍）"
                    else -> "（有效跌破 MA20 即离场，不补仓摊薄）"
                }
            )
            if (overnight) {
                appendLine("止盈目标：次日高开 ${f2(s.price * 1.01)}–${f2(s.price * 1.03)} 元（+1%~+3%）即走，不格局")
            } else if (left) {
                val first = if (s.ma20 > s.price) s.ma20 else s.price * 1.08
                appendLine("止盈目标：反弹至 ${f2(first)} 元（${if (s.ma20 > s.price) "MA20 附近" else "+8%"}）先减半；站上 MA20 后再持有，${f2(s.price * 1.15)} 元（+15%）清仓")
            } else {
                appendLine("止盈目标：${f2(s.price * 1.10)} 元（第一目标，+10% 减仓）；${f2(s.price * 1.20)} 元（第二目标，+20%）；浮盈后以 MA10 作移动止盈")
            }
        }
        appendLine("持有期：${when {
            overnight -> "隔夜（次日早盘9:30-10:00前清仓，仅缩量/一字涨停例外）"
            speculative -> "短线(数日)"
            left -> "波段(数周，以时间换空间，等估值修复)"
            else -> horizonLabel(horizon, s.score)
        }}")
        if (overnight) {
            appendLine("隔夜条件核对：")
            onNotes.forEach { appendLine("  $it") }
        } else if (left) {
            appendLine("左侧交易条件核对：")
            lc!!.notes.forEach { appendLine("  $it") }
        } else {
            appendLine("右侧交易条件核对：")
            rc!!.notes.forEach { appendLine("  $it") }
        }
        append("理由：综合评分 ${s.score}/100（${s.signal}）")
        val sl = strengthLabel(strength)
        if (sl.isNotBlank()) append("；$sl")
        if (h != null) {
            append("，持仓周期 $horizon")
            days?.let { append("，已持有 $it 个自然日") }
        }
        if (h != null && !pnlPct.isNaN()) append("，现持仓浮动 ${if (pnlPct >= 0) "+" else ""}${f2(pnlPct)}%")
        append(if (s.risks.isNotBlank()) "，主要风险为${s.risks}。" else "，技术面与量能信号决定方向。")
    }

    /** 持仓周期 → 持有期文案；无持仓时按评分回落短线/波段 */
    private fun horizonLabel(horizon: String, score: Int): String = when (horizon) {
        Holding.HORIZON_SHORT -> "短线(数日)"
        Holding.HORIZON_MID -> "波段(数周)"
        Holding.HORIZON_LONG -> "中线(数月)"
        else -> if (score >= 70) "波段(数周)" else "短线(数日)"
    }

    private fun localRisk(s: Snap, strength: String, left: Boolean = false, overnight: Boolean = false, board: BoardEvidence? = null): String = buildString {
        val speculative = strength == "SPECULATIVE"
        val onFit = if (overnight) overnightFit(s, board).first else false
        val lc = leftSideCheck(s)
        val level = when {
            overnight -> "高"
            speculative -> "高"
            left -> when {  // 左侧逆势，天然比右侧多一层“时间与浮亏”风险
                s.score >= 70 && lc.ok -> "中"
                s.score >= 55 && lc.ok -> "中"
                s.score >= 45 -> "中高"
                else -> "高"
            }
            else -> when {
                s.score >= 75 -> "低"
                s.score >= 55 -> "中"
                else -> "高"
            }
        }
        appendLine("风险等级：$level")
        appendLine(
            "主要风险：" + (if (overnight) "隔夜跳空低开风险，仅赚次日高开1%-3%溢价，隔夜不可控；" else "") +
                (if (speculative) "情绪接力高位博弈，波动与回撤风险大；" else "") +
                (if (left) "左侧逆势，趋势仍向下时可能持续浮亏、时间成本高；" else "") +
                (if (s.risks.isNotBlank()) s.risks else "趋势与量能信号偏弱，短线波动可能加大")
        )
        if (overnight) {
            appendLine("止损是否合理：是，单笔亏损>2%无条件止损；次日低开>2%集合竞价直接卖，不抱幻想")
        } else if (left) {
            val stop = s.price * 0.92
            appendLine(
                "止损是否合理：是，左侧止损放宽到成本 -8%（约 ${f2(stop)} 元）或前低下方 3%，取更宽者；" +
                    "配合首仓≤3成，单笔最大亏损仍在总资金 2% 以内，止损以内的浮亏不草率离场"
            )
        } else if (s.price > 0 && s.ma20 > 0) {
            appendLine("止损是否合理：是，以 MA20（${f2(s.ma20)} 元）作为趋势防线，有效跌破立即离场、不补仓摊薄")
        } else {
            appendLine("止损是否合理：建议以近期低点下方 2% 或 MA20 失守作为止损位，跌破不补仓")
        }
        val cap = when {
            overnight -> "3"
            speculative -> if (left) "3" else "2"
            left -> when { s.score >= 70 -> "5"; s.score >= 55 -> "5"; s.score >= 45 -> "3"; else -> "0" }
            else -> when { s.score >= 75 -> "4"; s.score >= 60 -> "3"; else -> "0" }
        }
        append("仓位建议：${cap}成仓以内，" + when {
            overnight -> "单票不超过3成、单日≤3只、严禁满仓；总回撤>2%立即空仓3天。"
            left -> "首仓≤3成（试仓2成为宜），企稳确认后加至合计5成封顶，不一次性满仓。"
            else -> "确认成立先给4成以内，趋势延续且量能配合再递增，单票不超过三成。"
        })
    }

    private fun localPortfolio(s: Snap, strength: String, holding: Holding? = null, days: Int? = null, left: Boolean = false, overnight: Boolean = false, board: BoardEvidence? = null): String = buildString {
        val h = holding?.takeIf { it.valid }
        val pnlPct = if (h != null && s.price > 0 && h.cost > 0) (s.price / h.cost - 1.0) * 100 else Double.NaN
        val horizon = Holding.normalizeHorizon(h?.horizon)
        val leader = strength == "LEADER"
        val speculative = strength == "SPECULATIVE"
        val onFit = if (overnight) overnightFit(s, board).first else false
        val rc = if (!left && !overnight) rightSideCheck(s) else null
        val lc = if (left) leftSideCheck(s) else null
        val buyGate = when {
            overnight -> if (onFit) 0 else Int.MAX_VALUE
            speculative -> Int.MAX_VALUE
            left -> if (leader) 45 else 48
            else -> if (leader) 60 else 65
        }
        val dec = when {
            overnight && h == null -> if (onFit) "批准尾盘买入(隔夜)" else "否决买入（不满足隔夜硬条件）"
            overnight && h != null && !pnlPct.isNaN() && pnlPct <= -2.0 -> "批准止损卖出"
            overnight && h != null -> "批准次日早盘清仓"
            left && h != null && !pnlPct.isNaN() && pnlPct <= -8.0 && s.score < 45 -> "减仓"
            left && h != null && !pnlPct.isNaN() && pnlPct <= -8.0 -> "持有"
            !left && h != null && !pnlPct.isNaN() && pnlPct <= -5.0 && s.score < 55 -> "减仓"
            !left && h != null && !pnlPct.isNaN() && pnlPct <= -5.0 ->
                if (horizon == Holding.HORIZON_SHORT) "批准卖出" else "减仓"
            h != null && !pnlPct.isNaN() && pnlPct > 5.0 -> if (speculative) "减仓" else "持有"
            speculative -> "观望"
            left -> if (lc!!.ok && s.score >= buyGate) "批准分批买入(首仓≤3成)" else "观望（左侧未企稳）"
            else -> if (rc!!.ok && s.score >= buyGate) "批准买入(右侧确认)" else "观望（右侧未确认）"
        }
        appendLine("最终决策：$dec")
        val waiting = dec.startsWith("观望") || dec.startsWith("否决")
        val cap = when {
            overnight -> "3"
            speculative -> if (left) "3" else "2"
            left -> if (waiting) "0" else "5"
            else -> if (waiting) "0" else when { s.score >= 80 -> "8"; s.score >= 70 -> "6"; s.score >= buyGate -> "4"; else -> "0" }
        }
        appendLine("仓位上限：${cap}成" + when {
            left && waiting -> "（条件触发后首仓2-3成，合计上限5成）"
            left -> "（首仓2-3成，企稳确认后加至合计5成封顶）"
            else -> ""
        })
        appendLine("持有期：${when {
            overnight -> "隔夜（次日早盘9:30-10:00前清仓）"
            speculative -> "短线(数日)"
            left -> "波段(数周，以时间换空间)"
            else -> horizonLabel(horizon, s.score)
        }}")
        appendLine("信心评分：${s.score}")
        append("理由：综合评分 ${s.score}/100、信号「${s.signal}」${if (left) "（左侧交易·逆势分批口径）" else if (overnight) "（杨永兴隔夜套利口径）" else "（右侧交易·趋势跟随口径）"}")
        val sl = strengthLabel(strength)
        if (sl.isNotBlank()) append("；$sl")
        if (h != null) {
            append("，持仓周期 $horizon")
            days?.let { append("，已持有 $it 个自然日") }
        }
        if (h != null && !pnlPct.isNaN()) append("，现持仓浮动 ${if (pnlPct >= 0) "+" else ""}${f2(pnlPct)}%")
        if (left) append("；左侧条件 ${if (lc!!.ok) "已满足" else "未满足"}（${lc.matched} 项）")
        if (!left && !overnight) append("；右侧条件 ${if (rc!!.ok) "已确认" else "未确认"}（${rc.matched}/4 项）")
        append(if (s.risks.isNotBlank()) "，主要制约为${s.risks}。" else "，无额外制约。")
        append(when {
            overnight -> "杨永兴隔夜套利：只赚次日高开1%-3%溢价，次日早盘无论盈亏坚决清仓；单笔亏>2%止损、低开>2%竞价卖，不格局不加仓。"
            speculative -> "情绪博弈型标的，仅限小仓位、快进快出，跌破止损坚决离场。"
            left -> "若企稳确认（站回 MA5/放量收阳）再加第二仓；反弹至 MA20 或前高先减半，不追满仓、不接放量破位。"
            else -> "等回踩 MA5/MA10 再介入，乖离>5% 不追高；守住 MA20 与 MA10 才继续持有。"
        })
    }

    // ===================== 流水线 =====================

    /** 个股所属行业（东财 f127）；失败返回空串 */
    private fun fetchIndustryName(code: String): String {
        val sec = EastmoneyApi.secid(code) ?: return ""
        return try {
            val d = JSONObject(
                Http.get(
                    "https://push2.eastmoney.com/api/qt/stock/get?secid=$sec&fields=f127",
                    mapOf("Referer" to "https://quote.eastmoney.com/")
                )
            ).optJSONObject("data") ?: return ""
            d.optString("f127", "").trim()
        } catch (e: Exception) {
            ""
        }
    }

    /** 按行业名匹配东财行业板块行情（涨跌幅 / 上涨家数 / 下跌家数）；未匹配返回 null */
    private fun fetchIndustryBoard(industry: String): Triple<Double, Int, Int>? {
        return try {
            val url = "https://push2.eastmoney.com/api/qt/clist/get" +
                "?pn=1&pz=200&po=1&np=1&fltt=2&invt=2&fid=f3&fs=m:90+t:2&fields=f14,f3,f104,f105"
            val data = JSONObject(
                Http.get(url, mapOf("Referer" to "https://quote.eastmoney.com/"))
            ).optJSONObject("data") ?: return null
            val arr = data.optJSONArray("diff") ?: return null
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (o.optString("f14", "") == industry) {
                    return Triple(o.optDouble("f3", 0.0), o.optInt("f104", 0), o.optInt("f105", 0))
                }
            }
            null
        } catch (e: Exception) {
            null
        }
    }

    /**
     * v2.12.93：大盘 + 所属板块环境分析块。
     * 汇总主要指数涨跌、全市场涨跌家数、所属行业板块涨跌幅与板块内家数、个股相对强弱，
     * 给出本地环境判断提示；事实与提示一并交交易员、组合经理裁决是否买入。取数失败按空环境处理，不阻断主流程。
     */
    private fun fetchMarketSectorBlock(code: String, snap: Snap): String {
        val industry = fetchIndustryName(code)
        val industryBoard = if (industry.isNotBlank()) fetchIndustryBoard(industry) else null
        val market = try { MarketApi.load() } catch (e: Exception) { null }
            ?: return "【大盘与板块】本次未取得大盘与板块行情，市场环境以个股技术面为准。"

        val topIdx = market.indices.filter { it.name in listOf("上证指数", "深证成指", "创业板指", "沪深300") }
        val sb = StringBuilder("【大盘与板块】\n")
        if (topIdx.isNotEmpty()) {
            sb.append("大盘：")
                .append(topIdx.joinToString("、") { "${it.name} ${f2(it.changePct)}%" })
                .append("。\n")
        }
        if (market.breadthUp >= 0) {
            sb.append("全市场：上涨 ${market.breadthUp} 家 / 下跌 ${market.breadthDown} 家")
            if (market.breadthFlat >= 0) sb.append(" / 平盘 ${market.breadthFlat} 家")
            sb.append("。\n")
        }
        if (industry.isNotBlank()) {
            sb.append("所属行业：「$industry」")
            if (industryBoard != null) {
                sb.append("今日 ${f2(industryBoard.first)}%（板块内上涨 ${industryBoard.second} / 下跌 ${industryBoard.third}）")
            } else {
                sb.append("板块今日涨跌未取得")
            }
            sb.append("。\n")
        }
        if (market.upSectors.isNotEmpty()) {
            sb.append("领涨板块：")
                .append(market.upSectors.joinToString("、") { "${it.name} ${f2(it.changePct)}%" })
                .append("。\n")
        }
        if (market.downSectors.isNotEmpty()) {
            sb.append("领跌板块：")
                .append(market.downSectors.joinToString("、") { "${it.name} ${f2(it.changePct)}%" })
                .append("。\n")
        }
        if (snap.price > 0) {
            val sh = topIdx.firstOrNull { it.name == "上证指数" }?.changePct
            val ind = industryBoard?.first
            sb.append("个股当日 ${f2(snap.pct)}%")
            if (sh != null) {
                sb.append("，相对上证 ${if (snap.pct - sh >= 0) "跑赢" else "跑输"} ${f2(kotlin.math.abs(snap.pct - sh))} 个百分点")
            }
            if (ind != null) {
                sb.append("，相对所属行业 ${if (snap.pct - ind >= 0) "跑赢" else "跑输"} ${f2(kotlin.math.abs(snap.pct - ind))} 个百分点")
            }
            sb.append("。\n")
        }
        val broadUp = market.breadthUp >= market.breadthDown
        val indUp = industryBoard == null || industryBoard.first >= 0
        val note = when {
            !broadUp && !indUp -> "大盘偏弱且所属行业领跌，个股缺少市场与板块共振支撑，新建仓位宜保守。"
            broadUp && indUp -> "大盘与所属行业偏强，个股具备一定市场环境支撑，可顺势结合技术面评估。"
            broadUp -> "大盘偏强但所属行业一般，个股独立性较强，需结合量能与趋势确认。"
            else -> "大盘偏弱，个股逆势走强需防补跌，仓位与止损从严。"
        }
        sb.append("环境判断：").append(note)
        return sb.toString()
    }

    // ================= 财报快照：多源降级链 + 会话内缓存 =================

    /** 财报快照内部结构；缺项为 NaN，格式化时显示「—」 */
    private data class FinanceSnap(
        val period: String,
        val revYi: Double, val revYoy: Double,
        val profitYi: Double, val profitYoy: Double,
        val roe: Double, val debt: Double, val gross: Double
    )

    /** 会话内内存缓存：code → 快照。一次分析内多轮调用不重复拉网；重启后自然刷新 */
    private val financeMem = LinkedHashMap<String, FinanceSnap>()

    /**
     * 拉取最新一期主要财务指标，降级链：东财 → 同花顺 → 新浪 → Tushare(已配 token)。
     * 任一源取到即返回；全部失败返回空串，由调用方标注缺失，不打断流程。
     */
    private fun fetchFinance(ctx: Context, code: String): String {
        financeMem[code]?.let { return formatFinance(it) }
        val snap = fetchEmFinance(code)
            ?: fetchThsFinance(code)
            ?: fetchSinaFinance(code)
            ?: fetchTsFinance(ctx, code)
        if (snap != null) {
            financeMem[code] = snap
            return formatFinance(snap)
        }
        return ""
    }

    private fun formatFinance(s: FinanceSnap): String {
        fun yoy(v: Double) = if (v.isNaN()) "—" else "${if (v >= 0) "+" else ""}${f2(v)}%"
        fun pct(v: Double) = if (v.isNaN()) "—" else "${f2(v)}%"
        return buildString {
            append("【最新财报】")
            if (s.period.isNotBlank()) append(s.period).append("：")
            if (s.revYi > 0) append("营业总收入 ${f2(s.revYi)} 亿元（同比 ${yoy(s.revYoy)}）")
            if (s.profitYi > 0) {
                if (s.revYi > 0) append("，")
                append("归母净利润 ${f2(s.profitYi)} 亿元（同比 ${yoy(s.profitYoy)}）")
            }
            if (!s.roe.isNaN()) append("，ROE(加权) ${pct(s.roe)}")
            if (!s.debt.isNaN()) append("，资产负债率 ${pct(s.debt)}")
            if (!s.gross.isNaN()) append("，毛利率 ${pct(s.gross)}")
            if (isEmpty()) return ""
        }.toString()
    }

    /** 源 1：东财 F10（字段最全、JSON 最规整） */
    private fun fetchEmFinance(code: String): FinanceSnap? {
        return try {
        val url = "https://datacenter.eastmoney.com/securities/api/data/v1/get" +
            "?reportName=RPT_F10_FINANCE_MAINFINADATA" +
            "&columns=REPORT_DATE_NAME,TOTALOPERATEREVE,PARENTNETPROFIT,TOTALOPERATEREVETZ," +
            "PARENTNETPROFITTZ,ROEJQ,ZCFZL,XSMLL" +
            "&filter=(SECURITY_CODE%3D%22$code%22)&pageNumber=1&pageSize=1" +
            "&sortColumns=REPORT_DATE&sortTypes=-1&source=HSF10&client=PC"
        val arr = JSONObject(Http.get(url, mapOf("Referer" to "https://emweb.securities.eastmoney.com/")))
            .optJSONObject("result")?.optJSONArray("data") ?: return null
        val d = arr.optJSONObject(0) ?: return null
        val rev = d.optDouble("TOTALOPERATEREVE", 0.0) / 1e8
        val profit = d.optDouble("PARENTNETPROFIT", 0.0) / 1e8
        if (rev <= 0.0 && profit <= 0.0) return null
        FinanceSnap(
            period = d.optString("REPORT_DATE_NAME", "").trim(),
            revYi = rev, revYoy = d.optDouble("TOTALOPERATEREVETZ", Double.NaN),
            profitYi = profit, profitYoy = d.optDouble("PARENTNETPROFITTZ", Double.NaN),
            roe = d.optDouble("ROEJQ", Double.NaN),
            debt = d.optDouble("ZCFZL", Double.NaN),
            gross = d.optDouble("XSMLL", Double.NaN)
        )
    } catch (e: Exception) { null }
    }

    /** 源 2：同花顺 F10（JSON 嵌套 flashData；银行股无毛利率） */
    private fun fetchThsFinance(code: String): FinanceSnap? {
        return try {
        val url = "http://basic.10jqka.com.cn/api/stock/finance/${code}_main.json"
        val root = JSONObject(Http.get(url, mapOf("Referer" to "http://basic.10jqka.com.cn/")))
        val fd = root.optString("flashData", "").ifBlank { return null }
        val data = JSONObject(fd)
        val title = data.optJSONArray("title") ?: return null
        val report = data.optJSONArray("report") ?: return null
        if (title.length() == 0 || report.length() == 0) return null
        val period = report.optJSONArray(0)?.optString(0, "") ?: ""
        val rowByName = HashMap<String, Int>()
        for (i in 0 until title.length()) {
            val name = title.optJSONArray(i)?.optString(0, "") ?: continue
            rowByName[name] = i
        }
        fun cell(vararg names: String): String? {
            for (n in names) {
                val i = rowByName[n] ?: continue
                val v = report.optJSONArray(i)?.optString(0, "")?.trim().orEmpty()
                if (v.isNotBlank() && v != "False" && v != "false") return v
            }
            return null
        }
        val rev = parseAmountYi(cell("营业总收入", "营业收入"))
        val profit = parseAmountYi(cell("净利润", "归属于母公司的净利润"))
        if (rev.isNaN() && profit.isNaN()) return null
        FinanceSnap(
            period = period,
            revYi = rev, revYoy = parsePct(cell("营业总收入同比增长率", "营业收入同比增长率")),
            profitYi = profit, profitYoy = parsePct(cell("净利润同比增长率")),
            roe = parsePct(cell("净资产收益率")),
            debt = parsePct(cell("资产负债率")),
            gross = parsePct(cell("销售毛利率", "毛利率"))
        )
    } catch (e: Exception) { null }
    }

    /** 源 3：新浪财经 HTML 表格（gb2312；无同比，比率取自指标页、金额取自利润表） */
    private fun fetchSinaFinance(code: String): FinanceSnap? {
        return try {
        val guideUrl = "https://money.finance.sina.com.cn/corp/go.php/vFD_FinancialGuideLine/stockid/$code/displaytype/4.phtml"
        val guide = Http.get(guideUrl, emptyMap())
        val year = SimpleDateFormat("yyyy", Locale.US).format(Date())
        val profitUrl = "https://money.finance.sina.com.cn/corp/go.php/vFD_ProfitStatement/stockid/$code/ctrl/$year/displaytype/4.phtml"
        val profitHtml = try { Http.get(profitUrl, emptyMap()) } catch (e: Exception) { "" }

        fun guideRow(label: String): String? {
            val m = Regex("<a[^>]*>${Regex.escape(label)}(?:\\(%\\))?</a></td>\\s*<td[^>]*>([^<]*)</td>").find(guide)
            return m?.groupValues?.get(1)?.trim()?.ifBlank { null }
        }
        fun profitRow(label: String): String? {
            if (profitHtml.isBlank()) return null
            val m = Regex("<a[^>]*>${Regex.escape(label)}</a></td>\\s*<td[^>]*>([^<]*)</td>").find(profitHtml)
            return m?.groupValues?.get(1)?.trim()?.ifBlank { null }
        }
        val roe = parsePct(guideRow("加权净资产收益率") ?: guideRow("净资产收益率"))
        val debt = parsePct(guideRow("资产负债率"))
        val gross = parsePct(guideRow("销售毛利率") ?: guideRow("毛利率"))
        // 利润表单位为万元 → 亿元
        val profitWan = profitRow("归属于母公司的净利润")?.replace(",", "")?.toDoubleOrNull()
        val revWan = (profitRow("营业总收入") ?: profitRow("营业收入"))?.replace(",", "")?.toDoubleOrNull()
        val profit = if (profitWan != null) profitWan / 1e4 else Double.NaN
        val rev = if (revWan != null) revWan / 1e4 else Double.NaN
        if (rev.isNaN() && profit.isNaN() && roe.isNaN() && debt.isNaN()) return null
        val period = Regex("20\\d{2}-\\d{2}-\\d{2}").find(guide)?.value ?: ""
        FinanceSnap(period, rev, Double.NaN, profit, Double.NaN, roe, debt, gross)
    } catch (e: Exception) { null }
    }

    /** 源 4：Tushare（需已配 token；免费档权限不足时静默跳过） */
    private fun fetchTsFinance(ctx: Context, code: String): FinanceSnap? {
        return try {
        val token = Prefs.tushareToken(ctx)
        if (token.isBlank()) return null
        val tc = TushareApi.tsCode(code)
        fun call(api: String, fields: String): JSONArray {
            val body = JSONObject()
                .put("api_name", api).put("token", token)
                .put("params", JSONObject().put("ts_code", tc))
                .put("fields", fields)
            val resp = JSONObject(Http.postJson(TushareApi.ENDPOINT, body.toString()))
            if (resp.optInt("code", -1) != 0) throw RuntimeException(resp.optString("msg", "Tushare 错误"))
            return resp.optJSONObject("data")?.optJSONArray("items") ?: JSONArray()
        }
        fun latestRow(items: JSONArray): JSONArray? {
            if (items.length() == 0) return null
            var best: JSONArray? = null; var bestDate = ""
            for (i in 0 until items.length()) {
                val row = items.optJSONArray(i) ?: continue
                val d = row.optString(0, "")
                if (d > bestDate) { bestDate = d; best = row }
            }
            return best
        }
        val ind = latestRow(call("fina_indicator",
            "end_date,roe_waa,roe,grossprofit_margin,debt_to_assets,or_yoy,netprofit_yoy"))
        val inc = try { latestRow(call("income", "end_date,total_revenue,n_income")) } catch (e: Exception) { null }
        fun rowD(row: JSONArray?, idx: Int): Double =
            if (row != null && row.length() > idx && !row.isNull(idx)) row.optDouble(idx, Double.NaN) else Double.NaN
        if (ind == null && inc == null) return null
        val roe = if (!rowD(ind, 1).isNaN()) rowD(ind, 1) else rowD(ind, 2)
        val revRaw = rowD(inc, 1); val profitRaw = rowD(inc, 2)
        val period = ind?.optString(0, "")?.ifBlank { inc?.optString(0, "") ?: "" } ?: ""
        FinanceSnap(
            period = period,
            revYi = if (revRaw.isFinite() && revRaw > 0) revRaw / 1e8 else Double.NaN,
            revYoy = rowD(ind, 5),
            profitYi = if (profitRaw.isFinite() && profitRaw > 0) profitRaw / 1e8 else Double.NaN,
            profitYoy = rowD(ind, 6),
            roe = roe, debt = rowD(ind, 3), gross = rowD(ind, 4)
        )
    } catch (e: Exception) { null }
    }

    /** 金额串 → 亿元；支持「亿 / 万」后缀与纯元值，无法解析返回 NaN */
    private fun parseAmountYi(raw: String?): Double {
        if (raw.isNullOrBlank()) return Double.NaN
        val t = raw.trim().replace(",", "")
        if (t == "--" || t == "False" || t == "false") return Double.NaN
        val m = Regex("^([-\\d.]+)\\s*(亿|万)?").find(t) ?: return Double.NaN
        val v = m.groupValues[1].toDoubleOrNull() ?: return Double.NaN
        return when (m.groupValues[2]) {
            "亿" -> v
            "万" -> v / 1e4
            else -> v / 1e8
        }
    }

    /** 百分比串 → 数值百分数；无法解析返回 NaN */
    private fun parsePct(raw: String?): Double {
        if (raw.isNullOrBlank()) return Double.NaN
        val t = raw.trim().replace(",", "").replace("%", "")
        if (t == "--" || t == "False" || t == "false") return Double.NaN
        return t.toDoubleOrNull() ?: Double.NaN
    }

    fun run(
        ctx: Context,
        code: String,
        name: String,
        summary: String,
        news: List<NewsApi.NewsItem>,
        newsStatus: String = "",
        holding: Holding? = null,
        style: String = STYLE_AUTO,
        bars: List<KLineBar> = emptyList(),
        quote: Quote? = null,
        onStage: (String, String, String) -> Unit
    ): Result {
        // 旧存档里的 conservative/aggressive 在这里归一到右侧/左侧；auto 在拿到真实行情后再判定
        val requested = normalizeStyle(style)
        val profiles = Prefs.llmProfiles(ctx)
        val active = Prefs.llmActiveIndex(ctx).coerceIn(0, (profiles.size - 1).coerceAtLeast(0))
        val cur = profiles.getOrNull(active)
        if (cur == null || cur.baseUrl.isBlank() || cur.apiKey.isBlank() || cur.model.isBlank()) {
            throw RuntimeException("请先在大模型设置中填写 API 地址、Key 和模型名")
        }

        val lean = Prefs.isLean(ctx)
        val newsLimit = if (lean) 4 else 6
        // 持有天数：优先手动填写值，否则按加入自选当天起算；不在自选或时间未知为 null
        val autoDays = Prefs.holdingDays(ctx, code)
        val holdDays = Prefs.effectiveDays(holding, autoDays)
        val snippetLimit = if (lean) 60 else 100

        LlmApi.resetStats()

        val newsBlock = buildString {
            if (news.isEmpty()) {
                append("【无新闻数据】")
                append(if (newsStatus.isNotBlank()) "检索状态：$newsStatus\n" else "\n")
                append("本次未获取到该股近期新闻，请如实说明，不要编造新闻内容。")
            } else {
                append("检索状态：${newsStatus.ifBlank { "共 ${news.size} 条" }}\n")
                news.take(newsLimit).forEachIndexed { i, n ->
                    append("${i + 1}. [${n.source}] ${n.title}（${n.date}）\n")
                    if (n.snippet.isNotBlank()) append("   ${n.snippet.take(snippetLimit)}\n")
                }
            }
        }

        // 把技术面摘要拆成「行情估值」与「技术指标」两块，各角色只取自己需要的部分
        val parts = summary.split("--- 技术指标 ---")
        val quoteBlock = parts.getOrElse(0) { summary }.trim()
        val techBlock = if (parts.size >= 2) parts[1].trim() else summary.trim()
        // 最新一期财务指标（本地取数，不调用模型）；取不到时在基本面块里明确标注缺失
        val financeBlock = fetchFinance(ctx, code)

        // 9 次调用完全一致的最小公共前缀（system 也一致）→ 供应商前缀缓存可连续命中
        val core = buildString {
            appendLine("【标的】$name（$code）")
            quoteBlock.lineSequence().firstOrNull { it.startsWith("最新价：") }?.let { appendLine(it) }
            techBlock.lineSequence().firstOrNull { it.startsWith("综合评分：") }?.let { appendLine(it) }
        }

        val snap = parseSnap(summary)
        // v2.12.82：打板/强势基因证据 + 龙头/妖股分层（取数失败按空证据，不阻断主流程）
        val board = fetchBoardEvidence(code, name, bars, quote)
        val strength = classifyStrength(snap, board)

        // v2.12.102：自动分析——先用真实行情把本次交易侧定下来（毫秒级、不调用模型），
        // 之后所有角色都只在这一侧的口径内表态，报告头部写明判定依据。
        val decision = if (requested == STYLE_AUTO) decideSide(snap, strength == "SPECULATIVE") else null
        val side = decision?.style ?: requested
        val left = side == STYLE_LEFT
        val overnight = side == STYLE_OVERNIGHT
        val autoNote = decision?.let { autoNoteText(it) } ?: ""
        val styleText = if (autoNote.isBlank()) styleBrief(side) else autoNote + "\n\n" + styleBrief(side)
        onStage(
            "风格判别", "完成",
            if (decision != null) "自动判定 → ${styleTitle(decision.style)}" else "手动指定：${styleTitle(side)}"
        )

        val boardText = boardBlock(board)
        // v2.12.93：大盘指数 + 市场广度 + 所属行业板块涨跌环境块（本地取数，交下游裁决是否买入）
        val marketBlock = fetchMarketSectorBlock(code, snap)

        // v2.12.43：现有持仓摘要（本地算好浮盈与仓位占比，模型不重复计算，省 token）
        // v2.12.55：补盈亏状态档位，强制下游按浮盈/浮亏与趋势给差异化动作
        val holdingBlock = buildString {
            val h = holding
            if (h == null || !h.valid) {
                append("【现有持仓】未录入持仓，按无持仓视角给新建仓位建议，无需考虑加仓、减仓或浮亏。")
            } else {
                appendLine("【现有持仓】")
                appendLine("成本价：${f2(h.cost)} 元；持股：${formatShares(h.shares)} 股")
                val horizon = Holding.normalizeHorizon(h.horizon)
                val daysText = when {
                    holding?.holdDaysBase != null -> "已持有 $holdDays 个自然日（手动填写基准，每日累计）"
                    holdDays != null -> "已持有 $holdDays 个自然日"
                    else -> "加入自选时间未知"
                }
                appendLine("持仓周期：$horizon；$daysText")
                var pnlPct = Double.NaN
                if (snap.price > 0) {
                    val costMv = h.cost * h.shares
                    val nowMv = snap.price * h.shares
                    val pnl = nowMv - costMv
                    pnlPct = if (h.cost > 0.0) (snap.price / h.cost - 1.0) * 100 else Double.NaN
                    append("现价：${f2(snap.price)} 元；持仓市值约 ${f2(nowMv)} 元；浮动")
                    append(if (pnl >= 0) "盈利" else "亏损")
                    append(" ${f2(kotlin.math.abs(pnl))} 元")
                    if (!pnlPct.isNaN()) append("（${if (pnlPct >= 0) "+" else ""}${f2(pnlPct)}%）")
                    appendLine()
                    val status = when {
                        pnlPct.isNaN() -> "数据不足"
                        pnlPct <= -5.0 -> "明显浮亏"
                        pnlPct < 0.0 -> "小幅浮亏"
                        pnlPct <= 5.0 -> "基本持平/小幅浮盈"
                        else -> "浮盈"
                    }
                    appendLine("持仓状态：$status（现价相对成本 ${if (pnlPct >= 0) "+" else ""}${f2(pnlPct)}%）")
                }
                if (h.cash > 0.0 && snap.price > 0.0) {
                    val posPct = snap.price * h.shares / h.cash * 100.0
                    appendLine("可用总资金：${f2(h.cash)} 元；该票仓位约 ${f2(posPct)}%")
                }
                append("请先对照成本价与现价的盈亏档位，再结合趋势、消息与持仓周期给出加仓/减仓/持有/清仓/观望建议；" +
                    "亏损且跌破止损或趋势走弱时应明确减仓或卖出止损，不得用「观望/持有」回避；无明确理由不要建议补仓摊薄。" +
                    "动作口径须匹配持仓周期：短线按数日维度，破位或高位滞涨快进快出，不因短期反弹恋战；中长线按数周至数月，回踩支撑可持有或加仓，容忍正常波动；长线以基本面与中期趋势为主，短期波动不轻易卖出。")
            }
        }

        // 每套配置的连续失败次数：同一配置连挂 2 次后本次分析不再尝试，避免长时间空等
        val fails = IntArray(profiles.size)
        // 全局熔断：连续 2 个环节完全不可用后，剩余环节直接走本地规则，保证报告能出
        var globalFails = 0
        var degraded = 0
        // 多空并行时保护 fails/globalFails 计数（网络调用在锁外执行，不阻塞并发）
        val askLock = Any()

        fun ask(task: String, extra: String = "", temp: Double = 0.7, maxTokens: Int = 640): String {
            synchronized(askLock) { if (globalFails >= 2) return "" }
            val u = buildString {
                append(core)
                if (extra.isNotBlank()) {
                    appendLine()
                    append(extra)
                }
                appendLine()
                append(task)
            }
            // 当前配置优先，其次轮换到其他已保存的配置（跨供应商兜底）
            val order = (listOf(active) + profiles.indices.filter { it != active }).distinct()
            for (idx in order) {
                if (idx !in profiles.indices) continue
                synchronized(askLock) { if (fails[idx] >= 2) continue }
                val p = profiles[idx]
                if (p.baseUrl.isBlank() || p.apiKey.isBlank() || p.model.isBlank()) continue
                val text = try {
                    LlmApi.chat(
                        p.baseUrl, p.apiKey, p.model, SYSTEM_BASE, u, temp,
                        p.fallback.ifBlank { null }, maxTokens
                    )
                } catch (e: Exception) {
                    synchronized(askLock) { fails[idx]++ }
                    Log.w("MultiAgent", "配置「${p.name}」调用未成功：${e.message?.take(80)}")
                    continue
                }
                if (text.isNotBlank()) {
                    synchronized(askLock) { globalFails = 0; fails[idx] = 0 }
                    if (idx != active) Log.i("MultiAgent", "配置「${p.name}」兜底成功（环节：${task.take(20)}）")
                    return text
                }
            }
            synchronized(askLock) { globalFails++ }
            return ""
        }

        // ---- 1. 四分析师合并为一次调用（同一份数据只发一遍，省掉 3 次重复上下文） ----
        onStage("四位分析师", "分析中", "")
        val analystExtra = buildString {
            appendLine(styleText)
            appendLine()
            appendLine("【估值与基本面】")
            appendLine(quoteBlock)
            if (financeBlock.isNotBlank()) appendLine(financeBlock)
            else appendLine("【最新财报】本次未取得财务指标，基本面判断以估值倍数为准。")
            appendLine()
            appendLine("【技术指标】")
            appendLine(techBlock)
            appendLine(boardText)
            appendLine(marketBlock)
            val sl = strengthLabel(strength)
            if (sl.isNotBlank()) appendLine("分层提示：$sl")
            appendLine()
            appendLine("【近期新闻】")
            append(newsBlock)
        }
        val analystText = ask(
            TASK_ANALYSTS,
            extra = analystExtra,
            maxTokens = 1800
        )

        val analystParts = splitAnalystSections(analystText)
        var fundamentals = analystParts[0]
        var sentiment = analystParts[1]
        var newsImpact = analystParts[2]
        var technical = analystParts[3]
        // 模型全文返回但没分段时，把整段放进基本面，其余走本地补全
        if (analystText.isNotBlank() && analystParts.all { it.isBlank() }) fundamentals = analystText

        if (fundamentals.isBlank()) { fundamentals = localFundamentals(snap); degraded++ }
        if (sentiment.isBlank()) { sentiment = localSentiment(snap); degraded++ }
        if (newsImpact.isBlank()) { newsImpact = localNews(news, newsStatus); degraded++ }
        if (technical.isBlank()) { technical = localTechnical(snap); degraded++ }

        // v2.12.93：大盘与板块环境环节——本地取数，不调用模型，不计入本地兜底计数
        val sectors = marketBlock

        onStage("基本面分析师", "完成", fundamentals)
        onStage("大盘与板块", "完成", sectors)
        onStage("情绪分析师", "完成", sentiment)
        onStage("新闻分析师", "完成", newsImpact)
        onStage("技术分析师", "完成", technical)

        val fourReports = buildString {
            appendLine("【基本面分析师】\n$fundamentals")
            appendLine("【情绪分析师】\n$sentiment")
            appendLine("【新闻分析师】\n$newsImpact")
            appendLine("【技术分析师】\n$technical")
        }

        // v2.12.47：原始本地证据（不经过模型二次概括），作为多空研究员的客观兜底线索。
        // 避免分析师环节输出偏弱、被截断或稀释利空时，多空手里只剩二手结论，只能凭当日走势臆测。
        val evidenceBlock = buildString {
            appendLine("【原始行情与估值】")
            appendLine(quoteBlock)
            appendLine()
            appendLine("【原始技术指标与本地风险/看多线索】")
            appendLine(techBlock)
            appendLine(boardText)
            appendLine(marketBlock)
            val sl = strengthLabel(strength)
            if (sl.isNotBlank()) appendLine("分层提示：$sl")
            appendLine()
            appendLine("【近期新闻线索】")
            append(newsBlock)
        }

        // ---- 2. 多空研究员辩论（两者都只依赖四份分析师报告，无相互依赖，并行调用省一轮墙钟） ----
        onStage("多头研究员", "辩论中", "")
        onStage("空头研究员", "辩论中", "")
        val debatePool = Executors.newFixedThreadPool(2)
        val debateContext = "$styleText\n\n$TASK_DEBATE_RULES\n\n【四位分析师报告】\n$fourReports\n\n$evidenceBlock"
        val bullF = debatePool.submit(Callable<String> { ask(TASK_BULL, extra = debateContext, maxTokens = 800) })
        val bearF = debatePool.submit(Callable<String> { ask(TASK_BEAR, extra = debateContext, maxTokens = 800) })
        val bullRaw = try { bullF.get(60, TimeUnit.SECONDS) } catch (e: Exception) { "" }
        val bearRaw = try { bearF.get(60, TimeUnit.SECONDS) } catch (e: Exception) { "" }
        debatePool.shutdown()
        val bull = bullRaw.ifBlank { localBull(snap).also { degraded++ } }
        val bear = bearRaw.ifBlank { localBear(snap).also { degraded++ } }
        onStage("多头研究员", "完成", bull)
        onStage("空头研究员", "完成", bear)

        val debate = buildString {
            appendLine("【多头研究员观点】\n$bull")
            appendLine("【空头研究员观点】\n$bear")
        }

        // ---- 3. 研究经理汇总：多空辩论后裁决更强一方，再交交易员（对齐 TradingAgents Research Manager） ----
        onStage("研究经理", "汇总中", "")
        val researchRaw = ask(TASK_RESEARCH_MGR, extra = "$styleText\n\n【多空辩论结论】\n$debate", temp = 0.3, maxTokens = 380)
        val research = researchRaw.ifBlank { localResearchManager(snap, strength, left, overnight, board).also { degraded++ } }.let { stripHeading(it) }
        onStage("研究经理", "完成", research)

        // ---- 4. 交易员（结合研究经理裁决、辩论与现有持仓给加减仓建议） ----
        onStage("交易员", "决策中", "")
        val traderRaw = ask(
            TASK_TRADER,
            extra = "$styleText\n\n【大盘与板块环境】\n$marketBlock\n\n【研究经理汇总】\n$research\n\n【多空辩论结论】\n$debate\n\n$evidenceBlock\n\n$holdingBlock",
            temp = 0.3, maxTokens = 520
        )
        val trader = traderRaw.ifBlank { localTrader(snap, strength, board, holding, holdDays, left, overnight).also { degraded++ } }.let { stripHeading(it) }
        onStage("交易员", "完成", trader)

        // ---- 5. 风控（结合现有仓位评估集中度与浮亏承受） ----
        onStage("风险管理", "评估中", "")
        val riskRaw = ask(
            TASK_RISK,
            extra = "$styleText\n\n$holdingBlock\n\n【交易员决策】\n$trader",
            temp = 0.3, maxTokens = 420
        )
        val risk = riskRaw.ifBlank { localRisk(snap, strength, left, overnight, board).also { degraded++ } }.let { stripHeading(it) }
        onStage("风险管理", "完成", risk)

        // ---- 6. 组合经理 ----
        onStage("组合经理", "终审中", "")
        val portfolioRaw = ask(
            TASK_PORTFOLIO,
            extra = "$styleText\n\n【大盘与板块环境】\n$marketBlock\n\n【交易员决策】\n$trader\n\n【风险评估】\n$risk\n\n$holdingBlock",
            temp = 0.3, maxTokens = 420
        )
        val portfolio = portfolioRaw.ifBlank { localPortfolio(snap, strength, holding, holdDays, left, overnight, board).also { degraded++ } }.let { stripHeading(it) }
        onStage("组合经理", "完成", portfolio)

        if (degraded > 0) Log.i("MultiAgent", "本次有 $degraded 个环节由本地规则补全")

        return Result(
            code, name, java.time.LocalDate.now().toString(),
            fundamentals, sectors, sentiment, newsImpact, technical,
            bull, bear, research, trader, risk, portfolio, degraded,
            decidedStyle = if (decision != null) side else "",
            autoNote = autoNote
        )
    }

    /** 从字符串解析信号（供校验/调试） */
    fun parseSignal(s: String): String = signalFromText(s).ifBlank { "观望" }
}
