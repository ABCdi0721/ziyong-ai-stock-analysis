package com.dsa.mobile

/**
 * v2.12.85：通达信(TDX)选股公式引擎。
 *
 * 支持子集：
 *  - 序列引用：C/CLOSE、O/OPEN、H/HIGH、L/LOW、V/VOL/VOLUME
 *  - 函数：MA(X,N)、EMA(X,N)、STD(X,N)（总体标准差）、REF(X,N)、CROSS(A,B)
 *  - 运算：+ - * /，比较 > >= < <= =，逻辑 AND OR NOT，括号
 *  - 语句：`名称:=表达式;` 赋值，末句 `XG:条件;` 作为选股条件（未写 XG 时取最后一句）
 *
 * 口径对齐通达信：EMA 按 alpha=2/(N+1) 递推、首根以收盘价起步，MA 为简单均线，STD 为总体标准差(ddof=0)。
 */
class FormulaException(
    message: String,
    val start: Int = -1,
    val len: Int = 0
) : Exception(message)

object FormulaEngine {

    /** 离线语法检查结果：ok=true 表示通过；否则给出错误句、详细信息与错误起始位置/长度 */
    data class CheckResult(
        val ok: Boolean,
        val statement: String = "",
        val detail: String = "",
        val start: Int = -1,
        val length: Int = 0
    )

    private val SERIES = setOf(
        "C", "CLOSE", "O", "OPEN", "H", "HIGH", "L", "LOW", "V", "VOL", "VOLUME"
    )
    private val ARITY = mapOf(
        "MA" to 2, "EMA" to 2, "STD" to 2, "REF" to 2, "CROSS" to 2
    )

    // ============ 词法 ============

    private sealed class Tok {
        abstract val start: Int
        abstract val end: Int
        data class NumTok(val v: Double, override val start: Int, override val end: Int) : Tok()
        data class IdTok(val name: String, override val start: Int, override val end: Int) : Tok()
        data class OpTok(val op: String, override val start: Int, override val end: Int) : Tok()
    }

    private fun tokenize(src: String): List<Tok> {
        val out = mutableListOf<Tok>()
        var i = 0
        val n = src.length
        fun isDigit(c: Char) = c in '0'..'9'
        fun isWord(c: Char) = c.isLetter() || c == '_'
        while (i < n) {
            val c = src[i]
            when {
                c.isWhitespace() || c == ';' -> i++
                c == ',' -> { out.add(Tok.OpTok(",", i, i + 1)); i++ }
                isDigit(c) || (c == '.' && i + 1 < n && isDigit(src[i + 1])) -> {
                    var j = i
                    var dot = false
                    while (j < n && (isDigit(src[j]) || (src[j] == '.' && !dot))) {
                        if (src[j] == '.') dot = true
                        j++
                    }
                    val num = src.substring(i, j)
                    out.add(Tok.NumTok(num.toDoubleOrNull()
                        ?: throw FormulaException("数字格式错误：$num", i, j - i), i, j))
                    i = j
                }
                isWord(c) -> {
                    var j = i
                    while (j < n && (isWord(src[j]) || isDigit(src[j]))) j++
                    out.add(Tok.IdTok(src.substring(i, j).uppercase(), i, j))
                    i = j
                }
                c in "+-*/()" -> { out.add(Tok.OpTok(c.toString(), i, i + 1)); i++ }
                c == '>' || c == '<' || c == '=' -> {
                    if (i + 1 < n && src[i + 1] == '=') {
                        out.add(Tok.OpTok("${c}=", i, i + 2)); i += 2
                    } else {
                        out.add(Tok.OpTok(c.toString(), i, i + 1)); i++
                    }
                }
                else -> throw FormulaException("无法识别的字符：'$c'", i, 1)
            }
        }
        return out
    }

    // ============ 语法树 ============

    private sealed class Node
    private data class NumNode(val v: Double) : Node()
    private data class VarNode(val name: String, val start: Int, val end: Int) : Node()
    private data class CallNode(val name: String, val args: List<Node>, val start: Int, val end: Int) : Node()
    private data class BinNode(val op: String, val l: Node, val r: Node) : Node()
    private data class NegNode(val e: Node) : Node()
    private data class NotNode(val e: Node) : Node()

