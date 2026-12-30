package com.hatopigeon.cubictimer.link;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothServerSocket;
import android.bluetooth.BluetoothSocket;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.Toast;

import androidx.annotation.Nullable;

import com.hatopigeon.cubicify.R;
import com.hatopigeon.cubictimer.CubicTimer;
import com.hatopigeon.cubictimer.utils.Prefs;
import com.hatopigeon.cubictimer.utils.PuzzleUtils;
import com.hatopigeon.cubictimer.utils.ScrambleGenerator;

import java.io.Closeable;
import java.io.IOException;
import java.util.UUID;

import static com.hatopigeon.cubictimer.utils.TTIntent.ACTION_LINK_CHANGED;
import static com.hatopigeon.cubictimer.utils.TTIntent.CATEGORY_UI_INTERACTIONS;
import static com.hatopigeon.cubictimer.utils.TTIntent.broadcast;

/**
 * The Bluetooth connection with another device that is running this app, to share the scrambles.
 * There is only one and it doesn't depend on any activity, so it survives screen changes.
 * <p>
 * All the methods must be called from the main thread. Every change is notified with
 * {@code ACTION_LINK_CHANGED}. The callers are responsible for having the Bluetooth permissions.
 */
@SuppressLint("MissingPermission")
public final class ScrambleLink {
    private static final String TAG = ScrambleLink.class.getSimpleName();
    private static final String SERVICE_NAME = "CubicTimerLink";
    private static final UUID SERVICE_UUID = UUID.fromString("6c1f7a52-6a0e-4d0c-9a5b-3f0c5e1d7b42");

    public enum Status {IDLE, LISTENING, CONNECTING, CONNECTED}

    private static final ScrambleLink INSTANCE = new ScrambleLink();

    private final Handler mainThread = new Handler(Looper.getMainLooper());

    private Status status = Status.IDLE;
    private boolean connectionFailed;
    private ScrambleSession session;
    // What has to be closed to stop listening or connecting
    private Closeable pending;
    // Changes with every attempt, to ignore the results of the cancelled ones
    private int attempt;

    private ScrambleLink() {
    }

    public static ScrambleLink get() {
        return INSTANCE;
    }

    public Status getStatus() {
        return status;
    }

    /** @return true if the last call to {@link #connect} has failed */
    public boolean hasConnectionFailed() {
        return connectionFailed;
    }

    /** @return the shared state, or null if there is no other device connected */
    @Nullable
    public ScrambleSession.State getState() {
        return status == Status.CONNECTED ? session.getState() : null;
    }

    public static String getMyName() {
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        String name = adapter == null ? null : adapter.getName();
        return name == null || name.isEmpty() ? Build.MODEL : name;
    }

    /** Waits until another device connects to this one. */
    public void listen() {
        disconnect();
        final int id = attempt;
        final BluetoothServerSocket server;
        try {
            // "Insecure" means that the devices don't have to be paired
            server = BluetoothAdapter.getDefaultAdapter()
                    .listenUsingInsecureRfcommWithServiceRecord(SERVICE_NAME, SERVICE_UUID);
        } catch (IOException | RuntimeException e) {
            Log.e(TAG, "Can not listen", e);
            connectionFailed = true;
            changed();
            return;
        }
        pending = server;
        status = Status.LISTENING;
        changed();

        new Thread(() -> {
            BluetoothSocket socket = null;
            try {
                socket = server.accept();
            } catch (IOException e) {
                Log.d(TAG, "Stopped listening: " + e.getMessage());
            }
            closeQuietly(server);
            onAttemptFinished(id, socket, true);
        }, "ScrambleLink listen").start();
    }

    /** Connects to a device that is waiting. */
    public void connect(BluetoothDevice device) {
        disconnect();
        final int id = attempt;
        status = Status.CONNECTING;
        changed();

        new Thread(() -> {
            BluetoothSocket connected = null;
            // It is common that the first attempt fails just after looking for devices
            for (int i = 0; i < 2 && connected == null; i++) {
                BluetoothSocket socket = null;
                try {
                    BluetoothAdapter.getDefaultAdapter().cancelDiscovery();
                    if (i > 0) Thread.sleep(700);
                    socket = device.createInsecureRfcommSocketToServiceRecord(SERVICE_UUID);
                    final BluetoothSocket current = socket;
                    mainThread.post(() -> {
                        if (id == attempt) pending = current;
                        else closeQuietly(current);
                    });
                    socket.connect();
                    connected = socket;
                } catch (IOException | InterruptedException | RuntimeException e) {
                    Log.d(TAG, "Can not connect: " + e.getMessage());
                    closeQuietly(socket);
                }
            }
            onAttemptFinished(id, connected, false);
        }, "ScrambleLink connect").start();
    }

