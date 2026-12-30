package com.hatopigeon.cubictimer.link;

import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

import static com.hatopigeon.cubictimer.utils.PuzzleUtils.TIME_DNF;
import static com.hatopigeon.cubictimer.utils.PuzzleUtils.TIME_UNKNOWN;

/**
 * Keeps the scramble of two connected devices identical. It only needs a pair of streams, so it
 * knows nothing about the connection (or Android).
 * <p>
 * The scrambles are organised in numbered <i>rounds</i>. One of the devices is the host: it is the
 * only one that generates scrambles and decides when a new round starts, so both devices can never
 * end up with different ones. A round ends when both devices have finished their solve, or when
 * anyone asks for another scramble or puzzle.
 */
public class ScrambleSession {
    public interface Generator {
        /** Called from a background thread. */
        String generate(String puzzle, int mbldNum);
    }

    /** The methods are called from background threads, never while holding the session lock. */
    public interface Listener {
        void onChanged();

        void onClosed(CloseReason reason);
    }

    public enum CloseReason {LOCAL, PEER, LOST, INCOMPATIBLE}

    /** The times of both devices in a round that both have finished. */
    public static class Result {
        public final int round;
        /** Position among the finished rounds with this puzzle, the skipped ones don't count. From 1. */
        public final int number;
        /** In the format of the solves, or {@code TIME_DNF}, or {@code TIME_UNKNOWN} if deleted. */
        public final long myTime;
        public final long peerTime;

        Result(int round, int number, long myTime, long peerTime) {
            this.round = round;
            this.number = number;
            this.myTime = myTime;
            this.peerTime = peerTime;
        }
    }

    /** An immutable copy of the state of the session. */
    public static class State {
        public final String peerName;
        /** Starts at 1. */
        public final int round;
        public final String puzzle;
        public final int mbldNum;
        /** Null while the scramble is being generated. */
        public final String scramble;
        public final boolean iAmDone;
        public final boolean peerIsDone;
        /** The last rounds that both have finished with this puzzle, the newest is the last one. */
        public final List<Result> results;

        State(ScrambleSession s) {
            peerName = s.peerName;
            round = s.round;
            puzzle = s.puzzle;
            mbldNum = s.mbldNum;
            scramble = s.scramble;
            iAmDone = s.iAmDone;
            peerIsDone = s.peerIsDone;
            results = Collections.unmodifiableList(new ArrayList<>(s.results));
        }

        /** @return the result of the last round that both have finished, or null */
        public Result getLastResult() {
            return results.isEmpty() ? null : results.get(results.size() - 1);
        }
    }

    static final int MAGIC = 0x43544c4b; // "CTLK"
    static final int VERSION = 3;
    /** How many results are kept, for the averages. */
    public static final int MAX_RESULTS = 5;
    private static final int MAX_NAME = 40;
    // DataOutputStream.writeUTF() can not write more than 65535 bytes (3 per char at most)
    static final int MAX_SCRAMBLE = 20000;

    private static final int MSG_HELLO = 1;
    private static final int MSG_STATE = 2;
    private static final int MSG_DONE = 3;
    private static final int MSG_NEW = 4;
    private static final int MSG_SET = 5;
    private static final int MSG_PUZZLE = 6;
    private static final int MSG_BYE = 7;
    private static final int MSG_TIME = 8;
    private static final int MSG_RESULT = 9;

    private interface Message {
        void write(DataOutputStream out) throws IOException;
    }

    private final boolean host;
    private final String myName;
    private final DataInputStream in;
    private final DataOutputStream out;
    private final Closeable connection;
    private final Generator generator;
    private final Listener listener;
    private final ExecutorService writer = Executors.newSingleThreadExecutor();
    private final ExecutorService generatorThread = Executors.newSingleThreadExecutor();

    // Everything below is guarded by "this"
    private boolean closed;
    private String peerName;
    private int round;
    private String puzzle;
    private int mbldNum;
    private String scramble;
    private boolean iAmDone;
    private boolean peerIsDone;
    // Of the current round, only valid when done
    private long myTime;
    private long peerTime;
    // The host decides which rounds have been finished by both
    private final List<Result> results = new ArrayList<>();