    private class Parser(private val t: List<Tok>) {
        private var pos = 0

        private fun peek(): Tok? = t.getOrNull(pos)
        private fun next(): Tok? = t.getOrNull(pos++)

        private fun expectOp(op: String) {
            val tok = next()
            if (tok !is Tok.OpTok || tok.op != op)
                throw FormulaException("语法错误：期望 '$op'", tok?.start ?: -1, tok?.let { it.end - it.start } ?: 0)
        }

        fun parseExpr(): Node = parseOr()

        private fun parseOr(): Node {
            var left = parseAnd()
            while (peek() is Tok.IdTok && (peek() as Tok.IdTok).name == "OR") {
                next(); val right = parseAnd()
                left = BinNode("OR", left, right)
            }
            return left
        }

        private fun parseAnd(): Node {
            var left = parseNot()
            while (peek() is Tok.IdTok && (peek() as Tok.IdTok).name == "AND") {
                next(); val right = parseNot()
                left = BinNode("AND", left, right)
            }
            return left
        }

        private fun parseNot(): Node {
            val tok = peek()
            if (tok is Tok.IdTok && tok.name == "NOT") { next(); return NotNode(parseNot()) }
            return parseCmp()
        }

        private fun parseCmp(): Node {
            var left = parseAdd()
            val tok = peek()
            if (tok is Tok.OpTok && tok.op in setOf(">", "<", ">=", "<=", "=")) {
                next(); val right = parseAdd()
                left = BinNode(tok.op, left, right)
            }
            return left
        }

        private fun parseAdd(): Node {
            var left = parseMul()
            while (peek() is Tok.OpTok && (peek() as Tok.OpTok).op in setOf("+", "-")) {
                val op = (peek() as Tok.OpTok).op; next(); val right = parseMul()
                left = BinNode(op, left, right)
            }
            return left
        }

        private fun parseMul(): Node {
            var left = parseUnary()
            while (peek() is Tok.OpTok && (peek() as Tok.OpTok).op in setOf("*", "/")) {
                val op = (peek() as Tok.OpTok).op; next(); val right = parseUnary()
                left = BinNode(op, left, right)
            }
            return left
        }

        private fun parseUnary(): Node {
            val tok = peek()
            if (tok is Tok.OpTok && tok.op == "-") { next(); return NegNode(parseUnary()) }
            if (tok is Tok.OpTok && tok.op == "+") { next(); return parseUnary() }
            return parsePrimary()
        }

        private fun parsePrimary(): Node {
            val tok = next() ?: throw FormulaException("表达式不完整")
            return when (tok) {
                is Tok.NumTok -> NumNode(tok.v)
                is Tok.IdTok -> {
                    val ahead = peek()
                    if (ahead is Tok.OpTok && ahead.op == "(") {
                        next() // '('
                        val args = mutableListOf<Node>()
                        if (!(peek() is Tok.OpTok && (peek() as Tok.OpTok).op == ")")) {
                            while (true) {
                                args.add(parseExpr())
                                val sep = peek()
                                if (sep is Tok.OpTok && sep.op == ",") { next() } else break
                            }
                        }
                        expectOp(")")
                        CallNode(tok.name, args, tok.start, ahead.end)
                    } else VarNode(tok.name, tok.start, tok.end)
                }
                is Tok.OpTok -> when (tok.op) {
                    "(" -> { val e = parseExpr(); expectOp(")"); e }
                    else -> throw FormulaException("语法错误：意外符号 '${tok.op}'", tok.start, tok.end - tok.start)
                }
            }
        }
    }

    // ============ 程序结构 ============

    private class Program(
        val assigns: List<Pair<String, Node>>,
        val condition: Node
    )

