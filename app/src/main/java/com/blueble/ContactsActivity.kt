package com.blueble

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import com.blueble.databinding.ActivityContactsBinding

class ContactsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityContactsBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityContactsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val dummyContacts = listOf(
            Contact("Alpha Station", "UT-001"),
            Contact("Bravo Station", "UT-002"),
            Contact("Charlie Station", "UT-003")
        )

        binding.rvContacts.layoutManager = LinearLayoutManager(this)
        binding.rvContacts.adapter = ContactAdapter(dummyContacts) { contact ->
            val intent = Intent(this, DialerActivity::class.java)
            intent.putExtra("peerId", contact.contactId)
            startActivity(intent)
            finish()
        }
    }
}