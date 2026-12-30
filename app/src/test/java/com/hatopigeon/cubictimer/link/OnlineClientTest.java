package com.hatopigeon.cubictimer.link;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;

import java.io.BufferedReader;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** Several clients with the real server (server/cubiclink.py), through a proxy that can be cut. */
public class OnlineClientTest {
    private static final String GRACE = "3";

    /** What one phone does. */
    private class Phone implements OnlineClient.Listener, ScrambleSession.Listener {
        final ScheduledExecutorService thread = Executors.newSingleThreadScheduledExecutor();
        final Proxy proxy = new Proxy();
        final String key;
        final OnlineClient client;
        volatile ScrambleSession session;
        volatile ScrambleSession.CloseReason closed;
        volatile String invite, accepted, added, refused;

        Phone(String name, String key) throws IOException {
            this.key = key;
            client = new OnlineClient("http://127.0.0.1:" + proxy.port(), key, name, new OnlineClient.Loop() {
                @Override
                public void post(Runnable r) {
                    try {
                        thread.execute(r);
                    } catch (RejectedExecutionException ignored) {
                    }
                }

                @Override
                public void postDelayed(Runnable r, long millis) {
                    try {
                        thread.schedule(r, millis, TimeUnit.MILLISECONDS);
                    } catch (RejectedExecutionException ignored) {
                    }
                }
            }, this);
            phones.add(this);
        }

        Phone(String name) throws IOException {
            this(name, "key-of-" + name + "-0123456789-0123456789");
        }

        <T> T get(Callable<T> c) {
            try {
                return thread.submit(c).get();
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        }

        void run(Runnable r) {
            get(() -> {
                r.run();
                return null;
            });
        }

        Phone open() {
            run(() -> client.setForeground(true));
            waitFor(() -> get(client::getStatus) == OnlineClient.Status.ONLINE);
            return this;
        }

        OnlineClient.Friend friend(String name) {
            return get(() -> {
                for (OnlineClient.Friend f : client.getFriends()) if (f.name.equals(name)) return f;
                return null;
            });
        }

        boolean sees(String name, boolean online, boolean busy) {
            OnlineClient.Friend f = friend(name);
            return f != null && f.online == online && f.busy == busy;
        }

        ScrambleSession.State state() {
            ScrambleSession s = session;
            return s == null ? null : s.getState();
        }

        void call(String name) {
            OnlineClient.Friend f = friend(name);
            run(() -> client.call(f));
        }

        void answer(boolean ok) {
            waitFor(() -> get(client::getIncomingCall) != null);
            run(() -> client.answer(client.getIncomingCall(), ok));
        }

        @Override
        public void onChanged() {
        }

        @Override
        public void onInvite(String url) {
            invite = String.valueOf(url);
        }

        @Override
        public void onAccepted(String error, String name) {
            accepted = error == null ? "ok " + name : error;
        }

        @Override
        public void onAdded(String name) {
            added = name;
        }

        @Override
        public void onRefused(String name, String reason) {
            refused = reason;
        }

        @Override
        public void onStart(boolean host, InputStream in, OutputStream out, Closeable connection) {
            closed = null;
            session = host
                    ? ScrambleSession.host("host", "333", 5, null, in, out, connection,
                            (puzzle, n) -> puzzle + " #" + generated.incrementAndGet(), this)
                    : ScrambleSession.guest("guest", in, out, connection, this);
            session.start();
        }

        @Override
        public void onClosed(ScrambleSession.CloseReason reason) {
            closed = reason;
            session = null;
        }
    }

    /** Passes everything to the server, until it is cut. */
    private class Proxy {
        final ServerSocket listener = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        final List<Socket> sockets = Collections.synchronizedList(new ArrayList<>());
        volatile boolean blocked;

        Proxy() throws IOException {
            start(() -> {
                while (true) {
                    Socket in = listener.accept();
                    if (blocked) {
                        in.close();
                        continue;
                    }
                    try {
                        Socket out = new Socket(InetAddress.getLoopbackAddress(), serverPort);
                        sockets.add(in);
                        sockets.add(out);
                        start(() -> copy(in, out));
                        start(() -> copy(out, in));
                    } catch (IOException e) {
                        in.close();
                    }
                }
            });
        }