    /** Disconnects from the other device, or stops trying to connect. */
    public void disconnect() {
        attempt++;
        connectionFailed = false;
        // Closing can block for a while
        final Closeable toClose = pending;
        pending = null;
        if (toClose != null) new Thread(() -> closeQuietly(toClose)).start();
        ScrambleSession old = session;
        session = null;
        boolean changed = status != Status.IDLE;
        status = Status.IDLE;
        if (old != null) old.close();
        if (changed) changed();
    }

    private void onAttemptFinished(int id, @Nullable BluetoothSocket socket, boolean host) {
        mainThread.post(() -> {
            if (id != attempt) {
                closeQuietly(socket);
                return;
            }
            pending = null;
            if (socket != null) {
                try {
                    startSession(id, socket, host);
                    return;
                } catch (IOException e) {
                    Log.e(TAG, "Can not start the session", e);
                    closeQuietly(socket);
                }
            }
            status = Status.IDLE;
            connectionFailed = true;
            changed();
        });
    }

    private void startSession(int id, BluetoothSocket socket, boolean host) throws IOException {
        ScrambleSession.Listener listener = new ScrambleSession.Listener() {
            @Override
            public void onChanged() {
                mainThread.post(() -> {
                    if (id == attempt) onSessionChanged();
                });
            }

            @Override
            public void onClosed(ScrambleSession.CloseReason reason) {
                mainThread.post(() -> {
                    if (id == attempt) onSessionClosed(reason);
                });
            }
        };
        if (host) {
            // The other device follows this one
            session = ScrambleSession.host(getMyName(),
                    Prefs.getString(R.string.pk_last_used_puzzle, PuzzleUtils.TYPE_333),
                    Prefs.getInt(R.string.pk_last_used_mbld_num, 5),
                    Prefs.getString(R.string.pk_last_used_scramble, ""),
                    socket.getInputStream(), socket.getOutputStream(), socket,
                    (puzzle, mbldNum) -> new ScrambleGenerator(puzzle).generateScramble(mbldNum),
                    listener);
        } else {
            session = ScrambleSession.guest(getMyName(), socket.getInputStream(),
                    socket.getOutputStream(), socket, listener);
        }
        status = Status.CONNECTING;
        session.start();
        changed();
    }

    private void onSessionChanged() {
        ScrambleSession.State state = session.getState();
        if (state == null) return;
        if (status != Status.CONNECTED) {
            status = Status.CONNECTED;
            toast(CubicTimer.getAppContext().getString(R.string.link_connected, state.peerName));
        }
        changed();
    }

    private void onSessionClosed(ScrambleSession.CloseReason reason) {
        connectionFailed = status != Status.CONNECTED;
        session = null;
        status = Status.IDLE;
        attempt++;
        int message;
        switch (reason) {
            case INCOMPATIBLE:
                message = R.string.link_incompatible;
                break;
            case PEER:
                message = R.string.link_closed_by_peer;
                break;
            default:
                message = R.string.link_lost;
        }
        toast(CubicTimer.getAppContext().getString(message));
        changed();
    }

    // Shared actions. They do nothing if there is no other device connected.

    /** @see ScrambleSession#markDone */
    public boolean markDone(int round, long time) {
        return session != null && session.markDone(round, time);
    }

    /** @see ScrambleSession#changeTime */
    public void changeTime(int round, long time) {
        if (session != null) session.changeTime(round, time);
    }

    /** @see ScrambleSession#requestNew */
    public void requestNew() {
        if (session != null) session.requestNew();
    }

    /** @see ScrambleSession#share */
    public void share(String scramble) {
        if (session != null) session.share(scramble);
    }

    /** @see ScrambleSession#requestPuzzle */
    public void requestPuzzle(String puzzle, int mbldNum) {
        if (session != null) session.requestPuzzle(puzzle, mbldNum);
    }

    private static void changed() {
        broadcast(CATEGORY_UI_INTERACTIONS, ACTION_LINK_CHANGED);
    }

    private static void toast(String text) {
        Toast.makeText(CubicTimer.getAppContext(), text, Toast.LENGTH_LONG).show();
    }

    private static void closeQuietly(@Nullable Closeable c) {
        try {
            if (c != null) c.close();
        } catch (IOException ignored) {
        }
    }
}
