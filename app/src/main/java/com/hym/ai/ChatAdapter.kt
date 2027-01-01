package com.hym.ai

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView

class ChatAdapter(
    private val onAllow: (ChatMessage) -> Unit,
    private val onCancel: (ChatMessage) -> Unit
) : RecyclerView.Adapter<ChatAdapter.Holder>() {

    private val items = ArrayList<ChatMessage>()

    fun submitList(newItems: List<ChatMessage>) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }

    class Holder(v: View) : RecyclerView.ViewHolder(v) {
        val userContainer: LinearLayout = v.findViewById(R.id.userContainer)
        val tvUserText: TextView = v.findViewById(R.id.tvUserText)
        val aiContainer: LinearLayout = v.findViewById(R.id.aiContainer)
        val tvAiMeta: TextView = v.findViewById(R.id.tvAiMeta)
        val tvAiText: TextView = v.findViewById(R.id.tvAiText)
        val planCard: LinearLayout = v.findViewById(R.id.planCard)
        val tvPlanBadge: TextView = v.findViewById(R.id.tvPlanBadge)
        val tvPlanSteps: TextView = v.findViewById(R.id.tvPlanSteps)
        val planButtonsRow: LinearLayout = v.findViewById(R.id.planButtonsRow)
        val btnAllowPlan: TextView = v.findViewById(R.id.btnAllowPlan)
        val btnCancelPlan: TextView = v.findViewById(R.id.btnCancelPlan)
        val tvPlanStatus: TextView = v.findViewById(R.id.tvPlanStatus)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_chat_message, parent, false)
        return Holder(view)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(h: Holder, position: Int) {
        val msg = items[position]
        if (msg.isUser) {
            h.userContainer.visibility = View.VISIBLE
            h.aiContainer.visibility = View.GONE
            h.tvUserText.text = msg.text
            return
        }

        h.userContainer.visibility = View.GONE
        h.aiContainer.visibility = View.VISIBLE
        h.tvAiMeta.text = msg.meta
        h.tvAiText.text = msg.text

        if (msg.planState == "none" || msg.planSteps.isBlank()) {
            h.planCard.visibility = View.GONE
            return
        }

        h.planCard.visibility = View.VISIBLE
        h.tvPlanSteps.text = msg.planSteps
        h.tvPlanBadge.text = if (msg.isSensitive) "🔒 PERMISSION REQUIRED" else "⚡ ACTION PLAN"

        val ctx = h.itemView.context
        when (msg.planState) {
            "pending" -> {
                h.planButtonsRow.visibility = View.VISIBLE
                h.tvPlanStatus.visibility = View.GONE
                h.btnAllowPlan.setOnClickListener { onAllow(msg) }
                h.btnCancelPlan.setOnClickListener { onCancel(msg) }
            }
            "approved" -> {
                h.planButtonsRow.visibility = View.GONE
                h.tvPlanStatus.visibility = View.VISIBLE
                h.tvPlanStatus.text = "⏳ Running..."
                h.tvPlanStatus.setTextColor(ContextCompat.getColor(ctx, R.color.neon_cyan))
            }
            "done" -> {
                h.planButtonsRow.visibility = View.GONE
                h.tvPlanStatus.visibility = View.VISIBLE
                h.tvPlanStatus.text = "✅ Completed"
                h.tvPlanStatus.setTextColor(ContextCompat.getColor(ctx, R.color.neon_green))
            }
            "cancelled" -> {
                h.planButtonsRow.visibility = View.GONE
                h.tvPlanStatus.visibility = View.VISIBLE
                h.tvPlanStatus.text = "✕ Cancelled"
                h.tvPlanStatus.setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
            }
            else -> {
                h.planButtonsRow.visibility = View.GONE
                h.tvPlanStatus.visibility = View.VISIBLE
                h.tvPlanStatus.text = "⚠️ Stopped / Notice"
                h.tvPlanStatus.setTextColor(ContextCompat.getColor(ctx, R.color.neon_red))
            }
        }
    }
}