    // Host only. The scramble of the next round is generated in advance, as some puzzles are slow.
    // While "nextScramble" is null there is always exactly one valid generation on its way.
    private String nextScramble;
    private int generationId;

    /**
     * @param connection closed when the session ends, it must unblock any pending read
     */
    private ScrambleSession(boolean host, String myName, InputStream in, OutputStream out,
                            Closeable connection, Generator generator, Listener listener) {
        this.host = host;
        this.myName = cleanName(myName);
        this.in = new DataInputStream(in);
        this.out = new DataOutputStream(new BufferedOutputStream(out));
        this.connection = connection;
        this.generator = generator;
        this.listener = listener;
    }

    /**
     * @param scramble the scramble of the first round, or null (or empty) to generate it
     */
    public static ScrambleSession host(String myName, String puzzle, int mbldNum, String scramble,
                                       InputStream in, OutputStream out, Closeable connection,
                                       Generator generator, Listener listener) {
        ScrambleSession s = new ScrambleSession(true, myName, in, out, connection, generator, listener);
        s.round = 1;
        s.puzzle = puzzle;
        s.mbldNum = mbldNum;
        s.scramble = isValidScramble(scramble) ? scramble : null;
        return s;
    }

    public static ScrambleSession guest(String myName, InputStream in, OutputStream out,
                                        Closeable connection, Listener listener) {
        return new ScrambleSession(false, myName, in, out, connection, null, listener);
    }

    public void start() {
        send(o -> {
            o.writeByte(MSG_HELLO);
            o.writeInt(MAGIC);
            o.writeInt(VERSION);
            o.writeUTF(myName);
        });
        synchronized (this) {
            if (host) {
                sendState();
                generateNext();
            }
        }
        Thread reader = new Thread(this::readLoop, "ScrambleSession reader");
        reader.setDaemon(true);
        reader.start();
    }

    /** @return the state, or null if both devices don't agree on it yet or the session is closed */
    public synchronized State getState() {
        return closed || peerName == null || round == 0 ? null : new State(this);
    }

    // Actions of the user of this device

    /**
     * The user has finished a solve with the scramble of the given round.
     *
     * @return false if it doesn't count: the round has ended or it had already been solved
     */
    public boolean markDone(int solvedRound, long time) {
        synchronized (this) {
            if (closed || solvedRound != round || iAmDone || scramble == null) return false;
            iAmDone = true;
            myTime = time;
            send(o -> {
                o.writeByte(MSG_DONE);
                o.writeInt(solvedRound);
                o.writeLong(time);
            });
            finishRoundIfDone();
        }
        listener.onChanged();
        return true;
    }

    /** The time of a round that this user has already finished has changed (penalty, deleted...). */
    public void changeTime(int solvedRound, long time) {
        synchronized (this) {
            if (closed) return;
            if (solvedRound == round && iAmDone) myTime = time;
            for (int i = 0; i < results.size(); i++) {
                Result r = results.get(i);
                if (r.round == solvedRound)
                    results.set(i, new Result(r.round, r.number, time, r.peerTime));
            }
            send(o -> {
                o.writeByte(MSG_TIME);
                o.writeInt(solvedRound);
                o.writeLong(time);
            });
        }
        listener.onChanged();
    }

    /**
     * @return positive if the first time wins, negative if it loses, 0 if it is a tie. A DNF loses
     * against any time.
     */
    public static int compareTimes(long mine, long other) {
        if (mine == TIME_DNF || other == TIME_DNF)
            return Boolean.compare(other == TIME_DNF, mine == TIME_DNF);
        return Long.compare(other, mine);
    }

    /** Asks for another scramble for both devices. */
    public void requestNew() {
        synchronized (this) {
            if (closed || scramble == null) return;
            if (host) {
                startRound(takeNextScramble());
            } else {
                final int current = round;
                send(o -> {
                    o.writeByte(MSG_NEW);
                    o.writeInt(current);
                });
            }
        }
        listener.onChanged();
    }

    /** Sets a scramble that has been chosen by the user on both devices. */
    public void share(String newScramble) {
        if (!isValidScramble(newScramble)) return;
        synchronized (this) {
            if (closed) return;
            if (host) {
                startRound(newScramble);
            } else {
                send(o -> {
                    o.writeByte(MSG_SET);
                    o.writeUTF(newScramble);
                });
            }
        }
        listener.onChanged();
    }

