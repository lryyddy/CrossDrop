package com.fastdrop.transfer

import android.app.Activity
import android.app.Instrumentation
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import com.fastdrop.transfer.platform.DeviceIdentity
import com.fastdrop.transfer.protocol.*
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket

/** Framework-only instrumentation for a fresh test installation on an ARM64 device.
 * Run with am instrument -w com.fastdrop.transfer.test/com.fastdrop.transfer.DeviceSmokeRunner.
 */
class DeviceSmokeRunner : Instrumentation() {
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        start()
    }

    private fun waitFor(condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 15_000
        while (!condition()) {
            check(SystemClock.elapsedRealtime() < deadline) { "Timed out waiting for app state" }
            SystemClock.sleep(100)
        }
    }

    override fun onStart() {
        val result = Bundle()
        val outcome = runCatching {
            val app = targetContext.applicationContext as FastDropApp
            val activity = startActivitySync(Intent(targetContext,MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            try {
                waitFor { app.initialized && app.engine.isListening }
                val notifications = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                check(notifications.activeNotifications.none { it.id == 1001 }) { "Idle app started a standing notification" }
                verifyTemporaryIdentity()
                val sink = app.fileStorage
                val meta = FileMeta(randomId(),"test-${randomId()}.bin",BLOCK_SIZE.toLong()+1)
                val f = sink.createIncomingFile(meta.name,MIME,meta.size,"")
                try {
                    val data = ByteArray(BLOCK_SIZE) { it.toByte() }
                    f.outputStream.use { it.write(data) }
                    val uri = requireNotNull(f.savedUriString)
                    check(sink.verifyPending(uri,BLOCK_SIZE.toLong(),data.sha()))
                    val reopened = requireNotNull(sink.reopen(meta,uri,BLOCK_SIZE.toLong()))
                    reopened.outputStream.use { it.write(17) }
                    check(sink.canResume(uri,meta.size))
                } finally { f.abort() }
                app.engine.setWebPortalEnabled(true,true)
                try {
                    check(app.engine.webPort.value > 0)
                    if (notifications.areNotificationsEnabled()) {
                        waitFor { notifications.activeNotifications.any { it.id == 1001 } }
                    }
                } finally { app.engine.setWebPortalEnabled(false) }
                waitFor { notifications.activeNotifications.none { it.id == 1001 } }
                check(app.engine.isListening)
            } finally { runOnMainSync { activity.finish() } }
        }
        result.putString("stream",outcome.exceptionOrNull()?.stackTraceToString() ?: "PASS: identity, MediaStore, idle and web service")
        finish(if (outcome.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED,result)
    }

    private fun verifyTemporaryIdentity() {
        val host = DeviceIdentity.temporary()
        val client = DeviceIdentity.temporary()
        check(host.pin != client.pin)
        val ip = InetAddress.getByName("127.0.0.1")
        host.listener().use { server ->
            server.bind(java.net.InetSocketAddress(ip,0))
            server.soTimeout = 5000
            val accepted = CompletableFuture.supplyAsync {
                (server.accept() as SSLSocket).use {
                    it.soTimeout = 5000
                    it.startHandshake()
                    check(it.inputStream.read() == 42)
                    it.outputStream.write(73)
                    it.outputStream.flush()
                    it.session.peerCertificates.first().encoded.sha()
                }
            }
            Socket(ip,server.localPort).use { raw ->
                raw.soTimeout = 5000
                client.open(raw,"127.0.0.1",server.localPort,host.pin).use {
                    it.outputStream.write(42)
                    it.outputStream.flush()
                    check(it.inputStream.read() == 73)
                }
            }
            check(accepted.get(12,TimeUnit.SECONDS) == client.pin)
        }
    }
}