        int port() {
            return listener.getLocalPort();
        }

        void cut(boolean block) {
            blocked = block;
            synchronized (sockets) {
                for (Socket s : sockets) {
                    try {
                        s.close();
                    } catch (IOException ignored) {
                    }
                }
                sockets.clear();
            }
        }

        private Object copy(Socket from, Socket to) throws IOException {
            byte[] buffer = new byte[4096];
            try (from; to) {
                for (int n; (n = from.getInputStream().read(buffer)) > 0; )
                    to.getOutputStream().write(buffer, 0, n);
            }
            return null;
        }

        private void start(Callable<Object> c) {
            Thread t = new Thread(() -> {
                try {
                    c.call();
                } catch (Exception ignored) {
                }
            });
            t.setDaemon(true);
            t.start();
        }
    }

    private final AtomicInteger generated = new AtomicInteger();
    private final List<Phone> phones = new ArrayList<>();
    private File data;
    private Process server;
    private volatile int serverPort;

    @Before
    public void startServer() throws Exception {
        if (data == null) {
            data = File.createTempFile("cubiclink", ".json");
            assertTrue(data.delete());
        }
        File script = new File("../server/cubiclink.py");
        if (!script.exists()) script = new File("server/cubiclink.py");
        ProcessBuilder builder = new ProcessBuilder("python3", script.getPath());
        builder.environment().put("CUBICLINK_PORT", String.valueOf(serverPort));
        builder.environment().put("CUBICLINK_DATA", data.getPath());
        builder.environment().put("CUBICLINK_GRACE", GRACE);
        builder.environment().put("CUBICLINK_CALL", "2");
        builder.redirectError(ProcessBuilder.Redirect.INHERIT);
        try {
            server = builder.start();
        } catch (IOException e) {
            Assume.assumeNoException("Python is needed", e);
        }
        String line = new BufferedReader(new InputStreamReader(server.getInputStream())).readLine();
        assertNotNull(line);
        serverPort = Integer.parseInt(line.substring(line.lastIndexOf(':') + 1));
    }

    private void stopServer() throws Exception {
        server.destroy();
        assertTrue(server.waitFor(5, TimeUnit.SECONDS));
        assertEquals(0, server.exitValue());
    }

    @After
    public void close() throws Exception {
        for (Phone p : phones) {
            if (p.session != null) p.session.close();
            p.thread.shutdownNow();
            p.proxy.cut(true);
            p.proxy.listener.close();
        }
        stopServer();
        data.delete();
    }

    private static void waitFor(BooleanSupplier condition) {
        long limit = System.currentTimeMillis() + 12_000;
        while (!condition.getAsBoolean()) {
            assertTrue("Timeout", System.currentTimeMillis() < limit);
            sleep(5);
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ignored) {
        }
    }

    private static String code(String url) {
        return url.substring(url.lastIndexOf('/') + 1);
    }

    private static String invite(Phone p) {
        p.invite = null;
        p.run(p.client::requestInvite);
        waitFor(() -> p.invite != null);
        return p.invite;
    }

    private static String accept(Phone p, String url) {
        p.accepted = null;
        p.run(() -> p.client.acceptInvite(code(url)));
        waitFor(() -> p.accepted != null);
        return p.accepted;
    }

    /** Two friends that are online. */
    private Phone[] friends() throws IOException {
        Phone david = new Phone("David").open(), manuel = new Phone("Manuel").open();
        assertEquals("ok David", accept(manuel, invite(david)));
        waitFor(() -> david.sees("Manuel", true, false) && manuel.sees("David", true, false));
        assertEquals("Manuel", david.added);
        return new Phone[]{david, manuel};
    }

    private Phone[] connected() throws IOException {
        Phone[] f = friends();
        f[0].call("Manuel");
        f[1].answer(true);
        waitForSame(f, 1);
        return f;
    }

    private static void waitForSame(Phone[] f, int round) {
        waitFor(() -> {
            ScrambleSession.State a = f[0].state(), b = f[1].state();
            return a != null && b != null && a.round == round && b.round == round
                    && a.scramble != null && a.scramble.equals(b.scramble);
        });
    }

    private static void solve(Phone p, int round, long time) {
        assertTrue(p.session.markDone(round, time));
    }

