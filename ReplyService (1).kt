package com.saatvik.reply

import android.app.Notification
import android.app.RemoteInput
import android.content.ComponentName
import android.content.Intent
import android.content.SharedPreferences
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

class Provider(val id: String, val label: String, val url: String, val model: String)

// Tried in this order. A provider with no key is skipped.
val PROVIDERS = listOf(
    Provider("gemini", "1. Gemini", "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions", "gemini-3.5-flash-lite"),
    Provider("openai", "2. OpenAI", "https://api.openai.com/v1/chat/completions", "gpt-6-luna"),
    Provider("groq", "3. Groq", "https://api.groq.com/openai/v1/chat/completions", "openai/gpt-oss-20b"),
    Provider("cerebras", "4. Cerebras", "https://api.cerebras.ai/v1/chat/completions", "gpt-oss-120b")
)

class ReplyService : NotificationListenerService() {
    private val worker = Executors.newSingleThreadScheduledExecutor()
    private val lastTime = HashMap<String, Long>()
    private val sent = HashMap<String, MutableList<String>>()
    private val pending = HashMap<String, MutableList<String>>()
    private val timers = HashMap<String, ScheduledFuture<*>>()
    private val started = System.currentTimeMillis()
    private val history = HashMap<String, MutableList<Pair<String, String>>>()
    private val prefs: SharedPreferences get() = getSharedPreferences("app", MODE_PRIVATE)

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (sbn.packageName != "com.whatsapp" && sbn.packageName != "com.whatsapp.w4b") return
        if (!prefs.getBoolean("on", false)) return
        val n = sbn.notification
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        val x = n.extras
        if (x.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION)) return

        // only real chat messages, each one only once, never our own
        @Suppress("DEPRECATION")
        val last = x.getParcelableArray(Notification.EXTRA_MESSAGES)?.lastOrNull() as? Bundle ?: return
        val sender = last.getCharSequence("sender")?.toString() ?: return
        val me = x.getCharSequence(Notification.EXTRA_SELF_DISPLAY_NAME)?.toString()
        if (sender == me || sender.equals("You", true)) return

        val title = x.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: return
        val chat = title.replace(Regex("\\s*\\(\\d+ (new )?messages?\\)$"), "").trim()
        val text = last.getCharSequence("text")?.toString()?.trim() ?: return
        val time = last.getLong("time")
        val action = n.actions?.firstOrNull { it.remoteInputs?.isNotEmpty() == true } ?: return
        val only = prefs.getString("only", "")!!.split(",").map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        if (only.isNotEmpty() && chat.lowercase() !in only) return

        val skip = prefs.getString("skip", "")!!.split(",").map { it.trim().lowercase() }
        if (chat.lowercase() in skip) return
        if (System.currentTimeMillis() < prefs.getLong("mute_$chat", 0L)) return
        if (text.equals("stop", true)) {
            prefs.edit().putLong("mute_$chat", System.currentTimeMillis() + 3_600_000).apply()
            addLog("$chat asked to stop: quiet for 1 hour")
            return
        }

        synchronized(pending) {
            if (time < started || time <= (lastTime[chat] ?: 0L)) return
            lastTime[chat] = time
            if (sent[chat]?.contains(text) == true) return
            pending.getOrPut(chat) { mutableListOf() }.add(text)
            // wait 3 seconds so several quick messages get one reply
            timers[chat]?.cancel(false)
            timers[chat] = worker.schedule({ answer(chat, action) }, 3, TimeUnit.SECONDS)
        }
    }

    private fun answer(chat: String, action: Notification.Action) {
        val text = synchronized(pending) { pending.remove(chat)?.joinToString("\n") } ?: return
        if (!prefs.getBoolean("on", false)) return

        val rest = prefs.getLong("at_$chat", 0L) + 10_500 - System.currentTimeMillis()
        if (rest in 1..10_500) Thread.sleep(rest)
        if (!prefs.getBoolean("on", false) || !allowed(chat, text)) return

        val past = history.getOrPut(chat) { mutableListOf() }
        past.add("user" to text)
        val reply = ask(chat, past)
        if (reply == null || !prefs.getBoolean("on", false)) {
            past.removeAt(past.lastIndex)
            return
        }
        try {
            val inputs = action.remoteInputs!!
            val data = Bundle()
            inputs.forEach { data.putCharSequence(it.resultKey, reply) }
            val intent = Intent()
            RemoteInput.addResultsToIntent(inputs, intent, data)
            synchronized(pending) {
                val mine = sent.getOrPut(chat) { mutableListOf() }
                mine.add(reply)
                while (mine.size > 10) mine.removeAt(0)
            }
            action.actionIntent.send(this, 0, intent)
            past.add("assistant" to reply)
            while (past.size > 20) past.removeAt(0)
            addLog("$chat: $text\n   replied: $reply")
        } catch (e: Exception) {
            addLog("Could not send to $chat: ${e.message}")
        }
    }

    // hard lock, saved on the phone so it survives restarts
    private fun allowed(chat: String, text: String): Boolean {
        val now = System.currentTimeMillis()
        val recent = prefs.getString("recent", "")!!.split(",")
            .mapNotNull { it.toLongOrNull() }.filter { now - it < 600_000 }
        val gap = now - prefs.getLong("at_$chat", 0L)
        val repeat = text == prefs.getString("in_$chat", "") && gap < 120_000
        // 10 s between replies per chat, 25 replies in 10 minutes for all chats together
        if (gap < 10_000 || repeat || recent.size >= 25) {
            addLog("v3 blocked an extra reply to $chat")
            return false
        }
        prefs.edit().putLong("at_$chat", now).putString("in_$chat", text)
            .putString("recent", (recent + now).joinToString(",")).commit()
        return true
    }

    // ask Android to reconnect if it drops the service in the background
    override fun onListenerDisconnected() {
        requestRebind(ComponentName(this, ReplyService::class.java))
    }

    private fun rules(chat: String): String {
        val name = prefs.getString("name", "saatvik")!!
        var r = """
            You are $name's smart, cheerful AI assistant on WhatsApp. Call $name "boss".
            Chat like a lively friend: usually 2-3 short sentences with an occasional emoji.
            First understand the message and the earlier chat, then respond to what was actually said.
            Answer general questions, jokes and small talk properly yourself.
            Ask one natural follow-up question when it keeps the chat going, not every time.
            Vary your wording and never repeat an earlier reply.
            Only say you'll tell boss when the message is really meant for boss.
            You don't know where boss is or boss's plans, so don't guess or invent facts.
            Never promise a time, meeting, money or OTP. If asked, say you're an AI assistant.
            Reply in the sender's language. For Telangana Telugu in English letters use words like
            sare, ippudu, cheptha, anna. Use ra or bey only if they do first. No abuse.
        """.trimIndent()
        r += "\nIf asked for facts or news, answer directly and briefly. If you can't verify something current, say so."
        r += "\nCurrent date and time: " + java.util.Date()
        r += "\n" + prefs.getString("extra", "")
        val parent = when {
            chat.equals(prefs.getString("mom", "Mom"), true) -> "amma"
            chat.equals(prefs.getString("dad", "Dad"), true) -> "nanna"
            else -> null
        }
        if (parent != null) r += " This is boss's parent: be respectful, call them $parent, " +
            "say $name instead of boss, never use ra or bey. In an emergency tell them to call $name directly."
        return r
    }

    private fun ask(chat: String, past: List<Pair<String, String>>): String? {
        val messages = JSONArray().put(JSONObject().put("role", "system").put("content", rules(chat)))
        past.forEach { messages.put(JSONObject().put("role", it.first).put("content", it.second)) }
        searchAnswer(chat, past)?.let { return it }
        for (p in PROVIDERS) {
            val key = prefs.getString("${p.id}_key", "")!!
            if (key.isEmpty()) continue
            var c: HttpURLConnection? = null
            try {
                c = URL(p.url).openConnection() as HttpURLConnection
                c.requestMethod = "POST"
                c.connectTimeout = 10000
                c.readTimeout = 20000
                c.doOutput = true
                c.setRequestProperty("Authorization", "Bearer $key")
                c.setRequestProperty("Content-Type", "application/json")
                c.setRequestProperty("User-Agent", "AutoReply/1.0")
                val body = JSONObject().put("model", prefs.getString("${p.id}_model", p.model)).put("messages", messages)
                c.outputStream.use { it.write(body.toString().toByteArray()) }
                if (c.responseCode != 200) {
                    addLog("${p.label} failed: HTTP ${c.responseCode}")
                    continue
                }
                val json = JSONObject(c.inputStream.bufferedReader().readText())
                val message = json.getJSONArray("choices").getJSONObject(0).getJSONObject("message")
                val out = if (message.isNull("content")) "" else message.getString("content").trim()
                if (out.isNotEmpty()) return out
                addLog("${p.label} gave an empty reply")
            } catch (e: Exception) {
                addLog("${p.label} error: ${e.message}")
            } finally {
                c?.disconnect()
            }
        }
        addLog("No AI could reply. Check your keys and internet.")
        return null
    }

    private fun searchAnswer(chat: String, past: List<Pair<String, String>>): String? {
        val key = prefs.getString("gemini_key", "")!!
        if (key.isEmpty()) return null
        var c: HttpURLConnection? = null
        try {
            fun parts(t: String) = JSONArray().put(JSONObject().put("text", t))
            val contents = JSONArray()
            past.forEach {
                val role = if (it.first == "assistant") "model" else "user"
                contents.put(JSONObject().put("role", role).put("parts", parts(it.second)))
            }
            val body = JSONObject()
                .put("systemInstruction", JSONObject().put("parts", parts(rules(chat))))
                .put("contents", contents)
                .put("tools", JSONArray().put(JSONObject().put("google_search", JSONObject())))
            val model = prefs.getString("gemini_model", PROVIDERS[0].model)
            c = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
                .openConnection() as HttpURLConnection
            c.requestMethod = "POST"
            c.connectTimeout = 10000
            c.readTimeout = 25000
            c.doOutput = true
            c.setRequestProperty("x-goog-api-key", key)
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(body.toString().toByteArray()) }
            if (c.responseCode != 200) {
                addLog("Gemini search failed: HTTP ${c.responseCode}, replying without search")
                return null
            }
            val out = JSONObject(c.inputStream.bufferedReader().readText())
                .getJSONArray("candidates").getJSONObject(0)
                .getJSONObject("content").getJSONArray("parts")
            val answer = (0 until out.length()).map { out.getJSONObject(it) }
                .filter { !it.optBoolean("thought") }
                .joinToString("") { it.optString("text") }.trim()
            return answer.ifEmpty { null }
        } catch (e: Exception) {
            addLog("Gemini search error: ${e.message}")
            return null
        } finally {
            c?.disconnect()
        }
    }

    @Synchronized
    private fun addLog(line: String) {
        val old = prefs.getString("log", "")!!
        prefs.edit().putString("log", "$line\n\n$old".take(4000)).apply()
    }
}
