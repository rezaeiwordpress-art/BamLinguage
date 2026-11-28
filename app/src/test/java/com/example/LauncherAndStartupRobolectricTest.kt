package com.example

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.core.app.ApplicationProvider
import com.example.app.BamLinguageApplication
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h915dp-xxhdpi")
class LauncherAndStartupRobolectricTest {

  @get:Rule
  val composeRule = createAndroidComposeRule<MainActivity>()

  @Test
  fun `manifest launcher intent resolves MainActivity as exported and enabled`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val pm = context.packageManager

    val mainLauncherIntent =
      Intent(Intent.ACTION_MAIN).apply {
        addCategory(Intent.CATEGORY_LAUNCHER)
        setPackage(context.packageName)
      }
    val resolved = pm.queryIntentActivities(mainLauncherIntent, PackageManager.MATCH_ALL)
    assertTrue(
      "Expected MAIN + CATEGORY_LAUNCHER to resolve MainActivity, got $resolved",
      resolved.any { it.activityInfo.name == MainActivity::class.java.name },
    )

    val launchIntent = pm.getLaunchIntentForPackage(context.packageName)
    assertNotNull("PackageManager.getLaunchIntentForPackage must return non-null intent", launchIntent)
    assertEquals(
      ComponentName(context.packageName, MainActivity::class.java.name),
      launchIntent!!.component,
    )

    val activityInfo = pm.getActivityInfo(launchIntent.component!!, PackageManager.MATCH_ALL)
    assertTrue("MainActivity must be exported=true", activityInfo.exported)
    assertTrue("MainActivity must be enabled=true", activityInfo.enabled)
    assertTrue("MainActivity.isEnabled must be true", activityInfo.isEnabled)
    assertTrue("Application must be enabled=true", activityInfo.applicationInfo.enabled)

    val bogusCategoryIntent =
      Intent(Intent.ACTION_MAIN).apply {
        addCategory("android.intent.action.LAUNCHER")
        setPackage(context.packageName)
      }
    val bogusResolved = pm.queryIntentActivities(bogusCategoryIntent, PackageManager.MATCH_ALL)
    assertTrue(
      "Bogus category android.intent.action.LAUNCHER must not exist",
      bogusResolved.isEmpty(),
    )
  }

  @Test
  fun `MainActivity cold start initializes BamLinguageApplication, DI container, theme, and Home dashboard without crashing`() {
    val activity = composeRule.activity
    assertTrue(activity.application is BamLinguageApplication)
    assertTrue(!activity.isFinishing)
    assertTrue(!activity.isDestroyed)

    composeRule.waitUntil(timeoutMillis = 15_000L) {
      ShadowLooper.idleMainLooper()
      composeRule.onAllNodesWithTag("bottom_navigation_bar").fetchSemanticsNodes().isNotEmpty() &&
        composeRule.onAllNodesWithTag("home_dashboard_list").fetchSemanticsNodes().isNotEmpty()
    }

    composeRule.onNodeWithTag("bottom_navigation_bar").assertIsDisplayed()
    composeRule.onNodeWithTag("home_dashboard_list").assertIsDisplayed()
  }

  @Test
  @Config(sdk = [24], qualifiers = "w411dp-h915dp-xxhdpi")
  fun `MainActivity starts cleanly on minSdk 24 without startup crashes`() {
    val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
    try {
      val activity = controller.get()
      assertTrue(activity.application is BamLinguageApplication)
      assertTrue(!activity.isFinishing)
      assertTrue(!activity.isDestroyed)
      ShadowLooper.idleMainLooper()
      val container = (activity.application as BamLinguageApplication).container
      assertNotNull(container.contentRepository)
      assertNotNull(container.learningRepository)
      assertNotNull(container.preferencesRepository)
    } finally {
      ShadowLooper.idleMainLooper()
      controller.pause().stop().destroy()
    }
  }
}
