package io.github.cobylinweiqi.fakeloc.xposed

import android.location.Location
import java.lang.reflect.Field
import java.util.Collections
import java.util.WeakHashMap

/**
 * Gives a [Location] back its own coordinates when spoofing is switched off.
 *
 * ## The problem
 *
 * Most of this module rewrites *return values*: a hooked `getLatitude()` answers
 * the anchor and the real field underneath stays untouched, so turning the
 * switch off needs no cleanup at all. The push paths are different. To survive a
 * native renderer that reads fields through JNI, `LocationPayload.overwriteAll`
 * writes the anchor straight into the object the app is about to receive — and
 * the app routinely keeps that object. The same happens inside `system_server`
 * on its last-location cache.
 *
 * After the switch is off, every getter hook steps aside, which means the app
 * now reads the fake numbers **we wrote into its own cached object**. That is a
 * report of "I turned it off and the position did not come back", and the module
 * caused it. The SDK's own caching makes this worse but is not the cause: the
 * object itself is polluted.
 *
 * ## How this fixes it
 *
 * [remember] snapshots the real fields just before a rewrite, and [markWritten]
 * records the values we put there. When [HookState] sees `playing` go from true
 * to false it calls [restoreAll]. A snapshot is restored **only while the fields
 * still carry the values we wrote** — if the app has since installed a fresh fix
 * in the same object, that newer value wins. Nothing is restored twice, and a
 * location the app has already discarded is simply gone from the weak map.
 *
 * Fields are read and written by reflection rather than through the public
 * getters: `LocationHooks` answers those getters with the anchor while spoofing
 * is on, so reading "the original" through `location.latitude` would just read
 * back our own lie.
 */
internal object LocationRestore {

    private const val TAG = "Restore"

    private data class Original(
        val latitude: Double,
        val longitude: Double,
        val accuracy: Float,
        val verticalAccuracy: Float,
        val altitude: Double,
        val speed: Float,
        val speedAccuracy: Float,
        val time: Long,
        val elapsedRealtimeNanos: Long,
        val mslAltitude: Double?,
        val mslAltitudeAccuracy: Float?,
        /** Anchor values we wrote, so a newer fix from the app is never undone. */
        var writtenLatitude: Double = Double.NaN,
        var writtenLongitude: Double = Double.NaN,
    )

    /** `Location`'s backing fields. `null` means this device's framework hides it. */
    private val latitudeField = field("mLatitude")
    private val longitudeField = field("mLongitude")
    private val accuracyField = field("mAccuracy")
    private val verticalAccuracyField = field("mVerticalAccuracyMeters")
    private val altitudeField = field("mAltitude")
    private val speedField = field("mSpeed")
    private val speedAccuracyField = field("mSpeedAccuracy")
    private val timeField = field("mTime")
    private val elapsedField = field("mElapsedRealtimeNanos")
    private val mslAltitudeField = field("mAltitudeMeters")
    private val mslAccuracyField = field("mAltitudeAccuracyMeters")

    /** Weak keys: a cached fix the app has released must not be pinned here. */
    private val originals: MutableMap<Location, Original> =
        Collections.synchronizedMap(WeakHashMap<Location, Original>())

    private fun field(name: String): Field? =
        runCatching { Location::class.java.getDeclaredField(name).apply { isAccessible = true } }
            .getOrNull()

    /** Snapshot [location] before [HookState.applyTo] changes it. */
    fun remember(location: Location) {
        val lat = number(latitudeField, location) as? Double ?: return
        val lng = number(longitudeField, location) as? Double ?: return
        val snapshot = Original(
            latitude = lat,
            longitude = lng,
            accuracy = (number(accuracyField, location) as? Float) ?: location.accuracy,
            verticalAccuracy = (number(verticalAccuracyField, location) as? Float)
                ?: location.verticalAccuracyMeters,
            altitude = (number(altitudeField, location) as? Double) ?: location.altitude,
            speed = (number(speedField, location) as? Float) ?: location.speed,
            speedAccuracy = (number(speedAccuracyField, location) as? Float)
                ?: location.speedAccuracyMetersPerSecond,
            time = (number(timeField, location) as? Long) ?: location.time,
            elapsedRealtimeNanos = (number(elapsedField, location) as? Long)
                ?: location.elapsedRealtimeNanos,
            mslAltitude = number(mslAltitudeField, location) as? Double,
            mslAltitudeAccuracy = number(mslAccuracyField, location) as? Float,
        )
        synchronized(originals) { originals.getOrPut(location) { snapshot } }
    }

    /** Records what the rewrite actually put into [location]. */
    fun markWritten(location: Location) {
        val lat = number(latitudeField, location) as? Double ?: return
        val lng = number(longitudeField, location) as? Double ?: return
        synchronized(originals) { originals[location]?.let {
            it.writtenLatitude = lat
            it.writtenLongitude = lng
        } }
    }

    /**
     * Undoes every rewrite whose fields are still ours. Returns how many fixes
     * were restored — printed once at shutdown so "I switched off and nothing
     * happened" can be told apart from "the app ignored the real fix".
     */
    fun restoreAll(): Int {
        var restored = 0
        synchronized(originals) {
            val entries = originals.entries.iterator()
            while (entries.hasNext()) {
                val (location, original) = entries.next()
                val currentLat = number(latitudeField, location) as? Double
                val currentLng = number(longitudeField, location) as? Double
                // A genuine fix that arrived after ours is newer information.
                // Leave it alone and drop the stale snapshot either way.
                if (currentLat == original.writtenLatitude && currentLng == original.writtenLongitude) {
                    put(latitudeField, location, original.latitude)
                    put(longitudeField, location, original.longitude)
                    put(accuracyField, location, original.accuracy)
                    put(verticalAccuracyField, location, original.verticalAccuracy)
                    put(altitudeField, location, original.altitude)
                    put(speedField, location, original.speed)
                    put(speedAccuracyField, location, original.speedAccuracy)
                    put(timeField, location, original.time)
                    put(elapsedField, location, original.elapsedRealtimeNanos)
                    if (original.mslAltitude != null) {
                        put(mslAltitudeField, location, original.mslAltitude)
                    }
                    if (original.mslAltitudeAccuracy != null) {
                        put(mslAccuracyField, location, original.mslAltitudeAccuracy)
                    }
                    restored++
                }
                entries.remove()
            }
        }
        if (restored > 0) HookKit.info(TAG, "restored $restored cached location(s) after switch-off")
        return restored
    }

    private fun number(field: Field?, receiver: Any): Any? =
        field?.let { runCatching { it.get(receiver) }.getOrNull() }

    private fun put(field: Field?, receiver: Any, value: Any) {
        if (field == null) return
        runCatching { field.set(receiver, value) }
    }
}
