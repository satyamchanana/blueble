package com.blueble

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView

class PeerAdapter(
    private val onConnectClick: (DiscoveredPeer) -> Unit
) : RecyclerView.Adapter<PeerAdapter.ViewHolder>() {

    private var peers: List<DiscoveredPeer> = emptyList()
    private var targetPeerId: String? = null

    class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val title: TextView = view.findViewById(R.id.tvPeerTitle)
        val subtitle: TextView = view.findViewById(R.id.tvPeerSubtitle)
        val rssi: TextView = view.findViewById(R.id.tvPeerRssi)
        val signal: TextView = view.findViewById(R.id.tvPeerSignal)
    }

    fun submitList(items: List<DiscoveredPeer>, preferredPeerId: String?) {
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
        val isMatch = targetPeerId != null && peer.peerId?.equals(targetPeerId, ignoreCase = true) == true
        val titleText = when {
            peer.peerId != null && isMatch -> "${peer.peerId} (Target)"
            peer.peerId != null -> "${peer.peerId} • ${peer.name}"
            else -> peer.name
        }
        holder.title.text = titleText
        holder.subtitle.text = peer.address
        holder.rssi.text = "${peer.rssi} dBm"
        holder.signal.text = peer.signalLabel()

        val colorRes = when {
            peer.rssi >= -60 -> R.color.blueble_success
            peer.rssi >= -75 -> R.color.blueble_primary
            peer.rssi >= -88 -> R.color.blueble_warn
            else -> R.color.blueble_danger
        }
        holder.rssi.setTextColor(ContextCompat.getColor(holder.itemView.context, colorRes))
        holder.itemView.setOnClickListener { onConnectClick(peer) }
    }

    override fun getItemCount(): Int = peers.size
}
