package com.damn.anotherglass.shared.rpc

import java.io.InputStream
import java.io.OutputStream
import java.net.SocketTimeoutException
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class RPCSession @JvmOverloads constructor(
    private val inputStream: InputStream,
    private val outputStream: OutputStream,
    private val onMessage: OnMessage,
    private val closeTransport: Runnable,
    private val pingIntervalMs: Long = DEFAULT_PING_INTERVAL_MS,
    private val pingTimeoutMs: Long = DEFAULT_PING_TIMEOUT_MS,
    private val shutdownOutput: Runnable? = null,
    private val threadNamePrefix: String = "RPCSession"
) {

    fun interface OnMessage {
        fun onMessage(message: RPCMessage)
    }

    private val queue = LinkedBlockingDeque<RPCMessage>()
    private val closed = AtomicBoolean(false)

    @Volatile
    private var lastReceivedMs: Long = System.currentTimeMillis()

    @Volatile
    private var failure: Throwable? = null

    @Volatile
    private var writerThread: Thread? = null

    @Volatile
    private var remoteDisconnect: Boolean = false

    val isOpen: Boolean
        get() = !closed.get()

    val isRemoteDisconnect: Boolean
        get() = remoteDisconnect

    fun send(message: RPCMessage): Boolean {
        if (closed.get()) return false
        return queue.offer(message)
    }

    @Throws(Exception::class)
    fun runBlocking() {
        val serializer = SerializerProvider.getSerializer(inputStream, outputStream)
        lastReceivedMs = System.currentTimeMillis()

        val writer = Thread({ runWriter(serializer) }, "$threadNamePrefix-writer").apply {
            isDaemon = true
        }
        writerThread = writer
        writer.start()

        try {
            while (!closed.get()) {
                val msg = serializer.readMessage()
                lastReceivedMs = System.currentTimeMillis()
                if (msg == null) {
                    break
                }
                if (msg.service == null) {
                    remoteDisconnect = true
                    break
                }
                when (msg.service) {
                    PingAPI.ID -> queue.offerFirst(RPCMessage(PingAPI.PONG_ID, null))
                    PingAPI.PONG_ID -> {
                        // lastReceivedMs already updated
                    }
                    else -> onMessage.onMessage(msg)
                }
            }
        } catch (t: Throwable) {
            if (!closed.get()) {
                failure = t
            }
        } finally {
            closed.set(true)
            closeTransport.run()
            writer.interrupt()
            try {
                writer.join(1000)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            failure?.let {
                throw if (it is Exception) it else RuntimeException(it)
            }
        }
    }

    private fun runWriter(serializer: IMessageSerializer) {
        try {
            while (!closed.get() || queue.isNotEmpty()) {
                if (closed.get()) {
                    val msg = queue.poll() ?: break
                    if (msg.service == null) {
                        serializer.writeMessage(msg)
                        shutdownOutput?.run()
                        break
                    }
                    continue
                }

                val msg = if (pingIntervalMs > 0) {
                    queue.poll(pingIntervalMs, TimeUnit.MILLISECONDS)
                } else {
                    queue.take()
                }

                if (msg != null) {
                    serializer.writeMessage(msg)
                    if (msg.service == null) {
                        closed.set(true)
                        shutdownOutput?.run()
                        try {
                            Thread.sleep(100)
                        } catch (_: InterruptedException) {
                            // proceed to close transport
                        }
                        closeTransport.run()
                        break
                    }
                } else {
                    if (pingTimeoutMs > 0 && System.currentTimeMillis() - lastReceivedMs > pingTimeoutMs) {
                        failure = SocketTimeoutException("Ping timeout: no response for ${pingTimeoutMs}ms")
                        close(false)
                        break
                    }
                    serializer.writeMessage(RPCMessage(PingAPI.ID, null))
                }
            }
        } catch (_: InterruptedException) {
            // exit cleanly
        } catch (t: Throwable) {
            if (!closed.get()) {
                failure = t
                close(false)
            }
        }
    }

    @JvmOverloads
    fun close(graceful: Boolean = true) {
        if (closed.compareAndSet(false, true)) {
            if (graceful) {
                queue.offerFirst(RPCMessage(null, null))
                try {
                    writerThread?.join(300)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
            closeTransport.run()
            writerThread?.interrupt()
        }
    }

    companion object {
        const val DEFAULT_PING_INTERVAL_MS = 5000L
        const val DEFAULT_PING_TIMEOUT_MS = 20000L
    }
}
