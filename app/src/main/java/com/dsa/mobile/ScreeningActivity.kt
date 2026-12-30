package com.dsa.mobile

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.dsa.mobile.databinding.ActivityScreeningBinding
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ScreeningActivity : BaseActivity() {

    private lateinit var binding: ActivityScreeningBinding
    private var running = false

    // v2.12.10：策略顺序可由用户长按调整，下拉项与运行入口都以这里为准
    private var strategies: List<ScreenStrategy> = Screening.STRATEGIES
    private var strategyNames: List<String> = Screening.STRATEGIES.map { it.name }
    // 展示名：去掉 #序号前缀；下拉适配器用它，选中回调与持久化仍按原始 name
    private var strategyDisplayNames: List<String> = strategies.map { Screening.displayName(it.name) }
    // v2.12.48：已保存的多套自定义策略
    private var customStrategyList: List<ScreenStrategy> = emptyList()

    /** 下拉末尾固定的「新建自定义策略」入口项（非真实策略，选中后打开空白编辑弹窗） */
    private val NEW_CUSTOM_NAME = "＋ 新建自定义策略"

    /** 构造下拉策略列表：内置策略 + 已保存自定义策略 + 末尾新建入口 */
    private fun buildStrategyList(): List<ScreenStrategy> {
        val builtin = Screening.ordered(Prefs.screenStrategyOrder(this))
            .filter { it.name != Screening.CUSTOM_NAME }
        return builtin + customStrategyList + ScreenStrategy(NEW_CUSTOM_NAME, 0.35)
    }

    // v2.5.0：结果筛选状态（板块 / 信号）
    private var resultItems: List<Triple<ScreenStock, Double, Map<String, Double>>> = emptyList()
    private var resultNews: Map<String, String> = emptyMap()
    // v2.6.1：所有策略按评分换算的信号标签（强烈买入/买入），信号筛选与列表徽标共用
    private var resultSignals: Map<String, String> = emptyMap()

    // v2.12.35：选股并发数（F1）；v2.12.97 改为设置页可配（默认16，仅做最大并发上限）；快照缓存命中标记（C2）
    private val screenConcurrency: Int get() = Prefs.screenConcurrency(this)
    private var snapshotFromCache = false
    // v2.12.97：5分钟内重复选股（策略不同）复用首次全市场快照截面，不重复拉全市场；日K复核仍按需
    private var cachedSnapshot: List<ScreenStock>? = null
    private var cachedSnapshotAt = 0L
    private var cachedSnapshotKey = ""
    private var cachedSnapshotLabel = ""
    private val SNAP_REUSE_MS = 5 * 60 * 1000L
    // 公式复核诊断：日K数据不足 / 拉取失败 / 引擎异常只数
    private var formulaDiagFail = 0

    // v2.12.84：纯硬条件型策略——截面只圈候选，日K复核不通过即剔除
    private val hardGateStrategies = setOf("3倍放量", "布林突破·MA60多头")

    /** v2.12.36：异常分级提示（F2）；非分级异常回退原始 message */
    private fun failMessage(e: Throwable): String =
        (e as? NetException)?.display() ?: (e.message ?: "未知错误")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityScreeningBinding.inflate(layoutInflater)
        setContentView(binding.root)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = "选股"

        // v2.12.10：先按用户保存的顺序还原策略列表，再填充下拉
        // v2.12.48：内置策略 + 已保存的多套自定义策略 + 末尾「新建自定义策略」入口
        customStrategyList = Prefs.customStrategies(this)
        strategies = buildStrategyList()
        strategyNames = strategies.map { it.name }
        strategyDisplayNames = strategies.map { Screening.displayName(it.name) }
        binding.strategySpinner.adapter =
            ArrayAdapter(this, R.layout.spinner_item, strategyDisplayNames)

        // 数据源快捷下拉：与设置页共用 screen_source 键；透明背景项，切换即持久化同步
        val sourceAdapter = ArrayAdapter(
            this, R.layout.spinner_item_transparent, Prefs.SCREEN_SOURCE_LABELS
        )
        sourceAdapter.setDropDownViewResource(R.layout.spinner_item_transparent)
        binding.spScreenSource.adapter = sourceAdapter
        val srcIdx = Prefs.SCREEN_SOURCE_VALUES.indexOf(Prefs.screenSource(this)).coerceAtLeast(0)
        binding.spScreenSource.setSelection(srcIdx)
        binding.spScreenSource.onItemSelectedListener = simpleSelected {
            val pos = binding.spScreenSource.selectedItemPosition
            Prefs.saveScreenSource(
                this, Prefs.SCREEN_SOURCE_VALUES.getOrElse(pos) { "auto" }
            )
        }

        // v2.12.90：新闻检索开关 / 成交额前500截断开关，进入页面恢复上次选择，切换即时持久化
        binding.cbNews.isChecked = Prefs.newsEnabled(this)
        binding.cbNews.setOnCheckedChangeListener { _, checked -> Prefs.saveNewsEnabled(this, checked) }
        binding.cbCap500.isChecked = Prefs.screenCap500(this)
        binding.cbCap500.setOnCheckedChangeListener { _, checked -> Prefs.saveScreenCap500(this, checked) }

        binding.screenRecycler.layoutManager = LinearLayoutManager(this)

        // v2.5.0：结果筛选（板块：沪深主板 / 科创板688 / 创业板300-301；信号：强烈买入/买入）
        binding.spFilterBoard.adapter = ArrayAdapter(
            this, R.layout.spinner_item, listOf("全部板块", "仅沪深主板", "仅科创板", "仅创业板")
        )
        binding.spFilterSignal.adapter = ArrayAdapter(
            this, R.layout.spinner_item, listOf("全部信号", "仅强烈买入", "仅买入")
        )
        binding.spFilterBoard.onItemSelectedListener = simpleSelected { applyFilter() }
        binding.spFilterSignal.onItemSelectedListener = simpleSelected {
            // 记住信号筛选选择（全部信号/仅强烈买入/仅买入）
            Prefs.saveScreenSignalFilter(this, binding.spFilterSignal.selectedItemPosition)
            applyFilter()
        }
        // v2.6.3：所有策略均支持信号筛选——信号为技术面快照信号（与详情页"操作信号"同源）
        binding.strategySpinner.onItemSelectedListener = simpleSelected {
            val pos = binding.strategySpinner.selectedItemPosition
            Prefs.saveScreenStrategyIdx(this, pos)
            strategies.getOrNull(pos)?.let { Prefs.saveScreenStrategyName(this, it.name) }
            refreshSignalOptions()
        }
        // v2.12.10：长按策略栏（或下拉本身）弹出排序面板
        val orderLongClick = View.OnLongClickListener {
            showStrategyOrderDialog()
            true
        }
        binding.strategyCard.setOnLongClickListener(orderLongClick)
        binding.strategySpinner.setOnLongClickListener(orderLongClick)
        // v2.12.49：策略行右侧「自定义」按钮，直接打开自定义策略管理（新建 / 选择已保存 / 删除）
        binding.btnCustomStrategy.setOnClickListener { showCustomStrategyManager() }
        // 恢复上次策略：排序后下标会变，优先按名称匹配，名称找不到再退回下标
        val savedName = Prefs.screenStrategyName(this)
        val savedIdx = strategyNames.indexOf(savedName).takeIf { it >= 0 }
            ?: Prefs.screenStrategyIdx(this).coerceIn(0, strategyNames.size - 1)
        binding.strategySpinner.setSelection(savedIdx)
        refreshSignalOptions()

        binding.btnRunScreen.setOnClickListener {
            if (running) return@setOnClickListener
            val idx = binding.strategySpinner.selectedItemPosition
            // v2.6.2：记住当前策略选择，下次进入选股页保持不变
            Prefs.saveScreenStrategyIdx(this, idx)
            val strategy = strategies.getOrNull(idx) ?: return@setOnClickListener
            Prefs.saveScreenStrategyName(this, strategy.name)
            when {
                strategy.name == NEW_CUSTOM_NAME ->
                    editCustomStrategy(null) { s -> runScreening(s) }
                // 已保存的自定义策略：直接按其保存的参数选股，不再先弹编辑弹窗
                else -> runScreening(strategy)
            }
            return@setOnClickListener
        }

        binding.btnHistory.setOnClickListener {
            startActivity(Intent(this, ScreenHistoryActivity::class.java))
        }
    }

    private fun simpleSelected(onSel: () -> Unit) =
        object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: android.widget.AdapterView<*>?, v: View?, pos: Int, id: Long) = onSel()
            override fun onNothingSelected(p: android.widget.AdapterView<*>?) {}
        }

    /**
     * v2.12.11：长按策略栏 → 策略排序面板（拖拽排序）。
     * 列表为 RecyclerView，长按行或拖动手柄上下拖动换位；保存后写进 Prefs 并刷新下拉。
     * 「自定义策略...」不参与排序，始终固定在下拉最后一项。
     */
    private fun showStrategyOrderDialog() {
        val density = resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()
        val textColor = com.google.android.material.color.MaterialColors.getColor(
            this, R.attr.dsaText, android.graphics.Color.DKGRAY
        )
        val subColor = com.google.android.material.color.MaterialColors.getColor(
            this, R.attr.dsaText2, android.graphics.Color.GRAY
        )
        val ctx = this

        val work = strategies.filter {
            it.name != Screening.CUSTOM_NAME && it.name != NEW_CUSTOM_NAME
        }.map { it.name }.toMutableList()

        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(dp(16), dp(12), dp(16), dp(6))

        val hint = TextView(this)
        hint.text = "长按行或拖动手柄调整顺序；「新建自定义策略」入口固定在最后一项，不参与排序。"
        hint.textSize = 12f
        hint.setTextColor(subColor)
        hint.setPadding(0, 0, 0, dp(10))
        box.addView(hint)

        val rv = RecyclerView(this)
        rv.layoutManager = LinearLayoutManager(this)
        box.addView(rv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(400)))

        var touchHelper: ItemTouchHelper? = null

        val adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                val row = LinearLayout(parent.context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(4), dp(12), dp(4), dp(12))
                }
                val seq = TextView(row.context).apply {
                    minWidth = dp(24); textSize = 12f; setTextColor(subColor)
                }
                val label = TextView(row.context).apply {
                    textSize = 14f; setTextColor(textColor)
                }
                val grip = TextView(row.context).apply {
                    text = "⠿"; textSize = 18f; setTextColor(subColor)
                    setPadding(dp(12), 0, 0, 0)
                    contentDescription = "拖拽手柄"
                }
                val trash = ImageView(row.context).apply {
                    setImageResource(R.drawable.ic_trash)
                    imageTintList = android.content.res.ColorStateList.valueOf(subColor)
                    val sz = dp(24)
                    layoutParams = LinearLayout.LayoutParams(sz, sz)
                    setPadding(dp(12), 0, 0, 0)
                    contentDescription = "删除策略"
                }
                row.addView(seq)
                row.addView(label, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                row.addView(grip)
                row.addView(trash)
                row.tag = arrayOf<View>(seq, label, grip, trash)
                return object : RecyclerView.ViewHolder(row) {}
            }

            override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
                val arr = holder.itemView.tag as Array<View>
                val seqV = arr[0] as TextView
                val labelV = arr[1] as TextView
                val gripV = arr[2] as TextView
                val trashV = arr[3] as ImageView
                val name = work[position]
                seqV.text = "${position + 1}"
                labelV.text = Screening.displayName(name)
                gripV.setOnLongClickListener {
                    touchHelper?.startDrag(holder)
                    true
                }
                val isCustom = customStrategyList.any { it.name == name }
                trashV.visibility = if (isCustom) View.VISIBLE else View.INVISIBLE
                trashV.setOnClickListener {
                    if (!isCustom) return@setOnClickListener
                    AlertDialog.Builder(ctx)
                        .setTitle("删除策略")
                        .setMessage("确定删除策略「${Screening.displayName(name)}」？")
                        .setPositiveButton("删除") { _, _ ->
                            val pos = holder.bindingAdapterPosition
                            if (pos < 0 || pos >= work.size) return@setPositiveButton
                            val delName = work[pos]
                            Prefs.deleteCustomStrategy(ctx, delName)
                            customStrategyList = Prefs.customStrategies(ctx)
                            work.removeAt(pos)
                            notifyItemRemoved(pos)
                            notifyItemRangeChanged(0, work.size)
                            Toast.makeText(ctx, "策略已删除", Toast.LENGTH_SHORT).show()
                        }
                        .setNegativeButton("取消", null)
                        .show()
                }
            }

            override fun getItemCount(): Int = work.size
        }
        rv.adapter = adapter

        touchHelper = ItemTouchHelper(object : ItemTouchHelper.Callback() {
            override fun getMovementFlags(recyclerView: RecyclerView, holder: RecyclerView.ViewHolder) =
                ItemTouchHelper.Callback.makeMovementFlags(ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0)

            override fun onMove(
                recyclerView: RecyclerView,
                from: RecyclerView.ViewHolder,
                to: RecyclerView.ViewHolder
            ): Boolean {
                val f = from.bindingAdapterPosition
                val t = to.bindingAdapterPosition
                if (f < 0 || t < 0) return false
                val tmp = work[f]
                work[f] = work[t]
                work[t] = tmp
                adapter.notifyItemMoved(f, t)
                adapter.notifyItemRangeChanged(0, work.size)
                return true
            }

            override fun onSwiped(holder: RecyclerView.ViewHolder, direction: Int) {}

            override fun isLongPressDragEnabled(): Boolean = true

            override fun onSelectedChanged(viewHolder: RecyclerView.ViewHolder?, actionState: Int) {
                super.onSelectedChanged(viewHolder, actionState)
                if (actionState == ItemTouchHelper.ACTION_STATE_DRAG) {
                    viewHolder?.itemView?.alpha = 0.85f
                }
            }

            override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                super.clearView(recyclerView, viewHolder)
                viewHolder.itemView.alpha = 1f
            }
        })
        touchHelper?.attachToRecyclerView(rv)

        AlertDialog.Builder(this)
            .setTitle("策略排序")
            .setView(box)
            .setPositiveButton("保存") { _, _ ->
                Prefs.saveScreenStrategyOrder(this, work.toList())
                applyStrategyOrder()
                Toast.makeText(this, "策略顺序已保存", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("恢复默认") { _, _ ->
                Prefs.saveScreenStrategyOrder(this, emptyList())
                applyStrategyOrder()
                Toast.makeText(this, "已恢复默认顺序", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 应用已保存的策略顺序，并尽量保持当前选中的策略不变（按名称匹配） */
    private fun applyStrategyOrder() {
        val keep = strategyNames.getOrNull(binding.strategySpinner.selectedItemPosition)
            ?: Prefs.screenStrategyName(this)
        customStrategyList = Prefs.customStrategies(this)
        strategies = buildStrategyList()
        strategyNames = strategies.map { it.name }
        strategyDisplayNames = strategies.map { Screening.displayName(it.name) }
        binding.strategySpinner.adapter =
            ArrayAdapter(this, R.layout.spinner_item, strategyDisplayNames)
        val pos = strategyNames.indexOf(keep).takeIf { it >= 0 } ?: 0
        binding.strategySpinner.setSelection(pos)
        Prefs.saveScreenStrategyIdx(this, pos)
        Prefs.saveScreenStrategyName(this, strategyNames.getOrNull(pos) ?: "")
        refreshSignalOptions()
    }

    /** v2.6.3：所有策略均保留三档信号筛选（信号=快照信号，与详情页一致） */
    private fun refreshSignalOptions() {
        binding.spFilterSignal.adapter = ArrayAdapter(
            this, R.layout.spinner_item, listOf("全部信号", "仅强烈买入", "仅买入")
        )
        binding.spFilterSignal.setSelection(Prefs.screenSignalFilter(this).coerceIn(0, 2))
    }

    /** v2.5.0：按板块 + 信号筛选结果并刷新列表 */
    private fun applyFilter() {
        var list = resultItems
        when (binding.spFilterBoard.selectedItemPosition) {
            // 1=仅沪深主板：沪市 600/601/603/605 + 深市 000/001/002/003（排除 688/300/301/北交所8xx/4xx）
            1 -> list = list.filter {
                it.first.code.startsWith("60") || it.first.code.startsWith("00")
            }
            2 -> list = list.filter { it.first.code.startsWith("688") }
            3 -> list = list.filter {
                it.first.code.startsWith("300") || it.first.code.startsWith("301")
            }
        }
        // v2.6.3：信号筛选对所有策略生效——按快照信号词过滤（与详情页"操作信号"完全同源）
        when (binding.spFilterSignal.selectedItemPosition) {
            1 -> list = list.filter { resultSignals[it.first.code] == "强烈买入" }
            2 -> list = list.filter { resultSignals[it.first.code] == "买入" }
        }
        val newsSub = resultNews.filterKeys { code -> list.any { it.first.code == code } }
        val signalSub = resultSignals.filterKeys { code -> list.any { it.first.code == code } }
        binding.screenRecycler.adapter = ScreenAdapter(list, newsSub, signalSub) { code ->
            startActivity(
                Intent(this, StockDetailActivity::class.java).putExtra("code", code)
            )
        }
    }

    /** 三档预设参数（一键填充到表单；留空表示不限制） */
    private val strategyPresets = mapOf(
        "严格" to mapOf(
            "price_min" to 3.0, "price_max" to 100.0, "mv_min" to 30.0, "mv_max" to 150.0,
            "pe_min" to 0.0, "pe_max" to 30.0, "pb_max" to 3.0, "vr_min" to 1.5, "vr_max" to 5.0,
            "turnover_min" to 3.0, "turnover_max" to 10.0, "change_min" to 0.0, "change_max" to 5.0,
            "amount_min" to 1.0
        ),
        "标准" to mapOf(
            "price_min" to 3.0, "price_max" to 100.0, "mv_min" to 50.0, "mv_max" to 300.0,
            "pe_min" to 0.0, "pe_max" to 40.0, "pb_max" to 4.0, "vr_min" to 1.0, "vr_max" to 5.0,
            "turnover_min" to 4.0, "turnover_max" to 12.0, "change_min" to 0.0, "change_max" to 7.0,
            "amount_min" to 0.5
        ),
        "宽松" to mapOf(
            "price_min" to 2.0, "price_max" to 200.0, "mv_min" to 30.0, "mv_max" to 500.0,
            "pe_min" to 0.0, "pe_max" to 80.0, "pb_max" to 6.0, "vr_min" to 0.8, "vr_max" to 8.0,
            "turnover_min" to 2.0, "turnover_max" to 15.0, "change_min" to -2.0, "change_max" to 9.0,
            "amount_min" to 0.2
        )
    )

    /** 重建下拉策略列表，尽量保持选中指定策略名 */
    private fun rebuildStrategySpinner(keepName: String? = null) {
        customStrategyList = Prefs.customStrategies(this)
        strategies = buildStrategyList()
        strategyNames = strategies.map { it.name }
        strategyDisplayNames = strategies.map { Screening.displayName(it.name) }
        binding.strategySpinner.adapter =
            ArrayAdapter(this, R.layout.spinner_item, strategyDisplayNames)
        val pos = keepName?.let { strategyNames.indexOf(it) }?.takeIf { it >= 0 } ?: 0
        binding.strategySpinner.setSelection(pos)
    }

    /** 自定义策略管理：列出已保存策略供编辑/删除，或新建一套；无已保存时直接打开新建弹窗 */
    private fun showCustomStrategyManager() {
        customStrategyList = Prefs.customStrategies(this)
        if (customStrategyList.isEmpty()) {
            editCustomStrategy(null) { s -> rebuildStrategySpinner(s.name) }
            return
        }
        val labels = customStrategyList.map { it.name } + NEW_CUSTOM_NAME
        val mgrDialog = AlertDialog.Builder(this)
            .setTitle("自定义策略（${customStrategyList.size} 套）· 长按可删除")
            .setItems(labels.toTypedArray()) { _, which ->
                if (which == labels.size - 1) {
                    editCustomStrategy(null) { s -> rebuildStrategySpinner(s.name) }
                } else {
                    editCustomStrategy(customStrategyList[which]) { s -> rebuildStrategySpinner(s.name) }
                }
            }
            .setNegativeButton("取消", null)
            .create()
        // 长按已保存策略项 → 确认删除（新建入口项不可删）
        mgrDialog.listView?.setOnItemLongClickListener { _, _, which, _ ->
            if (which == labels.size - 1) return@setOnItemLongClickListener false
            val del = customStrategyList[which]
            AlertDialog.Builder(this)
                .setTitle("删除策略")
                .setMessage("确定删除策略「${del.name}」？")
                .setPositiveButton("删除") { _, _ ->
                    Prefs.deleteCustomStrategy(this, del.name)
                    rebuildStrategySpinner()
                    Toast.makeText(this, "策略「${del.name}」已删除", Toast.LENGTH_SHORT).show()
                    mgrDialog.dismiss()
                }
                .setNegativeButton("取消", null)
                .show()
            true
        }
        mgrDialog.show()
    }

    /** 自定义策略编辑对话框：命名保存多套、覆盖、删除、三档预设填充 */
    private fun editCustomStrategy(current: ScreenStrategy?, onSaved: (ScreenStrategy) -> Unit) {
        val ctx = this
        val saved = current ?: customStrategyList.firstOrNull { it.name == current?.name }
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        // 成对字段：key 前缀、下限标签、上限标签
        val pairs = listOf(
            Triple("price", "价格下限(元)", "价格上限(元)"),
            Triple("mv", "市值下限(亿)", "市值上限(亿)"),
            Triple("pe", "PE 下限", "PE 上限"),
            Triple("vr", "量比下限", "量比上限"),
            Triple("turnover", "换手下限(%)", "换手上限(%)"),
            Triple("change", "涨跌下限(%)", "涨跌上限(%)")
        )
        val singles = listOf(
            "pb_max" to "PB 上限",
            "amount_min" to "成交额下限(亿元)",
            "amount_max" to "成交额上限(亿元)",
            "tech_weight" to "技术权重(0~1，默认0.35)"
        )

        fun valueOf(s: ScreenStrategy?, key: String): Double? = when (key) {
            "price_min" -> s?.priceMin; "price_max" -> s?.priceMax
            "mv_min" -> s?.mvMin; "mv_max" -> s?.mvMax
            "pe_min" -> s?.peMin; "pe_max" -> s?.peMax; "pb_max" -> s?.pbMax
            "vr_min" -> s?.vrMin; "vr_max" -> s?.vrMax
            "turnover_min" -> s?.turnoverMin; "turnover_max" -> s?.turnoverMax
            "change_min" -> s?.changeMin; "change_max" -> s?.changeMax
            // 成交额在模型里以「元」存储，输入框按「亿元」显示
            "amount_min" -> s?.amountMin?.div(1e8)
            "amount_max" -> s?.amountMax?.div(1e8)
            "tech_weight" -> s?.techWeight ?: 0.35
            else -> null
        }

        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), 0)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        // 内容超长时可滚动，避免底部字段与按钮被截断
        val scroll = ScrollView(ctx).apply {
            addView(container)
        }
        val views = HashMap<String, EditText>()

        fun numberEt(initial: Double?): EditText = EditText(ctx).apply {
            inputType = android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL or
                android.text.InputType.TYPE_NUMBER_FLAG_SIGNED
            setText(initial?.let {
                if (it == it.toLong().toDouble()) it.toLong().toString() else it.toString()
            } ?: "")
        }

        // 策略名
        val nameEt = EditText(ctx).apply {
            hint = "策略名称（如：保守白马 / 强势短线）"
            setText(saved?.name?.takeIf { it != Screening.CUSTOM_NAME && it != NEW_CUSTOM_NAME } ?: "")
        }
        container.addView(nameEt, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(12) })

        // ---- v2.12.88：策略类型下拉（普通参数填写 / 代码公式），默认普通 ----
        // v2.12.92：去掉平台默认下拉箭头背景，改由行内 ▾ 箭头跟随文字，避免可滚动弹窗内箭头错位漂浮
        val modeSpinner = android.widget.Spinner(ctx).apply {
            adapter = ArrayAdapter(
                ctx, R.layout.spinner_item,
                arrayOf("普通策略", "代码公式")
            ).apply { setDropDownViewResource(R.layout.spinner_item_transparent) }
            setSelection(if (saved?.mode == "formula") 1 else 0)
            background = null
        }
        val modeRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val modeLabel = TextView(ctx).apply { text = "策略类型"; textSize = 13f }
        val modeChevron = TextView(ctx).apply {
            text = "▾"
            textSize = 13f
            gravity = Gravity.CENTER_VERTICAL
            setTextColor(0xFF8A8A8E.toInt())
            setPadding(dp(8), 0, dp(2), 0)
        }
        modeRow.addView(modeLabel)
        modeRow.addView(modeSpinner, LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
        ))
        modeRow.addView(modeChevron)
        container.addView(modeRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(12) })

        // 代码公式区：仅在「代码公式」类型下显示
        val formulaGroup = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        // 普通参数区：仅在「普通策略」类型下显示
        val filterGroup = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }

        // ---- v2.12.85：源码公式编辑器 ----
        val sourceLabel = TextView(ctx).apply {
            text = "指标代码（粘贴通达信选股公式，按公式选股）"
            textSize = 11f
        }
        formulaGroup.addView(sourceLabel, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(6) })

        // ---- v2.12.91：代码专用编辑器：行号栏 + 等宽字体 + 自动换行 ----
        val codeBox = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            val bg = android.graphics.drawable.GradientDrawable().apply {
                setColor(0xFF1E1E2E.toInt())
                cornerRadius = dp(10).toFloat()
            }
            background = bg
            clipToOutline = true
        }
        val gutter = TextView(ctx).apply {
            typeface = Typeface.MONOSPACE
            setTextColor(0xFF8B8BA7.toInt())
            textSize = 12f
            gravity = Gravity.TOP or Gravity.END
            setPadding(dp(8), dp(10), dp(6), dp(10))
            text = "1"
        }
        val sourceEt = EditText(ctx).apply {
            setText(saved?.source ?: "")
            hint = "请输入指标源码（支持 MA / EMA / STD / REF / CROSS / AND / OR / NOT / 四则与比较运算）"
            setHintTextColor(0xFF6B6B88.toInt())
            inputType = android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            gravity = Gravity.TOP or Gravity.START
            typeface = Typeface.MONOSPACE
            setTextColor(0xFFEDEDF2.toInt())
            setBackgroundColor(Color.TRANSPARENT)
            minHeight = dp(150)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            // 多行自动换行：显式关闭单行与横向滚动，按编辑器宽度折行
            isSingleLine = false
            maxLines = Int.MAX_VALUE
            ellipsize = null
        }
        fun refreshGutter() {
            val lines = sourceEt.text.toString().split('\n').size
            gutter.text = (1..lines).joinToString("\n")
        }
        fun syncGutterScroll() { gutter.scrollY = sourceEt.scrollY }
        sourceEt.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) { refreshGutter(); syncGutterScroll() }
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        })
        sourceEt.setOnScrollChangeListener { _, _, _, _, _ -> syncGutterScroll() }
        refreshGutter()
        codeBox.addView(gutter, LinearLayout.LayoutParams(
            dp(34), LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        codeBox.addView(sourceEt, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
        ))
        // v2.12.92：代码框高度随源码行数自适应拉长（仅保留最小高度兜底），弹窗铺满整页以显示更多代码
        formulaGroup.addView(codeBox, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(6) })

        // 测试结果面板（仿通达信：当前公式 / 错误句 / 详细信息 / 错误起始位置与长度）
        val resultPanel = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        val resultTitle = TextView(ctx).apply {
            text = "测试结果"
            textSize = 12f
            setTextColor(0xFF33334D.toInt())
        }
        val resultBody = TextView(ctx).apply {
            textSize = 11f
            setTextIsSelectable(true)
            setLineSpacing(dp(3).toFloat(), 1f)
        }
        resultPanel.addView(resultTitle)
        resultPanel.addView(resultBody)

        fun renderCheck(r: FormulaEngine.CheckResult) {
            if (r.ok) {
                resultBody.text = "✓ 语法检查通过：未发现格式或句式错误，内置样例K线试跑无误。"
                resultBody.setTextColor(0xFF2E7D32.toInt())
            } else {
                val sb = StringBuilder()
                sb.append("当前公式：测试（条件选股公式）\n")
                if (r.statement.isNotBlank()) sb.append("错误句：").append(r.statement).append("\n")
                sb.append("详细信息：").append(r.detail)
                if (r.start >= 0) sb.append("\n错误起始位置：").append(r.start).append("；长度：").append(r.length)
                resultBody.text = sb.toString()
                resultBody.setTextColor(0xFFC62828.toInt())
            }
            resultPanel.visibility = View.VISIBLE
        }

        fun clipboard() = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val toolRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        val toolActions: List<Pair<String, () -> Unit>> = listOf(
            "粘贴" to {
                val txt = clipboard().primaryClip?.getItemAt(0)?.text?.toString() ?: ""
                sourceEt.setText(txt)
            },
            "复制" to {
                clipboard().setPrimaryClip(ClipData.newPlainText("formula", sourceEt.text.toString()))
                Toast.makeText(ctx, "源码已复制", Toast.LENGTH_SHORT).show()
            },
            "清空" to {
                sourceEt.setText("")
                resultPanel.visibility = View.GONE
            },
            "全选" to { sourceEt.selectAll() },
            "示例" to { sourceEt.setText(FormulaEngine.SAMPLE_FORMULA) },
            "测试" to {
                renderCheck(FormulaEngine.check(sourceEt.text.toString()))
            }
        )
        toolActions.forEach { (label, act) ->
            val btn = Button(ctx).apply {
                text = label
                textSize = 11f
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener { act() }
            }
            toolRow.addView(btn, LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            ).apply { marginEnd = dp(6) })
        }
        formulaGroup.addView(toolRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(4) })
        formulaGroup.addView(resultPanel, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(10) })

        // 三档预设按钮
        val presetRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        strategyPresets.keys.forEach { label ->
            val btn = Button(ctx).apply {
                text = label
                textSize = 12f
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener {
                    strategyPresets[label]?.forEach { (k, v) ->
                        views[k]?.setText(v.let {
                            if (it == it.toLong().toDouble()) it.toLong().toString() else it.toString()
                        })
                    }
                }
            }
            presetRow.addView(btn, LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            ).apply { marginEnd = dp(8) })
        }
        filterGroup.addView(presetRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(12) })

        // 成对下限/上限并排
        pairs.forEach { (prefix, minLabel, maxLabel) ->
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            listOf("${prefix}_min" to minLabel, "${prefix}_max" to maxLabel).forEach { (key, label) ->
                val col = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val lab = TextView(ctx).apply { text = label; textSize = 11f }
                val et = numberEt(valueOf(saved, key))
                views[key] = et
                col.addView(lab)
                col.addView(et)
                row.addView(col, LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                ).apply { marginEnd = dp(8) })
            }
            filterGroup.addView(row, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) })
        }

        // 单列字段
        singles.forEach { (key, label) ->
            val lab = TextView(ctx).apply { text = label; textSize = 11f }
            val et = numberEt(valueOf(saved, key))
            views[key] = et
            filterGroup.addView(lab)
            filterGroup.addView(et, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) })
        }

        // ---- v2.12.100：排除板块（多选，不勾选表示不排除） ----
        val boardLabels = listOf(
            "MAIN" to "主板",
            "CHINEXT" to "创业板",
            "STAR" to "科创板",
            "BSE" to "北交所"
        )
        val boardChecks = HashMap<String, android.widget.CheckBox>()
        val boardRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        boardLabels.forEach { (key, label) ->
            val cb = android.widget.CheckBox(ctx).apply {
                text = label
                textSize = 11f
                isChecked = saved?.excludeBoards?.contains(key) == true
            }
            boardChecks[key] = cb
            boardRow.addView(cb, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        filterGroup.addView(TextView(ctx).apply {
            text = "排除板块（勾选＝剔除该板块）"
            textSize = 11f
        })
        filterGroup.addView(boardRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(10) })

        // ---- v2.12.100：筛选口径下拉（决定是否走快照日K复核） ----
        val pipelineKeys = listOf("cross", "snap", "mix")
        val pipelineSpinner = android.widget.Spinner(ctx).apply {
            adapter = ArrayAdapter(
                ctx, R.layout.spinner_item,
                arrayOf(
                    "截面筛选（最快）",
                    "快照买入过滤（同今日买入）",
                    "因子+快照加权（折中）"
                )
            ).apply { setDropDownViewResource(R.layout.spinner_item_transparent) }
            setSelection(pipelineKeys.indexOf(saved?.pipeline ?: "cross").takeIf { it >= 0 } ?: 0)
            background = null
        }
        val pipelineRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        pipelineRow.addView(TextView(ctx).apply { text = "筛选口径"; textSize = 13f })
        pipelineRow.addView(pipelineSpinner, LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
        ))
        pipelineRow.addView(TextView(ctx).apply {
            text = "▾"
            textSize = 13f
            gravity = Gravity.CENTER_VERTICAL
            setTextColor(0xFF8A8A8E.toInt())
            setPadding(dp(8), 0, dp(2), 0)
        })
        filterGroup.addView(pipelineRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(4) })
        filterGroup.addView(TextView(ctx).apply {
            text = "截面筛选：因子分直接取前 60；快照买入过滤：Top100 拉日K，只留买入/强烈买入并按快照分排序；因子+快照加权：Top100 拉日K 按两项加权排序（权重取设置内「短线因子权重」）"
            textSize = 10f
            setTextColor(0xFF77777C.toInt())
            setLineSpacing(dp(2).toFloat(), 1f)
        }, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(12) })

        // 把两组表单挂到容器，并按当前类型显隐
        container.addView(formulaGroup)
        container.addView(filterGroup)
        fun applyMode(isFormula: Boolean) {
            formulaGroup.visibility = if (isFormula) View.VISIBLE else View.GONE
            filterGroup.visibility = if (isFormula) View.GONE else View.VISIBLE
        }
        applyMode(saved?.mode == "formula")
        modeSpinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                applyMode(position == 1)
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }

        fun readStrategy(): ScreenStrategy? {
            fun d(k: String): Double? = views[k]?.text?.toString()?.trim()?.toDoubleOrNull()
            val isFormula = modeSpinner.selectedItemPosition == 1
            var src: String? = null
            if (isFormula) {
                src = sourceEt.text.toString().trim().ifBlank { null }
                if (src == null) {
                    renderCheck(FormulaEngine.CheckResult(
                        ok = false, detail = "代码公式为空，请粘贴通达信选股公式，或切换为普通策略", start = 0, length = 0
                    ))
                    return null
                }
                val r = FormulaEngine.check(src)
                if (!r.ok) {
                    renderCheck(r)
                    return null
                }
            }
            var name = nameEt.text.toString().trim()
            if (name.isBlank()) name = "自定义策略 ${customStrategyList.size + 1}"
            // v2.12.100：技术权重可手填，留空沿用 0.35；范围收敛到 0~1
            val tw = (d("tech_weight") ?: 0.35).coerceIn(0.0, 1.0)
            val boards = boardChecks.filterValues { it.isChecked }.keys.toSet()
            return ScreenStrategy(
                name = name,
                techWeight = tw,
                priceMin = d("price_min"), priceMax = d("price_max"),
                mvMin = d("mv_min"), mvMax = d("mv_max"),
                peMax = d("pe_max"), peMin = d("pe_min"), pbMax = d("pb_max"),
                vrMin = d("vr_min"), vrMax = d("vr_max"),
                turnoverMin = d("turnover_min"), turnoverMax = d("turnover_max"),
                changeMin = d("change_min"), changeMax = d("change_max"),
                amountMin = d("amount_min")?.let { it * 1e8 },
                amountMax = d("amount_max")?.let { it * 1e8 },
                excludeBoards = boards,
                source = src,
                mode = if (isFormula) "formula" else "normal",
                pipeline = if (isFormula) "cross" else
                    (pipelineKeys.getOrNull(pipelineSpinner.selectedItemPosition) ?: "cross")
            )
        }

        val dialog = AlertDialog.Builder(ctx)
            .setTitle("自定义策略")
            .setMessage("先选择策略类型：普通策略按下方参数筛选；代码公式粘贴通达信选股源码。普通参数留空表示不限制。")
            .setView(scroll)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存并运行") { _, _ ->
                // 点击逻辑由 dialog.show() 后的按钮覆盖处理：校验失败时保持弹窗不关闭
            }
            .create()

        // 操作按钮行：保存（只保存不运行）/ 清空条件
        val actionRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(16), 0, dp(16), dp(12))
        }
        val saveBtn = Button(ctx).apply {
            text = "保存"
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                val strategy = readStrategy() ?: run {
                    Toast.makeText(ctx, "代码校验未通过，请修正后再保存", Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }
                Prefs.upsertCustomStrategy(ctx, strategy)
                rebuildStrategySpinner(strategy.name)
                Toast.makeText(ctx, "策略「${strategy.name}」已保存", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
            }
        }
        val clearBtn = Button(ctx).apply {
            text = "清空"
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                views.values.forEach { it.setText("") }
                boardChecks.values.forEach { it.isChecked = false }
                pipelineSpinner.setSelection(0)
            }
        }
        actionRow.addView(saveBtn, LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
        ).apply { marginEnd = dp(8) })
        actionRow.addView(clearBtn, LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
        ))
        container.addView(actionRow)

        dialog.show()
        // 覆盖「保存并运行」：公式校验失败时不关闭弹窗，留在编辑器内修正
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val strategy = readStrategy() ?: run {
                Toast.makeText(ctx, "代码校验未通过，请修正后再保存", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            Prefs.upsertCustomStrategy(ctx, strategy)
            rebuildStrategySpinner(strategy.name)
            Toast.makeText(ctx, "策略「${strategy.name}」已保存", Toast.LENGTH_SHORT).show()
            dialog.dismiss()
            onSaved(strategy)
        }
        // v2.12.92：弹窗铺满整页（不再限高 80%），超长内容在内部 ScrollView 滚动，代码框随内容拉长
        dialog.window?.let { w ->
            val lp = w.attributes
            lp.width = ViewGroup.LayoutParams.MATCH_PARENT
            lp.height = ViewGroup.LayoutParams.MATCH_PARENT
            w.attributes = lp
        }
    }

    /**
     * v2.6.0 自动数据源：按优先级依次尝试，全部失败抛最后异常。
     * 顺序：腾讯（免费、无需 Key）→ 东方财富 → Tushare → TickFlow
     */
    private fun fetchAuto(strategy: ScreenStrategy): Pair<List<ScreenStock>, String> {
        val attempts = listOf(
            Pair("tencent", "腾讯"),
            Pair("eastmoney", "东方财富"),
            Pair("tushare", "Tushare"),
            Pair("tickflow", "TickFlow")
        )
        var last: Exception = RuntimeException("所有数据源均失败")
        for ((id, label) in attempts) {
            try {
                val (list, usedLabel) = when (id) {
                    "tencent" -> fetchTencentWithFallback(strategy)
                    "eastmoney" -> Pair(fetchEastmoney(), "东方财富")
                    "tushare" -> Pair(fetchTushare(), "Tushare")
                    else -> Pair(fetchTickflow(strategy), "TickFlow")
                }
                return Pair(list, usedLabel)
            } catch (e: Exception) {
                last = e
                AppLog.record(
                    this, label, "数据源失败",
                    (e as? NetException)?.let { "${it.kind}: ${it.message}" } ?: (e.message ?: "")
                )
            }
        }
        throw last
    }

    private fun runScreening(strategy: ScreenStrategy) {
        running = true
        binding.btnRunScreen.isEnabled = false
        binding.screenStatus.text = "正在获取全市场数据…"
        Thread {
            // v2.4.0：短线·今日买入走专用流程（拉日K → 快照分析 → 只保留"买入"信号）
            // v2.12.30：短线·强势突破复用同一快照引擎
            // v2.12.31：#1/#2/#4/#5/#7 五个仓原始策略同样走短线快照引擎
            // 短线二次复核已回退至 v2.12.22 口径：仅按快照买入信号保留，不再叠加额外否决
            val shortScreenNames = setOf(
                "短线·今日买入", "短线·强势突破", "短线·周内涨停前瞻", "3倍放量",
                "布林突破·MA60多头",
                "#1 均线多头强势", "#2 回调低振幅买入", "#4 指标共振选股",
                "#5 双均线动量", "#7 唐奇安窄幅突破"
            )
            // v2.12.100：自定义策略若选了「快照买入过滤 / 因子+快照加权」口径，同样走日K复核流程
            if (strategy.mode == "formula" || strategy.name in shortScreenNames ||
                strategy.pipeline == "snap" || strategy.pipeline == "mix"
            ) {
                runShortScreening(strategy)
                return@Thread
            }
            // v2.5.0：新闻利好选股走新闻情绪打分流程
            if (strategy.name == "新闻利好选股") {
                runNewsScreening(strategy)
                return@Thread
            }
            // v2.12.6：热股榜·短线走热榜股票池 + 当日可买因子流程
            if (strategy.name == "热股榜·短线") {
                runHotScreening(strategy)
                return@Thread
            }
            // v2.12.9：中小市值·热门题材走「实时热门题材成分股 + 短线资金博弈」专用流程
            if (strategy.name == "中小市值·热门题材") {
                runThemeScreening(strategy)
                return@Thread
            }
            // 手动数据源选择：auto / eastmoney / tushare / tickflow / tencent / miaoxiang / futu
            val chosen = Prefs.screenSource(this)
            var source = when (chosen) {
                "eastmoney" -> "东方财富"
                "tushare" -> "Tushare"
                "tickflow" -> "TickFlow"
                "tencent" -> "腾讯"
                "miaoxiang" -> "MiaoXiang"
                "futu" -> "Futu"
                else -> "自动"
            }
            if (chosen == "miaoxiang" || chosen == "futu") {
                runOnUiThread {
                    binding.screenStatus.text = "「$source」暂未接入实时选股接口，已回退自动（腾讯→东财→Tushare→TickFlow）"
                    Toast.makeText(this, "$source 暂未接入选股，已回退自动", Toast.LENGTH_LONG).show()
                }
            }
            var all: List<ScreenStock>
            try {
                all = when (chosen) {
                    "eastmoney" -> fetchEastmoney()
                    "tushare" -> fetchTushare()
                    "tickflow" -> fetchTickflow(strategy)
                    "tencent" -> {
                        val (list, label) = fetchTencentWithFallback(strategy)
                        source = label
                        list
                    }
                    else -> {
                        // v2.6.0 自动：所有源按序尝试，腾讯优先
                        val (list, label) = fetchAuto(strategy)
                        source = label
                        list
                    }
                }
            } catch (e: Exception) {
                AppLog.record(this, source, "选股失败", failMessage(e))
                runOnUiThread {
                    val msg = failMessage(e)
                    binding.screenStatus.text = "获取失败：$msg"
                    Toast.makeText(this, "获取失败：$msg", Toast.LENGTH_LONG).show()
                    running = false
                    binding.btnRunScreen.isEnabled = true
                }
                return@Thread
            }
            all = enrichWithZhitu(all)
            val filtered = Screening.applyFilters(all, strategy)
            val scored = Screening.score(filtered, strategy, Prefs.riskWeight(this).toDouble(), Prefs.costWeight(this).toDouble()).take(60)

            // 保存历史选股（时间 + 策略 + 数据源 + 股票列表）
            Prefs.saveScreenHistory(
                this,
                ScreenHistory(
                    time = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date()),
                    strategy = strategy.name,
                    source = source,
                    total = all.size,
                    matched = filtered.size,
                    stocks = scored.take(30).map { ScreenHistoryStock(it.first.code, it.first.name, it.second) }
                )
            )
            AppLog.record(this, source, "选股完成", "全市场 ${all.size}，符合 ${filtered.size}，展示 ${scored.size}")

            // 前 10 只候选检索相关新闻标题（未配置新闻源时跳过）
            val newsMap = HashMap<String, String>()
            val newsCount = minOf(10, scored.size)
            if (newsCount > 0 && NewsApi.hasAnySource(this)) {                for (i in 0 until newsCount) {
                    val st = scored[i].first
                    runOnUiThread { binding.screenStatus.text = "检索新闻 ${i + 1}/$newsCount…" }
                    try {
                        val n = NewsApi.search(this, "${st.name} ${st.code} 股票")
                        if (n.isNotEmpty()) newsMap[st.code] = n.first().title
                    } catch (e: Exception) { /* 单只失败跳过 */ }
                }
            }

            // v2.6.3：快照信号在工作线程批量生成（与详情页"操作信号"同源）；
            // 腾讯日K并发优先，全部失败（WAF 拦截等）自动回退 TickFlow 批量日K
            val signalMap = if (scored.isNotEmpty()) buildSnapshotSignals(scored) else HashMap<String, String>()

            runOnUiThread {
                binding.btnRunScreen.isEnabled = true
                running = false
                if (scored.isEmpty()) {
                    binding.screenStatus.text = "共 ${all.size} 只（$source${cacheHint()}），无符合条件股票"
                } else {
                    val newsHint = if (newsMap.isNotEmpty()) "，已参考新闻 ${newsMap.size} 只" else ""
                    binding.screenStatus.text =
                        "全市场 ${all.size} 只（$source${cacheHint()}）→ 符合条件 ${filtered.size} 只 → 显示评分前 ${scored.size}$newsHint"
                }
                resultItems = scored
                resultNews = newsMap
                resultSignals = signalMap
                applyFilter()
            }
        }.start()
    }

    /**
     * v2.4.0 短线·今日买入引擎：
     * 全市场快照 → 预筛+多因子评分 Top100 → 逐只拉日K做快照分析（Analyzer）→
     * 只保留 buySignal=买入/强烈买入 的股票，按快照综合评分排序（保证详情页快照显示"买入"）
     */
    private fun runShortScreening(strategy: ScreenStrategy) {
        val chosen = Prefs.screenSource(this)
        var source = when (chosen) {
            "eastmoney" -> "东方财富"
            "tushare" -> "Tushare"
            "tickflow" -> "TickFlow"
            "tencent" -> "腾讯"
            "miaoxiang" -> "MiaoXiang"
            "futu" -> "Futu"
            else -> "自动"
        }
        if (chosen == "miaoxiang" || chosen == "futu") {
            runOnUiThread {
                binding.screenStatus.text = "「$source」暂未接入实时选股接口，已回退自动（腾讯→东财→Tushare→TickFlow）"
                Toast.makeText(this, "$source 暂未接入选股，已回退自动", Toast.LENGTH_LONG).show()
            }
        }
        var all: List<ScreenStock>
        // v2.12.97：5分钟内再次选股（哪怕换策略）复用首次全市场快照截面，不重复拉全市场；
        // 截面价格/量比/市值等为同一批快照，换策略只重做筛选与排名；日K复核仍按候选按需拉取。
        val reuse = cachedSnapshot != null &&
            System.currentTimeMillis() - cachedSnapshotAt < SNAP_REUSE_MS &&
            cachedSnapshotKey == chosen
        if (reuse) {
            all = cachedSnapshot!!
            source = cachedSnapshotLabel
        } else {
            try {
                all = when (chosen) {
                    "eastmoney" -> fetchEastmoney()
                    "tushare" -> fetchTushare()
                    "tickflow" -> fetchTickflow(strategy)
                    "tencent" -> {
                        val (list, label) = fetchTencentWithFallback(strategy)
                        source = label
                        list
                    }
                    else -> {
                        // v2.6.0 自动：所有源按序尝试，腾讯优先
                        val (list, label) = fetchAuto(strategy)
                        source = label
                        list
                    }
                }
            } catch (e: Exception) {
                AppLog.record(this, source, "选股失败", failMessage(e))
                runOnUiThread {
                    val msg = failMessage(e)
                    binding.screenStatus.text = "获取失败：$msg"
                    Toast.makeText(this, "获取失败：$msg", Toast.LENGTH_LONG).show()
                    running = false
                    binding.btnRunScreen.isEnabled = true
                }
                return
            }

            all = enrichWithZhitu(all)
            cachedSnapshot = all
            cachedSnapshotAt = System.currentTimeMillis()
            cachedSnapshotKey = chosen
            cachedSnapshotLabel = source
        }

        // 预筛 + 多因子评分 → 候选（并发拉日K）。
        // 纯硬条件型策略（3倍放量 / 布林突破·MA60多头）不按因子分排序截断；候选按成交额降序取池上限，
        // 控制复核容量（非条件门槛），复核以各自日K硬条件为准。其余短线策略保持因子分 Top100。
        val filtered = Screening.applyFilters(all, strategy)
        val scoredAll = Screening.score(filtered, strategy, Prefs.riskWeight(this).toDouble(), Prefs.costWeight(this).toDouble())
        val isFormula = strategy.mode == "formula"
        // v2.12.95：取消按成交额前200/500硬截断——公式/硬条件策略对预筛全量并发拉日K复核，
        // 避免成交额靠后的公式命中股被提前砍掉；请求量由并发提升 + 日K本地持久化缓存 + 截面预过滤共同摊薄。
        val factorByCode = scoredAll.associate { it.first.code to it.second }
        // v2.12.97 恢复「成交额截断前500」可选项：勾选=公式/硬条件候选按成交额降序取前500再拉日K；
        // 不勾选（默认）=不截断，预筛全量并发复核。其余短线策略维持因子分 Top100。
        val cap500 = Prefs.screenCap500(this)
        val base = if (cap500) filtered.sortedByDescending { it.amount }.take(500) else filtered
        // v2.12.95（B 截面预过滤）：拉日K前先剔除截面可判的无效/不满足股——
        // 1) 价格<=0 一律剔除（停牌/无成交不可在此判：腾讯免费快照不带 volume，volume=0 属缺失而非停牌，不能据此删）；
        // 2) 公式模式仅对 AND 链上「C/CLOSE 直接比较常数」的可证伪条款做截面判定，其余条款放行不臆删。
        val preCand = if (isFormula || strategy.name in hardGateStrategies) {
            base.mapNotNull { st ->
                val factor = factorByCode[st.code] ?: return@mapNotNull null
                if (st.price <= 0.0) return@mapNotNull null
                if (isFormula && !FormulaEngine.crossSectionKeep(st.price, strategy.source ?: "")) return@mapNotNull null
                Triple(st, factor, emptyMap())
            }
        } else scoredAll.take(100)
        if (preCand.isEmpty()) {
            runOnUiThread {
                binding.screenStatus.text = "全市场 ${all.size} 只（$source），预筛后无候选"
                binding.btnRunScreen.isEnabled = true
                running = false
            }
            return
        }
        val shortFactorW = Prefs.shortFactorWeight(this).toDouble()
        val executor = java.util.concurrent.Executors.newFixedThreadPool(screenConcurrency)
        var failCount = 0
        formulaDiagFail = 0
        try {
            val futures = preCand.map { (st, factor, _) ->
                executor.submit<Triple<ScreenStock, Double, SignalEval?>> {
                    val eval = when {
                        strategy.mode == "formula" -> analyzeFormulaStrategy(st, strategy.source!!)
                        strategy.name == "3倍放量" -> analyzeVolumeBreakout(st)
                        strategy.name == "布林突破·MA60多头" -> analyzeBollMa60Breakout(st)
                        else -> analyzeShortSignal(st)
                    }
                    Triple(st, factor, eval)
                }
            }
            val shortList = mutableListOf<Triple<ScreenStock, Double, Map<String, Double>>>()
            futures.forEachIndexed { i, f ->
                try {
                    val (st, factor, eval) = f.get()
                    // v2.12.100：自定义策略选「快照买入过滤」口径时与「短线·今日买入」同语义
                    val wantSnap = strategy.name == "短线·今日买入" ||
                        (!isFormula && strategy.pipeline == "snap")
                    if (isFormula || strategy.name in hardGateStrategies) {
                        // 硬门槛：日K复核条件不通过即剔除；通过后按 因子分×权重 + 快照综合分×权重 计综合评分，
                        // 右侧展示综合分并按其降序；3倍放量的 40 日量比写入分项备查。
                        if (eval != null) {
                            val finalScore = shortFactorW * factor + (1 - shortFactorW) * eval.score
                            val parts = preCand[i].third.toMutableMap()
                            if (strategy.name == "3倍放量") parts["volRatio"] = eval.ratio
                            shortList.add(Triple(st, finalScore, parts))
                        }
                    } else if (wantSnap) {
                        // 纯快照语义：仅保留买入/强烈买入信号
                        if (eval != null && eval.buy) shortList.add(Triple(st, eval.score, preCand[i].third))
                    } else {
                        // 混合口径：不设信号硬门槛，截面因子分与快照综合分加权；日K失败已按中性 50 兜底
                        val finalScore = shortFactorW * factor + (1 - shortFactorW) * (eval?.score ?: 50.0)
                        // v2.12.35：透传截面因子分项（含风险/成本惩罚），供结果行展开打分依据
                        shortList.add(Triple(st, finalScore, preCand[i].third))
                    }
                } catch (e: Exception) {
                    failCount++
                }
                val done = i + 1
                runOnUiThread { binding.screenStatus.text = "短线快照分析 $done/${futures.size}…" }
            }
            // 按综合评分降序，取前 30
            val scored = shortList.sortedByDescending { it.second }.take(30)

            // v2.6.1：信号标签移入专用徽标位（sSignal），sNews 位保留给新闻；文本不再带"信号："前缀
            val signalMap = HashMap<String, String>()
            for ((st, sc, _) in scored) {
                val sig = if (sc >= 80) "强烈买入" else "买入"
                signalMap[st.code] = sig
            }

            // 保存历史选股（策略=短线·今日买入，matched=快照买入数）
            Prefs.saveScreenHistory(
                this,
                ScreenHistory(
                    time = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date()),
                    strategy = strategy.name,
                    source = source,
                    total = all.size,
                    matched = scored.size,
                    stocks = scored.take(30).map { ScreenHistoryStock(it.first.code, it.first.name, it.second) }
                )
            )

            val failHint = if (failCount > 0) "，分析失败 $failCount 只" else ""
            val formulaHint = if (strategy.mode == "formula" && formulaDiagFail > 0) "，日K不足/失败 $formulaDiagFail 只" else ""
            AppLog.record(this, "公式", "汇总", "候选 ${preCand.size}，通过 ${scored.size}，日K不足/失败 $formulaDiagFail")
            val resultLabel = when {
                strategy.mode == "formula" -> "公式入选"
                strategy.name == "短线·今日买入" -> "快照信号买入"
                strategy.name == "3倍放量" -> "放量入选"
                strategy.name == "布林突破·MA60多头" -> "布林突破入选"
                strategy.pipeline == "snap" -> "快照信号买入"
                strategy.pipeline == "mix" -> "加权入选"
                else -> "入围"
            }
            runOnUiThread {
                binding.btnRunScreen.isEnabled = true
                running = false
                binding.screenStatus.text =
                    "全市场 ${all.size} 只（$source）→ 预筛 ${filtered.size} 只 → 快照复核 ${preCand.size} 只 → $resultLabel ${scored.size} 只$failHint$formulaHint"
                resultItems = scored
                resultNews = emptyMap()
                resultSignals = signalMap
                applyFilter()
            }
        } finally {
            executor.shutdown()
            try { executor.awaitTermination(30, java.util.concurrent.TimeUnit.SECONDS) } catch (_: Exception) { }
        }
    }

    /**
     * v2.12.6 热股榜·短线引擎：
     * 热股榜多源合并池（前 500，实测约 300 余只）→ 东方财富全市场快照取对应行情 →
     * 当日可买过滤（剔除停牌/无成交/涨跌停/ST）+ 策略因子过滤 →
     * 因子分 × 0.65 + 热度分 × 0.35 排序，取前 30
     */
    private fun runHotScreening(strategy: ScreenStrategy) {
        runOnUiThread { binding.screenStatus.text = "正在读取今日热股榜…" }
        val pool: List<HotRankApi.HotStock> = try {
            HotRankApi.fetchPool()
        } catch (e: Exception) {
            emptyList()
        }
        if (pool.isEmpty()) {
            runOnUiThread {
                binding.screenStatus.text = "热股榜暂不可用，请稍后重试"
                binding.btnRunScreen.isEnabled = true
                running = false
            }
            return
        }
        runOnUiThread { binding.screenStatus.text = "热股榜 ${pool.size} 只，正在获取行情快照…" }
        // v2.12.7：行情快照双源兜底——东财不可用时自动切腾讯全市场快照，避免直接提示无数据
        var all: List<ScreenStock> = emptyList()
        var srcLabel = "东方财富"
        try {
            all = fetchEastmoney()
        } catch (e: Exception) {
            all = emptyList()
        }
        if (all.isEmpty()) {
            runOnUiThread { binding.screenStatus.text = "东财快照暂不可用，切换腾讯源重试…" }
            try {
                all = fetchTencent()
                srcLabel = "腾讯"
            } catch (e: Exception) {
                all = emptyList()
            }
        }
        if (all.isEmpty()) {
            runOnUiThread {
                binding.screenStatus.text = "行情快照暂不可用，请稍后重试"
                binding.btnRunScreen.isEnabled = true
                running = false
            }
            return
        }

        all = enrichWithZhitu(all)

        // 热榜股票 → 快照（按代码对齐，北交所等未收录的自动跳过）
        val byCode = all.associateBy { it.code }
        val universe = pool.mapNotNull { h -> byCode[h.code]?.let { h to it } }

        // 当日可买过滤 + 策略因子过滤
        val filtered = mutableListOf<Pair<HotRankApi.HotStock, ScreenStock>>()
        universe.forEach { (h, st) ->
            if (st.price <= 0.0 || st.amount <= 0.0) return@forEach          // 停牌 / 当日无成交
            if (st.changePct >= 9.5 || st.changePct <= -9.5) return@forEach  // 已封涨停买不进 / 跌停不接
            if (st.name.contains("ST") || st.name.contains("退")) return@forEach
            if (Screening.applyFilters(listOf(st), strategy).isEmpty()) return@forEach
            filtered.add(h to st)
        }

        // 因子评分（与其它策略同一套 6 因子模型）
        val scored = Screening.score(filtered.map { it.second }, strategy, Prefs.riskWeight(this).toDouble(), Prefs.costWeight(this).toDouble())
        val hotByCode = filtered.associate { it.second.code to it.first }
        val poolSize = pool.size.coerceAtLeast(1)

        // 热度分：榜单越靠前越高（第 1 名 100 分，末位 0 分）
        val combined = scored.map { (st, factorScore, parts) ->
            val h = hotByCode[st.code]
            val heat = if (h == null) 0.0
            else 100.0 - (h.rank - 1).toDouble() / poolSize * 100.0
            Triple(st, factorScore * 0.65 + heat * 0.35, parts)
        }.sortedByDescending { it.second }.take(30)

        val signalMap = HashMap<String, String>()
        for ((st, sc, _) in combined) signalMap[st.code] = if (sc >= 80) "强烈买入" else "买入"

        Prefs.saveScreenHistory(
            this,
            ScreenHistory(
                time = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date()),
                strategy = strategy.name,
                source = "热股榜+$srcLabel",
                total = pool.size,
                matched = filtered.size,
                stocks = combined.take(30).map { ScreenHistoryStock(it.first.code, it.first.name, it.second) }
            )
        )

        runOnUiThread {
            binding.btnRunScreen.isEnabled = true
            running = false
            binding.screenStatus.text = if (combined.isEmpty()) {
                "热股榜 ${pool.size} 只 → 今日无满足短线条件的标的"
            } else {
                "热股榜 ${pool.size} 只 → 当天可买 ${filtered.size} 只 → 显示前 ${combined.size}"
            }
            resultItems = combined
            resultNews = emptyMap()
            resultSignals = signalMap
            applyFilter()
        }
    }

    /**
     * v2.12.9 中小市值·热门题材引擎（v2.12.10 换口径）：
     * 近 30 日热门题材（市场共识 + 交易活跃度 + 话题度，运行时现取，非固定名单）→ 该题材成分股 →
     * 全市场快照对齐 → 中小市值 + 短线资金博弈过滤 →
     * 因子分 × 0.78 + 题材热度分 × 0.22 排序，取前 30。
     * 题材取数不可用时退化为「中小市值 + 资金博弈」全市场筛选，并在状态栏说明口径。
     */
    private fun runThemeScreening(strategy: ScreenStrategy) {
        runOnUiThread { binding.screenStatus.text = "正在评估近 30 日热门题材（共识 · 活跃度 · 话题度）…" }
        val uni: ThemeHotApi.Universe? = try {
            ThemeHotApi.buildUniverse(applicationContext, 6)
        } catch (e: Exception) {
            null
        }

        runOnUiThread { binding.screenStatus.text = "正在获取全市场行情快照…" }
        var all: List<ScreenStock> = emptyList()
        var srcLabel = "东方财富"
        try {
            all = fetchEastmoney()
        } catch (e: Exception) {
            all = emptyList()
        }
        if (all.isEmpty()) {
            runOnUiThread { binding.screenStatus.text = "东财快照暂不可用，切换腾讯源重试…" }
            try {
                all = fetchTencent()
                srcLabel = "腾讯"
            } catch (e: Exception) {
                all = emptyList()
            }
        }
        if (all.isEmpty()) {
            runOnUiThread {
                binding.screenStatus.text = "行情快照暂不可用，请稍后重试"
                binding.btnRunScreen.isEnabled = true
                running = false
            }
            return
        }

        all = enrichWithZhitu(all)

        // 题材成分股 → 行情快照对齐（题材榜暂不可用时退化为全市场，只按中小市值 + 资金博弈筛选）
        val themeByCode = uni?.themeByCode ?: emptyMap()
        val themeHeat = uni?.themeHeat ?: emptyMap()
        val universe: List<ScreenStock> = if (themeByCode.isEmpty()) {
            all
        } else {
            all.filter { themeByCode.containsKey(ThemeHotApi.normalize(it.code)) }
        }

        val filtered = Screening.applyFilters(universe, strategy)
        val scored = Screening.score(filtered, strategy, Prefs.riskWeight(this).toDouble(), Prefs.costWeight(this).toDouble())

        // 题材热度分：直接用题材综合分（共识 45% + 活跃 30% + 话题 25%），个股分 × 0.78 + 热度 × 0.22
        val combined = scored.map { (st, factorScore, parts) ->
            val themeName = themeByCode[ThemeHotApi.normalize(st.code)] ?: ""
            val heat = themeHeat[themeName] ?: 40.0
            Triple(st, factorScore * 0.78 + heat * 0.22, parts)
        }.sortedByDescending { it.second }.take(30)

        val signalMap = HashMap<String, String>()
        for ((st, sc, _) in combined) signalMap[st.code] = if (sc >= 80) "强烈买入" else "买入"

        Prefs.saveScreenHistory(
            this,
            ScreenHistory(
                time = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date()),
                strategy = strategy.name,
                source = "热门题材+$srcLabel",
                total = universe.size,
                matched = filtered.size,
                stocks = combined.take(30).map { ScreenHistoryStock(it.first.code, it.first.name, it.second) }
            )
        )

        val themeText = uni?.themes?.take(3)?.joinToString(" · ") { it.name }.orEmpty()
        val themeCount = uni?.themes?.size ?: 0
        val topicNote = uni?.topicNote.orEmpty()
        val topicUnavailable = uni == null
        runOnUiThread {
            binding.btnRunScreen.isEnabled = true
            running = false
            val head = when {
                topicUnavailable && combined.isEmpty() ->
                    "题材取数暂不可用 → 按中小市值 + 资金博弈筛选：暂无符合条件的标的"
                topicUnavailable ->
                    "题材取数暂不可用 → 按中小市值 + 资金博弈筛选：${universe.size} 只 → 显示前 ${combined.size}"
                combined.isEmpty() ->
                    "近30日热门题材 $themeCount 个（$themeText）→ 成分股 ${universe.size} 只 → 暂无符合条件的标的"
                else ->
                    "近30日热门题材 $themeCount 个（$themeText）→ 成分股 ${universe.size} 只 → 符合条件 ${filtered.size} 只 → 显示前 ${combined.size}"
            }
            binding.screenStatus.text = if (topicUnavailable) {
                head
            } else {
                "$head\n口径：30日共识 45% · 活跃 30% · 话题 25%（$topicNote）"
            }
            resultItems = combined
            resultNews = emptyMap()
            resultSignals = signalMap
            applyFilter()
        }
    }

    /**
     * v2.5.0 新闻利好选股引擎：
     * 全市场快照 → 预筛+评分 Top60 → 逐只检索新闻 → 关键词情绪打分 →
     * 只保留利好/强利好（情绪分>0），按情绪分排序；结果行显示新闻情绪标签
     */
    private fun runNewsScreening(strategy: ScreenStrategy) {
        if (!NewsApi.hasAnySource(this)) {
            runOnUiThread {
                binding.btnRunScreen.isEnabled = true
                running = false
                binding.screenStatus.text = "未配置新闻检索 API，请在 设置 → 新闻检索 API 中填写（如 Bocha/Tavily）"
                Toast.makeText(this, "未配置新闻检索 API", Toast.LENGTH_LONG).show()
            }
            return
        }
        val chosen = Prefs.screenSource(this)
        var source = when (chosen) {
            "eastmoney" -> "东方财富"; "tushare" -> "Tushare"; "tickflow" -> "TickFlow"
            "tencent" -> "腾讯"; "miaoxiang" -> "MiaoXiang"; "futu" -> "Futu"
            else -> "自动"
        }
        if (chosen == "miaoxiang" || chosen == "futu") {
            runOnUiThread {
                binding.screenStatus.text = "「$source」暂未接入实时选股接口，已回退自动（腾讯→东财→Tushare→TickFlow）"
                Toast.makeText(this, "$source 暂未接入选股，已回退自动", Toast.LENGTH_LONG).show()
            }
        }
        var all: List<ScreenStock>
        try {
            all = when (chosen) {
                "eastmoney" -> fetchEastmoney()
                "tushare" -> fetchTushare()
                "tickflow" -> fetchTickflow(strategy)
                "tencent" -> {
                    val (list, label) = fetchTencentWithFallback(strategy)
                    source = label
                    list
                }
                else -> {
                    // v2.6.0 自动：所有源按序尝试，腾讯优先
                    val (list, label) = fetchAuto(strategy)
                    source = label
                    list
                }
            }
        } catch (e: Exception) {
            AppLog.record(this, source, "选股失败", failMessage(e))
            runOnUiThread {
                val msg = failMessage(e)
                binding.screenStatus.text = "获取失败：$msg"
                Toast.makeText(this, "获取失败：$msg", Toast.LENGTH_LONG).show()
                running = false
                binding.btnRunScreen.isEnabled = true
            }
            return
        }

        all = enrichWithZhitu(all)

        val filtered = Screening.applyFilters(all, strategy)
        val preCand = Screening.score(filtered, strategy, Prefs.riskWeight(this).toDouble(), Prefs.costWeight(this).toDouble()).take(60)
        if (preCand.isEmpty()) {
            runOnUiThread {
                binding.screenStatus.text = "全市场 ${all.size} 只（$source），预筛后无候选"
                binding.btnRunScreen.isEnabled = true
                running = false
            }
            return
        }

        val executor = java.util.concurrent.Executors.newFixedThreadPool(screenConcurrency)
        var failCount = 0
        try {
            val futures = preCand.map { (st, score, parts) ->
                executor.submit<Pair<Triple<ScreenStock, Double, Map<String, Double>>, Int>> {
                    val sc = try {
                        val news = NewsApi.search(this, "${st.name} ${st.code} 股票")
                        NewsSentiment.score(news).score
                    } catch (e: Exception) {
                        0
                    }
                    Triple(st, score, parts) to sc
                }
            }
            val newsList = mutableListOf<Pair<Triple<ScreenStock, Double, Map<String, Double>>, Int>>()
            val newsMap = HashMap<String, String>()
            futures.forEachIndexed { i, f ->
                try {
                    val (item, sc) = f.get()
                    if (sc > 0) {
                        newsList.add(item to sc)
                        newsMap[item.first.code] =
                            if (sc >= 3) "新闻情绪：强利好(+$sc)" else "新闻情绪：利好(+$sc)"
                    }
                } catch (e: Exception) {
                    failCount++
                }
                val done = i + 1
                runOnUiThread { binding.screenStatus.text = "新闻情绪分析 $done/${futures.size}…" }
            }
            val scored = newsList
                .sortedByDescending { it.second }
                .take(60)
                .map { it.first }

            Prefs.saveScreenHistory(
                this,
                ScreenHistory(
                    time = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date()),
                    strategy = strategy.name,
                    source = source,
                    total = all.size,
                    matched = scored.size,
                    stocks = scored.take(30).map { ScreenHistoryStock(it.first.code, it.first.name, it.second) }
                )
            )

            // v2.6.3：新闻利好选股同样用快照信号（与详情页一致），工作线程批量生成，
            // 腾讯日K失败自动回退 TickFlow 批量日K；所有策略信号筛选生效
            val signalMap = if (scored.isNotEmpty()) buildSnapshotSignals(scored) else HashMap<String, String>()

            val failHint = if (failCount > 0) "，检索失败 $failCount 只" else ""
            runOnUiThread {
                binding.btnRunScreen.isEnabled = true
                running = false
                binding.screenStatus.text =
                    "全市场 ${all.size} 只（$source）→ 预筛 ${filtered.size} 只 → 新闻利好 ${scored.size} 只$failHint"
                resultItems = scored
                resultNews = newsMap
                resultSignals = signalMap
                applyFilter()
            }
        } finally {
            executor.shutdown()
            try { executor.awaitTermination(30, java.util.concurrent.TimeUnit.SECONDS) } catch (_: Exception) { }
        }
    }

    /**
     * 单只短线信号：拉日K → 快照分析 → 仅 BUY/STRONG_BUY 返回快照分，其余返回 0（剔除）
     */
    /**
     * v2.6.3：批量生成快照信号（与详情页"操作信号"完全同源）。
     * 6 线程并发，每只股票内部按 腾讯主域 → 腾讯备用域 → 东方财富 三级回退拉日K。
     * 返回 Map<code, 中文信号>，单只失败跳过（该股无信号徽标）。
     */
    private fun buildSnapshotSignals(scored: List<Triple<ScreenStock, Double, Map<String, Double>>>): Map<String, String> {
        val signalMap = HashMap<String, String>()
        if (scored.isEmpty()) return signalMap

        val exec = java.util.concurrent.Executors.newFixedThreadPool(screenConcurrency)
        try {
            val futures = scored.map { (st, _, _) ->
                exec.submit<Pair<ScreenStock, String?>> { st to analyzeSnapshotSignal(st) }
            }
            futures.forEachIndexed { i, f ->
                try {
                    val (st, sig) = f.get()
                    if (!sig.isNullOrBlank()) signalMap[st.code] = sig
                } catch (e: Exception) { /* 单只失败跳过（该股无信号徽标） */ }
                val done = i + 1
                runOnUiThread { binding.screenStatus.text = "快照信号分析 $done/${futures.size}…" }
            }
        } finally {
            exec.shutdown()
            try { exec.awaitTermination(30, java.util.concurrent.TimeUnit.SECONDS) } catch (_: Exception) { }
        }
        return signalMap
    }

    /**
     * v2.6.3：拉日K做快照分析，返回与详情页"操作信号"完全同源的中文信号
     * （强烈买入/买入/观望/卖出/强烈卖出）；失败返回 null（该股不显示信号徽标）
     */
    private fun analyzeSnapshotSignal(st: ScreenStock): String? {
        return try {
            val bars = fetchSnapshotKline(st.code)
            val r = Analyzer.analyze(bars, st.code)
            Analyzer.SIGNAL_ZH[r.buySignal] ?: r.buySignal
        } catch (e: Exception) { null }
    }

    /** v2.6.3：快照日K回退链：腾讯主域 → 腾讯备用域 → 新浪（东财接口在部分网络不可达已剔除）；v2.12.35 会话内内存缓存 */
    private fun fetchSnapshotKline(code: String): List<KLineBar> {
        SnapshotCache.getKline(this, code)?.let { return it }
        val bars = try {
            TencentApi.fetchDailyKline(code, 120)
        } catch (e: Exception) {
            try {
                TencentApi.fetchDailyKlineAlt(code, 120)
            } catch (e2: Exception) {
                try {
                    EastmoneyApi.fetchDailyKline(code, 120)
                } catch (e3: Exception) {
                    SinaApi.fetchDailyKline(code, 120)
                }
            }
        }
        SnapshotCache.putKline(this, code, bars)
        return bars
    }

    /** 快照信号评估结果：score 为 0~100 综合分；valid=false 表示日K拉取失败/数据不足，score 按中性 50 兜底；buy 为是否买入信号；ratio 为放量策略的 40 日量比 */
    private data class SignalEval(val score: Double, val valid: Boolean, val buy: Boolean, val ratio: Double = 0.0)

    /**
     * 单只短线信号：拉日K → 快照分析。混合策略不再以买入信号作硬门槛，综合分直接参与
     * 因子/信号混合排序；日K失败或数据不足按中性 50 兜底，不据此剔除。
     */
    private fun analyzeShortSignal(st: ScreenStock): SignalEval {
        return try {
            val bars = fetchSnapshotKline(st.code)
            val r = Analyzer.analyze(bars, st.code)
            val buy = r.buySignal == "BUY" || r.buySignal == "STRONG_BUY"
            SignalEval(r.signalScore.toDouble(), true, buy)
        } catch (e: Exception) {
            SignalEval(50.0, false, false)
        }
    }

    /**
     * v2.12.73 「3倍放量」日K复核：
     * 当日成交量 ≥ 前 40 个交易日平均成交量的 3 倍；排除封跌停、一字板。
     * 返回 null 表示未通过（剔除）；通过时 score 取快照综合分参与评分排序，ratio 承载 40 日量比供分项展示。
     * 数据不足或拉取失败返回 null（不据此兜底放行）。
     */
    private fun analyzeVolumeBreakout(st: ScreenStock): SignalEval? {
        return try {
            val bars = fetchSnapshotKline(st.code)
            if (bars.size < 41) return null
            val last = bars.last()
            val prev40 = bars.subList(bars.size - 41, bars.size - 1)
            val avgVol = prev40.map { it.volume }.average()
            if (avgVol <= 0.0 || last.volume <= 0L) return null
            val volRatio40 = last.volume / avgVol
            if (volRatio40 < 3.0) return null

            val prevClose = bars[bars.size - 2].close
            val limit = MarketGuard.limitPct(st.code)
            if (prevClose > 0.0) {
                val chg = (last.close / prevClose - 1) * 100
                // 排除封跌停
                if (chg <= -(limit - 0.3)) return null
                // 排除一字板：振幅极小且贴涨停/跌停板
                val amp = if (last.close > 0.0) (last.high - last.low) / last.close * 100 else 100.0
                if (amp <= 0.5 && (chg >= limit - 1.0 || chg <= -(limit - 1.0))) return null
            }
            val r = Analyzer.analyze(bars, st.code)
            SignalEval(r.signalScore.toDouble(), true, true, volRatio40)
        } catch (e: Exception) {
            null
        }
    }

    /**
     * v2.12.84 「布林突破·MA60多头」日K复核：按 [BollMa60Rule] 复刻通达信公式硬条件。
     * 返回 null 表示未通过 / 数据不足 / 拉取失败（剔除，不兜底放行）；通过时 score 取快照综合分参与排序。
     */
    private fun analyzeBollMa60Breakout(st: ScreenStock): SignalEval? {
        return try {
            val bars = fetchSnapshotKline(st.code)
            val verdict = BollMa60Rule.evaluate(bars) ?: return null
            if (!verdict.passed) return null
            val r = Analyzer.analyze(bars, st.code)
            SignalEval(r.signalScore.toDouble(), true, true)
        } catch (e: Exception) {
            null
        }
    }

    /**
     * v2.12.85 源码公式日K复核：用 [FormulaEngine] 执行用户粘贴的通达信选股公式。
     * 返回 null 表示未通过 / 数据不足 / 运行失败（剔除，不兜底放行）；通过时 score 取快照综合分参与排序。
     */
    private fun analyzeFormulaStrategy(st: ScreenStock, source: String): SignalEval? {
        return try {
            val bars = fetchSnapshotKline(st.code)
            if (bars.size < 2) {
                formulaDiagFail++
                AppLog.record(this, "公式", "数据不足", "${st.code} bars=${bars.size}")
                return null
            }
            val passed = FormulaEngine.evaluate(bars, source)
            if (passed != true) return null
            val r = Analyzer.analyze(bars, st.code)
            SignalEval(r.signalScore.toDouble(), true, true)
        } catch (e: Exception) {
            formulaDiagFail++
            AppLog.record(this, "公式", "异常", "${st.code} ${e.message ?: "未知"}")
            null
        }
    }

    /** 缓存命中时的状态栏标注 */
    private fun cacheHint(): String = if (snapshotFromCache) "（近5分钟缓存）" else ""

    /** v2.12.35：快照按源 + 交易日短时缓存（C2）；命中复用，未命中拉取后回写 */
    private fun cachedSnapshot(source: String, block: () -> List<ScreenStock>): List<ScreenStock> {
        SnapshotCache.getSnapshot(this, source)?.let {
            snapshotFromCache = true
            return it
        }
        val list = block()
        if (list.isNotEmpty()) SnapshotCache.putSnapshot(this, source, list)
        snapshotFromCache = false
        return list
    }

    private fun fetchEastmoney(): List<ScreenStock> = cachedSnapshot("eastmoney") {
        EastmoneyApi.fetchAllStocks { done, total ->
            runOnUiThread {
                binding.screenStatus.text = "获取市场数据 $done/$total…"
            }
        }
    }

    private fun fetchTushare(): List<ScreenStock> {
        val token = Prefs.tushareToken(this)
        if (token.isBlank()) throw RuntimeException("未配置 Tushare Token（设置 → Tushare Token）")
        return cachedSnapshot("tushare") {
            TushareApi.fetchAllStocks(this, token) { done, total ->
                runOnUiThread {
                    binding.screenStatus.text = "获取 Tushare 数据 $done/$total…"
                }
            }
        }
    }

    /**
     * 腾讯自选股选股（v2.3.0，免费，无需 Key）：rank 接口翻页拉全市场，字段全就绪
     */
    private fun fetchTencent(): List<ScreenStock> = cachedSnapshot("tencent") {
        TencentScreenApi.fetchAllStocks { done, total ->
            runOnUiThread { binding.screenStatus.text = "获取腾讯数据 $done/$total…" }
        }.first
    }

    /** 腾讯快照视为完整的最小只数：低于该值判定翻页断流/被限流，触发跨源补页 */
    private val tencentMinComplete = 3000

    private fun sourceLabel(id: String): String = when (id) {
        "eastmoney" -> "东方财富"; "tushare" -> "Tushare"; "tickflow" -> "TickFlow"
        "tencent" -> "腾讯"; "miaoxiang" -> "MiaoXiang"; "futu" -> "Futu"; else -> "自动"
    }

    /**
     * v2.12.39 腾讯快照 + 断流补页：腾讯翻页完整且数量达标则直接用；否则按
     * 东财 → Tushare → TickFlow 拉兜底源，按代码合并补缺（腾讯已有记录优先）。
     * 返回(快照列表, 来源标注)。
     */
    private fun fetchTencentWithFallback(strategy: ScreenStrategy): Pair<List<ScreenStock>, String> {
        var tencentComplete = false
        val primary = cachedSnapshot("tencent") {
            val (list, complete) = TencentScreenApi.fetchAllStocks { done, total ->
                runOnUiThread { binding.screenStatus.text = "获取腾讯数据 $done/$total…" }
            }
            tencentComplete = complete
            list
        }
        if (primary.isNotEmpty() && tencentComplete && primary.size >= tencentMinComplete) {
            return Pair(primary, "腾讯")
        }

        runOnUiThread {
            binding.screenStatus.text = "腾讯数据不完整（${primary.size} 只），切换其他源补齐…"
        }
        val fallbacks = listOf(
            "eastmoney" to { fetchEastmoney() },
            "tushare" to { fetchTushare() },
            "tickflow" to { fetchTickflow(strategy) }
        )
        val merged = primary.toMutableList()
        val seen = primary.map { it.code }.toHashSet()
        var used = "腾讯"
        for ((id, block) in fallbacks) {
            try {
                val extra = block()
                if (extra.isEmpty()) continue
                for (st in extra) {
                    if (seen.add(st.code)) merged.add(st)
                }
                used = "腾讯+${sourceLabel(id)}"
                if (merged.size >= tencentMinComplete) break
            } catch (e: Exception) {
                AppLog.record(this, sourceLabel(id), "补页失败", failMessage(e))
            }
        }
        return Pair(merged, used)
    }

    /**
     * TickFlow 选股（v2.2.0 接入）：
     * 全市场实时行情 + 股本/财务分批 → 粗筛候选（量比暂不判断）→
     * 候选 klines 补算真实量比与 60 日动量 → 返回增强后的候选集
     */
    private fun fetchTickflow(strategy: ScreenStrategy): List<ScreenStock> {
        val key = Prefs.tickflowKey(this)
        if (key.isBlank()) throw RuntimeException("未配置 TickFlow API Key（设置 → TickFlow API Key）")
        return cachedSnapshot("tickflow") {
            val full = TickFlowApi.fetchAllStocks(key) { done, total ->
                runOnUiThread { binding.screenStatus.text = "获取 TickFlow 数据 $done/$total…" }
            }
            // 粗筛：量比暂不判断（真实量比需候选补算），并限制候选规模
            val pre = Screening.applyFilters(full, strategy.copy(vrMin = null, vrMax = null)).take(600)
            if (pre.isEmpty()) return@cachedSnapshot emptyList()
            TickFlowApi.enrichMomentum(key, pre) { done, total ->
                runOnUiThread { binding.screenStatus.text = "TickFlow 补算量比/动量 $done/$total…" }
            }
        }
    }

    /**
     * v2.12.40：配置了智兔数服 Token 时，用沪深股通成分快照为已取到的主链结果保守补缺字段
     * （只补主链缺失/为 0 的 PE/PB/市值/换手/量比/60日涨跌等，不用 0 冲掉已有值）；
     * 未配置 Token 或拉取失败时原样返回主链，不阻断选股。
     */
    private fun enrichWithZhitu(all: List<ScreenStock>): List<ScreenStock> {
        val token = Prefs.zhituToken(this)
        if (token.isBlank()) return all
        return try {
            ZhituApi.enrich(token, all)
        } catch (e: Exception) {
            AppLog.record(this, "智兔数服", "成分快照补缺失败", failMessage(e))
            all
        }
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }
}
