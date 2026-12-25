package com.blueble

import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView

class MessageAdapter : RecyclerView.Adapter<MessageAdapter.ViewHolder>() {

    private var messages: List<ChatMessage> = emptyList()

    class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val row: LinearLayout = view.findViewById(R.id.messageRow)
        val bubble: TextView = view.findViewById(R.id.tvBubble)
    }

    fun submitList(items: List<ChatMessage>) {
        messages = items
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_message, parent, false)
        return ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val msg = messages[position]
        val ctx = holder.itemView.context
        holder.bubble.text = msg.text
        if (msg.incoming) {
            holder.row.gravity = Gravity.START
            holder.bubble.setBackgroundResource(R.drawable.bg_bubble_in)
            holder.bubble.setTextColor(ContextCompat.getColor(ctx, R.color.blueble_bubble_in_text))
        } else {
            holder.row.gravity = Gravity.END
            holder.bubble.setBackgroundResource(R.drawable.bg_bubble_out)
            holder.bubble.setTextColor(ContextCompat.getColor(ctx, R.color.blueble_bubble_out_text))
        }
    }

    override fun getItemCount(): Int = messages.size
}
