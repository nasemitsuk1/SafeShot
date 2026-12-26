package com.safeshot.app.capture

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CaptureSettingsStoreTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("safeshot_capture_prefs", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    @Test
    fun isFloatingBarFirstEnabled_defaultsToTrue() {
        assertTrue(CaptureSettingsStore.DEFAULT_FLOATING_BAR_FIRST_ENABLED)
        assertTrue(CaptureSettingsStore.isFloatingBarFirstEnabled(context))
    }

    @Test
    fun setFloatingBarFirstEnabled_persistsFalseAndTrueRoundTrip() {
        CaptureSettingsStore.setFloatingBarFirstEnabled(context, false)
        assertFalse(CaptureSettingsStore.isFloatingBarFirstEnabled(context))

        CaptureSettingsStore.setFloatingBarFirstEnabled(context, true)
        assertTrue(CaptureSettingsStore.isFloatingBarFirstEnabled(context))
    }
}
