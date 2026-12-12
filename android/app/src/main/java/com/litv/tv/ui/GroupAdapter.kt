package com.litv.tv.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.litv.tv.R

/**
 * 左栏的频道分组。
 *
 * 第一项固定是「全部」，其余按后端返回的分组顺序。
 */
class GroupAdapter : RecyclerView.Adapter<GroupAdapter.VH>() {

    data class Row(val name: String, val count: Int)

    private val items = ArrayList<Row>()
    private var selected = 0

    /**
     * 源列专用：选中态用「半透明青底 + 细青边」，不跟分组列抢同一个实底。
     *
     * 四列模式下两列各有一个选中项，都用亮蓝实底时屏幕上两个大色块，
     * 看不出哪个是源、哪个是分组（真机截图反馈）。
     */
    var subtleSelected: Boolean = false
        set(value) {
            field = value
            notifyDataSetChanged()
        }

    var onPick: ((String?) -> Unit)? = null

    fun submit(rows: List<Row>, selectedName: String?) {
        items.clear()
        items.addAll(rows)
        selected = items.indexOfFirst { it.name == (selectedName ?: "全部") }.coerceAtLeast(0)
        notifyDataSetChanged()
    }

    fun selectedPosition(): Int = selected

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(LayoutInflater.from(parent.context).inflate(R.layout.item_group, parent, false))

    override fun onBindViewHolder(holder: VH, position: Int) {
        val row = items[position]
        holder.itemView.setBackgroundResource(
            if (subtleSelected) R.drawable.bg_source_item else R.drawable.bg_focusable
        )
        holder.name.text = row.name
        holder.count.text = if (row.count > 0) row.count.toString() else ""
        // 选中 = 实底（bg_focusable 的 state_selected），焦点 = 描边。
        // 以前只有文字变色、没有背景，而焦点描边又是另一套，读者分不清
        // 「我现在在哪」和「我选了哪个」——两个看起来都像"高亮"。
        holder.itemView.isSelected = position == selected
        holder.name.setTextColor(
            holder.itemView.context.getColor(
                if (position == selected) R.color.accent else R.color.text_primary
            )
        )
        holder.itemView.setOnClickListener {
            val prev = selected
            selected = position
            // 只刷这两项：notifyDataSetChanged 会重建整表，焦点被丢给第一个可聚焦项
            // （也就是「全部」）——这就是"选其他分类焦点跑回全部"。
            if (prev != position) {
                if (prev in items.indices) notifyItemChanged(prev)
                notifyItemChanged(position)
            }
            onPick?.invoke(if (row.name == "全部") null else row.name)
        }
        holder.itemView.setOnFocusChangeListener { v, hasFocus ->
            v.animate().scaleX(if (hasFocus) 1.02f else 1f)
                .scaleY(if (hasFocus) 1.02f else 1f)
                .setDuration(100).start()
        }
    }

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val name: TextView = v.findViewById(R.id.name)
        val count: TextView = v.findViewById(R.id.count)
    }

    /** 源列表用：名称 -> 源 id（「全部源」返回 0） */
    private var srcIds: Map<String, Long> = emptyMap()

    fun submitSources(rows: List<Row>, ids: Map<String, Long>, selectedName: String?) {
        srcIds = ids
        submit(rows, selectedName)
    }

    fun sourceIdOf(name: String?): Long {
        if (name == null || name == "全部源") return 0L
        return srcIds[name] ?: 0L
    }
}
