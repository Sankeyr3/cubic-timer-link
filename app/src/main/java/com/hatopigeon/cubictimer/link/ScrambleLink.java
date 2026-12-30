package com.hatopigeon.cubictimer.link;

import android.app.Activity;
import android.app.Application;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.hatopigeon.cubicify.BuildConfig;
import com.hatopigeon.cubicify.R;
import com.hatopigeon.cubictimer.CubicTimer;
import com.hatopigeon.cubictimer.utils.Prefs;
import com.hatopigeon.cubictimer.utils.PuzzleUtils;
import com.hatopigeon.cubictimer.utils.ScrambleGenerator;

import java.io.Closeable;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.security.SecureRandom;

import static com.hatopigeon.cubictimer.utils.TTIntent.ACTION_LINK_CHANGED;
import static com.hatopigeon.cubictimer.utils.TTIntent.CATEGORY_UI_INTERACTIONS;
import static com.hatopigeon.cubictimer.utils.TTIntent.broadcast;

/**
 * The online mode: the friends that have the app open and the session with one of them, to share the
 * scrambles. There is only one and it doesn't depend on any activity, so it survives screen changes.
 * <p>
 * All the methods must be called from the main thread. Every change is notified with
 * {@code ACTION_LINK_CHANGED}.
 */
public final class ScrambleLink {
    public static final int MAX_NAME = 20;
    // Changing from one activity to another is not leaving the app
    private static final long LEAVE_MILLIS = 2000;

    /** Receives the link of an invitation, or null if it was not possible to create it. */
    public interface InviteListener {
        void onInvite(@Nullable String url);
    }

    private static final ScrambleLink INSTANCE = new ScrambleLink();

    private final Handler mainThread = new Handler(Looper.getMainLooper());

    // Null until the user has chosen a name. Nothing is sent before that.
    @Nullable private OnlineClient client;
    private int startedActivities;
    private boolean foreground;
    @Nullable private String pendingInvite;
    @Nullable private InviteListener inviteListener;

    @Nullable private ScrambleSession session;
    private boolean connected;
    // Changes with every session, to ignore the events of the old ones
    private int sessionId;

    private final Runnable leaveRunnable = () -> setForeground(false);

    private ScrambleLink() {
    }

    public static ScrambleLink get() {
        return INSTANCE;
    }

