package com.blueble

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton

class ContactAdapter(
    private var contacts: List<Contact>,
    private val onClick: (Contact) -> Unit,
    private val onDelete: (Contact) -> Unit
) : RecyclerView.Adapter<ContactAdapter.ViewHolder>() {

    class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val avatar: TextView = view.findViewById(R.id.tvAvatar)
        val name: TextView = view.findViewById(R.id.tvName)
        val id: TextView = view.findViewById(R.id.tvId)
        val btnDelete: MaterialButton = view.findViewById(R.id.btnDelete)
    }

    fun submitList(updated: List<Contact>) {
        contacts = updated
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_contact, parent, false)
        return ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val contact = contacts[position]
        holder.avatar.text = contact.name.firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: "P"
        holder.name.text = contact.name
        holder.id.text = "Code: ${contact.contactId}"
        holder.itemView.setOnClickListener { onClick(contact) }
        holder.btnDelete.setOnClickListener { onDelete(contact) }
    }

    override fun getItemCount() = contacts.size
}
