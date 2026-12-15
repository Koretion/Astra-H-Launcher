package com.ts10.inspector.baselineprofile

import androidx.benchmark.macro.junit4.BaselineProfileRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Recorre el arranque del launcher y deja el panel en marcha unos segundos para que el perfil
 * incluya la inicialización, el primer dibujo de Compose y los bucles de CAN, OSM y 3D.
 */
@RunWith(AndroidJUnit4::class)
class BaselineProfileGenerator {
    @get:Rule
    val rule = BaselineProfileRule()

    @Test
    fun generate() = rule.collect(packageName = PACKAGE, includeInStartupProfile = true) {
        PERMISSIONS.forEach { device.executeShellCommand("pm grant $PACKAGE $it") }
        pressHome()
        startActivityAndWait()
        // El runtime termina de inicializarse ~2,5 s después del primer fotograma.
        device.waitForIdle()
        Thread.sleep(SETTLE_MS)
    }

    private companion object {
        const val PACKAGE = "com.ts10.inspector"
        const val SETTLE_MS = 8_000L
        val PERMISSIONS = listOf(
            "android.permission.ACCESS_FINE_LOCATION",
            "android.permission.ACCESS_COARSE_LOCATION",
            "android.permission.RECORD_AUDIO",
            "android.permission.CAMERA",
            "android.permission.POST_NOTIFICATIONS",
            "android.permission.BLUETOOTH_CONNECT",
            "android.permission.BLUETOOTH_SCAN",
        )
    }
}
