package com.damn.glass.shared.rpc

import android.content.Context
import android.util.Log
import com.damn.anotherglass.shared.Constants
import com.damn.anotherglass.shared.rpc.IRPCClient
import com.damn.anotherglass.shared.rpc.RPCHandler
import com.damn.anotherglass.shared.rpc.RPCMessage
import com.damn.anotherglass.shared.rpc.RPCMessageListener
import com.damn.anotherglass.shared.rpc.RPCSession
import java.net.InetSocketAddress
import java.net.Socket

class WiFiClient(private val hostIP: String? = null) : IRPCClient {

    @Volatile
    private var workerThread: WorkerThread? = null

    override fun start(context: Context, listener: RPCMessageListener) {
        if (workerThread != null) {
            Log.e(TAG, "Already started")
            return
        }

        val ip = hostIP ?: ConnectionUtils.getHostIPAddress(context)
        if (ip == null) {
            Log.e(TAG, "No host IP address")
            listener.onShutdown()
            return
        }

        Log.i(TAG, "Connecting to $ip")
        workerThread = WorkerThread(listener, ip).also { it.start() }
    }

    override fun send(message: RPCMessage) {
        workerThread?.send(message)
    }

    override fun stop() {
        workerThread?.let {
            it.shutdown()
            it.join()
        }
    }

    private inner class WorkerThread(
        listener: RPCMessageListener,
        private val ip: String
    ) : Thread() {

        private val handler: RPCHandler = RPCHandler(listener)

        @Volatile
        private var active = true

        @Volatile
        private var currentSocket: Socket? = null

        @Volatile
        private var currentSession: RPCSession? = null

        override fun run() {
            var attempt = 0
            while (active) {
                handler.onWaiting()
                val socket = Socket()
                currentSocket = socket
                try {
                    try {
                        socket.tcpNoDelay = true
                        socket.setSoLinger(true, 2)
                    } catch (_: Exception) {
                    }
                    attempt++
                    Log.i(TAG, "Connecting to $ip (attempt $attempt/$MAX_RECONNECT_ATTEMPTS)...")
                    socket.connect(InetSocketAddress(ip, Constants.defaultPort), CONNECT_TIMEOUT_MS)
                    if (!active) {
                        break
                    }
                    try {
                        socket.tcpNoDelay = true
                    } catch (_: Exception) {
                    }
                    Log.i(TAG, "Connected to $ip on attempt $attempt")
                    attempt = 0 // Reset attempt counter on success

                    var remoteDisconnect = false
                    socket.getInputStream().use { inputStream ->
                        socket.getOutputStream().use { outputStream ->
                            val session = RPCSession(
                                inputStream = inputStream,
                                outputStream = outputStream,
                                onMessage = { handler.onDataReceived(it) },
                                closeTransport = {
                                    try {
                                        socket.close()
                                    } catch (_: Exception) {
                                    }
                                },
                                pingIntervalMs = PING_INTERVAL_MS,
                                pingTimeoutMs = PING_TIMEOUT_MS,
                                shutdownOutput = {
                                    try {
                                        socket.shutdownOutput()
                                    } catch (_: Exception) {
                                    }
                                },
                                threadNamePrefix = "WiFiClient"
                            )
                            currentSession = session
                            if (!active) {
                                session.close(false)
                                return@use
                            }
                            handler.onConnectionStarted(socket.inetAddress.toString())
                            session.runBlocking()
                            remoteDisconnect = session.isRemoteDisconnect
                        }
                    }

                    if (!active) {
                        break
                    }
                    if (remoteDisconnect) {
                        Log.i(TAG, "Host at $ip requested disconnect")
                        break
                    }
                    Log.w(TAG, "Connection lost to $ip")
                    handler.onConnectionLost(null)
                } catch (e: Exception) {
                    if (!active) {
                        break
                    }
                    Log.w(TAG, "Connection failed (attempt $attempt/$MAX_RECONNECT_ATTEMPTS): ${e.message}")
                    handler.onConnectionLost(e.message)
                } finally {
                    currentSession = null
                    currentSocket = null
                    try {
                        socket.close()
                    } catch (_: Exception) {
                    }
                }

                if (!active) {
                    break
                }

                if (attempt >= MAX_RECONNECT_ATTEMPTS) {
                    Log.e(TAG, "Exhausted all $MAX_RECONNECT_ATTEMPTS reconnect attempts to $ip")
                    break
                }

                try {
                    sleep(RECONNECT_DELAY_MS)
                } catch (_: InterruptedException) {
                    break
                }
            }
            workerThread = null
            handler.onShutdown()
        }

        fun send(message: RPCMessage) {
            if (!active) {
                Log.w(TAG, "Cannot send, client is shutting down")
                return
            }
            val session = currentSession
            if (session == null) {
                Log.w(TAG, "Cannot send, not connected")
                return
            }
            session.send(message)
        }

        fun shutdown() {
            active = false
            currentSession?.close(true)
            try {
                currentSocket?.close()
            } catch (_: Exception) {
            }
            interrupt()
        }
    }

    companion object {
        private const val TAG = "WiFiClient"
        private const val CONNECT_TIMEOUT_MS = 5000
        private const val MAX_RECONNECT_ATTEMPTS = 5
        private const val RECONNECT_DELAY_MS = 2000L
        private const val PING_INTERVAL_MS = 5000L
        private const val PING_TIMEOUT_MS = 15000L
    }
}