    private int status(String path) throws IOException {
        return ((HttpURLConnection) new URL("http://127.0.0.1:" + serverPort + path).openConnection())
                .getResponseCode();
    }

    @Test
    public void theInvitationWorksOnceAndWithoutTheOther() throws Exception {
        Phone david = new Phone("David").open();
        String url = invite(david);
        // Looking at the page doesn't use it
        assertEquals(200, status("/i/" + code(url)));
        assertEquals(200, status("/i/" + code(url)));
        assertEquals("own", accept(david, url));

        david.run(() -> david.client.setForeground(false));
        Phone manuel = new Phone("Manuel").open();
        assertEquals("ok David", accept(manuel, url));
        waitFor(() -> manuel.sees("David", false, false));
        assertEquals(404, status("/i/" + code(url)));
        assertEquals("used", accept(new Phone("Eva").open(), url));

        david.open();
        waitFor(() -> david.sees("Manuel", true, false) && manuel.sees("David", true, false));
        // Not wasted if they already are friends
        String second = invite(david);
        assertEquals("already", accept(manuel, second));
        assertEquals(200, status("/i/" + code(second)));
    }

    @Test
    public void theInvitationWaitsForTheConnection() throws Exception {
        Phone david = new Phone("David").open();
        String url = invite(david);
        Phone manuel = new Phone("Manuel");
        manuel.run(() -> manuel.client.acceptInvite(code(url)));
        manuel.open();
        waitFor(() -> "ok David".equals(manuel.accepted));
    }

    @Test
    public void friendsNamesAndRemoving() throws Exception {
        Phone[] f = friends();
        f[1].run(() -> f[1].client.setName("Manu 🧊"));
        waitFor(() -> f[0].sees("Manu 🧊", true, false));
        f[1].run(() -> f[1].client.setForeground(false));
        waitFor(() -> f[0].sees("Manu 🧊", false, false));

        // Everything is still there after a restart of the server
        stopServer();
        startServer();
        waitFor(() -> f[0].sees("Manu 🧊", false, false));
        f[1].open();
        waitFor(() -> f[0].sees("Manu 🧊", true, false));

        waitFor(() -> f[1].sees("David", true, false));
        OnlineClient.Friend david = f[1].friend("David");
        f[1].run(() -> f[1].client.unfriend(david.id));
        waitFor(() -> f[0].friend("Manu 🧊") == null && f[1].friend("David") == null);
    }

    @Test
    public void callsThatAreNotAccepted() throws Exception {
        Phone[] f = friends();
        f[0].call("Manuel");
        f[1].answer(false);
        waitFor(() -> "no".equals(f[0].refused));
        assertNull(f[0].get(f[0].client::getCalling));

        f[0].call("Manuel");
        waitFor(() -> "no_answer".equals(f[0].refused));
        waitFor(() -> f[1].get(f[1].client::getIncomingCall) == null);

        f[0].call("Manuel");
        waitFor(() -> f[1].get(f[1].client::getIncomingCall) != null);
        f[0].run(f[0].client::cancelCall);
        waitFor(() -> f[1].get(f[1].client::getIncomingCall) == null);

        f[0].call("Manuel");
        waitFor(() -> f[1].get(f[1].client::getIncomingCall) != null);
        f[1].run(() -> f[1].client.setForeground(false));
        waitFor(() -> "offline".equals(f[0].refused));
    }

    @Test
    public void bothCallAtTheSameTime() throws Exception {
        Phone[] f = friends();
        f[0].call("Manuel");
        f[1].call("David");
        waitForSame(f, 1);
    }

    @Test
    public void shareScramblesAndResults() throws Exception {
        Phone[] f = connected();
        for (int round = 1; round <= 6; round++) {
            waitForSame(f, round);
            solve(f[round % 2], round, 10_000 + round);
            solve(f[1 - round % 2], round, 11_000);
        }
        waitForSame(f, 7);
        waitFor(() -> f[1].state().results.size() == 5);
        assertEquals(6, f[0].state().getLastResult().number);
        assertEquals(f[0].state().getLastResult().myTime, f[1].state().getLastResult().peerTime);

        // Someone else sees that they are busy
        Phone eva = new Phone("Eva").open();
        assertEquals("ok David", accept(eva, invite(f[0])));
        waitFor(() -> eva.sees("David", true, true));
        eva.call("David");
        waitFor(() -> "busy".equals(eva.refused));

        f[1].session.close();
        waitFor(() -> f[0].closed == ScrambleSession.CloseReason.PEER);
        waitFor(() -> eva.sees("David", true, false) && f[0].sees("Manuel", true, false));
        f[1].call("David");
        f[0].answer(true);
        waitForSame(f, 1);
    }

