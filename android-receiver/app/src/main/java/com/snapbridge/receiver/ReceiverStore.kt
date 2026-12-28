package com.snapbridge.receiver

import android.content.Context
import java.security.SecureRandom
import org.json.JSONArray
import org.json.JSONObject

/** One sender phone or tablet seen by this receiver. */
data class Sender(val id: String, val name: String) {
    val displayName: String
        get() = name.trim().ifEmpty { "Phone" }
}

/**
 * Pairing code, paired tokens and known senders. Saved in SharedPreferences
 * and kept in the same format as the other SnapBridge receivers.
 */
class ReceiverStore(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences("snapbridge_receiver", Context.MODE_PRIVATE)
    private val random = SecureRandom()

    companion object {
        private const val KEY_DEVICE_ID = "receiver_device_id"
        private const val KEY_PAIRING_CODE = "pairing_code"
        private const val KEY_TOKENS = "paired_tokens"
        private const val KEY_SENDERS = "known_senders"
        private const val KEY_SELECTED = "selected_sender_id"
        private const val KEY_AI_AUTO_OPEN = "ai_auto_open"
        private const val KEY_AI_TARGET = "ai_target_package"
        private const val MAX_TOKENS = 32
        private const val MAX_SENDERS = 12
    }

    /** A short stable id for this device, sent in the Bonjour TXT record. */
    val deviceId: String
        get() {
            val saved = prefs.getString(KEY_DEVICE_ID, null).orEmpty()
            if (saved.isNotEmpty()) return saved
            val generated = hex(6)
            prefs.edit().putString(KEY_DEVICE_ID, generated).apply()
            return generated
        }

    /** The 6-digit code shown on the screen. Survives restarts. */
    val pairingCode: String
        @Synchronized get() {
            val saved = prefs.getString(KEY_PAIRING_CODE, null).orEmpty()
            if (saved.length == 6) return saved
            return newPairingCode()
        }

    /** Makes a new 6-digit code. Senders that are already paired keep working. */
    @Synchronized
    fun newPairingCode(): String {
        val value = String.format("%06d", random.nextInt(1_000_000))
        prefs.edit().putString(KEY_PAIRING_CODE, value).apply()
        return value
    }

    /** Returns a new token when the code matches, or null for a wrong code. */
    @Synchronized
    fun pair(candidate: String): String? {
        if (candidate.trim() != pairingCode) return null
        val token = hex(16)
        val tokens = tokensLocked().toMutableList()
        tokens.add(token)
        while (tokens.size > MAX_TOKENS) tokens.removeAt(0)
        val array = JSONArray()
        for (item in tokens) array.put(item)
        prefs.edit().putString(KEY_TOKENS, array.toString()).apply()
        return token
    }

    @Synchronized
    fun isPaired(token: String): Boolean {
        if (token.isEmpty()) return false
        return tokensLocked().contains(token)
    }

    private fun tokensLocked(): List<String> {
        val raw = prefs.getString(KEY_TOKENS, null) ?: return emptyList()
        return try {
            val array = JSONArray(raw)
            val result = ArrayList<String>(array.length())
            for (i in 0 until array.length()) {
                val item = array.optString(i, "")
                if (item.isNotEmpty()) result.add(item)
            }
            result
        } catch (e: Exception) {
            emptyList()
        }
    }

    // MARK: - AI chat auto-open

    /** True when a new photo should open the chosen AI chat app by itself. */
    var aiAutoOpen: Boolean
        @Synchronized get() = prefs.getBoolean(KEY_AI_AUTO_OPEN, true)
        @Synchronized set(value) {
            prefs.edit().putBoolean(KEY_AI_AUTO_OPEN, value).apply()
        }

    /** Package name of the chosen AI chat app. Null means pick the first installed one. */
    val aiTargetPackage: String?
        @Synchronized get() = prefs.getString(KEY_AI_TARGET, null)?.takeIf { it.isNotEmpty() }

    @Synchronized
    fun setAiTargetPackage(packageName: String?) {
        if (packageName.isNullOrBlank()) {
            prefs.edit().remove(KEY_AI_TARGET).apply()
        } else {
            prefs.edit().putString(KEY_AI_TARGET, packageName).apply()
        }
    }

    // MARK: - Senders

    @Synchronized
    fun knownSenders(): List<Sender> {
        val raw = prefs.getString(KEY_SENDERS, null) ?: return emptyList()
        return try {
            val array = JSONArray(raw)
            val result = ArrayList<Sender>(array.length())
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val id = item.optString("id", "")
                if (id.isEmpty()) continue
                result.add(Sender(id, item.optString("name", "")))
            }
            result
        } catch (e: Exception) {
            emptyList()
        }
    }

    val selectedSenderId: String?
        @Synchronized get() = prefs.getString(KEY_SELECTED, null)?.takeIf { it.isNotEmpty() }

    val selectedSenderName: String?
        @Synchronized get() {
            val id = selectedSenderId ?: return null
            return knownSenders().firstOrNull { it.id == id }?.displayName
        }

    @Synchronized
    fun rememberSender(id: String, name: String, selectIfNone: Boolean) {
        if (id.isBlank()) return
        val list = knownSenders().toMutableList()
        list.removeAll { it.id == id }
        list.add(0, Sender(id, name.trim().ifEmpty { "Phone" }))
        while (list.size > MAX_SENDERS) list.removeAt(list.size - 1)
        saveSendersLocked(list)
        if (selectIfNone && selectedSenderId == null) {
            prefs.edit().putString(KEY_SELECTED, id).apply()
        }
    }

    @Synchronized
    fun selectSender(id: String, name: String) {
        if (id.isBlank()) return
        rememberSender(id, name, selectIfNone = false)
        prefs.edit().putString(KEY_SELECTED, id).apply()
    }

    @Synchronized
    fun selectSenderById(id: String?) {
        if (id.isNullOrBlank()) {
            prefs.edit().remove(KEY_SELECTED).apply()
        } else {
            prefs.edit().putString(KEY_SELECTED, id).apply()
        }
    }

    private fun saveSendersLocked(list: List<Sender>) {
        val array = JSONArray()
        for (sender in list) {
            val item = JSONObject()
            item.put("id", sender.id)
            item.put("name", sender.name)
            array.put(item)
        }
        prefs.edit().putString(KEY_SENDERS, array.toString()).apply()
    }

    private fun hex(bytes: Int): String {
        val data = ByteArray(bytes)
        random.nextBytes(data)
        return data.joinToString("") { "%02x".format(it) }
    }
}
