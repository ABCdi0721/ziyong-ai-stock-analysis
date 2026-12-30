package com.dsa.mobile

import android.content.Intent
import android.os.Bundle
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.dsa.mobile.databinding.ActivityChatBinding
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.format.DateTimeFormatter

/**
 * AI 对话页（v2.12.93 替换原 A 股回测入口）。
 * 使用当前选中的大模型配置做多轮问答；内置「股票分析」系统提示（skill），
 * 自动带入该股实时行情与技术快照，回答围绕个股展开，结论仅供参考。
 */
class ChatActivity : BaseActivity() {

    private lateinit var binding: ActivityChatBinding
    private var code = ""
    private var name = ""
    private var contextText = ""
    /** 多轮上下文：role(user/assistant) → 内容 */
    private val history = mutableListOf<Pair<String, String>>()
    private var replying = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityChatBinding.inflate(layoutInflater)
        setContentView(binding.root)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = "AI 对话"

        code = intent.getStringExtra("code") ?: ""
        name = intent.getStringExtra("name") ?: code
        binding.chatTitle.text = "$name（$code）"

        val p = currentProfile()
        if (p == null) {
            Toast.makeText(this, "请先在大模型设置中填写 API 地址、Key 和模型名", Toast.LENGTH_LONG).show()
            startActivity(Intent(this, SettingsActivity::class.java))
            finish()
            return
        }
        binding.chatModel.text = "${p.name} · ${p.model}"
        binding.chatSend.setOnClickListener { send() }
        loadContext()
    }

    /** 当前选中的模型配置；未填全返回 null */
    private fun currentProfile(): Prefs.LlmProfile? {
        val profiles = Prefs.llmProfiles(this)
        val active = Prefs.llmActiveIndex(this).coerceIn(0, (profiles.size - 1).coerceAtLeast(0))
        val p = profiles.getOrNull(active) ?: return null
        if (p.baseUrl.isBlank() || p.apiKey.isBlank() || p.model.isBlank()) return null
        return p
    }

    /** 后台拉取行情与日K，生成个股快照上下文；失败按空上下文处理，不阻断对话 */
    private fun loadContext() {
        Thread {
            val q = try { TencentApi.fetchQuote(code) } catch (e: Exception) { null }
            val bars = try { fetchKline() } catch (e: Exception) { emptyList() }
            contextText = if (bars.isNotEmpty()) {
                val r = Analyzer.analyze(bars, code)
                Analyzer.buildAnalysisSummary(code, name, q, r)
            } else {
                "行情与日K数据本次未取得，请基于用户提问作答；缺失的数据不要编造。"
            }
            runOnUiThread {
                addBubble(
                    "assistant",
                    "你好，我是这只股票的 AI 分析助手。可问我走势、估值、量能、风险与操作思路；" +
                        "回答基于当前行情与技术快照，仅供参考，不构成投资建议。"
                )
            }
        }.start()
    }

    private fun send() {
        if (replying) return
        val text = binding.chatInput.text.toString().trim()
        if (text.isEmpty()) return
        val p = currentProfile() ?: return
        replying = true
        binding.chatSend.isEnabled = false
        addBubble("user", text)
        binding.chatInput.setText("")
        history.add("user" to text)

        Thread {
            try {
                val system = buildSystem()
                val messages = JSONArray()
                    .put(JSONObject().put("role", "system").put("content", system))
                // 仅保留最近 10 轮（20 条）上下文，控制 token 占用
                history.takeLast(20).forEach { (role, content) ->
                    messages.put(JSONObject().put("role", role).put("content", content))
                }
                val reply = LlmApi.chatMessages(
                    p.baseUrl, p.apiKey, p.model, messages,
                    p.temperature, p.fallback.ifBlank { null }, 1200
                )
                history.add("assistant" to reply)
                runOnUiThread { addBubble("assistant", reply) }
            } catch (e: Exception) {
                runOnUiThread {
                    addBubble("assistant", "回复失败：${e.message ?: "网络或模型调用异常"}，请稍后重试。")
                }
            } finally {
                replying = false
                runOnUiThread { binding.chatSend.isEnabled = true }
            }
        }.start()
    }

    /** 股票分析 skill：固定角色口径 + 个股快照上下文 */
    private fun buildSystem(): String {
        val skill = "你是一名专业、审慎的 A 股投研助手，正在围绕用户指定的个股做问答分析。\n" +
            "要求：\n" +
            "1) 只能依据下面给出的行情、技术指标与用户提问作答；数据不足时明确说明缺什么，绝不编造价格、财报数字或新闻；\n" +
            "2) 输出中文，直接给结论，不写「好的」「以下是」这类解释性前言；\n" +
            "3) 涉及操作时给出明确倾向（偏多/偏空/中性）、主要依据与风险提示，并区分短线/波段/中线；\n" +
            "4) 不使用 ** 加粗、* 斜体等 Markdown 装饰，只用纯文本；\n" +
            "5) 结尾提示：分析仅供参考，不构成投资建议，市场有风险，决策需自行判断。"
        return skill + "\n\n【个股行情与技术快照】\n" + contextText
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun addBubble(role: String, text: String) {
        val ta = obtainStyledAttributes(
            intArrayOf(R.attr.dsaPrimary, R.attr.dsaCard, R.attr.dsaOnPrimary, R.attr.dsaText)
        )
        val primary = ta.getColor(0, 0xFFC62828.toInt())
        val card = ta.getColor(1, 0xFFEEEEEE.toInt())
        val onPrimary = ta.getColor(2, 0xFFFFFFFF.toInt())
        val textColor = ta.getColor(3, 0xFF212121.toInt())
        ta.recycle()

        val tv = TextView(this)
        tv.text = text
        tv.textSize = 14f
        tv.setPadding(dp(12), dp(10), dp(12), dp(10))
        val lp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        )
        lp.bottomMargin = dp(10)
        if (role == "user") {
            tv.setBackgroundColor(primary)
            tv.setTextColor(onPrimary)
            tv.gravity = android.view.Gravity.END
            lp.marginStart = dp(72)
        } else {
            tv.setBackgroundColor(card)
            tv.setTextColor(textColor)
            tv.gravity = android.view.Gravity.START
            lp.marginEnd = dp(72)
        }
        binding.chatMessages.addView(tv, lp)
        binding.chatScroll.post { binding.chatScroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    private fun fetchKline(): List<KLineBar> {
        val token = Prefs.tushareToken(this)
        if (token.isNotBlank()) {
            try {
                val end = LocalDate.now()
                val start = end.minusDays(500)
                val fmt = DateTimeFormatter.ofPattern("yyyyMMdd")
                val bars = TushareApi.fetchDailyKline(
                    token, code, start.format(fmt), end.format(fmt)
                )
                if (bars.size >= 20) return bars
            } catch (e: Exception) { /* 回退腾讯 */ }
        }
        return TencentApi.fetchDailyKline(code, 320)
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }
}