    @Test
    public void nothingIsLostWhenTheConnectionIsCut() throws Exception {
        Phone[] f = connected();
        for (int round = 1; round <= 8; round++) {
            waitForSame(f, round);
            Phone offline = f[round % 2], other = f[1 - round % 2];
            offline.proxy.cut(true);
            solve(offline, round, 10_000 + round);
            solve(other, round, 20_000 + round);
            if (round % 4 == 0) other.proxy.cut(false);
            sleep(100);
            offline.proxy.blocked = false;
        }
        waitForSame(f, 9);
        waitFor(() -> f[1].state().results.size() == 5);
        for (int i = 0; i < 5; i++) {
            ScrambleSession.Result a = f[0].state().results.get(i), b = f[1].state().results.get(i);
            assertEquals(i + 4, a.round);
            assertEquals(a.round, b.round);
            assertEquals(a.myTime, b.peerTime);
            assertEquals(b.myTime, a.peerTime);
        }
    }

    @Test
    public void theSessionSurvivesARestartOfTheServer() throws Exception {
        Phone[] f = connected();
        stopServer();
        solve(f[0], 1, 10_000);
        solve(f[1], 1, 12_000);
        startServer();
        waitForSame(f, 2);
        waitFor(() -> f[1].state().getLastResult() != null);
        assertEquals(10_000, f[1].state().getLastResult().peerTime);
        waitFor(() -> f[0].sees("Manuel", true, true));
    }

    @Test
    public void leavingTheApp() throws Exception {
        Phone[] f = connected();
        f[1].run(() -> f[1].client.setForeground(false));
        sleep(1000);
        f[1].open();
        sleep(4000);
        solve(f[0], 1, 10_000);
        solve(f[1], 1, 12_000);
        waitForSame(f, 2);

        f[1].run(() -> f[1].client.setForeground(false));
        waitFor(() -> f[0].closed == ScrambleSession.CloseReason.LOST);
        waitFor(() -> f[1].closed == ScrambleSession.CloseReason.LOST);
        waitFor(() -> f[0].sees("Manuel", false, false));
        assertEquals(OnlineClient.Status.OFF, f[1].get(f[1].client::getStatus));
        f[1].open();
        waitFor(() -> f[0].sees("Manuel", true, false));
    }

    @Test
    public void theSessionEndsIfTheOtherDoesNotComeBack() throws Exception {
        Phone[] f = connected();
        f[1].proxy.cut(true);
        waitFor(() -> f[0].closed == ScrambleSession.CloseReason.LOST);
        waitFor(() -> f[0].sees("Manuel", false, false));
        f[1].proxy.blocked = false;
        waitFor(() -> f[1].closed == ScrambleSession.CloseReason.LOST);
        waitFor(() -> f[0].sees("Manuel", true, false) && f[1].sees("David", true, false));
    }

    @Test
    public void theSessionEndsIfTheAppIsRestarted() throws Exception {
        Phone[] f = connected();
        f[1].proxy.cut(true);
        f[1].thread.shutdownNow();
        Phone again = new Phone("Manuel", f[1].key).open();
        waitFor(() -> f[0].closed == ScrambleSession.CloseReason.LOST);
        waitFor(() -> f[0].sees("Manuel", true, false));
        waitFor(() -> again.sees("David", true, false));
    }

    @Test
    public void theLastPhoneWithTheSameKeyWins() throws Exception {
        Phone first = new Phone("David").open();
        Phone second = new Phone("David").open();
        waitFor(() -> first.get(first.client::getStatus) == OnlineClient.Status.OFF);
        sleep(1500);
        assertEquals(OnlineClient.Status.ONLINE, second.get(second.client::getStatus));
    }
}
