package com.yuriy.diapason.ui.screens.results

import android.app.Application
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.yuriy.diapason.R
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The link in a shared result carries a Play referrer, so installs it brings show in Firebase
 * as `traffic_source.source = app_share` rather than `(direct)` (ANALYTICS.md, "Install
 * attribution"). Read back through resources: the resource compiler handles `%` and `&`.
 */
@RunWith(RobolectricTestRunner::class)
class ShareLinkTest {

    private val link = Uri.parse(
        ApplicationProvider.getApplicationContext<Application>().getString(R.string.share_app_link)
    )

    @Test
    fun `the share link opens Diapason's store listing`() {
        assertEquals("play.google.com", link.host)
        assertEquals("/store/apps/details", link.path)
        assertEquals("com.yuriy.diapason", link.getQueryParameter("id"))
    }

    @Test
    fun `the share link tags installs as coming from a shared result`() {
        // getQueryParameter decodes once, leaving the referrer Play hands to Firebase.
        assertEquals("utm_source=app_share&utm_medium=result", link.getQueryParameter("referrer"))
    }
}
