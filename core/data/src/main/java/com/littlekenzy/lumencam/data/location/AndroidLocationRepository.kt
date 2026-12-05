package com.littlekenzy.lumencam.data.location

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.littlekenzy.lumencam.domain.model.GeoLocation
import com.littlekenzy.lumencam.domain.repository.LocationRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Geotagging without Google Play Services: newest last-known fix from the fused / GPS /
 * network providers. Returns null (no geotag) when permission is missing or the fix is
 * older than 10 minutes – the photo is still saved.
 */
class AndroidLocationRepository(private val context: Context) : LocationRepository {

    @SuppressLint("MissingPermission")
    override suspend fun currentLocation(): GeoLocation? = withContext(Dispatchers.IO) {
        val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) return@withContext null
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return@withContext null
        val providers = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(LocationManager.FUSED_PROVIDER)
            if (fine) add(LocationManager.GPS_PROVIDER)
            add(LocationManager.NETWORK_PROVIDER)
            add(LocationManager.PASSIVE_PROVIDER)
        }
        val best: Location? = providers
            .mapNotNull { p -> runCatching { lm.getLastKnownLocation(p) }.getOrNull() }
            .maxByOrNull { it.time }
        best?.takeIf { System.currentTimeMillis() - it.time < 10 * 60 * 1000 }?.let {
            GeoLocation(it.latitude, it.longitude, if (it.hasAltitude()) it.altitude else null, it.time)
        }
    }
}
