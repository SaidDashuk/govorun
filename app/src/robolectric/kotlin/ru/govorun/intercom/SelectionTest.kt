package ru.govorun.intercom

import androidx.activity.ComponentActivity
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@Implements(className="ru.govorun.intercom.Vault",isInAndroidSdk=false)
class TestStorage {
    @Implementation fun __constructor__(context:android.content.Context) {}
    @Implementation fun fetch(k:String):String?=null
    @Implementation fun store(k:String,v:String) {}
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[32],shadows=[TestStorage::class],instrumentedPackages=["ru.govorun.intercom"])
@LooperMode(LooperMode.Mode.PAUSED)
class SelectionTest {
    @Test fun installedIntercomUsesTheSystemHeadsetWithoutBluetoothLocationOrStorageGrants() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val declared = app.packageManager.getPackageInfo(
            app.packageName, android.content.pm.PackageManager.GET_PERMISSIONS
        ).requestedPermissions.orEmpty().toSet()
        org.junit.Assert.assertTrue("The merged manifest is available", "android.permission.RECORD_AUDIO" in declared)
        val unnecessary = setOf("BLUETOOTH", "BLUETOOTH_CONNECT", "BLUETOOTH_SCAN", "ACCESS_FINE_LOCATION",
            "ACCESS_COARSE_LOCATION", "READ_CONTACTS", "MANAGE_EXTERNAL_STORAGE", "READ_EXTERNAL_STORAGE")
            .map { "android.permission.$it" }.toSet()
        org.junit.Assert.assertEquals(emptySet<String>(), declared.intersect(unnecessary))
    }

    private fun withPeer(): Session {
        val app=Robolectric.buildActivity(ComponentActivity::class.java).setup().get().application
        val s=Session(app)
        val mesh=s.mesh
        mesh.accept()
        check(mesh.create("Test","Admin","event"))
        val key="visitor"
        mesh.online(key)
        mesh.receive(key,"""{"type":"join","room":"${s.active!!.id}","text":"Guest","key":"test"}""")
        check(mesh.approve(key,"","g0"))
        mesh.receive(key,"""{"type":"brief","room":"${s.active!!.id}","key":"reply","inRoom":true}""")
        check(mesh.audience("g:g0").size==1 && mesh.audience("u:visitor").size==1)
        return s
    }
    @Test fun projectNotificationKeepsReceiveModeWithoutMicrophoneUntilExit(){
        val app=Robolectric.buildActivity(ComponentActivity::class.java).setup().get().application
        val session=Session(app)
        session.mesh.accept()
        session.foreground(true)
        check(session.mesh.create("Проект","Владелец","event"))
        val service=Robolectric.buildService(AudioService::class.java).create()
        try {
            service.get().onStartCommand(android.content.Intent(app,AudioService::class.java),0,1)
            check(AudioService.running && !session.mesh.speaking())
            service.get().onStartCommand(android.content.Intent("exit"),0,2)
            check(session.mesh.current()==null)
        } finally {service.destroy()}
        check(!AudioService.running)
    }

    @Test fun selectingOnlineGroupBeforeMicrophonePermission() {
        val s=withPeer()
        s.target("g:g0")
        s.foreground(true)
        s.warmVoice()
        check(s.to=="g:g0" && !s.mesh.speaking())
        check(!Diagnostics.journal.read().contains("mic.recording"))
    }
    @Test fun selectingOnlinePersonBeforeMicrophonePermission() {
        val s=withPeer()
        s.target("u:visitor")
        s.foreground(true)
        s.warmVoice()
        check(s.to=="u:visitor" && !s.mesh.speaking())
        check(!Diagnostics.journal.read().contains("mic.recording"))
    }
    @Test fun switchWithPermissionAndReviewLogWithoutStartingAudio() {
        val s=withPeer()
        org.robolectric.Shadows.shadowOf(s.getApplication<android.app.Application>())
            .grantPermissions(android.Manifest.permission.RECORD_AUDIO)
        s.foreground(true)
        for(destination in listOf("g:g0","u:visitor","all","","g:g0")) {
            s.target(destination)
            s.warmVoice()
            check(s.to==destination && !s.mesh.speaking())
        }
        s.navigate("help")
        s.diagnostics { check("Android" in it) }
        s.navigate("journal")
        s.disableAudio()
        val log=Diagnostics.journal.read()
        check("select.group.done" in log && "select.person.done" in log && "select.all.done" in log)
        check("mic.recording" !in log && "visitor" !in log && "Guest" !in log)
    }
    @Test fun pttFailureKeepsTheSelectionAndJournalUsable() {
        val s=withPeer()
        val app=s.getApplication<android.app.Application>()
        org.robolectric.Shadows.shadowOf(app).grantPermissions(android.Manifest.permission.RECORD_AUDIO)
        s.target("u:visitor")
        check(!s.pressIntercom() && !s.mesh.speaking())
        check(s.voiceMessage.isNotBlank())
        val report=Diagnostics.journal.read()
        check("voice.enable.failed" in report && journalFile(app,report).readText().contains("voice.enable.failed"))
        s.target("g:g0")
        check(!s.mesh.speaking())
    }

    @Test fun reportingIsOffUntilOptInAndIncludesOnlyTechnicalCrashDetails() {
        val s=withPeer()
        val app=s.getApplication<android.app.Application>()
        val origin=s.reportServer
        check(!DeviceReports.enabled(origin))
        s.reportToggle(true)
        Diagnostics.event("mic.send.failed",IllegalStateException("private message from Guest"))
        val batch=checkNotNull(DeviceReports.batch(origin))
        check(batch.room==s.active!!.id && batch.events.any{it.code=="test.enabled"})
        val raw=DeviceReports.body(batch)
        check("IllegalStateException" in raw && "private message" !in raw && "Guest" !in raw)
        s.reportToggle(false)
        DeviceReports.install(app)
        check(!DeviceReports.enabled(origin) && DeviceReports.batch(origin)==null)
    }

    @Test fun exportGrantsReadAccessToSingleTextFile() {
        // AndroidX FileProvider checks '/' in canonical paths. Run this integration test on Linux/macOS.
        org.junit.Assume.assumeTrue(java.io.File.separatorChar=='/')
        val app=withPeer().getApplication<android.app.Application>()
        Diagnostics.event("voice.enable.failed",IllegalStateException("private"))
        val intent=journalIntent(app,Diagnostics.journal.read())
        val uri=checkNotNull(intent.clipData).getItemAt(0).uri!!
        check(uri.scheme=="content" && uri.authority==app.packageName+".diagnostics")
        check(intent.flags and android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        val text=app.contentResolver.openInputStream(uri)!!.bufferedReader().use { it.readText() }
        check("voice.enable.failed" in text && "private" !in text && "java.library.path" !in text)
        val unrelated=java.io.File(app.cacheDir,"private.txt").apply { writeText("private") }
        check(runCatching {
            androidx.core.content.FileProvider.getUriForFile(app,app.packageName+".diagnostics",unrelated)
        }.exceptionOrNull() is IllegalArgumentException)
    }
    @Test fun nativeExitGetsReportedOnceAndStaysCleared() {
        val app=withPeer().getApplication<android.app.Application>()
        val activityManager=app.getSystemService(android.app.ActivityManager::class.java)
        val exit=org.robolectric.shadows.ShadowActivityManager.ApplicationExitInfoBuilder.newBuilder()
            .setProcessName(app.packageName).setTimestamp(System.currentTimeMillis())
            .setReason(android.app.ApplicationExitInfo.REASON_CRASH_NATIVE).setStatus(11)
            .setDescription("never include private system text").build()
        org.robolectric.Shadows.shadowOf(activityManager).addApplicationExitInfo(exit)
        Diagnostics.previousExit(app)
        val log=Diagnostics.journal
        check(log.hasCrash() && "native_crash status=11" in log.read() && "private" !in log.read())
        check(log.clear())
        Diagnostics.previousExit(app)
        check(log.read().isEmpty() && !log.hasCrash())
    }
}
