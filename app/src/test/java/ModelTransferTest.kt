package io.github.tan90degrees.roadlens

import java.io.*
import java.security.MessageDigest
import java.util.concurrent.Executor
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ModelTransferTest {
    @get:Rule val temp = TemporaryFolder()
    private val data = ByteArray(200001) { (it % 251).toByte() }
    private val sha = MessageDigest.getInstance("SHA-256").digest(data)
        .joinToString("") { "%02x".format(it) }
    private val files by lazy { ModelFiles(temp.root, data.size.toLong(), sha) }

    private fun source(block: (Long) -> ModelResponse) = object : ModelSource {
        override fun open(offset: Long) = block(offset)
    }
    private fun range(at:Long): ModelResponse {
        val bytes = data.copyOfRange(at.toInt(), data.size)
        return ModelResponse(206,"bytes $at-${data.lastIndex}/${data.size}",
            bytes.size.toLong(), bytes.inputStream())
    }
    private fun full(bytes:ByteArray = data) = ModelResponse(200, null, bytes.size.toLong(), bytes.inputStream())
    private fun fetch(remote:ModelSource) = files.download(remote, { false }, {}, {})
    private fun committed() {
        assertArrayEquals(data,files.installed.readBytes())
        assertFalse(files.partial.exists())
    }

    @Test fun separateRoadWeightsAndCheckpoints() {
        val road=ModelFiles(temp.root,data.size.toLong(),sha,Supercombo.NAME)
        files.partial.writeBytes(data.copyOf(12))
        road.install(data.inputStream())
        assertEquals(Supercombo.model(temp.root),road.installed)
        assertFalse(files.installed.exists())
        assertEquals(12L,files.partial.length())
        assertArrayEquals(data,road.installed.readBytes())
    }

    @Test fun pauseAndResumeAfterProcessDeath() {
        var stop = false
        assertThrows(InterruptedTransfer::class.java) {
            files.download(source { full() }, { stop }, { stop=true }, {})
        }
        val saved = files.partial.length()
        assertTrue(saved in 1L until data.size.toLong())
        assertFalse(files.installed.exists())
        val restored=ModelFiles(temp.root, data.size.toLong(),sha)
        restored.download(source { assertEquals(saved,it); range(it) }, { false }, {}, {})
        committed()
    }

    @Test fun fullResponseToRangeIsNotAppended() {
        files.partial.writeBytes(data.copyOf(2000))
        fetch(source { assertEquals(2000L,it); full() })
        committed()
    }

    @Test fun rangeRejectedRetriesOnceWithoutOffset() {
        files.partial.writeBytes(data.copyOf(100))
        val calls=mutableListOf<Long>()
        fetch(source {
            calls.add(it)
            if(it>0) ModelResponse(416,null,0,byteArrayOf().inputStream()) else full()
        })
        assertEquals(listOf(100L,0L),calls)
        committed()
    }

    @Test fun invalidRangePreservesCheckpoint() {
        files.partial.writeBytes(data.copyOf(150))
        assertThrows(TransferError::class.java) { fetch(source { range(151) }) }
        assertEquals(150L,files.partial.length())
        assertFalse(files.installed.exists())
    }

    @Test fun networkEofCanResume() {
        assertThrows(EOFException::class.java) {
            fetch(source { ModelResponse(200,null,-1,data.copyOf(5000).inputStream()) })
        }
        fetch(source { assertEquals(5000L,it); range(it) })
        committed()
    }

    @Test fun invalidDigestIsDiscarded() {
        assertThrows(TransferError::class.java) { fetch(source { full(ByteArray(data.size)) }) }
        assertFalse(files.installed.exists())
        assertFalse(files.partial.exists())
    }

    @Test fun oversizedStreamCannotPublish() {
        assertThrows(TransferError::class.java) {
            fetch(source { ModelResponse(200,null,-1,ByteArray(data.size+1).inputStream()) })
        }
        assertFalse(files.installed.exists())
    }

    @Test fun completeCheckpointNeedsNoNetwork() {
        files.partial.writeBytes(data)
        fetch(source { error("Should verify the finished file") })
        committed()
    }

    @Test fun invalidImportPreservesPreviousModelAndProgress() {
        files.installed.writeBytes(data)
        files.partial.writeBytes(data.copyOf(123))
        assertThrows(TransferError::class.java) { files.install(ByteArray(data.size).inputStream()) }
        assertArrayEquals(data,files.installed.readBytes())
        assertEquals(123L,files.partial.length())
        assertFalse(files.importing.exists())
    }

    private var selected=false
    private val direct=Executor { it.run() }
    private fun manager(remote:ModelSource,executor:Executor=direct)=
        ModelManager(files,{ selected },{ selected=it },{ remote },executor,direct)

    @Test fun downloadEnableSwitchDelete() {
        val m=manager(source { full() })
        m.download()
        committed()
        assertTrue(selected && m.state.value.enabled)
        m.enable(false)
        assertFalse(selected)
        assertTrue(files.installed.exists())
        m.enable(true)
        m.delete()
        assertFalse(selected || m.state.value.installed || files.installed.exists())
    }

    @Test fun failedReimportKeepsSelectedModel() {
        val m=manager(source { full() })
        m.download()
        m.install { byteArrayOf().inputStream() }
        assertNotNull(m.state.value.error)
        assertTrue(m.state.value.enabled)
        committed()
    }

    @Test fun retryAndCancelBrokenConnection() {
        var failed=true
        val m=manager(source {
            if (failed) ModelResponse(200,null,-1,data.copyOf(2345).inputStream())
            else range(it)
        })
        m.download()
        assertNotNull(m.state.value.error)
        assertEquals(2345L,m.state.value.bytes)
        m.stop(true)
        assertFalse(files.partial.exists())
        assertNull(m.state.value.error)
        m.download()
        failed=false
        m.download()
        committed()
    }

    @Test fun noDuplicateWritersAndCancelInFlight() {
        val queue=ArrayDeque<Runnable>()
        val executor=Executor { queue.add(it) }
        val m=manager(source { full() },executor)
        queue.removeFirst().run()
        m.download()
        m.download()
        m.install { error("no import while downloading") }
        assertEquals(1,queue.size)
        m.stop(true)
        queue.removeFirst().run()
        assertFalse(files.partial.exists() || files.installed.exists())
        assertTrue(m.state.value.idle)
    }

    @Test fun importCleansPausedDownload() {
        files.partial.writeBytes(data.copyOf(334))
        val m=manager(source { error("no network") })
        assertEquals(334L,m.state.value.bytes)
        m.install { data.inputStream() }
        committed()
        assertTrue(m.state.value.enabled)
    }
}
