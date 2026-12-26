package com.fastdrop.transfer.protocol

import java.security.SecureRandom
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap

import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class WebRequest(val ip: String) {
    val decision = CompletableFuture<Boolean>()
}

class WebShare(@Volatile var files: List<SendableFile>, val uploadOnly: Boolean = false, val plain: Boolean = false,
               private val clock: () -> Long = { System.nanoTime() / 1_000_000L }) {
    val sharedCount = MutableStateFlow(files.size)
    val pairedAddress = MutableStateFlow("")
    fun publish(next: List<SendableFile>) {
        files = next
        sharedCount.value = next.size
    }
    val cookieName = if (plain) "fd_lan" else "fd"
    val request = MutableStateFlow<WebRequest?>(null)
    val active = AtomicInteger()
    fun ask(ip: String): String? {
        val current = WebRequest(ip)
        if (expired || pairedIp.isNotEmpty() || !request.compareAndSet(null,current)) return null
        return try {
            if (current.decision.get(60,TimeUnit.SECONDS)) pair(code,ip) else null
        } catch (_: Exception) { null }
        finally { request.compareAndSet(current,null) }
    }
    private class UploadGrant(val target: ReceiveTarget, val files: MutableMap<String,FileMeta>,var used: Long) {
        var running = 0
        fun stale(now: Long) = running == 0 && (files.isEmpty() || now-used >= 600_000L)
    }
    @Volatile private var closed = false
    private val grants = mutableMapOf<String,UploadGrant>()
    @Synchronized fun reserve(files: List<FileMeta>, target: ReceiveTarget): String {
        val now = clock()
        grants.entries.removeIf { it.value.stale(now) }
        require(!closed && grants.size < 16) { "网页已关闭或上传批次过多" }
        return randomId().also { grants[it] = UploadGrant(target,files.associateBy { f -> f.id }.toMutableMap(),now) }
    }
    @Synchronized fun claim(id: String, meta: FileMeta): ReceiveTarget? {
        val grant = grants[id] ?: return null
        if (closed || grant.stale(clock())) { grants.remove(id); return null }
        if (grant.files[meta.id] != meta) return null
        grant.files.remove(meta.id)
        grant.running++
        return grant.target
    }
    @Synchronized fun finish(id: String) {
        val grant = grants[id] ?: return
        if (grant.running > 0) grant.running--
        grant.used = clock()
        if (grant.files.isEmpty() && grant.running == 0) grants.remove(id)
    }
    @Synchronized fun revoke(id: String, file: String?) {
        if (file == null) grants.remove(id)
        else grants[id]?.let { it.files.remove(file); if (it.files.isEmpty() && it.running == 0) grants.remove(id) }
    }
    @Synchronized fun close() {
        closed = true
        grants.clear()
        credential = ""
        request.value?.decision?.complete(false)
    }
    val code = (SecureRandom().nextInt(90000000) + 10000000).toString()
    private var attempts = 0
    private var credential = ""
    @Volatile var pairedIp = ""
        private set
    @Volatile var lastUsed = System.currentTimeMillis()
    val expired get() = closed || active.get() == 0 && System.currentTimeMillis() - lastUsed > 10 * 60_000L
    @Synchronized fun pair(value: String, ip: String): String? {
        if (expired || credential.isNotEmpty() || attempts >= 6) return null
        if (code != value) { attempts++; return null }
        lastUsed = System.currentTimeMillis()
        pairedIp = ip
        pairedAddress.value = ip
        credential = randomId()
        return credential
    }
    @Synchronized fun allow(cookie: String?, ip: String): Boolean {
        if (expired || pairedIp != ip || credential.isEmpty() ||
            cookie?.split(';')?.none { it.trim() == "$cookieName=$credential" } != false) return false
        lastUsed = System.currentTimeMillis()
        return true
    }
}
class DirectShare(val token: String, @Volatile var files: List<SendableFile>) {
    @Volatile var lastUsed = System.currentTimeMillis()
    @Volatile var metas: List<FileMeta>? = null
    @Synchronized fun publish(next: List<SendableFile>) {
        files = next
        metas = null
        lastUsed = System.currentTimeMillis()
    }
    private var owner = ""
    @Synchronized fun allow(value: String?, pin: String): Boolean {
        if (token != value || System.currentTimeMillis() - lastUsed > 30 * 60_000L ||
            (owner.isNotBlank() && owner != pin)) return false
        owner = pin
        lastUsed = System.currentTimeMillis()
        return true
    }
}
data class Reception(val request: PrepareRequest, val files: ConcurrentHashMap<String, FileMeta>,
                     val offsets: Map<String,Long>, val target: ReceiveTarget, val active: AtomicInteger = AtomicInteger(), @Volatile var updated: Long = System.currentTimeMillis())
interface ServerEvents {
    fun verifying(start: Boolean) {}
    fun info(): DeviceAnnouncement
    fun web(): WebShare?
    fun direct(): DirectShare?
    fun decide(request: PrepareRequest, ip: String, web: Boolean = false, alive: () -> Boolean): ReceiveChoice?
    fun inbound(name: String, session: String, file: FileMeta, sending: Boolean, socket: Socket): Work
    fun ended(work: Work, result: Published?, failure: Exception?)
    fun incomingText(name: String, text: String)
}
