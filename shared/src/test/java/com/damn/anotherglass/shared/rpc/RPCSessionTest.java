package com.damn.anotherglass.shared.rpc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

public class RPCSessionTest {

    private static Socket[] createLoopbackPair() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Socket client = new Socket(InetAddress.getLoopbackAddress(), server.getLocalPort());
            Socket accepted = server.accept();
            client.setTcpNoDelay(true);
            accepted.setTcpNoDelay(true);
            return new Socket[]{client, accepted};
        }
    }

    private static void closeQuietly(Socket socket) {
        try {
            socket.close();
        } catch (Exception ignored) {
        }
    }

    @Test
    public void sendAndReceive_deliversImmediately() throws Exception {
        Socket[] pair = createLoopbackPair();
        Socket s1 = pair[0];
        Socket s2 = pair[1];

        CountDownLatch received = new CountDownLatch(1);
        AtomicReference<RPCMessage> receivedMsg = new AtomicReference<>();

        RPCSession session1 = new RPCSession(
                s1.getInputStream(),
                s1.getOutputStream(),
                msg -> {
                },
                () -> closeQuietly(s1),
                5000L,
                20000L,
                null,
                "test-s1"
        );
        RPCSession session2 = new RPCSession(
                s2.getInputStream(),
                s2.getOutputStream(),
                msg -> {
                    receivedMsg.set(msg);
                    received.countDown();
                },
                () -> closeQuietly(s2),
                5000L,
                20000L,
                null,
                "test-s2"
        );

        Thread t1 = new Thread(() -> {
            try {
                session1.runBlocking();
            } catch (Exception ignored) {
            }
        });
        Thread t2 = new Thread(() -> {
            try {
                session2.runBlocking();
            } catch (Exception ignored) {
            }
        });
        t1.start();
        t2.start();

        long startMs = System.currentTimeMillis();
        assertTrue(session1.send(new RPCMessage("echo", "hello")));
        assertTrue(received.await(2, TimeUnit.SECONDS));
        long elapsedMs = System.currentTimeMillis() - startMs;

        assertNotNull(receivedMsg.get());
        assertEquals("echo", receivedMsg.get().service);
        assertEquals("hello", receivedMsg.get().payload);
        assertTrue("Expected immediate delivery, took " + elapsedMs + "ms", elapsedMs < 500);

        session1.close(true);
        t1.join(2000);
        t2.join(2000);
        assertTrue(!t1.isAlive());
        assertTrue(!t2.isAlive());
    }

    @Test
    public void pingPong_keepsAliveAndTimesOut() throws Exception {
        Socket[] pair = createLoopbackPair();
        Socket s1 = pair[0];
        Socket s2 = pair[1];

        AtomicReference<Exception> timeoutError = new AtomicReference<>();
        RPCSession session1 = new RPCSession(
                s1.getInputStream(),
                s1.getOutputStream(),
                msg -> {
                },
                () -> closeQuietly(s1),
                100L,
                350L,
                null,
                "test-ping"
        );

        Thread t1 = new Thread(() -> {
            try {
                session1.runBlocking();
            } catch (Exception e) {
                timeoutError.set(e);
            }
        });
        t1.start();

        // s2 never reads or replies with Pong
        t1.join(3000);
        closeQuietly(s2);

        assertTrue(!t1.isAlive());
        assertNotNull("Expected SocketTimeoutException", timeoutError.get());
        assertTrue(timeoutError.get() instanceof SocketTimeoutException);
    }

    @Test
    public void gracefulClose_notifiesPeerAndUnblocksReader() throws Exception {
        Socket[] pair = createLoopbackPair();
        Socket s1 = pair[0];
        Socket s2 = pair[1];

        RPCSession session1 = new RPCSession(
                s1.getInputStream(),
                s1.getOutputStream(),
                msg -> {
                },
                () -> closeQuietly(s1),
                5000L,
                20000L,
                () -> {
                    try {
                        s1.shutdownOutput();
                    } catch (Exception ignored) {
                    }
                },
                "test-close-1"
        );
        RPCSession session2 = new RPCSession(
                s2.getInputStream(),
                s2.getOutputStream(),
                msg -> {
                },
                () -> closeQuietly(s2),
                5000L,
                20000L,
                () -> {
                    try {
                        s2.shutdownOutput();
                    } catch (Exception ignored) {
                    }
                },
                "test-close-2"
        );

        Thread t1 = new Thread(() -> {
            try {
                session1.runBlocking();
            } catch (Exception ignored) {
            }
        });
        Thread t2 = new Thread(() -> {
            try {
                session2.runBlocking();
            } catch (Exception ignored) {
            }
        });
        t1.start();
        t2.start();

        Thread.sleep(50);
        session1.close(true);

        t1.join(2000);
        t2.join(2000);
        assertTrue("session1 should have stopped", !t1.isAlive());
        assertTrue("session2 should have unblocked on remote close", !t2.isAlive());
        assertTrue("session2 should detect remote graceful disconnect", session2.isRemoteDisconnect());
        assertFalse("session1 initiated close locally", session1.isRemoteDisconnect());
    }
}