    /** Changes the puzzle of both devices. */
    public void requestPuzzle(String newPuzzle, int newMbldNum) {
        synchronized (this) {
            if (closed) return;
            if (host) {
                changePuzzle(newPuzzle, newMbldNum);
            } else {
                if (!newPuzzle.equals(puzzle) || newMbldNum != mbldNum) {
                    // Don't go back to the old puzzle while the host answers
                    puzzle = newPuzzle;
                    mbldNum = newMbldNum;
                    scramble = null;
                }
                send(o -> {
                    o.writeByte(MSG_PUZZLE);
                    o.writeUTF(newPuzzle);
                    o.writeInt(newMbldNum);
                });
            }
        }
        listener.onChanged();
    }

    public void close() {
        close(CloseReason.LOCAL);
    }

    // Host

    private void startRound(String newScramble) {
        round++;
        scramble = newScramble;
        iAmDone = false;
        peerIsDone = false;
        sendState();
    }

    /** Null if it isn't ready. In that case it will be set as soon as it is generated. */
    private String takeNextScramble() {
        String next = nextScramble;
        if (next != null) {
            nextScramble = null;
            generateNext();
        }
        return next;
    }

    private void changePuzzle(String newPuzzle, int newMbldNum) {
        if (newPuzzle.equals(puzzle) && newMbldNum == mbldNum) {
            if (scramble != null) startRound(takeNextScramble());
            return;
        }
        puzzle = newPuzzle;
        mbldNum = newMbldNum;
        results.clear();
        nextScramble = null;
        generateNext();
        startRound(null);
    }

    private void finishRoundIfDone() {
        if (!host || !iAmDone || !peerIsDone) return;
        final Result r = new Result(round, results.isEmpty() ? 1
                : results.get(results.size() - 1).number + 1, myTime, peerTime);
        addResult(r);
        send(o -> {
            o.writeByte(MSG_RESULT);
            o.writeInt(r.round);
            o.writeInt(r.number);
            o.writeLong(r.myTime);
        });
        startRound(takeNextScramble());
    }

    private void addResult(Result r) {
        // It starts again with every puzzle
        if (r.number == 1) results.clear();
        results.add(r);
        if (results.size() > MAX_RESULTS) results.remove(0);
    }

    private void generateNext() {
        final int id = ++generationId;
        final String forPuzzle = puzzle;
        final int forMbldNum = mbldNum;
        try {
            generatorThread.execute(() -> {
                synchronized (this) {
                    if (closed || id != generationId) return;
                }
                String generated = generator.generate(forPuzzle, forMbldNum);
                synchronized (this) {
                    if (closed || id != generationId) return;
                    nextScramble = generated;
                    if (scramble != null) return;
                    scramble = takeNextScramble();
                    sendState();
                }
                listener.onChanged();
            });
        } catch (RejectedExecutionException ignored) {
            // Closed
        }
    }

    private void sendState() {
        final State s = new State(this);
        send(o -> {
            o.writeByte(MSG_STATE);
            o.writeInt(s.round);
            o.writeUTF(s.puzzle);
            o.writeInt(s.mbldNum);
            o.writeBoolean(s.scramble != null);
            if (s.scramble != null) o.writeUTF(s.scramble);
        });
    }

    // Connection

    private void send(Message message) {
        try {
            writer.execute(() -> {
                try {
                    message.write(out);
                    out.flush();
                } catch (IOException e) {
                    close(CloseReason.LOST);
                }
            });
        } catch (RejectedExecutionException ignored) {
            // Closed
        }
    }

    private void readLoop() {
        try {
            if (in.readByte() != MSG_HELLO || in.readInt() != MAGIC || in.readInt() != VERSION) {
                close(CloseReason.INCOMPATIBLE);
                return;
            }
            String name = cleanName(in.readUTF());
            synchronized (this) {
                peerName = name;
            }
            listener.onChanged();

            while (true) {
                int type = in.readByte();
                if (type == MSG_BYE) {
                    close(CloseReason.PEER);
                    return;
                }
                if (!readMessage(type)) {
                    close(CloseReason.INCOMPATIBLE);
                    return;
                }
                listener.onChanged();
            }
        } catch (IOException e) {
            close(CloseReason.LOST);
        }
    }

