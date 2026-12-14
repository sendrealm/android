# Sendrealm Android SDK

Android SDK for Sendrealm mobile push notifications.

Full installation, setup, and API documentation is maintained at:

https://docs.sendrealm.com

Maven artifact: `com.sendrealm:sendrealm-android`

## Install 0.2.0

Gradle resolves the SDK from Maven Central and Firebase dependencies from
Google's Maven repository. Check that `settings.gradle.kts` includes both.

```kotlin
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}
```

Add the dependency to your app's `build.gradle.kts`.

```kotlin
dependencies {
    implementation("com.sendrealm:sendrealm-android:0.2.0")
}
```

If you previously used the local Maven bundle, remove its `exclusiveContent`
block to use Maven Central. For local installation, follow the
[0.2.0 Maven bundle instructions](https://github.com/sendrealm/android/releases/tag/android-sdk-v0.2.0).

## Data-only pushes

Starting in 0.2.0, register for FCM without asking for notification permission.
Install the listener in `Application.onCreate` so it is ready when Android starts
your process for a background delivery.

```kotlin
import android.app.Application
import com.sendrealm.sdk.Sendrealm
import com.sendrealm.sdk.SendrealmConfig
import com.sendrealm.sdk.SendrealmSilentNotificationListener

class MyApplication : Application() {
    private val listener = SendrealmSilentNotificationListener { event ->
        val data = event.payload.data ?: return@SendrealmSilentNotificationListener
        if (data["kind"] == "sync") {
            // Enqueue your app's refresh work here.
        }
    }

    override fun onCreate() {
        super.onCreate()
        Sendrealm.addSilentNotificationListener(this, listener)
        Sendrealm.initialize(
            this,
            "YOUR_PUSH_APP_ID",
            SendrealmConfig().setRegisterForDataOnlyPush(true)
        )
    }
}
```

Declare the application class in your manifest. If your app already initializes
Sendrealm elsewhere, keep a single initialization and register the listener early.
Use `Sendrealm.removeSilentNotificationListener(listener)` to unsubscribe a listener.

Data-only pushes never create a notification. The callback runs on the FCM
service thread. Keep it short and use WorkManager for longer tasks. Delivery
is best effort and Android may delay it during Doze. Apps that also send
visible notifications can explicitly call `Sendrealm.requestPermission(activity)`
later. An explicit `optOut()` stays in effect until `optIn()`.