    /** 按 ';' 切分语句，保留每段在源码中的起始下标 */
    private fun splitStmts(source: String): List<Pair<Int, String>> {
        val out = mutableListOf<Pair<Int, String>>()
        var start = 0
        for (i in source.indices) {
            if (source[i] == ';') {
                out.add(start to source.substring(start, i))
                start = i + 1
            }
        }
        if (start < source.length) out.add(start to source.substring(start))
        return out
    }

    private fun isIdent(name: String): Boolean {
        if (name.isEmpty()) return false
        if (!(name[0].isLetter() || name[0] == '_')) return false
        return name.all { it.isLetter() || it == '_' || it.isDigit() }
    }

    private fun fail(stmt: String, off: Int, detail: String, localStart: Int, localLen: Int): CheckResult =
        CheckResult(
            ok = false,
            statement = stmt,
            detail = detail,
            start = if (localStart >= 0) off + localStart else -1,
            length = localLen
        )

    /** 静态遍历：校验未定义变量、未支持函数与参数个数 */
    private fun walk(node: Node, assigns: Set<String>, stmt: String, off: Int): CheckResult? {
        when (node) {
            is NumNode -> return null
            is VarNode -> {
                if (node.name in SERIES || node.name in assigns) return null
                return fail(stmt, off, "未定义的变量：${node.name}", node.start, node.end - node.start)
            }
            is CallNode -> {
                val arity = ARITY[node.name]
                    ?: return fail(stmt, off, "暂不支持的函数：${node.name}", node.start, node.end - node.start)
                if (node.args.size != arity)
                    return fail(stmt, off, "函数 ${node.name} 需要 $arity 个参数，实际 ${node.args.size} 个", node.start, node.end - node.start)
                node.args.forEach { walk(it, assigns, stmt, off)?.let { return it } }
                return null
            }
            is BinNode -> {
                walk(node.l, assigns, stmt, off)?.let { return it }
                return walk(node.r, assigns, stmt, off)
            }
            is NegNode -> return walk(node.e, assigns, stmt, off)
            is NotNode -> return walk(node.e, assigns, stmt, off)
        }
    }

    /**
     * 离线代码检查：词法 / 语法 / 静态引用 + 内置样例 K 线试跑。
     * @return [CheckResult]，ok=true 表示通过；否则含错误句、详细信息与错误起始位置/长度
     */
    fun check(source: String): CheckResult {
        if (source.isBlank()) return CheckResult(false, "", "源码为空，请粘贴选股公式", 0, 0)

        val segments = splitStmts(source)
        val assigns = mutableSetOf<String>()
        var hasOutput = false

        for ((off, stmtRaw) in segments) {
            val stmt = stmtRaw.trim()
            if (stmt.isBlank()) continue
            val sepAssign = stmt.indexOf(":=")
            val sepColon = stmt.indexOf(':')
            var lhs = ""
            val rhs: String
            if (sepAssign >= 0) {
                lhs = stmt.substring(0, sepAssign).trim()
                rhs = stmt.substring(sepAssign + 2).trim()
            } else if (sepColon >= 0) {
                lhs = stmt.substring(0, sepColon).trim()
                rhs = stmt.substring(sepColon + 1).trim()
                hasOutput = true
            } else {
                rhs = stmt.trim()
            }
            if (rhs.isBlank()) return fail(stmt, off, "语句缺少表达式", 0, 0)
            if (lhs.isNotEmpty() && !isIdent(lhs))
                return fail(stmt, off, "左侧名称不是合法标识符：$lhs", 0, lhs.length)

            val toks = try {
                tokenize(rhs)
            } catch (e: FormulaException) {
                return fail(stmt, off, e.message ?: "词法错误", e.start, e.len)
            }
            val node = try {
                Parser(toks).parseExpr()
            } catch (e: FormulaException) {
                return fail(stmt, off, e.message ?: "语法错误", e.start, e.len)
            }
            walk(node, assigns, stmt, off)?.let { return it }
            if (lhs.isNotEmpty()) assigns.add(lhs.uppercase())
        }

        if (!hasOutput)
            return CheckResult(false, "", "对不起，公式测试最少有1个输出（用 名称:条件; 作为选股输出）", 0, 0)

        // 样例 K 线试跑，捕获运行期错误（周期非法、引用过深等）
        return try {
            evaluate(sampleBars(), source) ?: false
            CheckResult(true)
        } catch (e: FormulaException) {
            CheckResult(false, "", "运行错误：${e.message ?: "未知错误"}", e.start, e.len)
        } catch (e: Exception) {
            CheckResult(false, "", "运行异常：${e.message ?: "未知错误"}", 0, 0)
        }
    }

