package com.blueble

import android.content.Context
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom

class PeerPrefs(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(
        UTConstants.PREFS_NAME,
        Context.MODE_PRIVATE
    )

    var localPeerId: String
        get() {
            val saved = prefs.getString(KEY_PEER_ID, null)
            if (!saved.isNullOrBlank()) return saved
            val generated = generatePeerId()
            prefs.edit().putString(KEY_PEER_ID, generated).apply()
            return generated
        }
        set(value) {
            val clean = value.trim().uppercase().take(12).ifEmpty { generatePeerId() }
            prefs.edit().putString(KEY_PEER_ID, clean).apply()
        }

    var localName: String
        get() {
            val saved = prefs.getString(KEY_LOCAL_NAME, null)
            if (!saved.isNullOrBlank()) return saved
            val fallback = (Build.MODEL ?: "My Phone").trim().take(18)
            prefs.edit().putString(KEY_LOCAL_NAME, fallback).apply()
            return fallback
        }
        set(value) {
            val clean = value.trim().take(24).ifEmpty { "My Phone" }
            prefs.edit().putString(KEY_LOCAL_NAME, clean).apply()
        }

    var micGain: Float
        get() = prefs.getFloat(KEY_MIC_GAIN, UTConstants.DEFAULT_MIC_GAIN)
            .coerceIn(UTConstants.MIN_MIC_GAIN, UTConstants.MAX_MIC_GAIN)
        set(value) {
            prefs.edit().putFloat(
                KEY_MIC_GAIN,
                value.coerceIn(UTConstants.MIN_MIC_GAIN, UTConstants.MAX_MIC_GAIN)
            ).apply()
        }

    var useBubbleView: Boolean
        get() = prefs.getBoolean(KEY_USE_BUBBLE_VIEW, true)
        set(value) {
            prefs.edit().putBoolean(KEY_USE_BUBBLE_VIEW, value).apply()
        }

    var includeLocationInSos: Boolean
        get() = prefs.getBoolean(KEY_SOS_LOCATION, false)
        set(value) {
            prefs.edit().putBoolean(KEY_SOS_LOCATION, value).apply()
        }

    fun getContacts(): List<Contact> {
        val raw = prefs.getString(KEY_CONTACTS, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val name = obj.optString("name").trim()
                    val id = obj.optString("id").trim()
                    if (name.isNotEmpty() && id.isNotEmpty()) add(Contact(name, id))
                }
            }
        }.getOrDefault(emptyList())
    }

    fun findContactName(peerId: String?): String? {
        if (peerId.isNullOrBlank()) return null
        return getContacts().firstOrNull { it.contactId.equals(peerId, ignoreCase = true) }?.name
    }

    fun saveContacts(contacts: List<Contact>) {
        val arr = JSONArray()
        for (c in contacts) {
            arr.put(
                JSONObject()
                    .put("name", c.name.trim())
                    .put("id", c.contactId.trim().uppercase())
            )
        }
        prefs.edit().putString(KEY_CONTACTS, arr.toString()).apply()
    }

    fun addContact(contact: Contact): List<Contact> {
        val current = getContacts().toMutableList()
        val cleanId = contact.contactId.trim().uppercase()
        current.removeAll { it.contactId.equals(cleanId, ignoreCase = true) }
        current.add(0, Contact(contact.name.trim(), cleanId))
        saveContacts(current)
        return current
    }

    fun removeContact(contactId: String): List<Contact> {
        val current = getContacts().filterNot { it.contactId.equals(contactId, ignoreCase = true) }
        saveContacts(current)
        return current
    }

    private fun generatePeerId(): String {
        val code = SecureRandom().nextInt(0x10000)
        return "UT-%04X".format(code)
    }

    companion object {
        private const val KEY_PEER_ID = "local_peer_id"
        private const val KEY_LOCAL_NAME = "local_name"
        private const val KEY_MIC_GAIN = "mic_gain"
        private const val KEY_USE_BUBBLE_VIEW = "use_bubble_view"
        private const val KEY_SOS_LOCATION = "sos_include_location"
        private const val KEY_CONTACTS = "contacts_json"
    }
}
