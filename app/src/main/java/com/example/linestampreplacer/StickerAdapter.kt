package com.example.linestampreplacer

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView

class StickerAdapter(
    private val onToggle: (String) -> Unit,
    private val onLongPress: (String) -> Unit,
    private val bindThumbnail: (StickerFile, ImageView) -> Unit
) : RecyclerView.Adapter<StickerAdapter.ViewHolder>() {

    private var items: List<StickerFile> = emptyList()
    private val selectedPaths = HashSet<String>()

    fun submit(list: List<StickerFile>, selected: Set<String>) {
        items = list
        selectedPaths.clear()
        selectedPaths.addAll(selected)
        notifyDataSetChanged()
    }

    fun displayedItems(): List<StickerFile> = items

    inner class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val thumb: ImageView = view.findViewById(R.id.thumb)
        val fileName: TextView = view.findViewById(R.id.fileName)
        val packName: TextView = view.findViewById(R.id.packName)
        val check: CheckBox = view.findViewById(R.id.check)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_sticker, parent, false)
        return ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val item = items[position]
        holder.fileName.text = item.name.ifEmpty { item.relativePath.substringAfterLast('/') }
        holder.packName.text = item.pack
        holder.check.isChecked = selectedPaths.contains(item.path)
        holder.itemView.isActivated = holder.check.isChecked

        holder.itemView.setOnClickListener { onToggle(item.path) }
        holder.itemView.setOnLongClickListener {
            onLongPress(item.path)
            true
        }

        bindThumbnail(item, holder.thumb)
    }

    override fun getItemCount(): Int = items.size
}