    /** @return false if the message is not valid */
    private boolean readMessage(int type) throws IOException {
        switch (type) {
            case MSG_STATE: {
                int newRound = in.readInt();
                String newPuzzle = in.readUTF();
                int newMbldNum = in.readInt();
                String newScramble = in.readBoolean() ? in.readUTF() : null;
                if (host || newRound < 1 || !isValidMbldNum(newMbldNum)) return false;
                synchronized (this) {
                    if (newRound != round) {
                        iAmDone = false;
                        peerIsDone = false;
                    }
                    round = newRound;
                    puzzle = newPuzzle;
                    mbldNum = newMbldNum;
                    scramble = newScramble;
                }
                return true;
            }
            case MSG_DONE: {
                int solvedRound = in.readInt();
                long time = in.readLong();
                if (!isValidTime(time)) return false;
                synchronized (this) {
                    if (solvedRound == round && !peerIsDone) {
                        peerIsDone = true;
                        peerTime = time;
                        finishRoundIfDone();
                    }
                }
                return true;
            }
            case MSG_TIME: {
                int solvedRound = in.readInt();
                long time = in.readLong();
                if (!isValidTime(time)) return false;
                synchronized (this) {
                    if (solvedRound == round && peerIsDone) peerTime = time;
                    for (int i = 0; i < results.size(); i++) {
                        Result r = results.get(i);
                        if (r.round == solvedRound)
                            results.set(i, new Result(r.round, r.number, r.myTime, time));
                    }
                }
                return true;
            }
            case MSG_RESULT: {
                int finishedRound = in.readInt();
                int number = in.readInt();
                long time = in.readLong();
                if (host || number < 1 || !isValidTime(time)) return false;
                synchronized (this) {
                    // The time of this device may have changed since the host received it
                    if (finishedRound == round && iAmDone)
                        addResult(new Result(finishedRound, number, myTime, time));
                }
                return true;
            }
            case MSG_NEW: {
                int current = in.readInt();
                if (!host) return false;
                synchronized (this) {
                    // If both ask for it at the same time, only one scramble is skipped
                    if (current == round && scramble != null) startRound(takeNextScramble());
                }
                return true;
            }
            case MSG_SET: {
                String newScramble = in.readUTF();
                if (!host) return false;
                synchronized (this) {
                    if (isValidScramble(newScramble)) startRound(newScramble);
                }
                return true;
            }
            case MSG_PUZZLE: {
                String newPuzzle = in.readUTF();
                int newMbldNum = in.readInt();
                if (!host || !isValidMbldNum(newMbldNum)) return false;
                synchronized (this) {
                    changePuzzle(newPuzzle, newMbldNum);
                }
                return true;
            }
        }
        return false;
    }

    private void close(CloseReason reason) {
        synchronized (this) {
            if (closed) return;
            closed = true;
        }
        generatorThread.shutdownNow();
        // Say goodbye, so the other device knows that the connection has not been lost
        if (reason == CloseReason.LOCAL) send(o -> o.writeByte(MSG_BYE));
        writer.shutdown();
        new Thread(() -> {
            try {
                // The writer may be blocked if the other device doesn't respond
                if (reason == CloseReason.LOCAL) writer.awaitTermination(1, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
            }
            try {
                connection.close();
            } catch (IOException ignored) {
            }
        }, "ScrambleSession close").start();
        listener.onClosed(reason);
    }

    private static boolean isValidMbldNum(int n) {
        return n >= 2 && n <= 99;
    }

    private static boolean isValidTime(long time) {
        return time >= 0 || time == TIME_DNF || time == TIME_UNKNOWN;
    }

    private static boolean isValidScramble(String s) {
        return s != null && !s.isEmpty() && s.length() <= MAX_SCRAMBLE;
    }

    private static String cleanName(String name) {
        String clean = name == null ? "" : name.replaceAll("\\p{Cntrl}", " ").trim();
        if (clean.isEmpty()) return "?";
        return clean.length() > MAX_NAME ? clean.substring(0, MAX_NAME) : clean;
    }
}
