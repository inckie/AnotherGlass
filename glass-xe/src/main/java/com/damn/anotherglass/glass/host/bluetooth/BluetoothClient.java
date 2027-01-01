package com.damn.anotherglass.glass.host.bluetooth;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothSocket;
import android.content.Context;
import android.util.Log;

import androidx.annotation.NonNull;

import com.damn.anotherglass.shared.Constants;
import com.damn.anotherglass.shared.rpc.IRPCClient;
import com.damn.anotherglass.shared.rpc.RPCHandler;
import com.damn.anotherglass.shared.rpc.RPCMessage;
import com.damn.anotherglass.shared.rpc.RPCMessageListener;
import com.damn.anotherglass.shared.rpc.RPCSession;
import com.damn.anotherglass.shared.utility.Closeables;
import com.damn.anotherglass.shared.utility.DisconnectReceiver;
import com.damn.anotherglass.shared.utility.Sleep;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Set;

public class BluetoothClient implements IRPCClient {

    private static final String TAG = "BluetoothClient";
    private static final long PING_INTERVAL_MS = 15_000L;
    private static final long PING_TIMEOUT_MS = 45_000L;

    private volatile Connection mConnection; // should be atomic

    private class Connection extends Thread {

        private final Context mContext;
        private final RPCHandler mHandler;

        private volatile boolean mActive = true;
        private volatile boolean mConnected = false;
        private volatile BluetoothSocket mSocket;
        private volatile RPCSession mSession;

        public Connection(Context context, RPCMessageListener listener) {
            mContext = context;
            mHandler = new RPCHandler(listener);
        }

        @SuppressLint("MissingPermission")
        @Override
        public void run() {
            try {
                BluetoothAdapter bt = BluetoothAdapter.getDefaultAdapter();
                bt.cancelDiscovery();
                Set<BluetoothDevice> pairedDevices = bt.getBondedDevices();
                if (null == pairedDevices || pairedDevices.isEmpty()) {
                    Log.e(TAG, "No paired devices found, aborting the connection");
                    return;
                }
                for (BluetoothDevice device : pairedDevices) {
                    if (!mActive) {
                        break;
                    }
                    // connect to the first phone we find
                    if (BluetoothClass.Device.PHONE_SMART == device.getBluetoothClass().getDeviceClass()) {
                        runLoop(device);
                        break;
                    }
                }
            } catch (IOException e) {
                if (mActive) {
                    Log.w(TAG, "Connection lost: " + e.getMessage());
                }
            } catch (Exception e) {
                if (mActive) {
                    Log.e(TAG, "Connection exception", e);
                }
            } finally {
                Log.i(TAG, "Client has stopped");
                mActive = false;
                mConnected = false;
                mSession = null;
                mSocket = null;
                mConnection = null;
                mHandler.onConnectionLost("Connection was shut down");
            }
        }

        public void send(@NonNull RPCMessage message) {
            RPCSession session = mSession;
            if (session == null || !session.send(message)) {
                Log.w(TAG, "Failed to queue message");
            }
        }

        public void shutdown() {
            Log.i(TAG, "Connection shutdown requested");
            mActive = false;
            RPCSession session = mSession;
            if (session != null) {
                session.close(true);
            }
            BluetoothSocket socket = mSocket;
            mSocket = null;
            Closeables.close(socket);
            try {
                join(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            Log.i(TAG, "Connection was shut down");
        }

        @SuppressLint("MissingPermission")
        private void runLoop(@NonNull BluetoothDevice device) throws Exception {
            BluetoothSocket socket = null;
            try {
                try {
                    socket = device.createInsecureRfcommSocketToServiceRecord(Constants.uuid);
                    mSocket = socket;
                    socket.connect();
                } catch (Exception e) {
                    if (!mActive) {
                        return;
                    }
                    Log.w(TAG, "Standard connection failed, trying fallback: " + e.getMessage());
                    Closeables.close(socket);
                    Sleep.sleep(500);
                    if (!mActive) {
                        return;
                    }
                    socket = (BluetoothSocket) device.getClass().getMethod("createRfcommSocket", int.class).invoke(device, 1);
                    mSocket = socket;
                    socket.connect();
                }
                if (!mActive) {
                    return;
                }
                Log.i(TAG, "Client has connected to " + device.getName());
                final BluetoothSocket connectedSocket = socket;
                try (OutputStream outputStream = connectedSocket.getOutputStream();
                     InputStream inputStream = connectedSocket.getInputStream()) {
                    final RPCSession session = new RPCSession(
                            inputStream,
                            outputStream,
                            mHandler::onDataReceived,
                            () -> Closeables.close(connectedSocket),
                            PING_INTERVAL_MS,
                            PING_TIMEOUT_MS,
                            null,
                            "BtClient"
                    );
                    mSession = session;
                    mConnected = true;
                    try (DisconnectReceiver ignored = new DisconnectReceiver(mContext, device, () -> session.close(false))) {
                        mHandler.onConnectionStarted(device.getName());
                        session.runBlocking();
                    }
                }
            } finally {
                mConnected = false;
                mSession = null;
                mSocket = null;
                Closeables.close(socket);
            }
        }

        public boolean isConnected() {
            return mConnected;
        }
    }

    @Override
    public void start(Context context, RPCMessageListener listener) {
        // todo: pass startup errors up
        if (null != mConnection) {
            Log.e(TAG, "Connection is already present");
            return;
        }
        mConnection = new Connection(context, listener);
        mConnection.start();
    }

    @Override
    public void send(@NonNull RPCMessage message) {
        Connection connection = mConnection;
        if (null == connection || !connection.isConnected()) {
            Log.d(TAG, "Connection is not active, message was not sent");
            return;
        }
        connection.send(message);
    }

    @Override
    public void stop() {
        Connection connection = mConnection;
        mConnection = null;
        if (null != connection) {
            connection.shutdown();
        }
    }

}