    /** The user is online while any activity of the app is visible. */
    public void init(Application application) {
        application.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
            @Override
            public void onActivityStarted(@NonNull Activity activity) {
                mainThread.removeCallbacks(leaveRunnable);
                if (startedActivities++ == 0) setForeground(true);
            }

            @Override
            public void onActivityStopped(@NonNull Activity activity) {
                if (--startedActivities == 0) mainThread.postDelayed(leaveRunnable, LEAVE_MILLIS);
            }

            @Override
            public void onActivityCreated(@NonNull Activity activity, @Nullable Bundle state) {
            }

            @Override
            public void onActivityResumed(@NonNull Activity activity) {
            }

            @Override
            public void onActivityPaused(@NonNull Activity activity) {
            }

            @Override
            public void onActivitySaveInstanceState(@NonNull Activity activity, @NonNull Bundle state) {
            }

            @Override
            public void onActivityDestroyed(@NonNull Activity activity) {
            }
        });
        createClient();
    }

    private void setForeground(boolean isForeground) {
        if (foreground == isForeground) return;
        foreground = isForeground;
        if (client != null) client.setForeground(foreground);
    }

    private void createClient() {
        String name = getMyName();
        if (client != null || name.isEmpty()) return;
        String key = Prefs.getString(R.string.pk_online_key, "");
        if (key.isEmpty()) {
            key = new BigInteger(200, new SecureRandom()).setBit(200).toString(36);
            Prefs.edit().putString(R.string.pk_online_key, key).apply();
        }
        client = new OnlineClient(BuildConfig.LINK_SERVER, key, name, new OnlineClient.Loop() {
            @Override
            public void post(Runnable r) {
                mainThread.post(r);
            }

            @Override
            public void postDelayed(Runnable r, long millis) {
                mainThread.postDelayed(r, millis);
            }
        }, new ClientListener());
        if (pendingInvite != null) client.acceptInvite(pendingInvite);
        pendingInvite = null;
        if (foreground) client.setForeground(true);
    }

    /** @return the name that the friends see, or an empty string if it has not been chosen yet */
    public static String getMyName() {
        return Prefs.getString(R.string.pk_online_name, "");
    }

    /** The first time it also starts the online mode. */
    public void setMyName(String name) {
        String clean = name.replaceAll("\\p{Cntrl}", " ").trim();
        if (clean.isEmpty() || clean.equals(getMyName())) return;
        Prefs.edit().putString(R.string.pk_online_name, clean).apply();
        if (client != null) client.setName(clean);
        else createClient();
        changed();
    }

    /** @return the connection with the server, or null if the user has not chosen a name yet */
    @Nullable
    public OnlineClient getClient() {
        return client;
    }

    /** Accepts an invitation as soon as it is possible. */
    public void acceptInvite(String code) {
        if (client != null) client.acceptInvite(code);
        else pendingInvite = code;
    }

    public void requestInvite(InviteListener listener) {
        inviteListener = listener;
        if (client != null) client.requestInvite();
    }

    /** @return the shared state, or null if there is no friend connected */
    @Nullable
    public ScrambleSession.State getState() {
        return connected && session != null ? session.getState() : null;
    }

    /** Leaves the session with the friend. */
    public void disconnect() {
        ScrambleSession old = session;
        if (old == null) return;
        session = null;
        connected = false;
        sessionId++;
        old.close();
        changed();
    }

    private class ClientListener implements OnlineClient.Listener {
        @Override
        public void onChanged() {
            changed();
        }

        @Override
        public void onInvite(@Nullable String url) {
            InviteListener listener = inviteListener;
            inviteListener = null;
            if (listener != null) listener.onInvite(url);
        }

        @Override
        public void onAccepted(@Nullable String error, @Nullable String name) {
            if (error == null) {
                toast(getString(R.string.online_new_friend, name));
                return;
            }
            switch (error) {
                case "already":
                    toast(getString(R.string.online_already_friends, name));
                    break;
                case "own":
                    toast(getString(R.string.online_own_invite));
                    break;
                case "full":
                    toast(getString(R.string.online_full));
                    break;
                default:
                    toast(getString(R.string.online_invalid_invite));
            }
        }

        @Override
        public void onAdded(String name) {
            toast(getString(R.string.online_new_friend, name));
        }

        @Override
        public void onRefused(String name, String reason) {
            switch (reason) {
                case "no":
                    toast(getString(R.string.online_refused, name));
                    break;
                case "busy":
                    toast(getString(R.string.online_refused_busy, name));
                    break;
                case "offline":
                    toast(getString(R.string.online_refused_offline, name));
                    break;
                default:
                    toast(getString(R.string.online_no_answer, name));
            }
        }

        @Override
        public void onStart(boolean host, InputStream in, OutputStream out, Closeable connection) {
            startSession(host, in, out, connection);
        }
    }

    private void startSession(boolean host, InputStream in, OutputStream out, Closeable connection) {
        disconnect();
        final int id = ++sessionId;
        ScrambleSession.Listener listener = new ScrambleSession.Listener() {
            @Override
            public void onChanged() {
                mainThread.post(() -> {
                    if (id == sessionId) onSessionChanged();
                });
            }

            @Override
            public void onClosed(ScrambleSession.CloseReason reason) {
                mainThread.post(() -> {
                    if (id == sessionId) onSessionClosed(reason);
                });
            }
        };
        if (host) {
            // The friend follows this device
            session = ScrambleSession.host(getMyName(),
                    Prefs.getString(R.string.pk_last_used_puzzle, PuzzleUtils.TYPE_333),
                    Prefs.getInt(R.string.pk_last_used_mbld_num, 5),
                    Prefs.getString(R.string.pk_last_used_scramble, ""),
                    in, out, connection,
                    (puzzle, mbldNum) -> new ScrambleGenerator(puzzle).generateScramble(mbldNum),
                    listener);
        } else {
            session = ScrambleSession.guest(getMyName(), in, out, connection, listener);
        }
        session.start();
    }

    private void onSessionChanged() {
        ScrambleSession.State state = session == null ? null : session.getState();
        if (state == null) return;
        if (!connected) {
            connected = true;
            toast(getString(R.string.link_connected, state.peerName));
        }
        changed();
    }

    private void onSessionClosed(ScrambleSession.CloseReason reason) {
        session = null;
        connected = false;
        sessionId++;
        switch (reason) {
            case INCOMPATIBLE:
                toast(getString(R.string.link_incompatible));
                break;
            case PEER:
                toast(getString(R.string.link_closed_by_peer));
                break;
            default:
                toast(getString(R.string.link_lost));
        }
        changed();
    }

    // Shared actions. They do nothing if there is no friend connected.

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

    private static String getString(int id, Object... args) {
        return CubicTimer.getAppContext().getString(id, args);
    }

    private static void toast(String text) {
        Toast.makeText(CubicTimer.getAppContext(), text, Toast.LENGTH_LONG).show();
    }
}
