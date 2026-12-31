package com.andrerinas.openheadunit.main

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import java.io.File
import java.util.concurrent.Executors

/**
 * The speed limit at the current position, from the road database packed into the APK. It works
 * offline. Without the database everything stays unknown. Map data (c) OpenStreetMap contributors.
 */
class RoadLimits(context: Context) {

    @Volatile var road: RoadMatcher.Road? = null
        private set

    @Volatile var cameraAhead = false
        private set

    private val app = context.applicationContext
    private val worker = Executors.newSingleThreadExecutor()
    private var database: SQLiteDatabase? = null
    private var cameras: List<RoadMatcher.Camera> = emptyList()
    private val tracker = RoadMatcher.Tracker()
    private val cells = object : LinkedHashMap<Long, List<RoadMatcher.Segment>>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, List<RoadMatcher.Segment>>?) =
            size > 24
    }

    init {
        worker.execute { open() }
    }

    fun update(lat: Double, lon: Double, heading: Double) {
        if (worker.isShutdown) return
        worker.execute {
            val db = database ?: return@execute
            try {
                val row = Math.floor(lat * 1e6 / RoadMatcher.CELL).toLong()
                val column = Math.floor(lon * 1e6 / RoadMatcher.CELL).toLong()
                val near = ArrayList<RoadMatcher.Segment>()
                for (r in row - 1..row + 1) {
                    for (c in column - 1..column + 1) near.addAll(cell(db, r * 100000 + c))
                }
                road = tracker.update(RoadMatcher.match(near, lat, lon, heading, tracker.road))
                cameraAhead = RoadMatcher.cameraAhead(cameras, lat, lon, heading)
            } catch (e: Exception) {
                Log.w(TAG, "Road lookup failed", e)
            }
        }
    }

    fun close() {
        worker.execute { database?.close() }
        worker.shutdown()
    }

    private fun cell(db: SQLiteDatabase, key: Long): List<RoadMatcher.Segment> =
        cells.getOrPut(key) {
            db.rawQuery("SELECT data FROM cells WHERE key = ?", arrayOf(key.toString())).use {
                if (it.moveToFirst()) RoadMatcher.decode(it.getBlob(0), key) else emptyList()
            }
        }

    /** SQLite cannot read from inside the APK, so the database is copied out once per install. */
    private fun open() {
        try {
            val file = File(app.filesDir, "roads.db")
            val marker = File(app.filesDir, "roads.version")
            val installed = app.packageManager.getPackageInfo(app.packageName, 0).lastUpdateTime.toString()
            if (!file.exists() || !marker.exists() || marker.readText() != installed) {
                val partial = File(app.filesDir, "roads.db.part")
                app.assets.open("roads.db").use { from -> partial.outputStream().use { from.copyTo(it) } }
                file.delete()
                if (!partial.renameTo(file)) return
                marker.writeText(installed)
            }
            val db = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY)
            val found = ArrayList<RoadMatcher.Camera>()
            db.rawQuery("SELECT lat, lon, bearing FROM cameras", null).use {
                while (it.moveToNext()) {
                    val bearing = if (it.isNull(2)) null else it.getInt(2)
                    found.add(RoadMatcher.Camera(it.getDouble(0), it.getDouble(1), bearing))
                }
            }
            cameras = found
            database = db
        } catch (e: Exception) {
            Log.w(TAG, "No road database", e)
        }
    }

    private companion object {
        const val TAG = "RoadLimits"
    }
}
