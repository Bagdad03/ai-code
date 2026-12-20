package com.openai.codex.jetbrains.bridge

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.system.CpuArch
import com.intellij.util.system.OS
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@Service(Service.Level.APP)
internal class OfficialCodexUpdates : Disposable {
    private val cache = PathManager.getSystemDir().resolve("ai-code/official-codex")
    private val repository = OfficialCodexRepository(cache, GitHubCodexReleaseSource(), OfficialCodexProbe::check)
    private val disposed = AtomicBoolean()
    private val legacyRecoveryAttempted = AtomicBoolean()
    private val startupEvents = AppExecutorUtil.createBoundedApplicationPoolExecutor("Official Codex startup results", 1)
    private var running: CompletableFuture<OfficialCodexRuntime>? = null
    private var runningForced = false
    private var lastCheck: Long? = null
    private var cleaned = false

    fun active(): OfficialCodexRuntime? = repository.active()

    fun availability(): OfficialCodexAvailability = repository.availability()

    fun versions(): Pair<String?, String?> = repository.versions()

    fun recoverLegacyStartup(): CompletableFuture<OfficialCodexRuntime>? =
        if (legacyRecoveryAttempted.compareAndSet(false, true)) refresh() else null

    @Synchronized
    fun refresh(force: Boolean = false): CompletableFuture<OfficialCodexRuntime> {
        running?.takeUnless { it.isDone }?.let { task ->
            // An ordinary refresh can leave a rejected release untouched. Honor an explicit retry after it finishes.
            return if (force && !runningForced) task.exceptionallyCompose { refresh(force = true) } else task
        }
        val now = System.nanoTime()
        if (!force && lastCheck?.let { now - it >= 0 && now - it < CHECK_INTERVAL_NANOS } == true) {
            active()?.let { return CompletableFuture.completedFuture(it) }
        }
        val task = CompletableFuture.supplyAsync({
            checkAlive()
            if (!cleaned) {
                cleaned = true
                // IDEA owns this cache for its lifetime. Keep all versions during the current process.
                runCatching { repository.cleanOnStartup() }.onFailure { LOG.warn("Could not clean the official Codex cache", it) }
            }
            repository.refresh(retryRejected = force, checkCanceled = ::checkAlive)
            active() ?: throw IOException("No compatible official Codex release is available in the cache")
        }, AppExecutorUtil.getAppExecutorService())
        running = task
        runningForced = force
        lastCheck = now
        task.whenComplete { _, error ->
            if (error != null && !disposed.get()) LOG.warn("Could not refresh the official Codex release", error)
        }
        return task
    }

    fun started(runtime: OfficialCodexRuntime) {
        startupEvents.execute {
            if (!disposed.get()) runCatching { repository.started(runtime) }
                .onFailure { LOG.warn("Could not record official Codex startup", it) }
        }
    }

    fun failedStartup(runtime: OfficialCodexRuntime): CompletableFuture<OfficialCodexRuntime?> =
        CompletableFuture.supplyAsync({
            checkAlive()
            repository.failedStartup(runtime)
        }, startupEvents)

    fun rollback(): CompletableFuture<OfficialCodexRuntime?> =
        CompletableFuture.supplyAsync({
            checkAlive()
            repository.rollback()
        }, AppExecutorUtil.getAppExecutorService())

    private fun checkAlive() {
        if (disposed.get()) throw CancellationException("AI Code was unloaded")
    }

    override fun dispose() {
        disposed.set(true)
        startupEvents.shutdown()
    }

    companion object {
        private val CHECK_INTERVAL_NANOS = TimeUnit.MINUTES.toNanos(15)
        private val LOG = Logger.getInstance(OfficialCodexUpdates::class.java)

        val supported: Boolean get() = OS.CURRENT == OS.Windows && CpuArch.CURRENT == CpuArch.X86_64

        fun instance(): OfficialCodexUpdates? = if (supported) service<OfficialCodexUpdates>() else null
    }
}
