package com.example.networktoolkit

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView

class ToolAdapter(
    private val tools: List<MainActivity.Tool>,
    private val onClick: (MainActivity.Tool) -> Unit
) : RecyclerView.Adapter<ToolAdapter.ViewHolder>() {

    class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val name: TextView = view.findViewById(R.id.toolName)
        val description: TextView = view.findViewById(R.id.toolDescription)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_tool, parent, false)
        return ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val tool = tools[position]
        holder.name.text = tool.name
        holder.description.text = tool.description
        holder.itemView.setOnClickListener { onClick(tool) }
    }

    override fun getItemCount() = tools.size
}
