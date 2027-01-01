package com.damn.anotherglass.core

import android.content.Context
import com.damn.anotherglass.logging.ALog
import com.damn.anotherglass.shared.Constants
import com.damn.anotherglass.shared.rpc.IRPCHost
import com.damn.anotherglass.shared.rpc.RPCHandler
import com.damn.anotherglass.shared.rpc.RPCMessage
import com.damn.anotherglass.shared.rpc.RPCMessageListener
import com.damn.anotherglass.shared.rpc.RPCSession
import com.damn.anotherglass.shared.utility.Closeables
import com.damn.xray.core.Logger
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import kotlin.concurrent.Volatile

class WiFiHost(listener: RPCMessageListener) : IRPCHost {

    private val logger = ALog(Logger.get(TAG))

    private val mHandler: RPCHandler = RPCHandler(listener)

    @Volatile
    private var mAcceptThread: AcceptThread? = null

    @Volatile
    private var mCurrentSession: ClientSession? = null

    override fun start(context: Context) {
        if (mAcceptThread != null) {
            logger.e(TAG, "Already started")
            return
        }
        mAcceptThread = AcceptThread().also { it.start() }
    }

    override fun send(message: RPCMessage) {
        val session = mCurrentSession
        if (session == null || !session.isConnected()) {
            logger.e(TAG, "Not connected")
        } else {
            session.send(message)
        }
    }

    override fun stop() {
        mAcceptThread?.let {
            mAcceptThread = null
            it.shutdown()
            it.join()
        }
        val session: ClientSession?
        synchronized(this) {
            session = mCurrentSession
            mCurrentSession = null
        }
        session?.close()
    }

    private fun handleNewConnection(newSocket: Socket) {
        val oldSession: ClientSession?
        val newSession = ClientSession(newSocket)
        synchronized(this) {
            oldSession = mCurrentSession
            mCurrentSession = newSession
        }
        if (oldSession != null && oldSession.isConnected()) {
            logger.i(TAG, "New connection from ${newSocket.inetAddress}, dropping old connection from ${oldSession.remoteAddress}")
            oldSession.close()
        }
        newSession.start()
    }

    inner class AcceptThread : Thread() {
        @Volatile
        private var mServerSocket: ServerSocket? = null
        @Volatile
        private var mActive = true

        override fun run() {
            try {
                mHandler.onWaiting()
                val serverSocket = ServerSocket(Constants.defaultPort)
                mServerSocket = serverSocket
                logger.i(TAG, "Listening for connections on port ${Constants.defaultPort}")

                while (mActive) {
                    try {
                        val clientSocket = serverSocket.accept()
                        if (!mActive) {
                            Closeables.close(clientSocket)
                            break
                        }
                        try {
                            clientSocket.tcpNoDelay = true
                            clientSocket.setSoLinger(true, 2)
                        } catch (_: Exception) {
                        }
                        handleNewConnection(clientSocket)
                    } catch (e: SocketException) {
                        if (!mActive) break
                        logger.w(TAG, "ServerSocket accept exception: ${e.message}")
                    } catch (e: Exception) {
                        if (!mActive) break
                        logger.e(TAG, "Accept error: ${e.message}")
                    }
                }
            } catch (e: Exception) {
                logger.e(TAG, "Failed to start ServerSocket on port ${Constants.defaultPort}: ${e.message}")
            } finally {
                Closeables.close(mServerSocket)
                mServerSocket = null
                mHandler.onShutdown()
            }
        }

        fun shutdown() {
            mActive = false
            Closeables.close(mServerSocket)
        }
    }

    inner class ClientSession(private val socket: Socket) : Thread() {
        @Volatile
        private var mActive = true

        @Volatile
        private var mSession: RPCSession? = null

        val remoteAddress: String = socket.inetAddress?.toString() ?: "unknown"

        fun isConnected(): Boolean = mActive && socket.isConnected && !socket.isClosed

        fun send(message: RPCMessage) {
            val session = mSession
            if (!mActive || session == null) {
                logger.w(TAG, "Cannot send, session is closing/closed")
                return
            }
            session.send(message)
        }

        fun close() {
            mActive = false
            mSession?.close(true)
            Closeables.close(socket)
            interrupt()
        }

        override fun run() {
            logger.i(TAG, "Client session started: $remoteAddress")
            try {
                socket.getInputStream().use { inputStream ->
                    socket.getOutputStream().use { outputStream ->
                        val session = RPCSession(
                            inputStream = inputStream,
                            outputStream = outputStream,
                            onMessage = { mHandler.onDataReceived(it) },
                            closeTransport = { Closeables.close(socket) },
                            pingIntervalMs = PING_INTERVAL_MS,
                            pingTimeoutMs = PING_TIMEOUT_MS,
                            shutdownOutput = {
                                try {
                                    socket.shutdownOutput()
                                } catch (_: Exception) {
                                }
                            },
                            threadNamePrefix = "WiFiHost"
                        )
                        mSession = session
                        if (!mActive) {
                            session.close(false)
                            return
                        }
                        mHandler.onConnectionStarted(remoteAddress)
                        session.runBlocking()
                    }
                }
            } catch (e: Exception) {
                logger.w(TAG, "Session error ($remoteAddress): ${e.message}")
            } finally {
                mActive = false
                mSession = null
                Closeables.close(socket)
                logger.i(TAG, "Client session ended: $remoteAddress")
                synchronized(this@WiFiHost) {
                    if (mCurrentSession === this) {
                        mCurrentSession = null
                        mHandler.onConnectionLost(null)
                        if (mAcceptThread != null) {
                            mHandler.onWaiting()
                        }
                    }
                }
            }
        }
    }

    companion object {
        private const val TAG = "WiFiHost"
        private const val PING_INTERVAL_MS = 5000L
        private const val PING_TIMEOUT_MS = 20000L
    }
}
