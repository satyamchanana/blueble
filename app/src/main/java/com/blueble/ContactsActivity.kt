package com.blueble

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.LinearLayoutManager
import com.blueble.databinding.ActivityContactsBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar

class ContactsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityContactsBinding
    private lateinit var prefs: PeerPrefs
    private lateinit var adapter: ContactAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityContactsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContacts) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        prefs = PeerPrefs(this)
        val initial = prefs.getContacts()

        adapter = ContactAdapter(
            contacts = initial,
            onClick = { contact ->
                val intent = Intent(this, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                    putExtra("peerId", contact.contactId)
                    putExtra("peerName", contact.name)
                }
                startActivity(intent)
                finish()
            },
            onDelete = { contact ->
                MaterialAlertDialogBuilder(this)
                    .setTitle("Remove ${contact.name}?")
                    .setMessage("You can always add them back later.")
                    .setPositiveButton("Remove") { _, _ ->
                        refreshList(prefs.removeContact(contact.contactId))
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        )

        binding.rvContacts.layoutManager = LinearLayoutManager(this)
        binding.rvContacts.adapter = adapter
        updateEmptyState(initial)

        binding.btnBack.setOnClickListener { finish() }
        binding.btnAddContact.setOnClickListener { showAddContactDialog() }
        binding.btnShowMyCode.setOnClickListener { showMyCodeDialog() }
    }

    private fun showMyCodeDialog() {
        val code = prefs.localPeerId
        val name = prefs.localName
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            val pad = (24 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad / 2)
        }
        val tvCode = TextView(this).apply {
            text = code
            textSize = 36f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(ContextCompat.getColor(this@ContactsActivity, R.color.blueble_primary))
            gravity = Gravity.CENTER
        }
        val tvHint = TextView(this).apply {
            text = "Share this code so $name can be added to Saved People."
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(0, (12 * resources.displayMetrics.density).toInt(), 0, 0)
        }
        box.addView(tvCode)
        box.addView(tvHint)

        MaterialAlertDialogBuilder(this)
            .setTitle("My BlueBLE Code")
            .setView(box)
            .setPositiveButton("Share") { _, _ ->
                val share = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, "Add me on BlueBLE — Name: $name, Code: $code")
                }
                startActivity(Intent.createChooser(share, "Share phone code"))
            }
            .setNeutralButton("Copy") { _, _ ->
                val cm = getSystemService(ClipboardManager::class.java)
                cm?.setPrimaryClip(ClipData.newPlainText("BlueBLE Code", code))
                Snackbar.make(binding.root, "Copied $code", Snackbar.LENGTH_SHORT).show()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showAddContactDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (22 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
        }
        val etName = EditText(this).apply {
            hint = "Name (e.g. Grandma, Mom)"
            setSingleLine()
        }
        val etId = EditText(this).apply {
            hint = "Their phone code (e.g. UT-1A2B)"
            setSingleLine()
        }
        container.addView(etName)
        container.addView(etId)

        MaterialAlertDialogBuilder(this)
            .setTitle("Add Person")
            .setMessage("Find their phone code inside Settings on their phone.")
            .setView(container)
            .setPositiveButton("Save") { _, _ ->
                val name = etName.text.toString().trim()
                val id = etId.text.toString().trim().uppercase()
                if (name.isNotEmpty() && id.isNotEmpty()) {
                    refreshList(prefs.addContact(Contact(name, id)))
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun refreshList(updated: List<Contact>) {
        adapter.submitList(updated)
        updateEmptyState(updated)
    }

    private fun updateEmptyState(list: List<Contact>) {
        binding.tvEmpty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
    }
}
