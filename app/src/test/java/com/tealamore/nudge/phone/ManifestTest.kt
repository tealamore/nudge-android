package com.tealamore.nudge.phone

import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import androidx.test.core.app.ApplicationProvider
import com.tealamore.nudge.NudgeApp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The merged manifest, so something a library adds shows up here too. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ManifestTest {

    private val app = ApplicationProvider.getApplicationContext<NudgeApp>()
    private val info = app.packageManager.getPackageInfo(
        app.packageName,
        PackageManager.GET_ACTIVITIES or PackageManager.GET_RECEIVERS or
            PackageManager.GET_SERVICES or PackageManager.GET_PROVIDERS
    )

    @Test
    fun `only the main screen can be opened by other apps`() {
        val open = listOf(info.activities, info.receivers, info.services, info.providers)
            .flatMap { it.orEmpty().toList() }
            .filter { it.exported && it.name.startsWith("com.tealamore") }
            .map { it.name.substringAfterLast('.') }
        assertEquals(listOf("MainActivity"), open)
    }

    @Test
    fun `whatever a library opens to others needs a permission only Android has`() {
        val unguarded = listOf(info.activities, info.receivers, info.services)
            .flatMap { it.orEmpty().toList() }
            .filter { it.exported && !it.name.startsWith("com.tealamore") && !it.name.startsWith("androidx.test") }
            .filter { (it as? ActivityInfo)?.permission == null && (it as? ServiceInfo)?.permission == null }
            .map { it.name }
        assertEquals(emptyList<String>(), unguarded)
    }

    @Test
    fun `it can't take over the screen, like a ring did`() {
        val asked = app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS).requestedPermissions.orEmpty()
        assertFalse(android.Manifest.permission.USE_FULL_SCREEN_INTENT in asked)
        assertFalse(android.Manifest.permission.VIBRATE in asked)
        assertTrue(android.Manifest.permission.USE_EXACT_ALARM in asked)
    }

    @Test
    fun `backups are off`() {
        assertEquals(0, app.applicationInfo.flags and ApplicationInfo.FLAG_ALLOW_BACKUP)
    }
}
