package org.mewx.wenku8.util

import android.content.Context

/**
 * Pure local reader stub for Google Play Services (GMS) availability checks.
 *
 * Firebase and Play Services transitive dependencies were removed in pure local builds;
 * [isGmsAvailable] always resolves to `false` in production while retaining
 * [setTestAvailabilityOverride] for unit-test compatibility.
 */
object GoogleServicesHelper {
    @Volatile
    private var cachedGmsAvailable: Boolean? = null

    @Volatile
    private var testAvailabilityOverride: ((Context) -> Boolean)? = null

    fun isGmsAvailable(context: Context): Boolean {
        cachedGmsAvailable?.let { return it }
        synchronized(this) {
            cachedGmsAvailable?.let { return it }
            val appContext = context.applicationContext ?: context
            val override = testAvailabilityOverride
            val available = if (override != null) {
                override(appContext)
            } else {
                false
            }
            cachedGmsAvailable = available
            CrashReporter.setKey(CrashReporter.Keys.GMS_AVAILABLE, available)
            return available
        }
    }

    internal fun setTestAvailabilityOverride(override: ((Context) -> Boolean)?) {
        synchronized(this) {
            testAvailabilityOverride = override
            cachedGmsAvailable = null
        }
    }

    internal fun resetForTests() {
        synchronized(this) {
            testAvailabilityOverride = null
            cachedGmsAvailable = null
        }
    }
}
