package com.hatopigeon.cubictimer.link;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.DataOutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** Connects two sessions with a local socket, which behaves like the real connection. */
public class ScrambleSessionTest {
    private static class Side implements ScrambleSession.Listener {
        ScrambleSession session;
        Socket socket;
        volatile ScrambleSession.CloseReason closed;

        @Override
        public void onChanged() {
        }

        @Override
        public void onClosed(ScrambleSession.CloseReason reason) {
            closed = reason;
        }

        ScrambleSession.State state() {
            return session.getState();
        }

        void finish() {
            finish(10_000);
        }

        void finish(long time) {
            session.markDone(state().round, time);
        }
    }

    private final AtomicInteger generated = new AtomicInteger();
    private volatile int generationMillis = 0;
    private final Side host = new Side();
    private final Side guest = new Side();

    @Before
    public void connect() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            guest.socket = new Socket(server.getInetAddress(), server.getLocalPort());
            host.socket = server.accept();
        }
        host.session = ScrambleSession.host("Host\n phone", "333", 5, "R U R' U'",
                host.socket.getInputStream(), host.socket.getOutputStream(), host.socket,
                (puzzle, mbldNum) -> {
                    try {
                        Thread.sleep(generationMillis);
                    } catch (InterruptedException ignored) {
                    }
                    return puzzle + " x" + mbldNum + " #" + generated.incrementAndGet();
                }, host);
        guest.session = ScrambleSession.guest("Guest", guest.socket.getInputStream(),
                guest.socket.getOutputStream(), guest.socket, guest);
    }

    private void start() {
        host.session.start();
        guest.session.start();
        waitForSame(1);
    }

    @After
    public void close() {
        host.session.close();
        guest.session.close();
    }

    private static void waitFor(BooleanSupplier condition) {
        long limit = System.currentTimeMillis() + 5000;
        while (!condition.getAsBoolean()) {
            assertTrue("Timeout", System.currentTimeMillis() < limit);
            try {
                Thread.sleep(2);
            } catch (InterruptedException ignored) {
            }
        }
    }

    private void waitForSame(int round) {
        waitFor(() -> {
            ScrambleSession.State h = host.state(), g = guest.state();
            return h != null && g != null && h.round == round && g.round == round
                    && h.scramble != null && h.scramble.equals(g.scramble);
        });
        assertEquals(host.state().puzzle, guest.state().puzzle);
    }

    private static void settle() throws InterruptedException {
        Thread.sleep(150);
    }

    @Test
    public void guestGetsTheScrambleOfTheHost() {
        start();
        assertEquals("R U R' U'", guest.state().scramble);
        assertEquals("Host  phone", guest.state().peerName);
        assertEquals("Guest", host.state().peerName);
    }

    @Test
    public void newScrambleOnlyWhenBothHaveFinished() throws Exception {
        start();
        String first = host.state().scramble;
        guest.finish();
        guest.finish();
        waitFor(() -> host.state().peerIsDone);
        settle();
        assertEquals(1, host.state().round);
        assertEquals(first, guest.state().scramble);
        assertTrue(guest.state().iAmDone);
        assertFalse(guest.state().peerIsDone);

        host.finish();
        waitForSame(2);
        assertNotEquals(first, host.state().scramble);
        assertFalse(guest.state().iAmDone);
        assertFalse(host.state().peerIsDone);

        host.finish();
        waitFor(() -> guest.state().peerIsDone);
        guest.finish();
        waitForSame(3);
    }

    @Test
    public void finishingAnOldRoundIsIgnored() throws Exception {
        start();
        host.session.requestNew();
        waitForSame(2);
        assertFalse(guest.session.markDone(1, 10_000));
        host.finish();
        settle();
        assertEquals(2, host.state().round);
        assertFalse(host.state().peerIsDone);
    }

    @Test
    public void bothAskingForANewScrambleSkipOnlyOne() throws Exception {
        start();
        guest.session.requestNew();
        waitForSame(2);
        // The request of the guest is for round 2, but the host has already moved to 3
        host.session.requestNew();
        guest.session.requestNew();
        settle();
        assertTrue(host.state().round <= 4);
        waitForSame(host.state().round);
    }

    @Test
    public void slowGenerationAndPuzzleChanges() throws Exception {
        generationMillis = 100;
        start();
        guest.session.requestPuzzle("444", 5);
        assertEquals("444", guest.state().puzzle);
        assertNull(guest.state().scramble);
        waitForSame(2);
        assertTrue(host.state().scramble.startsWith("444"));
        host.session.requestPuzzle("mega", 5);
        host.session.requestPuzzle("333mbld", 7);
        waitFor(() -> guest.state().scramble != null && guest.state().scramble.startsWith("333mbld x7"));
        settle();
        waitForSame(4);
    }

    @Test
    public void sharedScramble() {
        start();
        guest.session.share("F2 B2");
        waitForSame(2);
        assertEquals("F2 B2", host.state().scramble);
        host.session.share("L2 R2");
        waitForSame(3);
        assertEquals("L2 R2", guest.state().scramble);
    }

    @Test
    public void hostWithoutScrambleGeneratesIt() throws Exception {
        host.session = ScrambleSession.host("H", "333", 5, "", host.socket.getInputStream(),
                host.socket.getOutputStream(), host.socket, (p, n) -> "generated", host);
        start();
        assertEquals("generated", guest.state().scramble);
    }

    @Test
    public void closing() {
        start();
        guest.session.close();
        waitFor(() -> host.closed != null);
        assertEquals(ScrambleSession.CloseReason.PEER, host.closed);
        assertEquals(ScrambleSession.CloseReason.LOCAL, guest.closed);
        assertNull(host.state());
        assertNull(guest.state());
    }

    @Test
    public void losingTheConnection() throws Exception {
        start();
        guest.socket.close();
        waitFor(() -> host.closed != null && guest.closed != null);
        assertEquals(ScrambleSession.CloseReason.LOST, host.closed);
    }

    @Test
    public void rejectsOtherProtocols() throws Exception {
        host.session.start();
        DataOutputStream out = new DataOutputStream(guest.socket.getOutputStream());
        out.writeByte(1);
        out.writeInt(ScrambleSession.MAGIC);
        out.writeInt(ScrambleSession.VERSION + 1);
        waitFor(() -> host.closed != null);
        assertEquals(ScrambleSession.CloseReason.INCOMPATIBLE, host.closed);
    }

    private void waitForResult(int round, long hostTime, long guestTime) {
        waitFor(() -> {
            ScrambleSession.Result h = host.state().getLastResult(), g = guest.state().getLastResult();
            return h != null && g != null && h.round == round && g.round == round
                    && h.myTime == hostTime && h.peerTime == guestTime
                    && g.myTime == guestTime && g.peerTime == hostTime;
        });
    }

    @Test
    public void resultOfBothOrders() {
        start();
        host.finish(12_340);
        waitFor(() -> guest.state().peerIsDone);
        assertNull(host.state().getLastResult());
        assertNull(guest.state().getLastResult());
        guest.finish(11_110);
        waitForSame(2);
        waitForResult(1, 12_340, 11_110);

        guest.finish(9_000);
        waitFor(() -> host.state().peerIsDone);
        // The last result stays until both have finished
        waitForResult(1, 12_340, 11_110);
        host.finish(-1);
        waitForSame(3);
        waitForResult(2, -1, 9_000);
    }

    @Test
    public void penaltiesChangeTheResult() {
        start();
        guest.finish(10_000);
        guest.session.changeTime(1, 12_000);
        waitFor(() -> host.state().peerIsDone);
        host.finish(11_000);
        waitForSame(2);
        waitForResult(1, 11_000, 12_000);
        // The next round has already started
        host.session.changeTime(1, 13_000);
        guest.session.changeTime(1, -1);
        waitForResult(1, 13_000, -1);
        host.session.changeTime(1, -2);
        waitForResult(1, -2, -1);
        // It doesn't change the current round
        assertFalse(host.state().iAmDone);
        assertFalse(guest.state().peerIsDone);
    }

    @Test
    public void onlyTheFirstTimeCounts() {
        start();
        guest.finish(10_000);
        assertFalse(guest.session.markDone(1, 5_000));
        host.finish(11_000);
        waitForResult(1, 11_000, 10_000);
    }

    @Test
    public void skippedRoundHasNoResult() {
        start();
        guest.finish(10_000);
        waitFor(() -> host.state().peerIsDone);
        host.session.requestNew();
        waitForSame(2);
        assertNull(host.state().getLastResult());
        assertNull(guest.state().getLastResult());
    }

    private void playRound(long hostTime, long guestTime) {
        int round = host.state().round;
        host.finish(hostTime);
        guest.finish(guestTime);
        waitForSame(round + 1);
        waitForResult(round, hostTime, guestTime);
        assertEquals(host.state().getLastResult().number, guest.state().getLastResult().number);
    }

    @Test
    public void resultsOfTheLastFive() {
        start();
        for (int i = 1; i <= 4; i++) playRound(10_000 + i, 20_000 + i);
        // A skipped scramble doesn't count
        guest.finish(1);
        guest.session.requestNew();
        waitForSame(6);
        assertEquals(4, guest.state().getLastResult().number);
        playRound(10_005, 20_005);
        assertEquals(5, guest.state().getLastResult().number);
        guest.session.changeTime(6, -1);
        waitForResult(6, 10_005, -1);
        for (Side side : new Side[]{host, guest}) {
            assertEquals(5, side.state().results.size());
            for (int i = 0; i < 4; i++) {
                ScrambleSession.Result r = side.state().results.get(i);
                assertEquals(i + 1, r.number);
                assertEquals((side == host ? 10_001 : 20_001) + i, r.myTime);
                assertEquals((side == host ? 20_001 : 10_001) + i, r.peerTime);
            }
        }
        playRound(10_006, 20_006);
        assertEquals(6, guest.state().getLastResult().number);
        assertEquals(2, guest.state().results.get(0).number);

        // Every puzzle starts again
        guest.session.requestPuzzle("222", 5);
        waitForSame(9);
        playRound(5_000, 6_000);
        assertEquals(1, guest.state().getLastResult().number);
        assertEquals(1, guest.state().results.size());
        assertEquals(1, host.state().results.size());
    }

    @Test
    public void whoWins() {
        assertTrue(ScrambleSession.compareTimes(10_000, 10_010) > 0);
        assertTrue(ScrambleSession.compareTimes(10_010, 10_000) < 0);
        assertEquals(0, ScrambleSession.compareTimes(10_000, 10_000));
        assertTrue(ScrambleSession.compareTimes(10_000, -1) > 0);
        assertTrue(ScrambleSession.compareTimes(-1, 10_000) < 0);
        assertEquals(0, ScrambleSession.compareTimes(-1, -1));
    }

    /** Both users press everything at random. In the end both devices must agree. */
    @Test
    public void randomUse() throws Exception {
        start();
        String[] puzzles = {"333", "222", "444"};
        Thread[] users = new Thread[2];
        for (int u = 0; u < 2; u++) {
            Side side = u == 0 ? host : guest;
            Random random = new Random(u);
            users[u] = new Thread(() -> {
                for (int i = 0; i < 3000; i++) {
                    int action = random.nextInt(20);
                    if (action == 0) side.session.requestPuzzle(puzzles[random.nextInt(3)], 5);
                    else if (action == 1) side.session.share("S" + random.nextInt());
                    else if (action < 5) side.session.requestNew();
                    else side.finish();
                    if (i % 50 == 0) Thread.yield();
                }
            });
            users[u].start();
        }
        for (Thread user : users) user.join();
        settle();
        waitForSame(host.state().round);
        assertNull(host.closed);
        assertNull(guest.closed);
        // It still works
        int round = host.state().round;
        if (!host.state().iAmDone) host.finish();
        if (!guest.state().iAmDone) guest.finish();
        waitForSame(round + 1);
    }
}
