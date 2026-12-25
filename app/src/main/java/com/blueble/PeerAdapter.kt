package com.blueble

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton

class PeerAdapter(
    private val onOpenClick: (DiscoveredPeer) -> Unit,
    private val onCallClick: (DiscoveredPeer) -> Unit
) : RecyclerView.Adapter<PeerAdapter.ViewHolder>() {

    private var peers: List<DiscoveredPeer> = emptyList()
    private var savedContacts: List<Contact> = emptyList()
    private var targetPeerId: String? = null

    class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val avatar: TextView = view.findViewById(R.id.tvPeerAvatar)
        val title: TextView = view.findViewById(R.id.tvPeerTitle)
        val distance: TextView = view.findViewById(R.id.tvPeerDistance)
        val btnCall: MaterialButton = view.findViewById(R.id.btnPeerCall)
    }

    fun submitList(
        items: List<DiscoveredPeer>,
        contacts: List<Contact>,
        preferredPeerId: String?
    ) {
        savedContacts = contacts
        targetPeerId = preferredPeerId?.trim()?.takeIf { it.isNotEmpty() }
        peers = if (targetPeerId != null) {
            items.sortedWith(
                compareByDescending<DiscoveredPeer> {
                    it.peerId?.equals(targetPeerId, ignoreCase = true) == true
                }.thenByDescending { it.rssi }
            )
        } else {
            items
        }
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_peer, parent, false)
        return ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val peer = peers[position]
        val display = peer.displayName(savedContacts)
        val initial = display.firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: "P"
        val isMatch = targetPeerId != null && peer.peerId?.equals(targetPeerId, ignoreCase = true) == true

        holder.avatar.text = initial
        holder.title.text = display
        holder.distance.text = if (isMatch) "${peer.distanceLabel()} • Selected" else peer.distanceLabel()

        val colorRes = when {
            peer.rssi >= -60 -> R.color.blueble_success
            peer.rssi >= -75 -> R.color.blueble_primary
            peer.rssi >= -88 -> R.color.blueble_warn
            else -> R.color.blueble_muted
        }
        holder.distance.setTextColor(ContextCompat.getColor(holder.itemView.context, colorRes))

        holder.itemView.setOnClickListener { onOpenClick(peer) }
        holder.btnCall.setOnClickListener { onCallClick(peer) }
    }

    override fun getItemCount(): Int = peers.size
}
