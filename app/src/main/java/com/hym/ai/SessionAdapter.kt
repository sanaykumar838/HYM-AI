package com.hym.ai

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView

class SessionAdapter(
    private val onSelect: (ChatSession) -> Unit,
    private val onRename: (ChatSession) -> Unit,
    private val onDelete: (ChatSession) -> Unit
) : RecyclerView.Adapter<SessionAdapter.Holder>() {

    private val items = ArrayList<ChatSession>()
    private var activeId: String = ""

    fun submit(list: List<ChatSession>, activeSessionId: String) {
        items.clear()
        items.addAll(list)
        activeId = activeSessionId
        notifyDataSetChanged()
    }

    class Holder(v: View) : RecyclerView.ViewHolder(v) {
        val row: LinearLayout = v.findViewById(R.id.sessionRow)
        val tvTitle: TextView = v.findViewById(R.id.tvSessionTitle)
        val btnRename: TextView = v.findViewById(R.id.btnRenameSession)
        val btnDelete: TextView = v.findViewById(R.id.btnDeleteSession)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_session, parent, false)
        return Holder(v)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(h: Holder, position: Int) {
        val s = items[position]
        val isActive = s.id == activeId
        h.tvTitle.text = s.title
        h.tvTitle.setTextColor(
            ContextCompat.getColor(
                h.itemView.context,
                if (isActive) R.color.neon_cyan else R.color.text_primary
            )
        )
        h.row.setBackgroundResource(if (isActive) R.drawable.bg_glass_plan_card else R.drawable.bg_glass_chip)
        h.row.setOnClickListener { onSelect(s) }
        h.btnRename.setOnClickListener { onRename(s) }
        h.btnDelete.setOnClickListener { onDelete(s) }
    }
}
