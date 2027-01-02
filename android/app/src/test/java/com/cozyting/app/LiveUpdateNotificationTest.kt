package com.cozyting.app

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import com.cozyting.app.capture.CaptureEngineMode
import com.cozyting.app.capture.CaptureScopeMode
import com.cozyting.app.capture.SilenceRecoverySnapshot
import com.cozyting.app.cast.CastNotificationFormatter
import com.cozyting.app.cast.MediaControlDispatchPolicy
import com.cozyting.app.cast.NowPlayingInfo
import com.cozyting.app.cast.NowPlayingTracker
import com.cozyting.app.compat.LiveUpdateNotificationCompat
import com.cozyting.app.compat.NotificationPermissionCompat
import com.cozyting.app.ui.AppLanguage
import com.cozyting.app.ui.AppLocaleManager
import com.cozyting.app.ui.PrefsCastSettingsStore
import com.cozyting.app.ui.SharedMasterVolumeMuteState
import com.cozyting.app.ui.SharedSpeakerVolumeSyncState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LiveUpdateNotificationTest {

    @Before
    fun setUp() {
        resetState()
    }

    @After
    fun tearDown() {
        resetState()
    }

    private fun resetState() {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences(PrefsCastSettingsStore.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        AppLocaleManager.saveSelectedLanguage(app, AppLanguage.SYSTEM)
        SettingsActivity.liveUpdateSdkIntOverrideForTest = null
        SharedMasterVolumeMuteState.resetForTest()
        SharedSpeakerVolumeSyncState.resetForTest()
        CastService.running.set(false)
        CastService.handle = 0L
        CastService.paused = false
        CastService.source = "app"
        CastService.activeEngineMode = CaptureEngineMode.STANDARD
        CastService.activeScopeMode = CaptureScopeMode.SINGLE_APP
        CastService.targetPackage = ""
        CastService.targetLabel = ""
        CastService.lastStats = ""
        CastService.lastFailMessage = ""
        CastService.silenceHintMessage = ""
        CastService.silenceRecoveryState = SilenceRecoverySnapshot()
        CastService.targetChangeListener = null
        CastService.clearActiveReceiverIps()
        CastService.clearRecentEventsForTest()
    }

    @Test
    fun manifestDeclaresPostPromotedNotificationsAsNonRuntimePermission() {
        val app = RuntimeEnvironment.getApplication()
        @Suppress("DEPRECATION")
        val pkgInfo = app.packageManager.getPackageInfo(
            app.packageName,
            android.content.pm.PackageManager.GET_PERMISSIONS,
        )
        val requested = pkgInfo.requestedPermissions?.toSet().orEmpty()
        assertTrue(
            "AndroidManifest.xml must declare android.permission.POST_PROMOTED_NOTIFICATIONS",
            requested.contains("android.permission.POST_PROMOTED_NOTIFICATIONS"),
        )
        // Non-runtime permission must never be added to cold-start runtime requests
        assertFalse(
            NotificationPermissionCompat.runtimePermissionsForColdStart(36)
                .contains("android.permission.POST_PROMOTED_NOTIFICATIONS"),
        )
    }

    @Test
    fun liveUpdateCompatHelper_appliesOnlyOnApi36WhenEnabledAndSanitizesShortText() {
        val app = RuntimeEnvironment.getApplication()
        val channel = LiveUpdateNotificationCompat.createSilentLiveChannel(
            channelId = CastService.LIVE_CHANNEL,
            name = "Live",
            description = "Silent live capsule",
        )
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, channel.importance)
        assertNull(channel.sound)
        assertFalse(channel.shouldVibrate())
        assertFalse(channel.shouldShowLights())
        assertFalse(channel.canShowBadge())

        assertNull(LiveUpdateNotificationCompat.sanitizeShortCriticalText(null))
        assertNull(LiveUpdateNotificationCompat.sanitizeShortCriticalText("   "))
        assertEquals("2台·35%", LiveUpdateNotificationCompat.sanitizeShortCriticalText("  2台·35%  "))
        val truncated = LiveUpdateNotificationCompat.sanitizeShortCriticalText("1234567890")
        assertNotNull(truncated)
        assertTrue(truncated!!.length <= LiveUpdateNotificationCompat.MAX_SHORT_CRITICAL_TEXT_LENGTH)
        assertTrue(truncated.endsWith("…"))

        // 1) API 36 + enabled -> sets EXTRA_REQUEST_PROMOTED_ONGOING and applies short critical text
        var capturedShortText: String? = null
        val builder36 = Notification.Builder(app, CastService.LIVE_CHANNEL)
            .setContentTitle("Test")
            .setSmallIcon(R.drawable.ic_stat_miplay)
            .setOngoing(true)
        val applied36 = LiveUpdateNotificationCompat.applyLiveUpdate(
            builder = builder36,
            enabled = true,
            shortCriticalText = "2台·35%",
            sdkInt = 36,
            shortCriticalTextApplier = { _, text -> capturedShortText = text },
        )
        val notif36 = builder36.build()
        assertTrue(applied36)
        assertTrue(notif36.extras.getBoolean(LiveUpdateNotificationCompat.EXTRA_REQUEST_PROMOTED_ONGOING, false))
        assertEquals("2台·35%", capturedShortText)

        // 2) API 36 + user disabled -> no promoted ongoing extra, no short text
        var capturedDisabled: String? = null
        val builderDisabled = Notification.Builder(app, CastService.CHANNEL)
            .setContentTitle("Test")
            .setSmallIcon(R.drawable.ic_stat_miplay)
            .setOngoing(true)
        val appliedDisabled = LiveUpdateNotificationCompat.applyLiveUpdate(
            builder = builderDisabled,
            enabled = false,
            shortCriticalText = "2台·35%",
            sdkInt = 36,
            shortCriticalTextApplier = { _, text -> capturedDisabled = text },
        )
        val notifDisabled = builderDisabled.build()
        assertFalse(appliedDisabled)
        assertFalse(notifDisabled.extras.getBoolean(LiveUpdateNotificationCompat.EXTRA_REQUEST_PROMOTED_ONGOING, false))
        assertNull(capturedDisabled)

        // 3) API 35 (< 36) -> graceful fallback, no promoted ongoing extra
        var capturedLegacy: String? = null
        val builder35 = Notification.Builder(app, CastService.CHANNEL)
            .setContentTitle("Test")
            .setSmallIcon(R.drawable.ic_stat_miplay)
            .setOngoing(true)
        val applied35 = LiveUpdateNotificationCompat.applyLiveUpdate(
            builder = builder35,
            enabled = true,
            shortCriticalText = "35%",
            sdkInt = 35,
            shortCriticalTextApplier = { _, text -> capturedLegacy = text },
        )
        val notif35 = builder35.build()
        assertFalse(applied35)
        assertFalse(notif35.extras.getBoolean(LiveUpdateNotificationCompat.EXTRA_REQUEST_PROMOTED_ONGOING, false))
        assertNull(capturedLegacy)
    }

    @Test
    fun capsuleShortTextAndTriLingualCopy_areConciseNaturalAndFreeOfTechJargon() {
        val app = RuntimeEnvironment.getApplication()
        val singleStats = """{"receivers":[{"ip":"192.0.2.10","ui_state":"streaming","state":2}]}"""
        val multiStats = """
            {"receivers":[
                {"ip":"192.0.2.10","ui_state":"streaming","state":2},
                {"ip":"192.0.2.11","ui_state":"streaming","state":2}
            ]}
        """.trimIndent()
        val connectingStats = """{"receivers":[{"ip":"192.0.2.10","ui_state":"connecting"}]}"""
        val reconnectingStats = """
            {"receivers":[
                {"ip":"192.0.2.10","ui_state":"streaming","state":2},
                {"ip":"192.0.2.11","ui_state":"reconnecting"}
            ]}
        """.trimIndent()

        val forbiddenJargon = listOf("API 36", "Live Updates", "Broadcast", "Promoted Ongoing", "PendingIntent")
        val settingsTitles = mutableSetOf<String>()
        val channelNames = mutableSetOf<String>()
        val mutedCapsules = mutableSetOf<String>()
        val pausedCapsules = mutableSetOf<String>()

        for (lang in listOf(AppLanguage.ZH_CN, AppLanguage.EN, AppLanguage.JA)) {
            AppLocaleManager.saveSelectedLanguage(app, lang)
            val ctx = AppLocaleManager.localizedContext(app)
            val capStrings = CastNotificationFormatter.CapsuleStrings.fromContext(ctx)

            val single = CastNotificationFormatter.formatCapsuleText(
                paused = false,
                statsJson = singleStats,
                volumePercent = 35,
                strings = capStrings,
            )
            assertEquals("35%", single)

            val multi = CastNotificationFormatter.formatCapsuleText(
                paused = false,
                statsJson = multiStats,
                volumePercent = 35,
                strings = capStrings,
            )
            assertTrue("Multi capsule text should stay <= 8 chars for $lang: $multi", multi.length <= 8)
            assertTrue(multi.contains("2") && multi.contains("35%"))

            val mutedSingle = CastNotificationFormatter.formatCapsuleText(
                paused = false,
                statsJson = singleStats,
                volumePercent = 0,
                isMuted = true,
                strings = capStrings,
            )
            assertTrue(mutedSingle.length <= 8)
            mutedCapsules += mutedSingle

            val mutedMulti = CastNotificationFormatter.formatCapsuleText(
                paused = false,
                statsJson = multiStats,
                volumePercent = 0,
                isMuted = true,
                strings = capStrings,
            )
            assertTrue(mutedMulti.length <= 8)
            assertTrue(mutedMulti.contains("2"))

            val pausedCap = CastNotificationFormatter.formatCapsuleText(
                paused = true,
                statsJson = multiStats,
                volumePercent = 35,
                strings = capStrings,
            )
            assertTrue(pausedCap.length <= 8)
            pausedCapsules += pausedCap

            val connCap = CastNotificationFormatter.formatCapsuleText(
                paused = false,
                statsJson = connectingStats,
                volumePercent = 35,
                strings = capStrings,
            )
            assertTrue(connCap.length <= 8)

            val reconnCap = CastNotificationFormatter.formatCapsuleText(
                paused = false,
                statsJson = reconnectingStats,
                volumePercent = 35,
                strings = capStrings,
            )
            assertTrue(reconnCap.length <= 8)

            val userVisibleStrings = listOf(
                ctx.getString(R.string.cast_live_channel_name),
                ctx.getString(R.string.cast_live_channel_desc),
                ctx.getString(R.string.settings_live_capsule_title),
                ctx.getString(R.string.settings_live_capsule_sub),
                ctx.getString(R.string.cast_action_prev),
                ctx.getString(R.string.cast_action_play),
                ctx.getString(R.string.cast_action_next),
                ctx.getString(R.string.cast_action_mute),
                ctx.getString(R.string.cast_action_unmute),
            )
            for (text in userVisibleStrings) {
                assertTrue("String must not be blank for $lang", text.isNotBlank())
                for (jargon in forbiddenJargon) {
                    assertFalse(
                        "User-visible copy must not leak jargon '$jargon' in $lang: $text",
                        text.contains(jargon, ignoreCase = true),
                    )
                }
            }
            settingsTitles += ctx.getString(R.string.settings_live_capsule_title)
            channelNames += ctx.getString(R.string.cast_live_channel_name)
        }

        assertEquals(3, settingsTitles.size)
        assertEquals(3, channelNames.size)
        assertEquals(3, mutedCapsules.size)
        assertEquals(3, pausedCapsules.size)
    }

    @Test
    fun castServiceNotification_compliesWithAndroid16LiveUpdates_usesDirectActivityContentIntent_andSetsAlbumArt() {
        val app = RuntimeEnvironment.getApplication()
        AppLocaleManager.saveSelectedLanguage(app, AppLanguage.ZH_CN)
        val settings = PrefsCastSettingsStore(app)
        assertTrue("Live capsule toggle must default to ON", settings.liveUpdateCapsuleEnabled)

        val controller = Robolectric.buildService(CastService::class.java).create()
        val service = controller.get()
        service.liveUpdateSdkIntOverrideForTest = 36
        var capturedShortText: String? = null
        service.shortCriticalTextApplierForTest = { _, text -> capturedShortText = text }

        val art = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        CastService.running.set(true)
        CastService.source = "app"
        CastService.paused = false
        CastService.targetPackage = "com.example.music"
        CastService.targetLabel = "示例音乐"
        CastService.setActiveReceiverIps(listOf("192.0.2.10", "192.0.2.11"))
        CastService.lastStats = """
            {"receivers":[
                {"ip":"192.0.2.10","ui_state":"streaming","state":2},
                {"ip":"192.0.2.11","ui_state":"streaming","state":2}
            ]}
        """.trimIndent()
        service.setNotificationVolumeForTest(35)
        service.setLatestNowPlayingForTest(
            NowPlayingInfo(
                title = "Night Drive",
                artist = "Synthwave Band",
                durationMs = 210_000L,
                positionMs = 15_000L,
                isPlaying = true,
                artwork = art,
                sourcePackage = "com.example.music",
                available = true,
                placeholderReasonZh = "",
            ),
        )

        service.updateNotification(force = true)

        val nm = service.getSystemService(NotificationManager::class.java)
        val liveChannel = nm.getNotificationChannel(CastService.LIVE_CHANNEL)
        assertNotNull("API 36+ must create silent LIVE_CHANNEL", liveChannel)
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, liveChannel.importance)
        assertNull(liveChannel.sound)
        assertFalse(liveChannel.shouldVibrate())
        assertFalse(liveChannel.shouldShowLights())

        val notif = shadowOf(nm).getNotification(CastService.NOTIF_ID)
        assertNotNull(notif)
        assertEquals(CastService.LIVE_CHANNEL, notif.channelId)
        assertTrue((notif.flags and Notification.FLAG_ONGOING_EVENT) != 0)
        assertTrue((notif.flags and Notification.FLAG_ONLY_ALERT_ONCE) != 0)
        assertTrue(notif.extras.getBoolean(LiveUpdateNotificationCompat.EXTRA_REQUEST_PROMOTED_ONGOING, false))
        assertEquals("2台·35%", capturedShortText)
        assertFalse(
            "Live Updates notification must NEVER be colorized",
            notif.extras.getBoolean(Notification.EXTRA_COLORIZED, false),
        )
        @Suppress("DEPRECATION")
        assertNull("Live Updates notification must NEVER use RemoteViews contentView", notif.contentView)
        @Suppress("DEPRECATION")
        assertNull("Live Updates notification must NEVER use RemoteViews bigContentView", notif.bigContentView)
        @Suppress("DEPRECATION")
        assertNull("Live Updates notification must NEVER use RemoteViews headsUpContentView", notif.headsUpContentView)
        assertNotNull("Album art large icon must be attached when artwork is available", notif.getLargeIcon())
        assertEquals("Night Drive · Synthwave Band", notif.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString())

        // Direct Activity PendingIntent targeting QuickCastPanelActivity (ZERO trampoline!)
        val contentIntent = notif.contentIntent
        assertNotNull(contentIntent)
        val shadowPi = shadowOf(contentIntent)
        assertTrue("contentIntent must be an Activity PendingIntent (no trampoline)", shadowPi.isActivity)
        assertFalse("contentIntent must NOT use a BroadcastReceiver trampoline", shadowPi.isBroadcast)
        assertFalse("contentIntent must NOT use a Service trampoline", shadowPi.isService)
        assertEquals(QuickCastPanelActivity::class.java.name, shadowPi.savedIntent.component?.className)

        // Turning off Live Updates toggle in settings smoothly degrades to legacy IMPORTANCE_LOW channel
        settings.liveUpdateCapsuleEnabled = false
        capturedShortText = null
        service.onStartCommand(
            Intent(service, CastService::class.java).setAction(CastService.ACTION_REFRESH_NOTIFICATION),
            0,
            1,
        )
        val fallbackNotif = shadowOf(nm).getNotification(CastService.NOTIF_ID)
        assertEquals(CastService.CHANNEL, fallbackNotif.channelId)
        assertFalse(fallbackNotif.extras.getBoolean(LiveUpdateNotificationCompat.EXTRA_REQUEST_PROMOTED_ONGOING, false))
        assertNull(capturedShortText)

        // API 34 (< 36) also smoothly degrades even when preference is true
        settings.liveUpdateCapsuleEnabled = true
        service.liveUpdateSdkIntOverrideForTest = 34
        capturedShortText = null
        service.updateNotification(force = true)
        val api34Notif = shadowOf(nm).getNotification(CastService.NOTIF_ID)
        assertEquals(CastService.CHANNEL, api34Notif.channelId)
        assertFalse(api34Notif.extras.getBoolean(LiveUpdateNotificationCompat.EXTRA_REQUEST_PROMOTED_ONGOING, false))
        assertNull(capturedShortText)

        art.recycle()
        controller.destroy()
    }

    @Test
    fun expandedActions_withActiveMediaSession_showPrevPlayPauseNextAndDispatchViaMediaControlPolicy() {
        val app = RuntimeEnvironment.getApplication()
        AppLocaleManager.saveSelectedLanguage(app, AppLanguage.ZH_CN)

        val controller = Robolectric.buildService(CastService::class.java).create()
        val service = controller.get()
        val mediaSession = MediaSession(service, "test-notif-controls")
        try {
            val mediaController = MediaController(service, mediaSession.sessionToken)
            var simulatedState: Int? = PlaybackState.STATE_PLAYING
            val sentButtons = mutableListOf<Int>()
            val sentTransport = mutableListOf<MediaControlDispatchPolicy.ControlAction>()

            val tracker = NowPlayingTracker(
                context = service,
                onUpdate = {},
                publishMetadata = true,
                ignoreSameStateProgressUpdates = true,
            ).apply {
                packageNameOverrideForTest = { "com.example.media3player" }
                playbackStateOverrideForTest = { simulatedState }
                isMedia3ServicePackageOverrideForTest = { true }
                dispatchMediaButtonOverrideForTest = { _, keyCode ->
                    sentButtons += keyCode
                    true
                }
                sendTransportOverrideForTest = { _, action ->
                    sentTransport += action
                }
            }

            CastService.running.set(true)
            CastService.source = "app"
            CastService.targetPackage = "com.example.media3player"
            CastService.targetLabel = "Media3 Player"
            CastService.lastStats = """{"receivers":[{"ip":"192.0.2.10","ui_state":"streaming","state":2}]}"""
            service.setSessionTrackerForTest(tracker)
            tracker.refreshControllersForTest(listOf(mediaController))

            val notifPlaying = service.buildNotification()
            val actionsPlaying = notifPlaying.actions.orEmpty()
            assertEquals("Active media session must expose exactly 3 quick actions", 3, actionsPlaying.size)
            assertEquals("上一首", actionsPlaying[0].title.toString())
            assertEquals("暂停", actionsPlaying[1].title.toString())
            assertEquals("下一首", actionsPlaying[2].title.toString())
            assertEquals(CastService.ACTION_MEDIA_PREVIOUS, shadowOf(actionsPlaying[0].actionIntent).savedIntent.action)
            assertEquals(CastService.ACTION_MEDIA_PLAY_PAUSE, shadowOf(actionsPlaying[1].actionIntent).savedIntent.action)
            assertEquals(CastService.ACTION_MEDIA_NEXT, shadowOf(actionsPlaying[2].actionIntent).savedIntent.action)

            // Dispatch Prev / Pause / Next through CastService -> NowPlayingTracker -> MediaControlDispatchPolicy
            service.onStartCommand(Intent(service, CastService::class.java).setAction(CastService.ACTION_MEDIA_PREVIOUS), 0, 1)
            service.onStartCommand(Intent(service, CastService::class.java).setAction(CastService.ACTION_MEDIA_PLAY_PAUSE), 0, 2)
            service.onStartCommand(Intent(service, CastService::class.java).setAction(CastService.ACTION_MEDIA_NEXT), 0, 3)

            assertEquals(
                listOf(
                    KeyEvent.KEYCODE_MEDIA_PREVIOUS,
                    KeyEvent.KEYCODE_MEDIA_PAUSE,
                    KeyEvent.KEYCODE_MEDIA_NEXT,
                ),
                sentButtons,
            )
            assertTrue(sentTransport.isEmpty())

            // When media session transitions to PAUSED -> middle action flips to "播放" and dispatches KEYCODE_MEDIA_PLAY
            sentButtons.clear()
            simulatedState = PlaybackState.STATE_PAUSED
            tracker.refreshControllersForTest(listOf(mediaController))

            val notifPaused = service.buildNotification()
            val actionsPaused = notifPaused.actions.orEmpty()
            assertEquals(3, actionsPaused.size)
            assertEquals("播放", actionsPaused[1].title.toString())

            service.onStartCommand(Intent(service, CastService::class.java).setAction(CastService.ACTION_MEDIA_PLAY_PAUSE), 0, 4)
            assertEquals(listOf(KeyEvent.KEYCODE_MEDIA_PLAY), sentButtons)

            tracker.stop()
        } finally {
            mediaSession.release()
            controller.destroy()
        }
    }

    @Test
    fun expandedActions_withoutMediaSession_showMuteAndStopAndToggleMuteSafely() {
        val app = RuntimeEnvironment.getApplication()
        AppLocaleManager.saveSelectedLanguage(app, AppLanguage.ZH_CN)
        val settings = PrefsCastSettingsStore(app)
        settings.volumeGuardEnabled = true
        settings.volumeGuardSafeLimit = 60

        val controller = Robolectric.buildService(CastService::class.java).create()
        val service = controller.get()
        service.liveUpdateSdkIntOverrideForTest = 36
        var capturedShortText: String? = null
        service.shortCriticalTextApplierForTest = { _, text -> capturedShortText = text }

        CastService.running.set(true)
        CastService.source = "app"
        CastService.targetPackage = "com.example.music"
        CastService.targetLabel = "示例音乐"
        CastService.setActiveReceiverIps(listOf("192.0.2.10"))
        CastService.lastStats = """{"receivers":[{"ip":"192.0.2.10","ui_state":"streaming","state":2}]}"""
        service.setSessionTrackerForTest(null)
        service.setNotificationVolumeForTest(40)

        val notif = service.buildNotification()
        val actions = notif.actions.orEmpty()
        assertEquals("Without active media session, must expose Mute + Stop (<= 3 actions)", 2, actions.size)
        assertEquals("静音", actions[0].title.toString())
        assertEquals("停止", actions[1].title.toString())
        assertEquals(CastService.ACTION_TOGGLE_MUTE, shadowOf(actions[0].actionIntent).savedIntent.action)
        assertEquals(CastService.ACTION_STOP, shadowOf(actions[1].actionIntent).savedIntent.action)
        assertEquals("40%", capturedShortText)

        // Tap Mute -> volume becomes 0%, action becomes "取消静音", capsule becomes "静音"
        service.onStartCommand(Intent(service, CastService::class.java).setAction(CastService.ACTION_TOGGLE_MUTE), 0, 1)
        val nm = shadowOf(service.getSystemService(NotificationManager::class.java))
        val mutedNotif = nm.getNotification(CastService.NOTIF_ID)
        assertEquals(2, mutedNotif.actions.size)
        assertEquals("取消静音", mutedNotif.actions[0].title.toString())
        assertEquals("静音", capturedShortText)
        assertNotificationMuteVolumeState(settings, expectedVolume = 0, unsetFallback = 40)

        // Tap Unmute -> restores 40%, action returns to "静音", capsule returns to "40%"
        service.onStartCommand(Intent(service, CastService::class.java).setAction(CastService.ACTION_TOGGLE_MUTE), 0, 2)
        val unmutedNotif = nm.getNotification(CastService.NOTIF_ID)
        assertEquals("静音", unmutedNotif.actions[0].title.toString())
        assertEquals("40%", capturedShortText)
        assertNotificationMuteVolumeState(settings, expectedVolume = 40, unsetFallback = 0)

        // High-volume safety: muting from 80% then unmuting from background notification clamps to safeLimit (60%)
        service.setNotificationVolumeForTest(80)
        SharedMasterVolumeMuteState.recordMasterVolumeCommit(80, mapOf("192.0.2.10" to 80))
        service.onStartCommand(Intent(service, CastService::class.java).setAction(CastService.ACTION_TOGGLE_MUTE), 0, 3)
        assertEquals("静音", capturedShortText)
        service.onStartCommand(Intent(service, CastService::class.java).setAction(CastService.ACTION_TOGGLE_MUTE), 0, 4)
        assertEquals("60%", capturedShortText)
        assertNotificationMuteVolumeState(settings, expectedVolume = 60, unsetFallback = 0)

        controller.destroy()
    }

    @Test
    fun lowFrequencyUpdates_ignoreProgressTicks_debounceRapidVolume_andTeardownImmediatelyOnStop() {
        val app = RuntimeEnvironment.getApplication()
        AppLocaleManager.saveSelectedLanguage(app, AppLanguage.ZH_CN)

        val controller = Robolectric.buildService(CastService::class.java).create()
        val service = controller.get()
        service.liveUpdateSdkIntOverrideForTest = 36
        service.volumeNotifDebounceMsForTest = 500L
        val appliedShortTexts = mutableListOf<String>()
        service.shortCriticalTextApplierForTest = { _, text -> appliedShortTexts += text }

        CastService.running.set(true)
        CastService.source = "app"
        CastService.targetPackage = "com.example.music"
        CastService.targetLabel = "示例音乐"
        CastService.setActiveReceiverIps(listOf("192.0.2.10"))
        CastService.lastStats = """{"receivers":[{"ip":"192.0.2.10","ui_state":"streaming","state":2}]}"""
        service.setNotificationVolumeForTest(30)
        service.setLatestNowPlayingForTest(
            NowPlayingInfo(
                title = "Track One",
                artist = "Artist A",
                durationMs = 200_000L,
                positionMs = 1_000L,
                isPlaying = true,
                artwork = null,
                sourcePackage = "com.example.music",
                available = true,
                placeholderReasonZh = "",
            ),
        )

        // Initial post
        service.updateNotification(force = true)
        assertEquals(listOf("30%"), appliedShortTexts)

        // Progress-only updates (1s ticks) must NOT re-post notification
        for (sec in 2..10) {
            service.setLatestNowPlayingForTest(
                NowPlayingInfo(
                    title = "Track One",
                    artist = "Artist A",
                    durationMs = 200_000L,
                    positionMs = sec * 1_000L,
                    isPlaying = true,
                    artwork = null,
                    sourcePackage = "com.example.music",
                    available = true,
                    placeholderReasonZh = "",
                ),
            )
            service.updateNotification(force = false)
        }
        assertEquals("Progress-only ticks must never trigger extra notification updates", 1, appliedShortTexts.size)

        // Track metadata change DOES trigger an update
        service.setLatestNowPlayingForTest(
            NowPlayingInfo(
                title = "Track Two",
                artist = "Artist B",
                durationMs = 200_000L,
                positionMs = 0L,
                isPlaying = true,
                artwork = null,
                sourcePackage = "com.example.music",
                available = true,
                placeholderReasonZh = "",
            ),
        )
        service.updateNotification(force = false)
        assertEquals(2, appliedShortTexts.size)

        // Rapid volume adjustments are debounced into a SINGLE notification refresh
        for (vol in listOf(35, 40, 45, 55)) {
            service.onStartCommand(
                Intent(service, CastService::class.java)
                    .setAction(CastService.ACTION_VOLUME)
                    .putExtra(CastService.EXTRA_VOLUME, vol),
                0,
                vol,
            )
        }
        // Before debounce window elapses, no extra notification update has been posted
        assertEquals("Volume updates must be debounced", 2, appliedShortTexts.size)

        // Advance main looper past debounce window -> single refresh with final volume 55%
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(600))
        assertEquals(listOf("30%", "30%", "55%"), appliedShortTexts)

        // Schedule another volume change then immediately stop casting -> teardown cancels notification & pending debounce
        service.onStartCommand(
            Intent(service, CastService::class.java)
                .setAction(CastService.ACTION_VOLUME)
                .putExtra(CastService.EXTRA_VOLUME, 70),
            0,
            70,
        )
        service.stopCast(trigger = CastService.STOP_SOURCE_NOTIFICATION)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(600))

        val nm = shadowOf(service.getSystemService(NotificationManager::class.java))
        assertNull("Notification must be cancelled immediately when casting stops", nm.getNotification(CastService.NOTIF_ID))
        assertEquals("Cancelled debounce must never re-post after stop", 3, appliedShortTexts.size)

        controller.destroy()
    }

    @Test
    fun settingsActivity_showsLiveCapsuleToggleOnApi36DefaultOn_persistsAndRefreshesRunningService_andHidesBelowApi36() {
        val app = RuntimeEnvironment.getApplication()
        val settings = PrefsCastSettingsStore(app)
        assertTrue(settings.liveUpdateCapsuleEnabled)

        // 1) Below API 36 -> switch is hidden
        SettingsActivity.liveUpdateSdkIntOverrideForTest = 34
        val controller34 = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        val activity34 = controller34.get()
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(
            "Status bar live capsule switch should be hidden below API 36",
            activity34.window.decorView.findViewWithTag<View>(SettingsActivity.TAG_LIVE_UPDATE_CAPSULE_SWITCH),
        )
        controller34.pause().stop().destroy()

        // 2) API 36+ -> switch is visible, defaults ON, toggles OFF & notifies running CastService
        SettingsActivity.liveUpdateSdkIntOverrideForTest = 36
        CastService.running.set(true)
        val controller36 = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        val activity36 = controller36.get()
        shadowOf(Looper.getMainLooper()).idle()

        val toggleRow = activity36.window.decorView.findViewWithTag<View>(SettingsActivity.TAG_LIVE_UPDATE_CAPSULE_SWITCH)
        assertNotNull("Status bar live capsule switch must be visible on API 36+", toggleRow)

        toggleRow!!.performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(PrefsCastSettingsStore(app).liveUpdateCapsuleEnabled)
        val refreshIntent = shadowOf(activity36).nextStartedService
        assertNotNull("Toggling live capsule while casting must refresh active notification", refreshIntent)
        assertEquals(CastService.ACTION_REFRESH_NOTIFICATION, refreshIntent.action)

        toggleRow.performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(PrefsCastSettingsStore(app).liveUpdateCapsuleEnabled)

        controller36.pause().stop().destroy()
    }

    @Test
    fun nowPlayingTrackerRefresh_skipsRedundantPublishWhenUnchanged_andPublishesOnRealChange() {
        val controller = Robolectric.buildService(CastService::class.java).create()
        val service = controller.get()
        val mediaSession = MediaSession(service, "test-refresh-dedup")
        val art1 = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply {
            eraseColor(0xFF224466.toInt())
            setPixel(10, 10, 0xFF88AACC.toInt())
        }
        val art2Identical = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply {
            eraseColor(0xFF224466.toInt())
            setPixel(10, 10, 0xFF88AACC.toInt())
            // Force another mutation round-trip so generationId differs from art1
            setPixel(0, 0, 0xFF224466.toInt())
        }
        val art3Different = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply {
            eraseColor(0xFF993322.toInt())
        }
        try {
            val mediaController = MediaController(service, mediaSession.sessionToken)
            val shadowController = shadowOf(mediaController)
            shadowController.setMetadata(
                MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, "Midnight City")
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, "M83")
                    .putLong(MediaMetadata.METADATA_KEY_DURATION, 240_000L)
                    .putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, art1)
                    .build(),
            )
            shadowController.setPlaybackState(
                PlaybackState.Builder()
                    .setState(PlaybackState.STATE_PLAYING, 10_000L, 1.0f)
                    .build(),
            )
            val updates = mutableListOf<NowPlayingInfo>()

            val tracker = NowPlayingTracker(
                context = service,
                onUpdate = { updates += it },
                publishMetadata = true,
                ignoreSameStateProgressUpdates = true,
            ).apply {
                packageNameOverrideForTest = { "com.example.music" }
                activeSessionsProviderForTest = { listOf(mediaController) }
            }

            CastService.running.set(true)
            CastService.targetPackage = "com.example.music"

            tracker.start()
            assertEquals("Initial start must publish once", 1, updates.size)
            assertEquals("Midnight City", updates.last().title)
            assertEquals(true, updates.last().isPlaying)

            // Repeated polling refresh() with unchanged session/state/metadata must skip publish()
            tracker.refresh()
            tracker.refresh()
            assertEquals("Unchanged refresh() must skip redundant publish()", 1, updates.size)

            // Simulate progress tick + Binder-deserialized new Bitmap instance with identical pixels
            shadowController.setPlaybackState(
                PlaybackState.Builder()
                    .setState(PlaybackState.STATE_PLAYING, 20_000L, 1.0f)
                    .build(),
            )
            shadowController.setMetadata(
                MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, "Midnight City")
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, "M83")
                    .putLong(MediaMetadata.METADATA_KEY_DURATION, 240_000L)
                    .putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, art2Identical)
                    .build(),
            )
            tracker.refresh()
            assertEquals(
                "refresh() with same playing state and pixel-identical re-deserialized artwork must skip publish()",
                1,
                updates.size,
            )

            // Playback state change (PLAYING -> PAUSED) MUST publish on refresh()
            shadowController.setPlaybackState(
                PlaybackState.Builder()
                    .setState(PlaybackState.STATE_PAUSED, 20_000L, 0.0f)
                    .build(),
            )
            tracker.refresh()
            assertEquals(2, updates.size)
            assertEquals(false, updates.last().isPlaying)

            // Real metadata/artwork change MUST publish on refresh()
            shadowController.setMetadata(
                MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, "Outro")
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, "M83")
                    .putLong(MediaMetadata.METADATA_KEY_DURATION, 245_000L)
                    .putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, art3Different)
                    .build(),
            )
            tracker.refresh()
            assertEquals(3, updates.size)
            assertEquals("Outro", updates.last().title)

            // stop() resets fingerprint so subsequent start() publishes cleanly
            tracker.stop()
            tracker.start()
            assertEquals(4, updates.size)

            tracker.stop()
        } finally {
            art1.recycle()
            art2Identical.recycle()
            art3Different.recycle()
            mediaSession.release()
            controller.destroy()
        }
    }

    @Test
    fun computeNotificationSignature_ignoresBitmapGenerationId_andSkipsRepeatedNotifyForIdenticalArtwork() {
        val app = RuntimeEnvironment.getApplication()
        AppLocaleManager.saveSelectedLanguage(app, AppLanguage.ZH_CN)

        val controller = Robolectric.buildService(CastService::class.java).create()
        val service = controller.get()
        service.liveUpdateSdkIntOverrideForTest = 36
        val appliedShortTexts = mutableListOf<String>()
        service.shortCriticalTextApplierForTest = { _, text -> appliedShortTexts += text }

        val art1 = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply {
            eraseColor(0xFF336699.toInt())
            setPixel(12, 24, 0xFFEEDD33.toInt())
        }
        val art2 = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply {
            eraseColor(0xFF336699.toInt())
            setPixel(12, 24, 0xFFEEDD33.toInt())
            // Mutate and restore a pixel (bumps Skia generationId on real Android while keeping pixels identical)
            setPixel(0, 0, 0xFF112233.toInt())
            setPixel(0, 0, 0xFF336699.toInt())
        }
        val artDifferent = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply {
            eraseColor(0xFFAA3322.toInt())
        }

        try {
            assertTrue("Test precondition: art1 and art2 must be distinct instances", art1 !== art2)
            assertTrue("Test precondition: art1 and art2 must have identical pixel contents", art1.sameAs(art2))
            assertEquals(
                "Deterministic artworkSignature must match for two distinct pixel-identical Bitmaps",
                NowPlayingInfo.artworkSignature(art1),
                NowPlayingInfo.artworkSignature(art2),
            )
            assertNotEquals(
                "Deterministic artworkSignature must differ when pixel contents change",
                NowPlayingInfo.artworkSignature(art1),
                NowPlayingInfo.artworkSignature(artDifferent),
            )

            CastService.running.set(true)
            CastService.source = "app"
            CastService.paused = false
            CastService.targetPackage = "com.example.music"
            CastService.targetLabel = "示例音乐"
            CastService.setActiveReceiverIps(listOf("192.0.2.10"))
            CastService.lastStats = """{"receivers":[{"ip":"192.0.2.10","ui_state":"streaming","state":2}]}"""
            service.setNotificationVolumeForTest(35)

            val copy = CastNotificationFormatter.NotificationCopy(
                title = "Night Drive · Synthwave Band",
                collapsedText = "正在投送 · 1 台音箱",
                expandedText = null,
            )

            service.setLatestNowPlayingForTest(
                NowPlayingInfo(
                    title = "Night Drive",
                    artist = "Synthwave Band",
                    durationMs = 210_000L,
                    positionMs = 15_000L,
                    isPlaying = true,
                    artwork = art1,
                    sourcePackage = "com.example.music",
                    available = true,
                    placeholderReasonZh = "",
                ),
            )
            val sig1 = service.computeNotificationSignature(
                copy = copy,
                liveUpdatesActive = true,
                shortCriticalText = "35%",
                hasControllableMedia = true,
                mediaPlaying = true,
                muted = false,
            )
            service.updateNotification(force = true)
            assertEquals("Initial notify must post once", 1, appliedShortTexts.size)

            // Distinct Bitmap with identical pixels + different generationId -> identical signature & NO notify()
            service.setLatestNowPlayingForTest(
                NowPlayingInfo(
                    title = "Night Drive",
                    artist = "Synthwave Band",
                    durationMs = 210_000L,
                    positionMs = 25_000L,
                    isPlaying = true,
                    artwork = art2,
                    sourcePackage = "com.example.music",
                    available = true,
                    placeholderReasonZh = "",
                ),
            )
            val sig2 = service.computeNotificationSignature(
                copy = copy,
                liveUpdatesActive = true,
                shortCriticalText = "35%",
                hasControllableMedia = true,
                mediaPlaying = true,
                muted = false,
            )
            assertEquals(
                "Identical artwork across Binder deserializations must produce the same signature",
                sig1,
                sig2,
            )
            service.updateNotification(force = false)
            assertEquals(
                "Identical artwork with different generationId must NOT re-trigger NotificationManager.notify()",
                1,
                appliedShortTexts.size,
            )

            // Same dimensions but genuinely different artwork pixels -> new signature & triggers notify()
            service.setLatestNowPlayingForTest(
                NowPlayingInfo(
                    title = "Night Drive",
                    artist = "Synthwave Band",
                    durationMs = 210_000L,
                    positionMs = 30_000L,
                    isPlaying = true,
                    artwork = artDifferent,
                    sourcePackage = "com.example.music",
                    available = true,
                    placeholderReasonZh = "",
                ),
            )
            val sig3 = service.computeNotificationSignature(
                copy = copy,
                liveUpdatesActive = true,
                shortCriticalText = "35%",
                hasControllableMedia = true,
                mediaPlaying = true,
                muted = false,
            )
            assertNotEquals("Different artwork pixel content must change notification signature", sig1, sig3)
            service.updateNotification(force = false)
            assertEquals(
                "Changed artwork pixel content must trigger a notification update",
                2,
                appliedShortTexts.size,
            )
        } finally {
            art1.recycle()
            art2.recycle()
            artDifferent.recycle()
            controller.destroy()
        }
    }

    @Test
    fun externalVolumeSyncFromStats_syncsSharedMuteState_clearsStuckMutedCapsule_andRefreshesSnapshot() {
        val app = RuntimeEnvironment.getApplication()
        AppLocaleManager.saveSelectedLanguage(app, AppLanguage.ZH_CN)
        val settings = PrefsCastSettingsStore(app)

        val controller = Robolectric.buildService(CastService::class.java).create()
        val service = controller.get()
        var nowMs = 10_000L
        service.clockMsProvider = { nowMs }
        service.liveUpdateSdkIntOverrideForTest = 36
        service.volumeNotifDebounceMsForTest = 500L
        var capturedShortText: String? = null
        service.shortCriticalTextApplierForTest = { _, text -> capturedShortText = text }

        CastService.running.set(true)
        CastService.source = "app"
        CastService.targetPackage = "com.example.music"
        CastService.targetLabel = "示例音乐"
        CastService.setActiveReceiverIps(listOf("192.0.2.10"))
        CastService.lastStats = """{"receivers":[{"ip":"192.0.2.10","ui_state":"streaming","state":2,"volume_now":40}]}"""
        service.setSessionTrackerForTest(null)
        service.seedNotificationVolumes(listOf("192.0.2.10"), premute = 40, speakerVolumesMap = emptyMap())
        service.updateNotification(force = true)
        assertEquals("40%", capturedShortText)

        // 1) User mutes via notification action -> SharedMasterVolumeMuteState enters muted state
        service.onStartCommand(Intent(service, CastService::class.java).setAction(CastService.ACTION_TOGGLE_MUTE), 0, 1)
        val nm = shadowOf(service.getSystemService(NotificationManager::class.java))
        assertTrue(SharedMasterVolumeMuteState.snapshot().muteState.muted)
        assertEquals(0, SharedMasterVolumeMuteState.snapshot().masterVolume)
        assertEquals("静音", capturedShortText)
        assertEquals("取消静音", nm.getNotification(CastService.NOTIF_ID).actions[0].title.toString())

        // 2) Speaker volume is externally raised to 45% via voice/hardware buttons after grace window
        nowMs += 3_000L
        val externalStats = """{"receivers":[{"ip":"192.0.2.10","ui_state":"streaming","state":2,"volume_now":45}]}"""
        CastService.lastStats = externalStats
        service.syncNotificationVolumeFromStats(externalStats)

        // SharedMasterVolumeMuteState must be updated immediately and exit stale muted state
        val afterSync = SharedMasterVolumeMuteState.snapshot()
        assertFalse("External volume increase must clear SharedMasterVolumeMuteState.muted", afterSync.muteState.muted)
        assertNull("External volume increase must clear stale mute snapshot", afterSync.muteState.snapshot)
        assertEquals(45, afterSync.masterVolume)
        assertEquals(45, afterSync.speakerVolumes["192.0.2.10"])

        // After debounce window, Live Updates capsule and mute button reflect 45% unmuted state
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(600))
        assertEquals("45%", capturedShortText)
        assertEquals("静音", nm.getNotification(CastService.NOTIF_ID).actions[0].title.toString())

        // 3) Tapping Mute -> Unmute now snapshots the fresh 45% (NOT stale 40% or 0%)
        service.onStartCommand(Intent(service, CastService::class.java).setAction(CastService.ACTION_TOGGLE_MUTE), 0, 2)
        assertEquals("静音", capturedShortText)
        assertEquals(45, SharedMasterVolumeMuteState.snapshot().muteState.snapshot?.masterVolume)

        service.onStartCommand(Intent(service, CastService::class.java).setAction(CastService.ACTION_TOGGLE_MUTE), 0, 3)
        assertEquals("45%", capturedShortText)
        assertNotificationMuteVolumeState(settings, expectedVolume = 45, unsetFallback = 0)

        controller.destroy()
    }

    @Test
    fun seedNotificationVolumes_andSpeakerAddedWithNonZeroVolume_clearStaleSharedMuteState() {
        val app = RuntimeEnvironment.getApplication()
        AppLocaleManager.saveSelectedLanguage(app, AppLanguage.ZH_CN)

        val controller = Robolectric.buildService(CastService::class.java).create()
        val service = controller.get()
        service.liveUpdateSdkIntOverrideForTest = 36
        var capturedShortText: String? = null
        service.shortCriticalTextApplierForTest = { _, text -> capturedShortText = text }

        CastService.running.set(true)
        CastService.source = "app"
        CastService.targetPackage = "com.example.music"
        CastService.targetLabel = "示例音乐"
        CastService.setActiveReceiverIps(listOf("192.0.2.10"))
        CastService.lastStats = """{"receivers":[{"ip":"192.0.2.10","ui_state":"streaming","state":2}]}"""
        service.setSessionTrackerForTest(null)

        // Put shared mute state into stale muted state
        SharedMasterVolumeMuteState.toggle(
            currentMasterVolume = 40,
            selectedSpeakerIds = setOf("192.0.2.10"),
            currentSpeakerVolumes = mapOf("192.0.2.10" to 40),
            policy = com.cozyting.app.ui.VolumeSafetyGuard.Policy(),
        )
        assertTrue(SharedMasterVolumeMuteState.snapshot().muteState.muted)

        // 1) Seeding with 0% preserves muted state
        service.seedNotificationVolumes(listOf("192.0.2.10"), premute = 0, speakerVolumesMap = emptyMap())
        assertTrue(
            "Seeding with 0% must preserve muted state",
            SharedMasterVolumeMuteState.snapshot().muteState.muted,
        )

        // 2) Seeding with non-zero volume calls onCastSpeakersActivated and clears stale muted state
        service.seedNotificationVolumes(listOf("192.0.2.10"), premute = 35, speakerVolumesMap = emptyMap())
        assertFalse(
            "Seeding with non-zero volume must clear stale muted state",
            SharedMasterVolumeMuteState.snapshot().muteState.muted,
        )
        assertNull(SharedMasterVolumeMuteState.snapshot().muteState.snapshot)
        service.updateNotification(force = true)
        assertEquals("35%", capturedShortText)

        // 3) Mute active speaker again, then simulate ACTION_ADD with 0% vs non-zero volume
        service.onStartCommand(Intent(service, CastService::class.java).setAction(CastService.ACTION_TOGGLE_MUTE), 0, 1)
        assertTrue(SharedMasterVolumeMuteState.snapshot().muteState.muted)
        assertEquals("静音", capturedShortText)

        // Adding a speaker at 0% keeps muted state intact
        service.applySpeakerAddedForNotification("192.0.2.11", 0)
        assertTrue(
            "Adding a speaker with 0% volume must keep muted state",
            SharedMasterVolumeMuteState.snapshot().muteState.muted,
        )

        // Adding/activating a speaker with non-zero volume clears muted state & updates capsule
        service.applySpeakerAddedForNotification("192.0.2.11", 50)
        assertFalse(
            "Adding a speaker with non-zero volume must clear stale muted state",
            SharedMasterVolumeMuteState.snapshot().muteState.muted,
        )
        assertNull(SharedMasterVolumeMuteState.snapshot().muteState.snapshot)
        CastService.lastStats = """
            {"receivers":[
                {"ip":"192.0.2.10","ui_state":"streaming","state":2},
                {"ip":"192.0.2.11","ui_state":"streaming","state":2}
            ]}
        """.trimIndent()
        service.updateNotification(force = true)
        assertEquals("2台·25%", capturedShortText)
        val nm = shadowOf(service.getSystemService(NotificationManager::class.java))
        assertEquals("静音", nm.getNotification(CastService.NOTIF_ID).actions[0].title.toString())

        controller.destroy()
    }

    /**
     * In-memory shared volume state always reflects mute/unmute across all flavors.
     * SharedPreferences persistence is enabled only for the standard flavor; acceptance builds
     * intentionally skip volume persistence so quiet 0% acceptance defaults never leak across runs.
     */
    private fun assertNotificationMuteVolumeState(
        settings: PrefsCastSettingsStore,
        expectedVolume: Int,
        unsetFallback: Int,
    ) {
        assertEquals(expectedVolume, SharedMasterVolumeMuteState.snapshot().masterVolume)
        if (BuildConfig.IS_ACCEPTANCE) {
            assertEquals(
                "Acceptance flavor must not persist master volume to SharedPreferences",
                unsetFallback,
                settings.loadMasterVolume(unsetFallback),
            )
            assertTrue(
                "Acceptance flavor must not persist speaker volumes to SharedPreferences",
                settings.loadSpeakerVolumes().isEmpty(),
            )
        } else {
            assertEquals(expectedVolume, settings.loadMasterVolume(unsetFallback))
        }
    }
}
