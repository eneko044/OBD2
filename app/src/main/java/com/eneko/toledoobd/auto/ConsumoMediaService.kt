package com.eneko.toledoobd.auto

import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.support.v4.media.MediaBrowserCompat
import android.support.v4.media.MediaDescriptionCompat
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.media.MediaBrowserServiceCompat
import com.eneko.toledoobd.ConnState
import com.eneko.toledoobd.MainActivity
import com.eneko.toledoobd.overlay.OverlayBus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Android Auto no deja a otras apps pintar encima de Google Maps. Lo que sí deja es que una app
 * de música ponga título, subtítulo y carátula en la tarjeta de "lo que suena" que sale junto al
 * mapa. Este servicio se hace pasar por fuente multimedia y en esa tarjeta pone el consumo.
 * Los datos los lee del panel (la app tiene que estar abierta en el móvil con el OBD conectado).
 */
class ConsumoMediaService : MediaBrowserServiceCompat() {

    private lateinit var session: MediaSessionCompat
    private lateinit var art: ConsumoArt
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var lastKey: String? = null
    private var lastArt: Bitmap? = null

    override fun onCreate() {
        super.onCreate()
        art = ConsumoArt(this)
        session = MediaSessionCompat(this, "ToledoConsumo").apply {
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() {
                    setPlaying(true)
                    // Si aún no hay OBD conectado, abre la app en el móvil para que se conecte sola.
                    if (OverlayBus.data.value?.first?.conn !is ConnState.Connected) openApp()
                }
                override fun onPlayFromMediaId(mediaId: String?, extras: Bundle?) = onPlay()
                override fun onPause() = setPlaying(false)
                override fun onStop() = onPause()
            })
            isActive = true
        }
        sessionToken = session.sessionToken
        setPlaying(true)

        // Una vez por segundo basta: el ELM327 por línea K no da más de 2 lecturas por segundo.
        scope.launch {
            while (isActive) {
                publish()
                delay(1000)
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        session.isActive = false
        session.release()
        super.onDestroy()
    }

    override fun onGetRoot(clientPackageName: String, clientUid: Int, rootHints: Bundle?) =
        BrowserRoot(ROOT, null)

    override fun onLoadChildren(parentId: String, result: Result<MutableList<MediaBrowserCompat.MediaItem>>) {
        if (parentId != ROOT) {
            result.sendResult(mutableListOf())
            return
        }
        val item = MediaDescriptionCompat.Builder()
            .setMediaId(ITEM)
            .setTitle("Consumo en directo")
            .setSubtitle("L/100 km del OBD")
            .setIconBitmap(lastArt)
            .build()
        result.sendResult(mutableListOf(MediaBrowserCompat.MediaItem(item, MediaBrowserCompat.MediaItem.FLAG_PLAYABLE)))
    }

    private fun setPlaying(on: Boolean) {
        session.setPlaybackState(
            PlaybackStateCompat.Builder()
                .setActions(
                    PlaybackStateCompat.ACTION_PLAY or PlaybackStateCompat.ACTION_PAUSE or
                        PlaybackStateCompat.ACTION_PLAY_PAUSE or PlaybackStateCompat.ACTION_STOP or
                        PlaybackStateCompat.ACTION_PLAY_FROM_MEDIA_ID,
                )
                .setState(
                    if (on) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED,
                    PlaybackStateCompat.PLAYBACK_POSITION_UNKNOWN, 1f,
                )
                .build(),
        )
    }

    /** Pasa el último estado del panel a la tarjeta de Android Auto (solo si ha cambiado algo). */
    private fun publish() {
        val data = OverlayBus.data.value
        val s = data?.first
        val v = data?.second?.vehicle
        val connected = s != null && s.conn is ConnState.Connected && s.ecuResponding

        val title: String
        val subtitle: String
        val value: Float?
        val unit: String
        val moving = s?.instL100 != null
        val avg = s?.trip?.avgL100
        if (!connected || v == null) {
            title = "Sin conexión OBD"
            subtitle = if (s == null) "Abre Toledo OBD en el móvil y conecta" else "Conecta el OBD en el móvil"
            value = null
            unit = ""
        } else {
            // Android Auto oscurece la imagen al lado del mapa: el consumo de ahora va también
            // en el título, que siempre sale en blanco nítido.
            value = if (moving) s!!.instL100 else s!!.instLph
            unit = if (moving) "L/100" else "L/h"
            val media = "Media " + (avg?.let(ConsumoArt::fmt) ?: "--")
            title = if (moving) "Ahora ${ConsumoArt.fmt(value!!)} · $media L/100" else "Parado ${ConsumoArt.fmt(value!!)} L/h · $media"
            subtitle = buildList {
                add("${s.live.speed.toInt()} km/h")
                s.gear?.let { add("${it}ª marcha") }
                if (s.trip.distanceKm >= 0.1) add(String.format(java.util.Locale.getDefault(), "%.1f km", s.trip.distanceKm))
                if (s.trip.fuelL >= 0.01) add(String.format(java.util.Locale.getDefault(), "%.2f L", s.trip.fuelL))
            }.joinToString(" · ").ifEmpty { v.shortTitle }
        }

        val key = "$title|$subtitle|${value?.let(ConsumoArt::fmt)}|$moving"
        if (key == lastKey) return
        lastKey = key

        val bmp = art.draw(
            value = value,
            unit = unit,
            average = avg,
            moving = moving,
            ecoGood = v?.ecoGood ?: 5.5f,
            ecoBad = v?.ecoBad ?: 9f,
        )
        lastArt = bmp
        session.setMetadata(
            MediaMetadataCompat.Builder()
                .putString(MediaMetadataCompat.METADATA_KEY_MEDIA_ID, ITEM)
                .putString(MediaMetadataCompat.METADATA_KEY_TITLE, title)
                .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, subtitle)
                .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, v?.shortTitle ?: "Toledo OBD")
                .putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_TITLE, title)
                .putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_SUBTITLE, subtitle)
                .putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, bmp)
                .putBitmap(MediaMetadataCompat.METADATA_KEY_DISPLAY_ICON, bmp)
                .build(),
        )
    }

    private fun openApp() {
        runCatching {
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    private companion object {
        const val ROOT = "root"
        const val ITEM = "consumo"
    }
}