    private fun parse(source: String): Program {
        if (source.isBlank()) throw FormulaException("源码为空，请粘贴选股公式")
        val stmts = source.split(";").map { it.trim() }.filter { it.isNotEmpty() }
        if (stmts.isEmpty()) throw FormulaException("源码为空，请粘贴选股公式")
        val assigns = mutableListOf<Pair<String, Node>>()
        var condition: Node? = null
        for (stmt in stmts) {
            val eqIdx = stmt.indexOf(":=")
            val colonIdx = stmt.indexOf(':')
            val lhs: String; val rhs: String
            if (eqIdx >= 0) {
                lhs = stmt.substring(0, eqIdx).trim()
                rhs = stmt.substring(eqIdx + 2).trim()
            } else if (colonIdx >= 0) {
                lhs = stmt.substring(0, colonIdx).trim()
                rhs = stmt.substring(colonIdx + 1).trim()
            } else {
                lhs = ""; rhs = stmt
            }
            if (rhs.isBlank()) throw FormulaException("语句缺少表达式：$stmt")
            val node = Parser(tokenize(rhs)).parseExpr()
            if (lhs.isNotEmpty()) {
                val key = lhs.uppercase()
                assigns.add(key to node)
                if (key == "XG") condition = node
            } else {
                condition = node
            }
        }
        val cond = condition ?: throw FormulaException("未找到选股条件（XG: 或最后一句）")
        return Program(assigns, cond)
    }

    // ============ 求值 ============

