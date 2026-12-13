package io.github.homoland.ohealthconnect.device.xiaomi

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.TreeMap

internal object EcoChannelFrame {
    const val TYPE_CMD: Byte = 0
    const val TYPE_ACK: Byte = 1
    const val TYPE_SINGLE_CMD: Byte = 2
    const val TYPE_SINGLE_ACK: Byte = 3

    const val ACK_SUCCESS: Byte = 0
    const val ACK_READY: Byte = 1
    const val ACK_BUSY: Byte = 2
    const val ACK_SYNC: Byte = 5

    fun encodeCmd(dataType: Byte, frameCount: Int): ByteArray =
        ByteBuffer.allocate(6).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(0)
            .put(TYPE_CMD)
            .put(dataType)
            .putShort(frameCount.toShort())
            .array()

    fun encodeAck(status: Byte, sequences: List<Int> = emptyList()): ByteArray =
        ByteBuffer.allocate(4 + sequences.size * 2).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(0)
            put(TYPE_ACK)
            put(status)
            for (seq in sequences) putShort(seq.toShort())
        }.array()

    fun encodeSingleCmd(dataType: Byte, payload: ByteArray): ByteArray =
        ByteArray(4 + payload.size).also { out ->
            out[0] = 0
            out[1] = 0
            out[2] = TYPE_SINGLE_CMD
            out[3] = dataType
            System.arraycopy(payload, 0, out, 4, payload.size)
        }

    fun encodeSingleAck(status: Byte): ByteArray =
        byteArrayOf(0, 0, TYPE_SINGLE_ACK, status)

    fun encodeData(sequence: Int, payload: ByteArray, offset: Int, end: Int): ByteArray {
        val len = end - offset
        return ByteBuffer.allocate(2 + len).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(sequence.toShort())
            put(payload, offset, len)
        }.array()
    }
}

/**
 * Outbound half of the Xiaomi BLE `zsb`/`cmc`/`e84` framing protocol (no CRC32).
 * Writes frames to [writeFrame] and receives ACK frames from [onTxNotify].
 */
internal class EcoTxChannel(
    @Volatile var mtu: Int = 23,
    @Volatile var useSingleCmd: Boolean = false,
    private val writeFrame: (ByteArray) -> Unit,
    private val onSendResult: (Boolean) -> Unit,
) {
    private data class QueuedMessage(val dataType: Byte, val payload: ByteArray)
    private enum class State { IDLE, WAIT_SINGLE_ACK, WAIT_ACK, SENDING }

    private val pending = ArrayDeque<QueuedMessage>()
    private var state = State.IDLE
    private var active: QueuedMessage? = null
    private var chunkSize = 18
    private var frameCount = 0

    fun enqueue(dataType: Byte, payload: ByteArray) {
        pending.addLast(QueuedMessage(dataType, payload.copyOf()))
        if (state == State.IDLE) startNext()
    }

    fun onTxNotify(packet: ByteArray) {
        if (packet.size < 4) return
        val buf = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN)
        val seq = buf.short.toInt() and 0xFFFF
        if (seq != 0) return
        val type = buf.get()
        val status = buf.get()
        when (type) {
            EcoChannelFrame.TYPE_SINGLE_ACK -> {
                if (state != State.WAIT_SINGLE_ACK) return
                finishActive(status == EcoChannelFrame.ACK_SUCCESS)
            }
            EcoChannelFrame.TYPE_ACK -> {
                if (state != State.WAIT_ACK && state != State.SENDING) return
                when (status) {
                    EcoChannelFrame.ACK_SUCCESS -> finishActive(true)
                    EcoChannelFrame.ACK_READY -> {
                        state = State.SENDING
                        for (i in 1..frameCount) sendChunk(i)
                    }
                    EcoChannelFrame.ACK_SYNC -> {
                        val missing = mutableListOf<Int>()
                        while (buf.remaining() >= 2) {
                            missing += buf.short.toInt() and 0xFFFF
                        }
                        for (m in missing) {
                            if (m in 1..frameCount) sendChunk(m)
                        }
                    }
                    else -> finishActive(false)
                }
            }
        }
    }

    fun clear() {
        pending.clear()
        active = null
        state = State.IDLE
        frameCount = 0
    }

    private fun startNext() {
        val next = pending.removeFirstOrNull() ?: run {
            state = State.IDLE
            active = null
            return
        }
        active = next
        val singleLimit = (mtu - 7).coerceAtLeast(1)
        if (useSingleCmd && next.payload.size <= singleLimit) {
            state = State.WAIT_SINGLE_ACK
            writeFrame(EcoChannelFrame.encodeSingleCmd(next.dataType, next.payload))
        } else {
            chunkSize = (mtu - 5).coerceAtLeast(16)
            frameCount = if (next.payload.isEmpty()) 1 else ((next.payload.size - 1) / chunkSize) + 1
            state = State.WAIT_ACK
            writeFrame(EcoChannelFrame.encodeCmd(next.dataType, frameCount))
        }
    }

    private fun sendChunk(sequence: Int) {
        val msg = active ?: return
        val start = (sequence - 1) * chunkSize
        val end = minOf(msg.payload.size, sequence * chunkSize)
        if (start > msg.payload.size) return
        writeFrame(EcoChannelFrame.encodeData(sequence, msg.payload, start, end))
    }

    private fun finishActive(success: Boolean) {
        state = State.IDLE
        active = null
        onSendResult(success)
        if (state == State.IDLE) startNext()
    }
}

