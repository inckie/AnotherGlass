package com.damn.anotherglass.core;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothServerSocket;
import android.bluetooth.BluetoothSocket;
import android.content.Context;
import android.content.pm.PackageManager;

import androidx.core.app.ActivityCompat;

import com.damn.anotherglass.shared.Constants;
import com.damn.anotherglass.shared.rpc.IRPCHost;
import com.damn.anotherglass.shared.rpc.RPCHandler;
import com.damn.anotherglass.shared.rpc.RPCMessage;
import com.damn.anotherglass.shared.rpc.RPCMessageListener;
import com.damn.anotherglass.shared.rpc.RPCSession;
import com.damn.anotherglass.shared.utility.Closeables;
import com.damn.anotherglass.shared.utility.DisconnectReceiver;
import com.damn.xray.android.adapters.ALog;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;


public class BluetoothHost implements IRPCHost {

    private static final String NAME = "AnotherGlass";
    private static final String TAG = "GlassHostBt";
    private static final long PING_INTERVAL_MS = 15_000L;
    private static final long PING_TIMEOUT_MS = 45_000L;

    private final RPCHandler mHandler;

    private volatile WorkerThread mWorkerThread;
    private volatile boolean mActive; // are we still need to run the accept loop?

    public BluetoothHost(RPCMessageListener listener) {
        mHandler = new RPCHandler(listener);
    }

    @Override
    public void start(Context context) {
        if (ActivityCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            mHandler.onShutdown();
            return;
        }
        mActive = true;
        mWorkerThread = new WorkerThread(context);
        mWorkerThread.start();
    }

    @Override
    public void stop() {
        mActive = false;
        WorkerThread thread = this.mWorkerThread;
        if (null != thread) {
            mWorkerThread = null;
            thread.shutdown();
        }
    }

    @Override
    public void send(RPCMessage message) {
        if (!mActive) {
            ALog.e(TAG, "send() called when not active");
            return;
        }
        WorkerThread thread = this.mWorkerThread;
        if (null != thread) {
            thread.send(message);
        } else {
            ALog.e(TAG, "send() failed to queue message, no connection thread available");
        }
    }

    private class WorkerThread extends Thread {
        private final Context mContext;
        private volatile BluetoothServerSocket mServerSocket;
        private volatile BluetoothSocket mCurrentSocket;
        private volatile RPCSession mCurrentSession;

        public WorkerThread(Context context) {
            mContext = context;
        }

        @SuppressLint("MissingPermission")
        public void run() {
            final BluetoothAdapter bt = BluetoothAdapter.getDefaultAdapter();
            while (mActive) {
                // recreate listening socket on each iteration
                try {
                    mServerSocket = bt.listenUsingInsecureRfcommWithServiceRecord(NAME, Constants.uuid);
                } catch (IOException e) {
                    mHandler.onConnectionLost(e.getLocalizedMessage());
                    break;
                }

                mHandler.onWaiting();

                BluetoothSocket acceptedSocket;
                try {
                    acceptedSocket = mServerSocket.accept();
                } catch (IOException e) {
                    Closeables.close(mServerSocket);
                    mServerSocket = null;
                    if (!mActive) {
                        break;
                    }
                    ALog.e(TAG, "Bluetooth accept failed: " + e, e);
                    mHandler.onConnectionLost(e.getLocalizedMessage());
                    continue;
                }

                Closeables.close(mServerSocket);
                mServerSocket = null;
                if (acceptedSocket == null) {
                    continue;
                }

                mCurrentSocket = acceptedSocket;
                String error = null;
                try {
                    runLoop(acceptedSocket);
                } catch (Exception e) {
                    if (mActive) {
                        ALog.e(TAG, "Exception in runLoop: " + e, e);
                        error = e.getLocalizedMessage();
                    }
                } finally {
                    mCurrentSession = null;
                    mCurrentSocket = null;
                    Closeables.close(acceptedSocket);
                    mHandler.onConnectionLost(error);
                }
            }
            mWorkerThread = null;
            mActive = false;
            mHandler.onShutdown();
        }

        public void send(RPCMessage message) {
            RPCSession session = mCurrentSession;
            if (session != null) {
                session.send(message);
            } else {
                ALog.w(TAG, "send() called with no active session");
            }
        }

        public void shutdown() {
            mActive = false;
            BluetoothServerSocket serverSocket = mServerSocket;
            mServerSocket = null;
            Closeables.close(serverSocket);

            RPCSession session = mCurrentSession;
            if (session != null) {
                session.close(true);
            }
            BluetoothSocket socket = mCurrentSocket;
            mCurrentSocket = null;
            Closeables.close(socket);

            try {
                join(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        @SuppressLint("MissingPermission")
        private void runLoop(BluetoothSocket socket) throws Exception {
            final BluetoothDevice remoteDevice = socket.getRemoteDevice();
            ALog.d(TAG, "Connected to " + remoteDevice.getName());

            try (InputStream inputStream = socket.getInputStream();
                 OutputStream outputStream = socket.getOutputStream()) {
                final RPCSession session = new RPCSession(
                        inputStream,
                        outputStream,
                        mHandler::onDataReceived,
                        () -> Closeables.close(socket),
                        PING_INTERVAL_MS,
                        PING_TIMEOUT_MS,
                        null,
                        "BtHost"
                );
                mCurrentSession = session;
                if (!mActive) {
                    session.close(false);
                    return;
                }
                try (DisconnectReceiver ignored = new DisconnectReceiver(mContext, remoteDevice, () -> {
                    ALog.i(TAG, "Device was disconnected");
                    session.close(false);
                })) {
                    mHandler.onConnectionStarted(remoteDevice.getName());
                    session.runBlocking();
                }
            }
        }
    }

}
