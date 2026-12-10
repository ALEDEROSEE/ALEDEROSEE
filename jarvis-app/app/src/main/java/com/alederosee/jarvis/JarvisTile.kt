package com.alederosee.jarvis

import android.app.Activity
import android.app.PendingIntent
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log

/**
 * El botón de Jarvis en los ajustes rápidos (los que aparecen al deslizar desde arriba): un toque y Jarvis
 * te escucha, sin buscar la app. Si el teléfono está bloqueado, primero pide desbloquearlo.
 */
class JarvisTile : TileService() {

    companion object {
        private const val REQ = 500

        /**
         * Pide al teléfono agregar el botón a los ajustes rápidos (Android 13 en adelante). false si este
         * teléfono no lo permite y hay que agregarlo a mano. [alTerminar] recibe si se agregó (o ya estaba).
         */
        fun pedirAgregar(activity: Activity, alTerminar: (agregado: Boolean) -> Unit): Boolean {
            if (Build.VERSION.SDK_INT < 33) return false
            val sbm = activity.getSystemService(StatusBarManager::class.java) ?: return false
            return try {
                sbm.requestAddTileService(
                    ComponentName(activity, JarvisTile::class.java),
                    activity.getString(R.string.tile_nombre),
                    Icon.createWithResource(activity, R.drawable.ic_mic),
                    activity.mainExecutor,
                ) { resultado ->
                    alTerminar(
                        resultado == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED ||
                            resultado == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED,
                    )
                }
                true
            } catch (e: Exception) {
                Log.w(TAG, "No pude pedir el botón de ajustes rápidos", e)
                false
            }
        }
    }

    override fun onStartListening() {
        super.onStartListening()
        val tile = qsTile ?: return
        tile.state = Tile.STATE_ACTIVE
        tile.label = getString(R.string.tile_nombre)
        if (Build.VERSION.SDK_INT >= 29) tile.subtitle = getString(R.string.tile_subtitulo)
        tile.icon = Icon.createWithResource(this, R.drawable.ic_mic)
        tile.updateTile()
    }

    override fun onClick() {
        super.onClick()
        if (isLocked) unlockAndRun { abrirChat() } else abrirChat()
    }

    private fun abrirChat() {
        val intent = Intent(this, ChatActivity::class.java)
            .setAction(ChatActivity.ACTION_HABLAR)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startActivityAndCollapse(
                    PendingIntent.getActivity(this, REQ, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT),
                )
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(intent)
            }
        } catch (e: Exception) {
            Log.w(TAG, "El botón de ajustes rápidos no pudo abrir el chat", e)
        }
    }
}
