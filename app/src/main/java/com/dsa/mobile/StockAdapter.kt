package com.dsa.mobile

import android.graphics.Typeface
import android.text.Spannable
import android.text.SpannableString
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.dsa.mobile.databinding.ItemStockBinding

/**
 * 自选股列表适配器
 * v2.12.104：底部「量比 / 换手」同行最右侧补支撑位与压力位（由 WatchlistFragment 算好塞进 levels）
 */
class StockAdapter(
    private val items: MutableList<Pair<String, Quote?>>,
    private val levels: MutableMap<String, PriceLevels.Levels>,
    private val onClick: (String) -> Unit,
    private val onLongClick: (String) -> Unit
) : RecyclerView.Adapter<StockAdapter.Holder>() {

    class Holder(val binding: ItemStockBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(ItemStockBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val (code, q) = items[position]
        val b = holder.binding
        b.tvCode.text = code
        if (q == null) {
            b.tvName.text = "加载中…"
            b.tvPrice.text = "--"
            b.tvChange.text = "--"
            b.tvExtra.text = ""
            b.tvScore.text = ""
            b.tvLevels.text = ""
        } else {
            b.tvName.text = q.name + boardSuffix(code)
            b.tvPrice.text = String.format("%.2f", q.price)
            val color = if (q.changePct >= 0) 0xFFE53935.toInt() else 0xFF43A047.toInt()
            b.tvChange.text = String.format("%+.2f%%", q.changePct)
            b.tvChange.setTextColor(color)
            b.tvPrice.setTextColor(color)
            b.tvExtra.text = "量比 ${String.format("%.2f", q.volumeRatio)}  换手 ${String.format("%.2f", q.turnover)}%"
            b.tvScore.text = ""
            b.tvLevels.text = levelsText(levels[code])
        }
        b.root.setOnClickListener { onClick(code) }
        b.root.setOnLongClickListener { onLongClick(code); true }
        ThemeManager.applyTagAlpha(b.root, b.root.context)
        ThemeManager.applyTagAlpha(b.tvChange, b.root.context)
    }

    /** 支撑绿、压力红，标签跟随次级文字色；没有数据时留空 */
    private fun levelsText(lv: PriceLevels.Levels?): CharSequence {
        if (lv == null) return ""
        val support = String.format("%.2f", lv.support)
        val resistance = String.format("%.2f", lv.resistance)
        val text = "支撑 $support  压力 $resistance"
        val s = SpannableString(text)
        val ss = text.indexOf(support)
        val rs = text.indexOf(resistance)
        if (ss >= 0) {
            s.setSpan(ForegroundColorSpan(0xFF43A047.toInt()), ss, ss + support.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            s.setSpan(StyleSpan(Typeface.BOLD), ss, ss + support.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        if (rs >= 0) {
            s.setSpan(ForegroundColorSpan(0xFFE53935.toInt()), rs, rs + resistance.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            s.setSpan(StyleSpan(Typeface.BOLD), rs, rs + resistance.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return s
    }
}
