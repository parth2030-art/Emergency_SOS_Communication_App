package com.example.emergencysoscommunicationapp

import android.graphics.Paint
import android.location.Location
import android.net.Uri
import android.util.Log
import org.osmdroid.tileprovider.tilesource.ITileSource
import org.osmdroid.tileprovider.tilesource.OnlineTileSourceBase
import org.osmdroid.tileprovider.tilesource.TileSourcePolicy
import org.osmdroid.util.GeoPoint
import org.osmdroid.util.MapTileIndex
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Polyline
import java.util.Locale
import kotlin.math.roundToInt

object MapHelper {

    private const val TAG = "MapHelper"

    /**
     * Stadia Maps OSM Bright raster tiles.
     *
     * The underlying map data is OpenStreetMap-derived.
     *
     * Stadia Maps requires an API key for Android/mobile applications.
     */
    fun getOsmTileSource(): ITileSource {

        val apiKey = BuildConfig.STADIA_MAPS_API_KEY.trim()

        if (apiKey.isEmpty()) {
            Log.e(
                TAG,
                "STADIA_MAPS_API_KEY is missing. Check local.properties."
            )
        }

        return object : OnlineTileSourceBase(
            "StadiaMapsOSMBright",
            0,
            20,
            256,
            ".png",
            arrayOf(
                "https://tiles.stadiamaps.com/tiles/osm_bright/"
            ),
            "© OpenStreetMap contributors",
            TileSourcePolicy(
                2,
                TileSourcePolicy.FLAG_NO_BULK
            )
        ) {

            override fun getTileURLString(mapTileIndex: Long): String {

                val zoom = MapTileIndex.getZoom(mapTileIndex)
                val x = MapTileIndex.getX(mapTileIndex)
                val y = MapTileIndex.getY(mapTileIndex)

                return "${getBaseUrl()}$zoom/$x/$y.png?api_key=${Uri.encode(apiKey)}"
            }
        }
    }

    /**
     * Calculates total approximate route distance in metres by summing distances
     * between consecutive route points.
     */
    fun calculateRouteDistanceMeters(points: List<GeoPoint>): Double {
        if (points.size < 2) return 0.0
        var totalMeters = 0.0
        val result = FloatArray(1)
        for (i in 0 until points.size - 1) {
            val start = points[i]
            val end = points[i + 1]
            Location.distanceBetween(
                start.latitude,
                start.longitude,
                end.latitude,
                end.longitude,
                result
            )
            if (result[0].isFinite() && result[0] >= 0f) {
                totalMeters += result[0]
            }
        }
        return totalMeters
    }

    /**
     * Formats distance cleanly in metres (< 1000 m) or kilometres (>= 1000 m).
     */
    fun formatDistance(distanceMeters: Double): String {
        return if (distanceMeters < 1000.0) {
            "${distanceMeters.roundToInt()} m"
        } else {
            String.format(Locale.getDefault(), "%.2f km", distanceMeters / 1000.0)
        }
    }

    /**
     * Builds a styled OSMDroid Polyline for visualizing the victim's SOS route.
     */
    fun createRoutePolyline(
        mapView: MapView,
        points: List<GeoPoint>,
        colorInt: Int,
        width: Float = 10f
    ): Polyline {
        return Polyline(mapView).apply {
            outlinePaint.color = colorInt
            outlinePaint.strokeWidth = width
            outlinePaint.strokeCap = Paint.Cap.ROUND
            outlinePaint.strokeJoin = Paint.Join.ROUND
            outlinePaint.isAntiAlias = true
            setPoints(points)
        }
    }
}