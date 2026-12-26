package com.mitv.familyhome

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import coil.load

class MessageAdapter(
    private val repository: BoardRepository,
    private val onClick: (FamilyMessage) -> Unit
) : RecyclerView.Adapter<MessageAdapter.MessageViewHolder>() {

    private var items: List<FamilyMessage> = emptyList()

    fun submitList(newItems: List<FamilyMessage>) {
        items = newItems
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): MessageViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_message_card, parent, false)
        return MessageViewHolder(view)
    }

    override fun onBindViewHolder(holder: MessageViewHolder, position: Int) {
        holder.bind(items[position])
    }

    override fun getItemCount(): Int = items.size

    inner class MessageViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val tvPinBadge: TextView = itemView.findViewById(R.id.tvPinBadge)
        private val tvMsgTime: TextView = itemView.findViewById(R.id.tvMsgTime)
        private val tvMsgBody: TextView = itemView.findViewById(R.id.tvMsgBody)
        private val ivMsgThumb: ImageView = itemView.findViewById(R.id.ivMsgThumb)

        init {
            itemView.setOnFocusChangeListener { v, hasFocus ->
                val scale = if (hasFocus) 1.04f else 1.0f
                v.animate().scaleX(scale).scaleY(scale).setDuration(120).start()
            }
        }

        fun bind(msg: FamilyMessage) {
            tvPinBadge.visibility = if (msg.pinned) View.VISIBLE else View.GONE
            tvMsgTime.text = (if (msg.author.isNotBlank()) msg.author + " · " else "") + TimeFormatters.formatIsoShort(msg.createdAt)

            if (msg.text.isNotBlank()) {
                tvMsgBody.visibility = View.VISIBLE
                tvMsgBody.text = msg.text
            } else {
                tvMsgBody.visibility = View.GONE
            }

            val imgUrl = repository.resolveImageUrl(msg.image)
            if (imgUrl.isNotBlank()) {
                ivMsgThumb.visibility = View.VISIBLE
                ivMsgThumb.load(imgUrl, TvSystemHelper.getImageLoader(itemView.context))
            } else {
                ivMsgThumb.visibility = View.GONE
            }

            itemView.setOnClickListener { onClick(msg) }
        }
    }
}
