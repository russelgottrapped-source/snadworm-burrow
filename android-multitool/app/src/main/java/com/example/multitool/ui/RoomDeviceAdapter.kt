package com.example.multitool.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.example.multitool.R

/** One line in the slide-up list. Cell towers aren't [selectable]: they can't be tracked. */
data class RoomRow(
    val id: String, val title: String, val detail: String,
    val colorRes: Int, val selected: Boolean, val selectable: Boolean
)

class RoomDeviceAdapter(
    private val onPick: (String) -> Unit, private val onMore: (View, String) -> Unit
) : ListAdapter<RoomRow, RoomDeviceAdapter.Holder>(Diff) {

    class Holder(view: View) : RecyclerView.ViewHolder(view) {
        val title: TextView = view.findViewById(R.id.rowTitle)
        val detail: TextView = view.findViewById(R.id.rowDetail)
        val more: View = view.findViewById(R.id.rowMore)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Holder(
        LayoutInflater.from(parent.context).inflate(R.layout.row_room_device, parent, false)
    )

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val row = getItem(position)
        val context = holder.itemView.context
        holder.title.text = if (row.selected) "◉ ${row.title}" else row.title
        holder.title.setTextColor(ContextCompat.getColor(
            context, if (row.selected) R.color.danger else R.color.text_primary))
        holder.detail.text = row.detail
        holder.detail.setTextColor(ContextCompat.getColor(context, row.colorRes))
        holder.more.visibility = if (row.selectable) View.VISIBLE else View.INVISIBLE
        holder.more.setOnClickListener { onMore(it, row.id) }
        holder.itemView.setOnClickListener { onPick(row.id) }
        holder.itemView.isClickable = row.selectable
    }

    private object Diff : DiffUtil.ItemCallback<RoomRow>() {
        override fun areItemsTheSame(a: RoomRow, b: RoomRow) = a.id == b.id
        override fun areContentsTheSame(a: RoomRow, b: RoomRow) = a == b
        override fun getChangePayload(a: RoomRow, b: RoomRow) = Unit   // no flicker on each refresh
    }
}
