package com.sendrealm.sdk

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SendrealmLifecycleTest {
    private lateinit var app: Application
    private val sdk = Sendrealm
    private val lifecycle = sdk.testingCreateLifecycleCallbacks()
    private val activity by lazy { Robolectric.buildActivity(Activity::class.java).get() }

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        sdk.testingResetState(app)
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    @After
    fun reset() {
        sdk.testingResetState(app)
    }

    // Keep real intent parsing while marking test clicks already tracked.
    private fun intent(id: String? = "n", click: String? = null, action: String? = null) =
        Intent().putExtra(Sendrealm.EXTRA_NOTIFICATION_ID, id)
            .putExtra(Sendrealm.EXTRA_CLICK_ID, click)
            .putExtra(Sendrealm.EXTRA_ACTION_ID, action)
            .putExtra("com.sendrealm.sdk.extra.TRACKED", true)

    private fun launch(url: String?) =
        sdk.testingBuildExternalLaunchIntent("n", "d", "c", "view", url, "{}", true)

    @Test
    fun freshInstallHasNeitherOptOutNorSubscription() {
        assertFalse(sdk.isOptedOut(app))
        assertFalse(sdk.getState(app).subscribed)
    }

    @Test
    fun cachedTokenWithoutDeviceIsNotARegistration() {
        sdk.testingSetState(app, deviceId = null, registrationToken = "t")
        assertFalse(sdk.getState().registered)
        assertTrue(sdk.getDiagnostics(app).registrationTokenPresent)
    }

    @Test
    fun disabledSubscriptionRetainsItsRegistrationForOptIn() {
        sdk.testingSetState(app, registrationToken = "t", subscribed = false)
        assertTrue(sdk.getState().registered)
        assertEquals("unsubscribed", sdk.getState().tokenStatus)
    }

    @Test
    fun missingTokenTakesPrecedenceOverStoredSubscription() {
        sdk.testingSetState(app, subscribed = true)
        assertFalse(sdk.getState().registered)
        assertEquals("missing", sdk.getState().tokenStatus)
    }

    @Test
    fun permissionIsUndeterminedUntilFirstObservation() {
        assertEquals("not_determined", sdk.getPermissionStatus(app))
        sdk.refreshPermissionState(app, trackServerEvent = false)
        assertEquals("denied", sdk.getPermissionStatus(app))
    }

    @Test
    fun actualGrantOverridesStoredDenial() {
        sdk.testingSetState(app, permissionGranted = false)
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertEquals("authorized", sdk.getPermissionStatus(app))
        assertTrue(sdk.getState().permissionGranted)
    }

    @Test
    fun permissionListenerWaitsForContextBeforeReporting() {
        val events = mutableListOf<Boolean>()
        sdk.addPermissionObserver { events.add(it) }
        assertTrue(events.isEmpty())
        sdk.refreshPermissionState(app, trackServerEvent = false)
        assertEquals(listOf(false), events)
    }

    @Test
    fun removedObserverStopsReceivingPermissionChanges() {
        sdk.testingSetState(app)
        val events = mutableListOf<Boolean>()
        val observer = SendrealmPermissionObserver { events.add(it) }
        sdk.addPermissionObserver(observer)
        sdk.removePermissionObserver(observer)
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        sdk.refreshPermissionState(app, trackServerEvent = false)
        assertEquals(listOf(false), events)
    }

    @Test
    fun subscriptionListenerGetsStoredDecisionEvenWithoutPermission() {
        sdk.testingSetState(app, subscribed = true)
        val events = mutableListOf<Boolean>()
        sdk.addSubscriptionObserver { events.add(it) }
        assertEquals(listOf(true), events)
    }

    @Test
    fun blankTokenDoesNotConsumeQueueCapacity() {
        sdk.testingEnqueueRegistration(app, "  ")
        assertEquals(0, sdk.testingQueueCounts(app).registrations)
    }

    @Test
    fun pendingOptOutBlocksRegistrationBeforeStoredStateChanges() {
        sdk.testingSetState(app, subscribed = true)
        sdk.testingEnqueueSubscription(app, false)
        sdk.testingEnqueueRegistration(app, "rotated")
        assertTrue(sdk.testingQueuedRegistrations(app).isEmpty())
        assertTrue(sdk.isOptedOut(app))
    }

    @Test
    fun pendingOptInDoesNotOverrideStoredOptOutBeforeConfirmation() {
        sdk.testingSetState(app, subscribed = false)
        sdk.testingEnqueueSubscription(app, true)
        assertTrue(sdk.isOptedOut(app))
    }

    @Test
    fun subscriptionQueueRetainsOnlyLastIntentWithFreshKey() {
        sdk.testingEnqueueSubscription(app, false, "old")
        val first = sdk.testingQueuedSubscriptions(app).single()
        sdk.testingEnqueueSubscription(app, true, "new", "enabled")
        val current = sdk.testingQueuedSubscriptions(app).single()
        assertEquals(true, current["subscribed"])
        assertEquals("new", current["registrationId"])
        assertEquals("enabled", current["reason"])
        assertNotEquals(first["idempotencyKey"], current["idempotencyKey"])
    }

    @Test
    fun repeatedRegistrationMovesTokenToBackWithoutLosingOthers() {
        listOf("a", "b", "a").forEach { sdk.testingEnqueueRegistration(app, it) }
        assertEquals(listOf("b", "a"), sdk.testingQueuedRegistrations(app).map { it["registrationId"] })
    }

    @Test
    fun flushDropsReplacedRegistrationWithoutMakingARequest() {
        sdk.testingSetState(app, deviceId = null, registrationToken = "current")
        sdk.testingEnqueueRegistration(app, "replaced")
        sdk.testingFlushPendingWorkBlocking(app)
        assertTrue(sdk.testingQueuedRegistrations(app).isEmpty())
    }

    @Test
    fun flushDropsPreviouslyQueuedRegistrationAfterLocalOptOut() {
        sdk.testingEnqueueRegistration(app, "token")
        sdk.testingSetState(app, deviceId = null, registrationToken = "token", subscribed = false)
        sdk.testingFlushPendingWorkBlocking(app)
        assertTrue(sdk.testingQueuedRegistrations(app).isEmpty())
    }

    @Test
    fun handledIntentsStillReturnDataWithoutDispatchingCallbacks() {
        var clicks = 0
        sdk.addNotificationClickListener { clicks++ }
        val result = sdk.handleNotificationOpen(intent().putExtra("com.sendrealm.sdk.extra.HANDLED", true))
        assertEquals("n", result?.notificationId)
        assertEquals(0, clicks)
    }

    @Test
    fun preTrackedIntentStillReachesTheApplication() {
        val clicks = mutableListOf<String?>()
        sdk.addNotificationClickListener { clicks.add(it.notificationId) }
        sdk.handleNotificationOpen(intent())
        assertEquals(listOf("n"), clicks)
    }

    @Test
    fun actionIdAloneCannotTurnAnOrdinaryIntentIntoAPushOpen() {
        assertNull(sdk.handleNotificationOpen(intent(id = null, action = "view")))
    }

    @Test
    fun blankActionStillCountsAsABodyClick() {
        var actions = 0
        var clicks = 0
        sdk.addNotificationActionListener { actions++ }
        sdk.addNotificationClickListener { clicks++ }
        sdk.handleNotificationOpen(intent(action = " "))
        assertEquals(0, actions)
        assertEquals(1, clicks)
    }

    @Test
    fun removingActionListenerDoesNotRemoveClickListener() {
        val seen = mutableListOf<String>()
        val listener = SendrealmNotificationActionListener { seen.add("action") }
        sdk.addNotificationActionListener(listener)
        sdk.addNotificationClickListener { seen.add("click") }
        sdk.removeNotificationActionListener(listener)
        sdk.handleNotificationOpen(intent(action = "reply"))
        assertEquals(listOf("click"), seen)
    }

    @Test
    fun removingClickListenerPreservesActions() {
        val seen = mutableListOf<String?>()
        val listener = SendrealmNotificationClickListener { seen.add("click") }
        sdk.addNotificationClickListener(listener)
        sdk.addNotificationActionListener { seen.add(it.actionIdentifier) }
        sdk.removeNotificationClickListener(listener)
        sdk.handleNotificationOpen(intent(action = "reply"))
        assertEquals(listOf("reply"), seen)
    }

    @Test
    fun distinctClickIdsDoNotCollapseIntoOneNotificationKey() {
        sdk.testingSetState(app)
        sdk.handleNotificationOpen(intent(click = "c1"))
        sdk.handleNotificationOpen(intent(click = "c2"))
        assertEquals(setOf("c1", "c2"), sdk.testingRecentOpenKeys(app).keys)
    }

    @Test
    fun notificationIdIsFallbackDeduplicationKey() {
        sdk.testingSetState(app)
        sdk.handleNotificationOpen(intent().putExtra(Sendrealm.EXTRA_PAYLOAD, "{}"))
        assertEquals(setOf("n"), sdk.testingRecentOpenKeys(app).keys)
    }

    @Test
    fun rawPayloadIsLastResortOpenKey() {
        sdk.testingSetState(app)
        sdk.handleNotificationOpen(intent(null).putExtra(Sendrealm.EXTRA_PAYLOAD, "{}"))
        assertEquals(setOf("{}"), sdk.testingRecentOpenKeys(app).keys)
    }

    @Test
    fun launchUrlWithoutPayloadDoesNotCreateSyntheticOpenKey() {
        sdk.testingSetState(app)
        val result = sdk.handleNotificationOpen(intent(null).putExtra(Sendrealm.EXTRA_LAUNCH_URL, "shop://home"))
        assertEquals("shop://home", result?.launchUrl)
        assertTrue(sdk.testingRecentOpenKeys(app).isEmpty())
    }

    @Test
    fun oldOpenKeysArePrunedWhileRecentKeysRemain() {
        sdk.testingSetState(app)
        val now = System.currentTimeMillis()
        app.getSharedPreferences("sendrealm_push", 0).edit()
            .putString("recent_open_keys", """{"old":1,"fresh":$now}""").commit()
        sdk.handleNotificationOpen(intent())
        assertEquals(setOf("fresh", "n"), sdk.testingRecentOpenKeys(app).keys)
    }

    @Test
    fun invalidJsonPreservesRawOpenForDiagnostics() {
        sdk.testingSetState(app)
        val result = sdk.handleNotificationOpen(intent().putExtra(Sendrealm.EXTRA_PAYLOAD, "{"))
        assertNull(result?.payload)
        assertEquals("{", sdk.getDiagnostics(app).lastOpenPayload)
    }

    @Test
    fun dataOnlyMarkerBlocksActionsAndOpenPersistence() {
        sdk.testingSetState(app)
        val raw = """{"metadata":{"data_only":true}}"""
        val result = sdk.handleNotificationOpen(intent(action = "reply").putExtra(Sendrealm.EXTRA_PAYLOAD, raw))
        assertNull(result)
        assertNull(sdk.getDiagnostics(app).lastOpenPayload)
        assertTrue(sdk.testingRecentOpenKeys(app).isEmpty())
    }

    @Test
    fun blankUrlCannotCreateExternalIntent() {
        assertNull(launch("  "))
    }

    @Test
    fun bareDomainBecomesHttpsWithoutLosingQuery() {
        assertEquals("https://example.test/view?id=3", launch(" example.test/view?id=3 ")?.dataString)
    }

    @Test
    fun externalIntentPassesAllAttributionToApp() {
        val intent = requireNotNull(launch("shop://order"))
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertTrue(intent.hasCategory(Intent.CATEGORY_BROWSABLE))
        val result = requireNotNull(sdk.handleNotificationOpen(intent))
        assertEquals("d", result.deliveryId)
        assertEquals("c", result.clickId)
        assertEquals("view", result.actionIdentifier)
        assertEquals("shop://order", result.launchUrl)
    }

    @Test
    fun blankAndroidOverrideFallsBackToSharedLaunchUrl() {
        val payload = """{"metadata":{"android_launch_url":" ","launch_url":"shop://fallback"}}"""
        assertEquals("shop://fallback", sdk.testingResolveLaunchUrl("\n", payload))
    }

    @Test
    fun iosOnlyUrlIsNotAnAndroidDestination() {
        val payload = """{"metadata":{"ios_launch_url":"ios://home"}}"""
        assertNull(sdk.testingResolveLaunchUrl(null, payload))
    }

    // Foreground, data-only payloads without an ID trigger no network tracking.
    private fun silent() = sdk.onSilentNotificationReceived(
        app, SendrealmPayload(metadata = SendrealmMetadata(dataOnly = true)), """{"data":{}}"""
    )

    @Test
    fun overlappingActivitiesStayForegroundUntilLastStop() {
        lifecycle.onActivityStarted(activity)
        val other = Robolectric.buildActivity(Activity::class.java).get()
        lifecycle.onActivityStarted(other)
        lifecycle.onActivityStopped(activity)
        assertTrue(silent().isForeground)
        lifecycle.onActivityStopped(other)
        // Opt-out suppresses background tracking while still exposing the lifecycle state.
        sdk.testingSetState(app, subscribed = false)
        assertFalse(silent().isForeground)
    }

    @Test
    fun extraStopDoesNotRequireTwoStartsToReachForeground() {
        lifecycle.onActivityStopped(activity)
        lifecycle.onActivityStarted(activity)
        assertTrue(silent().isForeground)
    }

    @Test
    fun pausingDoesNotHideAStartedActivity() {
        lifecycle.onActivityStarted(activity)
        lifecycle.onActivityPaused(activity)
        assertTrue(silent().isForeground)
    }

    @Test
    fun silentListenerExceptionDoesNotBlockOtherHandlers() {
        lifecycle.onActivityStarted(activity)
        var deliveries = 0
        sdk.addSilentNotificationListener { throw IllegalStateException("test") }
        sdk.addSilentNotificationListener { deliveries++ }
        silent()
        assertEquals(1, deliveries)
    }

    @Test
    fun removingSilentListenerStopsDeliveryButKeepsDiagnostics() {
        lifecycle.onActivityStarted(activity)
        var deliveries = 0
        val listener = SendrealmSilentNotificationListener { deliveries++ }
        sdk.addSilentNotificationListener(listener)
        sdk.removeSilentNotificationListener(listener)
        silent()
        assertEquals(0, deliveries)
        assertEquals("""{"data":{}}""", sdk.getDiagnostics(app).lastNotificationPayload)
    }

    @Test
    fun foregroundListenerCanSuppressASingleMessage() {
        lifecycle.onActivityStarted(activity)
        val listener = SendrealmForegroundNotificationListener { it.preventDefault() }
        sdk.addForegroundNotificationListener(listener)
        assertFalse(sdk.onNotificationReceived(app, SendrealmPayload(), "{}").shouldDisplay)
        sdk.removeForegroundNotificationListener(listener)
        assertTrue(sdk.onNotificationReceived(app, SendrealmPayload(), "{}").shouldDisplay)
    }

    @Test
    fun foregroundSilentPayloadDoesNotBecomeAClickOrVisibleAlert() {
        lifecycle.onActivityStarted(activity)
        sdk.addNotificationClickListener { fail("unexpected click") }
        sdk.addForegroundNotificationListener { fail("unexpected visible alert") }
        silent()
        assertNull(sdk.getDiagnostics(app).lastOpenPayload)
        assertEquals(0, sdk.testingQueueCounts(app).events)
    }

    @Test
    fun foregroundDisplayCanBeRestoredAfterGlobalSuppression() {
        sdk.setForegroundPresentation(app, SendrealmForegroundPresentationOptions(display = false))
        assertFalse(sdk.shouldDisplayForegroundNotification(app))
        sdk.setForegroundPresentation(app, SendrealmForegroundPresentationOptions())
        assertTrue(sdk.shouldDisplayForegroundNotification(app))
    }
}
