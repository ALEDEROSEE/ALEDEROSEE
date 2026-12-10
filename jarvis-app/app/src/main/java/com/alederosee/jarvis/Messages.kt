package com.alederosee.jarvis

import android.app.Notification
import android.app.Person
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Parcelable
import android.provider.Settings
import android.service.notification.StatusBarNotification
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Un mensaje que llegó como notificación (WhatsApp, Gmail, Telegram…). */
data class Mensaje(val app: String, val pkg: String, val title: String, val text: String, val time: Long)

/** Guarda los mensajes en un archivo privado de la app (nunca salen del teléfono sin tu clave de IA). */
object MessageStore {
    private const val FILE = "mensajes.json"
    private const val KEEP_MS = 36L * 60 * 60 * 1000
    private val lock = Any()

    /** Apps de mensajería conocidas y su nombre para decirlo en voz alta. */
    private val APPS = mapOf(
        "com.whatsapp" to "WhatsApp",
        "com.whatsapp.w4b" to "WhatsApp Business",
        "org.telegram.messenger" to "Telegram",
        "org.telegram.messenger.web" to "Telegram",
        "com.instagram.android" to "Instagram",
        "com.facebook.orca" to "Messenger",
        "com.facebook.katana" to "Facebook",
        "com.google.android.gm" to "Gmail",
        "com.microsoft.office.outlook" to "Outlook",
        "com.google.android.apps.messaging" to "Mensajes",
        "com.samsung.android.messaging" to "Mensajes",
        "com.android.mms" to "Mensajes",
        "com.discord" to "Discord",
        "org.thoughtcrime.securesms" to "Signal",
        "com.Slack" to "Slack",
        "com.microsoft.teams" to "Teams",
        "com.google.android.apps.dynamite" to "Google Chat",
        "com.linkedin.android" to "LinkedIn",
        "com.twitter.android" to "X",
        "com.snapchat.android" to "Snapchat",
        "com.zhiliaoapp.musically" to "TikTok",
        "com.google.android.apps.classroom" to "Classroom",
    )

    /**
     * El servicio que lee las notificaciones solo viene en la versión completa: Google Play Protect
     * bloquea instalar desde el navegador cualquier app que lo tenga.
     */
    private const val LISTENER = "com.alederosee.jarvis.MessageListener"

    fun listenerComponent(context: Context): ComponentName = ComponentName(context.packageName, LISTENER)

    /** true en la versión completa (la que puede leer mensajes). */
    fun isSupported(context: Context): Boolean = try {
        @Suppress("DEPRECATION")
        context.packageManager.getServiceInfo(listenerComponent(context), 0)
        true
    } catch (e: PackageManager.NameNotFoundException) {
        false
    }

    fun isListenerEnabled(context: Context): Boolean {
        if (!isSupported(context)) return false
        val flat = Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners")
            ?: return false
        val me = listenerComponent(context)
        return flat.split(":").any { ComponentName.unflattenFromString(it) == me }
    }

    fun record(context: Context, sbn: StatusBarNotification) {
        if (sbn.packageName == context.packageName || sbn.isOngoing) return
        val n = sbn.notification ?: return
        if ((n.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return
        val known = APPS[sbn.packageName]
        val isMessage = n.category == Notification.CATEGORY_MESSAGE || n.category == Notification.CATEGORY_EMAIL
        if (known == null && !isMessage) return

        val extras = n.extras ?: return
        val conversation = extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString()?.trim()
        var title = (conversation ?: extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()).orEmpty().trim()
        var text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty().trim()
        lastMessage(extras)?.let { (sender, body) ->
            if (body.isNotBlank()) {
                text = if (!conversation.isNullOrBlank() && sender.isNotBlank()) "$sender: $body" else body
            }
            if (title.isBlank()) title = sender
        }
        if (title.isBlank() && text.isBlank()) return

        val message = Mensaje(
            app = known ?: appLabel(context, sbn.packageName),
            pkg = sbn.packageName,
            title = title.take(80),
            text = text.replace(Regex("\\s+"), " ").take(300),
            time = sbn.postTime,
        )
        synchronized(lock) {
            val list = load(context)
            if (list.any { it.pkg == message.pkg && it.title == message.title && it.text == message.text }) return
            list += message
            val cutoff = System.currentTimeMillis() - KEEP_MS
            save(context, list.filter { it.time >= cutoff }.takeLast(200))
        }
    }

    /** Último mensaje de una notificación con estilo de chat: (remitente, texto). */
    private fun lastMessage(extras: Bundle): Pair<String, String>? {
        @Suppress("DEPRECATION")
        val messages = extras.getParcelableArray(Notification.EXTRA_MESSAGES) ?: return null
        val last = messages.lastOrNull() as? Bundle ?: return null
        val body = last.getCharSequence("text")?.toString() ?: return null
        var sender = last.getCharSequence("sender")?.toString().orEmpty()
        if (sender.isBlank() && Build.VERSION.SDK_INT >= 28) {
            @Suppress("DEPRECATION")
            val person = last.getParcelable<Parcelable>("sender_person") as? Person
            sender = person?.name?.toString().orEmpty()
        }
        return sender to body
    }

    fun since(context: Context, from: Long): List<Mensaje> =
        load(context).filter { it.time >= from }.sortedBy { it.time }

    /** Borra lo que ya se leyó en el informe. */
    fun prune(context: Context, before: Long) {
        synchronized(lock) {
            save(context, load(context).filter { it.time >= before })
        }
    }

    private fun load(context: Context): MutableList<Mensaje> {
        synchronized(lock) {
            val file = File(context.filesDir, FILE)
            if (!file.exists()) return mutableListOf()
            return try {
                val arr = JSONArray(file.readText())
                MutableList(arr.length()) { i ->
                    val o = arr.getJSONObject(i)
                    Mensaje(o.optString("app"), o.optString("pkg"), o.optString("title"), o.optString("text"), o.optLong("time"))
                }
            } catch (e: Exception) {
                Log.w(TAG, "Archivo de mensajes dañado, lo reinicio", e)
                mutableListOf()
            }
        }
    }

    private fun save(context: Context, list: List<Mensaje>) {
        val arr = JSONArray()
        list.forEach {
            arr.put(
                JSONObject()
                    .put("app", it.app)
                    .put("pkg", it.pkg)
                    .put("title", it.title)
                    .put("text", it.text)
                    .put("time", it.time),
            )
        }
        val tmp = File(context.filesDir, "$FILE.tmp")
        tmp.writeText(arr.toString())
        if (!tmp.renameTo(File(context.filesDir, FILE))) {
            File(context.filesDir, FILE).writeText(arr.toString())
            tmp.delete()
        }
    }

    private fun appLabel(context: Context, pkg: String): String = try {
        val pm = context.packageManager
        @Suppress("DEPRECATION")
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    } catch (e: Exception) {
        pkg.substringAfterLast('.').replaceFirstChar { it.uppercase() }
    }
}
