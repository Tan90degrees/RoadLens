package io.github.tan90degrees.roadlens

import java.io.*
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal enum class Phase { IDLE, FETCHING, PAUSING, CANCELLING, CHECKING, IMPORTING, DELETING }

internal data class ModelState(
    val phase: Phase = Phase.IDLE,
    val bytes: Long = 0,
    val installed: Boolean = false,
    val enabled: Boolean = false,
    val error: String? = null
) {
    val idle get() = phase == Phase.IDLE
    val hasTask get() = bytes > 0 || error != null
}

/** A single process-wide writer. No Activity, URI or network connection is persisted. */
internal class ModelManager(
    private val files: ModelFiles,
    private val selected: () -> Boolean,
    private val select: (Boolean) -> Unit,
    private val sourceFactory: () -> ModelSource = { GithubSource() },
    private val worker: Executor = Executors.newSingleThreadExecutor(),
    private val interrupt: Executor = Executors.newSingleThreadExecutor()
) {
    private fun snapshot(error: String? = null): ModelState {
        val installed = files.installed.isFile && files.installed.length() == files.size
        return ModelState(bytes = files.partial.length(), installed = installed,
            enabled = installed && selected(), error = error)
    }
    private val current = MutableStateFlow(snapshot())
    val state = current.asStateFlow()
    private var source: ModelSource? = null

    init { worker.execute { runCatching { files.remove(files.importing) } } }

    @Synchronized fun enable(value: Boolean) {
        if (!current.value.idle || !current.value.installed) return
        select(value)
        current.value = snapshot()
    }

    @Synchronized private fun start(phase: Phase, operation: () -> Unit) {
        if (!current.value.idle) return
        current.value = current.value.copy(phase = phase, error = null)
        worker.execute {
            var error: String? = null
            try {
                operation()
            } catch (e: Exception) {
                error = when {
                    e is TransferError -> e.message
                    phase == Phase.IMPORTING -> "导入失败，请选择原版 detection-fp32.onnx"
                    e.message?.contains("ENOSPC") == true -> "存储空间不足，请清理后继续"
                    else -> "下载中断，请检查网络后重试，或选择本地导入"
                }
            }
            synchronized(this) {
                when (current.value.phase) {
                    Phase.PAUSING -> error = null
                    Phase.CANCELLING -> error = try {
                        files.remove(files.partial)
                        null
                    } catch (e: IOException) { e.message }
                    else -> Unit
                }
                source = null
                current.value = snapshot(error)
            }
        }
    }

    @Synchronized fun download() {
        if (!current.value.idle || current.value.installed) return
        val remote = sourceFactory()
        source = remote
        start(Phase.FETCHING) {
            var tick = 0L
            files.download(remote, { current.value.phase != Phase.FETCHING }, { bytes ->
                val now = System.nanoTime()
                if (now-tick >= 100_000_000L || bytes == files.size || tick == 0L) {
                    synchronized(this) {
                        if (current.value.phase == Phase.FETCHING)
                            current.value = current.value.copy(bytes = bytes)
                    }
                    tick = now
                }
            }, {
                synchronized(this) {
                    if (current.value.phase != Phase.FETCHING) throw InterruptedTransfer()
                    current.value = current.value.copy(phase = Phase.CHECKING, bytes = files.size)
                }
            })
            select(true)
        }
    }

    @Synchronized fun stop(discard: Boolean) {
        val state = current.value
        if (state.phase == Phase.FETCHING) {
            current.value = state.copy(phase = if (discard) Phase.CANCELLING else Phase.PAUSING)
            source?.let { remote -> interrupt.execute { runCatching { remote.interrupt() } } }
        } else if (discard && state.idle) {
            start(Phase.DELETING) { files.remove(files.partial) }
        }
    }

    fun install(open: () -> InputStream) = start(Phase.IMPORTING) {
        open().use { files.install(it) }
        select(true)
    }

    fun delete() = start(Phase.DELETING) {
        files.remove(files.partial)
        files.remove(files.installed)
        select(false)
    }
}