/**
 * Inbound half of the Xiaomi BLE `zsb`/`cmc`/`e84` framing protocol (no CRC32).
 * Feeds notifications from [onRxNotify], sends ACKs via [writeAck], and emits complete messages.
 */
internal class EcoRxChannel(
    private val writeAck: (ByteArray) -> Unit,
    private val onMessage: (dataType: Byte, payload: ByteArray) -> Unit,
) {
    private var expectedFrames = 0
    private var currentType: Byte = 0
    private val fragments = TreeMap<Int, ByteArray>()
    val hasPendingFrames: Boolean get() = expectedFrames > 0

    fun onRxNotify(packet: ByteArray) {
        if (packet.size < 3) return
        val buf = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN)
        val seq = buf.short.toInt() and 0xFFFF
        if (seq == 0) {
            if (packet.size < 4) return
            val cmdType = buf.get()
            val dataType = buf.get()
            when (cmdType) {
                EcoChannelFrame.TYPE_SINGLE_CMD -> {
                    val payload = packet.copyOfRange(4, packet.size)
                    writeAck(EcoChannelFrame.encodeSingleAck(EcoChannelFrame.ACK_SUCCESS))
                    onMessage(dataType, payload)
                }
                EcoChannelFrame.TYPE_CMD -> {
                    if (packet.size < 6) return
                    val total = buf.short.toInt() and 0xFFFF
                    if (total <= 0 || total > 1024) return
                    fragments.clear()
                    currentType = dataType
                    expectedFrames = total
                    writeAck(EcoChannelFrame.encodeAck(EcoChannelFrame.ACK_READY))
                }
            }
            return
        }

        if (expectedFrames <= 0 || seq > expectedFrames) return
        if (!fragments.containsKey(seq)) {
            fragments[seq] = packet.copyOfRange(2, packet.size)
        }
        if (fragments.size == expectedFrames) {
            val out = ByteArrayOutputStream()
            var complete = true
            for (i in 1..expectedFrames) {
                val part = fragments[i]
                if (part == null) {
                    complete = false
                    break
                }
                out.write(part)
            }
            if (complete) {
                val type = currentType
                reset()
                writeAck(EcoChannelFrame.encodeAck(EcoChannelFrame.ACK_SUCCESS))
                onMessage(type, out.toByteArray())
            }
        }
    }

    fun requestMissingSync(maxCount: Int = 4) {
        if (expectedFrames <= 0) return
        val missing = mutableListOf<Int>()
        for (i in 1..expectedFrames) {
            if (!fragments.containsKey(i)) {
                missing += i
                if (missing.size >= maxCount) break
            }
        }
        if (missing.isNotEmpty()) {
            writeAck(EcoChannelFrame.encodeAck(EcoChannelFrame.ACK_SYNC, missing))
        }
    }

    fun reset() {
        expectedFrames = 0
        currentType = 0
        fragments.clear()
    }
}
