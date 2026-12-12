package com.vish4lg.tripstops

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.google.android.gms.location.*
import kotlinx.coroutines.*

class TripService : Service() {
    companion object {
        const val ACTION_STOP = "stop"
        private const val CH = "trip"
        private const val NID = 7
    }

    private val fused by lazy { LocationServices.getFusedLocationProviderClient(this) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var started = false
    private var rerouting = false
    private var lastAttempt = 0L

    private val cb = object : LocationCallback() {
        override fun onLocationResult(r: LocationResult) {
            val l = r.lastLocation ?: return
            val here = LatLon(l.latitude, l.longitude)
            val off = TripState.onLocation(this@TripService, here, l.accuracy)
            val now = System.currentTimeMillis()
            if (off && !rerouting && now - lastAttempt > 60_000) { lastAttempt = now; reroute(here) }
            notifyNow()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopTrip(); return START_NOT_STICKY }
        if (TripState.trip == null) TripState.load(this)
        if (TripState.trip == null) { stopSelf(); return START_NOT_STICKY }
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CH, "Trip progress", NotificationManager.IMPORTANCE_LOW))
        try {
            ServiceCompat.startForeground(this, NID, build(),
                if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0)
        } catch (e: Exception) { stopSelf(); return START_NOT_STICKY }
        startUpdates()
        return START_STICKY
    }

    @SuppressLint("MissingPermission")
    private fun startUpdates() {
        if (started) return
        val req = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 5000L).setMinUpdateIntervalMillis(3000L).build()
        try { fused.requestLocationUpdates(req, cb, Looper.getMainLooper()); started = true }
        catch (e: SecurityException) { stopSelf() }
    }

    private fun reroute(from: LatLon) {
        val t = TripState.trip ?: return
        rerouting = true
        TripState.refresh("Off route — updating stops…")
        scope.launch {
            try {
                val nt = RouteRepo.buildTrip(from, t.destName, t.dest, t.includeVillages)
                if (TripState.trip != null) TripState.start(this@TripService, nt, keepHistory = true)
            } catch (e: Exception) {
                TripState.resetOff(); TripState.refresh("Couldn't update route (no network?)")
            } finally { rerouting = false; notifyNow() }
        }
    }

    private fun build(): Notification {
        val s = TripState.ui.value
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), flags)
        val share = PendingIntent.getActivity(this, 1,
            Intent(this, MainActivity::class.java).putExtra(MainActivity.EXTRA_SHARE, true), flags)
        val stop = PendingIntent.getService(this, 2, Intent(this, TripService::class.java).setAction(ACTION_STOP), flags)
        return NotificationCompat.Builder(this, CH)
            .setSmallIcon(android.R.drawable.ic_dialog_map)
            .setContentTitle(s.header.ifBlank { "Trip Stops" })
            .setContentText(s.rows.firstOrNull { it.kind != Kind.PASSED }?.label ?: s.status)
            .setStyle(NotificationCompat.BigTextStyle().bigText(s.rows.joinToString("\n") { it.label }))
            .setOngoing(true).setOnlyAlertOnce(true).setSilent(true)
            .setContentIntent(open)
            .addAction(0, "Share", share)
            .addAction(0, "Stop", stop)
            .build()
    }

    private fun notifyNow() {
        if (TripState.trip != null) getSystemService(NotificationManager::class.java).notify(NID, build())
    }

    private fun stopTrip() {
        fused.removeLocationUpdates(cb); started = false
        TripState.clear(this)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        fused.removeLocationUpdates(cb); scope.cancel(); super.onDestroy()
    }
}
