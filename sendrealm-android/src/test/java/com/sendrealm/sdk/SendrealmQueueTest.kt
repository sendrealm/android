package com.sendrealm.sdk

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SendrealmQueueTest {
    private lateinit var context: Context
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        server = MockWebServer()
        server.start()
        Sendrealm.testingResetState(context)
        Sendrealm.testingSetState(
            context = context,
            baseUrl = server.url("/").toString(),
            deviceId = "device_123",
            registrationToken = "fcm-token",
            subscribed = true,
            permissionGranted = true
        )
    }

    @After
    fun tearDown() {
        Sendrealm.testingResetState(context)
        server.shutdown()
    }

    @Test
    fun failedTagsAndEventsQueueThenFlushClearsAfterSuccess() {
        server.enqueue(status(500))
        val tagsResult = awaitBooleanCallback { callback ->
            Sendrealm.addTags(
                mapOf(
                    "plan" to "pro",
                    "signed_in" to true,
                    "removed" to null
                ),
                callback
            )
        }

        assertTrue(tagsResult)
        val initialTagsRequest = takeRequestBody()
        assertEquals("/v1/tags", initialTagsRequest.path)
        assertEquals("pro", initialTagsRequest.body["tags"].asJsonObject["plan"].asString)
        assertTrue(initialTagsRequest.body["tags"].asJsonObject["removed"].isJsonNull)

        server.enqueue(status(500))
        val eventResult = awaitBooleanCallback { callback ->
            Sendrealm.trackEvent(
                "checkout_completed",
                mapOf("order_id" to "order_123", "amount" to 42),
                callback
            )
        }

        assertTrue(eventResult)
        val initialEventRequest = takeRequestBody()
        assertEquals("/v1/track", initialEventRequest.path)
        assertEquals("checkout_completed", initialEventRequest.body["event_type"].asString)
        assertEquals("order_123", initialEventRequest.body["properties"].asJsonObject["order_id"].asString)

        val queuedEventKey = Sendrealm.testingQueuedEvents(context)
            .first()["idempotencyKey"] as String
        assertTrue(queuedEventKey.startsWith("checkout_completed-"))
        assertEquals(1, Sendrealm.testingQueueCounts(context).events)
        assertEquals(3, Sendrealm.testingQueueCounts(context).tags)
        assertTrue(Sendrealm.testingQueuedTags(context).containsKey("removed"))
        assertNull(Sendrealm.testingQueuedTags(context)["removed"])

        server.enqueue(status(500))
        server.enqueue(status(500))
        Sendrealm.testingFlushPendingWorkBlocking(context)

        val failedTagsFlush = takeRequestBody()
        val failedEventFlush = takeRequestBody()
        assertEquals("/v1/tags", failedTagsFlush.path)
        assertEquals("/v1/track", failedEventFlush.path)
        assertEquals(queuedEventKey, failedEventFlush.body["idempotency_key"].asString)
        assertEquals(1, Sendrealm.testingQueueCounts(context).events)
        assertEquals(3, Sendrealm.testingQueueCounts(context).tags)

        server.enqueue(status(200))
        server.enqueue(status(200))
        Sendrealm.testingFlushPendingWorkBlocking(context)

        assertEquals("/v1/tags", takeRequestBody().path)
        assertEquals("/v1/track", takeRequestBody().path)
        assertEquals(0, Sendrealm.testingQueueCounts(context).events)
        assertEquals(0, Sendrealm.testingQueueCounts(context).tags)
    }

    @Test
    fun subscriptionRetryPreservesIdempotencyKeyAndBacksOff() {
        Sendrealm.testingEnqueueSubscription(
            context = context,
            subscribed = false,
            registrationId = "fcm-token",
            reason = "opt_out_failed"
        )
        val original = Sendrealm.testingQueuedSubscriptions(context).single()
        val originalKey = original["idempotencyKey"] as String
        val originalNextAttemptAt = original["nextAttemptAt"] as Long

        server.enqueue(status(503))
        Sendrealm.testingFlushPendingWorkBlocking(context)

        val request = takeRequestBody()
        assertEquals("/v1/subscription", request.path)
        assertFalse(request.body["subscribed"].asBoolean)
        assertEquals("fcm-token", request.body["registration_id"].asString)
        assertEquals(originalKey, request.body["idempotency_key"].asString)

        val retried = Sendrealm.testingQueuedSubscriptions(context).single()
        assertEquals(originalKey, retried["idempotencyKey"])
        assertEquals(1, retried["retryCount"])
        assertTrue((retried["nextAttemptAt"] as Long) > originalNextAttemptAt)

        Sendrealm.testingFlushPendingWorkBlocking(context)
        assertNull(server.takeRequest(200, TimeUnit.MILLISECONDS))
        assertEquals(1, Sendrealm.testingQueuedSubscriptions(context).size)
    }

    @Test
    fun registrationQueueDeduplicatesTokensAndLimitsStoredItems() {
        repeat(1001) { index ->
            Sendrealm.testingEnqueueRegistration(
                context = context,
                registrationId = "token_$index",
                reason = "test"
            )
        }
        Sendrealm.testingEnqueueRegistration(
            context = context,
            registrationId = "token_1000",
            reason = "latest"
        )

        val registrations = Sendrealm.testingQueuedRegistrations(context)

        assertEquals(1000, registrations.size)
        assertFalse(registrations.any { it["registrationId"] == "token_0" })
        assertEquals(1, registrations.count { it["registrationId"] == "token_1000" })
        assertEquals("latest", registrations.last()["reason"])
        assertNotNull(registrations.last()["idempotencyKey"])
    }

    @Test
    fun retryDelayIsExponentialAndCapped() {
        assertEquals(1_000L, Sendrealm.testingRetryDelayMs(0))
        assertEquals(2_000L, Sendrealm.testingRetryDelayMs(1))
        assertEquals(256_000L, Sendrealm.testingRetryDelayMs(20))
    }

    @Test
    fun firstFailedEventAndRetryShareAnIdempotencyKey() {
        server.enqueue(status(503))
        assertTrue(awaitBooleanCallback { Sendrealm.trackEvent("paid", callback = it) })
        val key = takeRequestBody().body["idempotency_key"].asString
        server.enqueue(status(200))
        Sendrealm.testingFlushPendingWorkBlocking(context)
        assertEquals(key, takeRequestBody().body["idempotency_key"].asString)
    }

    @Test
    fun failedNotificationDeliveryRetainsOriginalKeyAndAttribution() {
        server.enqueue(status(503))
        val payload = SendrealmPayload(metadata = SendrealmMetadata(notificationId = "n"))
        server.enqueue(status(503))
        Sendrealm.onNotificationReceived(context, payload, "{}")
        val attempts = List(2) { takeRequestBody().body }
        waitUntil { Sendrealm.testingQueuedEvents(context).size == 2 }
        val delivery = attempts.single { it["event_type"].asString == "delivery" }
        val queued = Sendrealm.testingQueuedEvents(context).single { it["eventType"] == "delivery" }
        assertEquals("n", queued["notificationId"])
        assertEquals(delivery["idempotency_key"].asString, queued["idempotencyKey"])
    }

    @Test
    fun failedBackgroundEventUsesTheSameKeyWhenQueued() {
        server.enqueue(status(503))
        Sendrealm.onSilentNotificationReceived(context, SendrealmPayload(), "{}")
        val request = takeRequestBody().body
        waitUntil { Sendrealm.testingQueuedEvents(context).isNotEmpty() }
        assertEquals("background_notification_received", request["event_type"].asString)
        assertEquals(request["idempotency_key"].asString, Sendrealm.testingQueuedEvents(context).single()["idempotencyKey"])
    }

    @Test
    fun twoIdenticalOfflineEventsRemainDistinct() {
        repeat(2) {
            server.enqueue(status(500))
            assertTrue(awaitBooleanCallback { Sendrealm.trackEvent("open", callback = it) })
        }
        assertEquals(2, Sendrealm.testingQueuedEvents(context).map { it["idempotencyKey"] }.toSet().size)
    }

    @Test
    fun partialFlushRemovesOnlySuccessfulEvents() {
        listOf("first", "second").forEach { name ->
            server.enqueue(status(500))
            assertTrue(awaitBooleanCallback { Sendrealm.trackEvent(name, callback = it) })
        }
        server.enqueue(status(503))
        server.enqueue(status(200))
        Sendrealm.testingFlushPendingWorkBlocking(context)
        assertEquals("first", Sendrealm.testingQueuedEvents(context).single()["eventType"])
    }

    @Test
    fun missingDeviceDefersEventUntilInitialization() {
        Sendrealm.testingSetState(context, deviceId = null, baseUrl = server.url("/").toString())
        assertTrue(awaitBooleanCallback { Sendrealm.trackEvent("queued", callback = it) })
        assertEquals(0, server.requestCount)
        Sendrealm.testingSetState(context, deviceId = "new", baseUrl = server.url("/").toString())
        server.enqueue(status(202))
        Sendrealm.testingFlushPendingWorkBlocking(context)
        assertEquals("new", takeRequestBody().body["device_id"].asString)
        assertTrue(Sendrealm.testingQueuedEvents(context).isEmpty())
    }

    @Test
    fun failedEventWithNestedPropertiesPreservesTheOriginalPayload() {
        server.enqueue(status(500))
        val properties = mapOf("order" to mapOf("paid" to false, "items" to listOf("item")))
        assertTrue(awaitBooleanCallback { Sendrealm.trackEvent("order", properties, it) })
        val initial = takeRequestBody().body
        server.enqueue(status(200))
        Sendrealm.testingFlushPendingWorkBlocking(context)
        assertEquals(initial["properties"], takeRequestBody().body["properties"])
    }

    @Test
    fun tagRetriesMergeEditsWithLatestValueWinning() {
        server.enqueue(status(500))
        assertTrue(awaitBooleanCallback { Sendrealm.addTags(mapOf("plan" to "old", "paid" to false), it) })
        server.enqueue(status(500))
        assertTrue(awaitBooleanCallback { Sendrealm.addTag("plan", "new", it) })
        assertEquals(mapOf("plan" to "new", "paid" to false), Sendrealm.testingQueuedTags(context))
    }

    @Test
    fun removingOfflineTagSupersedesItsQueuedValue() {
        server.enqueue(status(500))
        assertTrue(awaitBooleanCallback { Sendrealm.addTag("region", "south", it) })
        server.enqueue(status(500))
        assertTrue(awaitBooleanCallback { Sendrealm.removeTag("region", it) })
        assertEquals(mapOf("region" to null), Sendrealm.testingQueuedTags(context))
    }

    @Test
    fun tagNormalizationTrimsStringsAndPreservesZeroAndFalse() {
        server.enqueue(status(200))
        val tags = mapOf("city" to "  Rio ", "flag" to false, "count" to 0, "empty" to "  ")
        assertTrue(awaitBooleanCallback { Sendrealm.addTags(tags, it) })
        val sent = takeRequestBody().body["tags"].asJsonObject
        assertEquals("Rio", sent["city"].asString)
        assertFalse(sent["flag"].asBoolean)
        assertEquals(0, sent["count"].asInt)
        assertTrue(sent["empty"].isJsonNull)
    }

    @Test
    fun queuedTagsWaitForDeviceBeforeFlushing() {
        server.enqueue(status(503))
        assertTrue(awaitBooleanCallback { Sendrealm.addTag("tier", "paid", it) })
        Sendrealm.testingSetState(context, deviceId = null)
        Sendrealm.testingFlushPendingWorkBlocking(context)
        assertEquals(mapOf("tier" to "paid"), Sendrealm.testingQueuedTags(context))
    }

    @Test
    fun optInRetryUsesRotatedToken() {
        Sendrealm.testingEnqueueSubscription(context, true, "old")
        server.enqueue(status(200))
        Sendrealm.testingFlushPendingWorkBlocking(context)
        assertEquals("fcm-token", takeRequestBody().body["registration_id"].asString)
    }

    @Test
    fun optOutRetryTargetsOriginalTokenAfterRotation() {
        Sendrealm.testingEnqueueSubscription(context, false, "old")
        server.enqueue(status(200))
        Sendrealm.testingFlushPendingWorkBlocking(context)
        assertEquals("old", takeRequestBody().body["registration_id"].asString)
        assertTrue(Sendrealm.isOptedOut(context))
    }

    @Test
    fun optInRetryFallsBackToQueuedTokenWhenCacheIsMissing() {
        Sendrealm.testingSetState(context, baseUrl = server.url("/").toString(), registrationToken = null)
        Sendrealm.testingEnqueueSubscription(context, true, "queued")
        server.enqueue(status(200))
        Sendrealm.testingFlushPendingWorkBlocking(context)
        assertEquals("queued", takeRequestBody().body["registration_id"].asString)
    }

    @Test
    fun retryWithoutStateChangeDoesNotNotifySubscriptionObserversTwice() {
        val events = mutableListOf<Boolean>()
        Sendrealm.addSubscriptionObserver { events.add(it) }
        Sendrealm.testingEnqueueSubscription(context, true)
        server.enqueue(status(200))
        Sendrealm.testingFlushPendingWorkBlocking(context)
        assertEquals(listOf(true), events)
        assertTrue(Sendrealm.testingQueuedSubscriptions(context).isEmpty())
    }

    @Test
    fun failedLiveActivityRegistrationDoesNotQueueAnFcmRegistration() {
        server.enqueue(status(503))
        assertFalse(awaitBooleanCallback { Sendrealm.registerLiveActivityToken("t", callback = it) })
        assertEquals("android_registration", takeRequestBody().body["token_type"].asString)
        assertTrue(Sendrealm.testingQueuedRegistrations(context).isEmpty())
    }

    @Test
    fun liveActivityDeletionKeepsCustomAttributesAndActivityId() {
        server.enqueue(status(200))
        assertTrue(awaitBooleanCallback {
            Sendrealm.deleteLiveActivityToken("t", "a", activityType = "Trip", attributesType = "Details", callback = it)
        })
        val request = takeRequestBody()
        assertEquals("/v1/live-activities/tokens", request.path)
        assertEquals("a", request.body["activity_id"].asString)
        assertEquals("Trip", request.body["activity_type"].asString)
        assertEquals("Details", request.body["attributes_type"].asString)
    }

    @Test
    fun rejectedLiveActivityDeletionLeavesPushSubscriptionUnchanged() {
        server.enqueue(status(403))
        assertFalse(awaitBooleanCallback { Sendrealm.deleteLiveActivityToken("t", callback = it) })
        assertTrue(Sendrealm.isSubscribed())
        assertEquals("fcm-token", Sendrealm.getState().registrationToken)
    }

    private fun status(code: Int): MockResponse =
        MockResponse()
            .setResponseCode(code)
            .setHeader("Content-Type", "application/json")
            .setBody(if (code in 200..299) "{}" else """{"error":{"message":"failed"}}""")

    private fun awaitBooleanCallback(block: (((Boolean) -> Unit) -> Unit)): Boolean {
        var result: Boolean? = null
        block { success -> result = success }
        waitUntil { result != null }
        return result ?: false
    }

    private fun waitUntil(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 3_000
        while (!condition() && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(condition())
    }

    private fun takeRequestBody(): RecordedJsonRequest {
        val request = server.takeRequest(2, TimeUnit.SECONDS)
            ?: throw AssertionError("Expected mock server request")
        return RecordedJsonRequest(
            path = request.path?.substringBefore("?").orEmpty(),
            body = JsonParser.parseString(request.body.readUtf8()).asJsonObject
        )
    }

    private data class RecordedJsonRequest(
        val path: String,
        val body: JsonObject
    )
}