    private class Interpreter(
        private val series: Map<String, DoubleArray>,
        private val assigns: List<Pair<String, Node>>
    ) {
        private val memo = HashMap<String, DoubleArray>()
        private var depth = 0

        fun run(node: Node): DoubleArray {
            if (depth > 16) throw FormulaException("赋值引用层级过深或存在循环引用")
            depth++
            val out = try { eval(node) } finally { depth-- }
            return out
        }

        private fun eval(node: Node): DoubleArray = when (node) {
            is NumNode -> DoubleArray(len()) { node.v }
            is VarNode -> resolveVar(node.name)
            is CallNode -> call(node)
            is NegNode -> run(node.e).map { -it }.toDoubleArray()
            is NotNode -> run(node.e).map { if (it > 0.5) 0.0 else 1.0 }.toDoubleArray()
            is BinNode -> bin(node)
        }

        private fun len(): Int = series.values.firstOrNull()?.size ?: 0

        private fun resolveVar(name: String): DoubleArray {
            series[name]?.let { return it }
            val def = assigns.firstOrNull { it.first == name } ?: run {
                val lower = name.lowercase()
                series[lower]?.let { return it }
                throw FormulaException("未定义的变量：$name")
            }
            memo[def.first]?.let { return it }
            val arr = run(def.second)
            memo[def.first] = arr
            return arr
        }

        private fun argArr(node: Node): DoubleArray = run(node)

        private fun call(node: CallNode): DoubleArray {
            val n = len()
            val a = node.args
            fun period(idx: Int): Int {
                if (a.size <= idx) throw FormulaException("函数 ${node.name} 参数不足")
                val v = run(a[idx]).firstOrNull()?.toInt()
                    ?: throw FormulaException("函数 ${node.name} 周期参数无效")
                if (v <= 0) throw FormulaException("函数 ${node.name} 周期必须大于 0")
                return v
            }
            return when (node.name) {
                "MA" -> Indicators.sma(argArr(a[0]), period(1))
                "EMA" -> tdxEma(argArr(a[0]), period(1))
                "STD" -> stdPop(argArr(a[0]), period(1))
                "REF" -> {
                    val x = argArr(a[0]); val p = period(1)
                    DoubleArray(n) { i -> if (i - p >= 0) x[i - p] else Double.NaN }
                }
                "CROSS" -> {
                    if (a.size != 2) throw FormulaException("CROSS 需要两个参数")
                    val x = argArr(a[0]); val y = argArr(a[1])
                    DoubleArray(n) { i ->
                        if (i - 1 < 0) 0.0
                        else if (x[i] > y[i] && x[i - 1] <= y[i - 1]) 1.0 else 0.0
                    }
                }
                else -> throw FormulaException("暂不支持的函数：${node.name}")
            }
        }

        private fun stdPop(x: DoubleArray, p: Int): DoubleArray {
            val n = x.size
            return DoubleArray(n) { i ->
                val from = maxOf(0, i - p + 1)
                val cnt = i - from + 1
                if (cnt < p) Double.NaN
                else {
                    var sum = 0.0
                    for (k in from..i) sum += x[k]
                    val mean = sum / cnt
                    var sq = 0.0
                    for (k in from..i) { val d = x[k] - mean; sq += d * d }
                    Math.sqrt(sq / cnt)
                }
            }
        }

        /** 通达信 EMA：alpha=2/(N+1)，首根以收盘价起步（与 TDX 口径一致） */
        private fun tdxEma(x: DoubleArray, p: Int): DoubleArray {
            val n = x.size
            if (n == 0) return DoubleArray(0)
            val alpha = 2.0 / (p + 1)
            val out = DoubleArray(n)
            out[0] = x[0]
            for (i in 1 until n) out[i] = alpha * x[i] + (1 - alpha) * out[i - 1]
            return out
        }

        private fun bin(node: BinNode): DoubleArray {
            val l = run(node.l); val r = run(node.r)
            val n = len()
            return when (node.op) {
                "+" -> DoubleArray(n) { l[it] + r[it] }
                "-" -> DoubleArray(n) { l[it] - r[it] }
                "*" -> DoubleArray(n) { l[it] * r[it] }
                "/" -> DoubleArray(n) { if (r[it] == 0.0) Double.NaN else l[it] / r[it] }
                ">" -> cmp(l, r) { x, y -> x > y }
                "<" -> cmp(l, r) { x, y -> x < y }
                ">=" -> cmp(l, r) { x, y -> x >= y }
                "<=" -> cmp(l, r) { x, y -> x <= y }
                "=" -> cmp(l, r) { x, y -> Math.abs(x - y) < 1e-9 }
                "AND" -> DoubleArray(n) { if (l[it] > 0.5 && r[it] > 0.5) 1.0 else 0.0 }
                "OR" -> DoubleArray(n) { if (l[it] > 0.5 || r[it] > 0.5) 1.0 else 0.0 }
                else -> throw FormulaException("不支持的运算：${node.op}")
            }
        }

        private fun cmp(l: DoubleArray, r: DoubleArray, f: (Double, Double) -> Boolean): DoubleArray =
            DoubleArray(l.size) { i -> if (f(l[i], r[i])) 1.0 else 0.0 }
    }

    /** 用日K（旧→新）判定最近一根是否满足条件；数据不足或运行失败返回 null */
    fun evaluate(bars: List<KLineBar>, source: String): Boolean? {
        if (bars.size < 2) return null
        val n = bars.size
        val close = DoubleArray(n) { bars[it].close }
        val open = DoubleArray(n) { bars[it].open }
        val high = DoubleArray(n) { bars[it].high }
        val low = DoubleArray(n) { bars[it].low }
        val vol = DoubleArray(n) { bars[it].volume.toDouble() }
        val series = mapOf(
            "C" to close, "CLOSE" to close,
            "O" to open, "OPEN" to open,
            "H" to high, "HIGH" to high,
            "L" to low, "LOW" to low,
            "V" to vol, "VOL" to vol, "VOLUME" to vol
        )
        val program = parse(source)
        val out = Interpreter(series, program.assigns).run(program.condition)
        val v = out.lastOrNull() ?: return null
        if (v.isNaN()) return false
        return v > 0.5
    }

