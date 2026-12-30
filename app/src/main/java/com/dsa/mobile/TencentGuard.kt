package com.dsa.mobile

/**
 * 腾讯免费行情接口的轻量限流防护（对齐东财 / 财联社策略）。
 *
 * 按域名分别计数：某域名连续失败达到阈值后进入短暂冷却，冷却期内直接抛
 * [NetException]（RATE_LIMIT），让上层兜底源（备用域 / 东财 / 新浪）快速接管；
 * 任意一次成功即把该域名失败计数与冷却时间复位。
 *
 * 说明：主域 web.ifzq.gtimg.cn、备用域 proxy.finance.qq.com、行情域 qt.gtimg.cn
 * 各自独立计数，避免主域被限导致备用域也被一并跳过。
 */
object TencentGuard {
    private const val FAIL_LIMIT = 3
    private const val COOLDOWN_MS = 15_000L

    private class State(
        var fails: Int = 0,
        var bannedUntil: Long = 0L
    )

    private val states = HashMap<String, State>()
    private val lock = Any()

    private fun stateFor(host: String): State = synchronized(lock) {
        states.getOrPut(host) { State() }
    }

    /** 当前是否处于冷却期（冷却期内不应再打该域名） */
    fun isCooling(host: String): Boolean =
        System.currentTimeMillis() < stateFor(host).bannedUntil

    private fun checkAllowed(host: String) {
        if (isCooling(host)) {
            throw NetException(ErrKind.RATE_LIMIT, "腾讯接口限流冷却中")
        }
    }

    private fun recordSuccess(host: String) {
        synchronized(lock) {
            val s = stateFor(host)
            s.fails = 0
            s.bannedUntil = 0L
        }
    }

    private fun recordFailure(host: String) {
        synchronized(lock) {
            val s = stateFor(host)
            s.fails++
            if (s.fails >= FAIL_LIMIT) {
                s.bannedUntil = System.currentTimeMillis() + COOLDOWN_MS
            }
        }
    }

    /** 包裹一次腾讯请求：冷却期快速失败；成功复位；失败计数，达阈值后进入冷却。 */
    fun <T> call(host: String, block: () -> T): T {
        checkAllowed(host)
        return try {
            val result = block()
            recordSuccess(host)
            result
        } catch (e: Throwable) {
            recordFailure(host)
            throw e
        }
    }
}
