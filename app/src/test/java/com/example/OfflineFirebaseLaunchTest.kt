package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.cloud.FirebaseAuthHelper
import com.example.data.cloud.GlobalAppConfigDoc
import com.example.data.cloud.NoorCloudRepository
import com.google.firebase.FirebaseApp
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class OfflineFirebaseLaunchTest {

    @Test
    fun `cloud repository and auth helper launch cleanly without crash when FirebaseApp is uninitialized`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        // Simulate GitHub APK build without google-services.json
        FirebaseApp.getApps(context).toList().forEach { app ->
            runCatching { app.delete() }
        }
        assertTrue(FirebaseApp.getApps(context).isEmpty())

        assertNull(FirebaseAuthHelper.currentUserOrNull())

        val cloudRepo = NoorCloudRepository(context)
        val config = cloudRepo.observeGlobalAppConfig().first()
        assertEquals(GlobalAppConfigDoc(), config)

        assertNull(cloudRepo.fetchGlobalAppConfigFromServer())
        assertTrue(cloudRepo.observeActiveCompetitions().first().isEmpty())
        assertTrue(cloudRepo.observeActiveAnnouncements().first().isEmpty())
        assertTrue(cloudRepo.observePublishedCmsContent().first().isEmpty())
        assertTrue(cloudRepo.observeAllUsersAdmin().first().isEmpty())
        assertNull(cloudRepo.observeCurrentUserProfile("test_uid").first())
        assertNull(cloudRepo.observeMyAdminRecord("test_uid").first())
    }
}