    /**
     * v2.12.95 截面预过滤（B）：拉日K前，用快照价判定输出条件 AND 链上「C/CLOSE 直接比较常数」的可证伪条款。
     * REF/MA/EMA/STD/CROSS、OR、赋值、V/H/L 及 `=` 精确相等等无法在截面安全判定的条款一律放行，绝不臆删（避免 false negative）。
     * @return true=候选保留进入日K复核；false=截面已确定不满足，可跳过拉取
     */
    fun crossSectionKeep(price: Double, source: String): Boolean {
        if (price.isNaN() || price <= 0.0) return false
        return try {
            val program = parse(source)
            nodeKeep(program.condition, price)
        } catch (e: Exception) {
            true // 解析失败不删，交给日K复核
        }
    }

    private fun nodeKeep(n: Node, price: Double): Boolean = when (n) {
        is BinNode -> when (n.op) {
            "AND" -> nodeKeep(n.l, price) && nodeKeep(n.r, price)
            "OR" -> nodeKeep(n.l, price) || nodeKeep(n.r, price)
            else -> constantCmpKeep(n, price)
        }
        else -> true
    }

    private fun constantCmpKeep(n: BinNode, price: Double): Boolean {
        // 只处理一侧为 C/CLOSE 变量、另一侧为数值常数的直接比较
        val const = (if (n.l is NumNode) n.l else if (n.r is NumNode) n.r else return true) as NumNode
        val closeSide = when {
            n.l is VarNode && (n.l as VarNode).name in listOf("C", "CLOSE") -> true
            n.r is VarNode && (n.r as VarNode).name in listOf("C", "CLOSE") -> true
            else -> return true // 含函数/序列变量/赋值，截面不可判，放行
        }
        if (!closeSide) return true
        return when (n.op) {
            ">" -> price > const.v
            "<" -> price < const.v
            ">=" -> price >= const.v
            "<=" -> price <= const.v
            else -> true // `=` 精确相等或其他运算符截面不可靠，放行
        }
    }

    /**
     * 离线校验：解析 + 用内置样例日K试跑，捕获语法与运行错误。
     * @return null 表示通过；否则返回可读错误信息
     */
    fun dryRun(source: String): String? = check(source).let { if (it.ok) null else it.detail }

    /** 内置样例日K（震荡上行，仅供语法/运行校验，不代表必然触发信号） */
    private fun sampleBars(): List<KLineBar> {
        val closes = ArrayList<Double>(120)
        for (i in 0 until 60) closes.add(10.0 + Math.sin(i / 4.0) * 0.05)
        for (i in 60 until 116) closes.add(10.0 + (i - 59) * 0.015)
        closes.addAll(listOf(10.70, 10.75, 10.55, 11.00))
        return closes.mapIndexed { i, c ->
            KLineBar("2026-${(i % 12) + 1}-${(i % 28) + 1}", c, c, c + 0.02, c - 0.02, 1000L)
        }
    }

    /** 内置示例公式（图2 同款：布林突破·MA60多头），供编辑器一键填入 */
    val SAMPLE_FORMULA = """
        MID:=MA(CLOSE,20);
        TMP:=STD(CLOSE,20);
        TOP:=MID+2*TMP;
        BOTTOM:=MID-2*TMP;
        BOLLB:=(CLOSE-BOTTOM)/(TOP-BOTTOM);
        WIDTH:=0.6*(TOP-BOTTOM)/MID;
        DIF:=EMA(CLOSE,12)-EMA(CLOSE,26);
        DEA:=EMA(DIF,9);
        MACD:=2*(DIF-DEA);
        SD:=REF(C,1)<REF(C,2) AND REF(C,2)<REF(C,3);
        MA60:=MA(C,60);
        B条件:=CROSS(BOLLB,WIDTH) AND MACD>=REF(MACD,1) AND NOT(SD) AND C>MA60 AND MA60>REF(MA60,1);
        XG:B条件;
    """.trimIndent()
}
