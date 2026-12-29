package com.vyom.agent.ui

import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.vyom.agent.R
import com.vyom.agent.databinding.ItemChatBinding
import com.vyom.agent.model.ChatMessage

class ChatAdapter : RecyclerView.Adapter<ChatAdapter.Holder>() {

    private val items = mutableListOf<ChatMessage>()

    fun add(message: ChatMessage) {
        items.add(message)
        notifyItemInserted(items.size - 1)
    }

    fun clear() {
        items.clear()
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemChatBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return Holder(binding)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = items[position]
        with(holder.binding) {
            bubbleRoot.gravity = if (item.isUser) Gravity.END else Gravity.START
            bubbleCard.setBackgroundResource(
                if (item.isUser) R.drawable.bg_bubble_user else R.drawable.bg_bubble_vyom
            )
            tvMessage.text = item.text
            tvMessage.setTextColor(
                ContextCompat.getColor(
                    root.context,
                    if (item.isError) R.color.vyom_warning else R.color.vyom_text
                )
            )
            if (item.meta.isNotBlank() && !item.isUser) {
                tvMeta.visibility = View.VISIBLE
                tvMeta.text = item.meta
            } else {
                tvMeta.visibility = View.GONE
            }
        }
    }

    override fun getItemCount(): Int = items.size

    class Holder(val binding: ItemChatBinding) : RecyclerView.ViewHolder(binding.root)
}
