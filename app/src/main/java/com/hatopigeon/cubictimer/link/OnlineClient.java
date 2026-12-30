package com.hatopigeon.cubictimer.link;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.Closeable;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okio.ByteString;

/**
 * The connection with the server of the online mode (see {@code server/cubiclink.py}): who is
 * online, the invitations, the calls, and the streams with the friend that is connected.
 * <p>
 * It doesn't depend on Android. All the methods must be called from the thread of the loop, and the
 * listener is called from it too.
 */
public class OnlineClient {
    /** The thread of the client. */
    public interface Loop {
        void post(Runnable r);

        void postDelayed(Runnable r, long millis);
    }

    public interface Listener {
        /** The status, the friends or the calls have changed. */
        void onChanged();

        /** @param url null if it was not possible to create it */
        void onInvite(String url);

        /** The answer to {@link #acceptInvite}. Without error if they are friends now. */
        void onAccepted(String error, String name);

        /** Someone has accepted an invitation of this user. */
        void onAdded(String name);

        /** The friend can't or doesn't want to connect. */
        void onRefused(String name, String reason);

        /** A friend has connected. Closing the connection leaves the session. */
        void onStart(boolean host, InputStream in, OutputStream out, Closeable connection);
    }

    public enum Status {OFF, CONNECTING, ONLINE}

    public static class Friend {
        public final String id;
        public final String name;
        public final boolean online;
        /** Already connected with someone. */
        public final boolean busy;

        Friend(String id, String name, boolean online, boolean busy) {
            this.id = id;
            this.name = name;
            this.online = online;
            this.busy = busy;
        }
    }

    private static final int PROTOCOL = 1;
    private static final int CLOSE_REPLACED = 4000;
    private static final int CLOSE_VERSION = 4001;
    private static final long[] RETRY_MILLIS = {500, 1000, 2000, 4000, 8000};
    // The server waits a bit less than this
    private static final long GRACE_MILLIS = 130_000;
    // A connection may have died without notice after this time in the background
    private static final long STALE_MILLIS = 15_000;

    private final OkHttpClient http = new OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .pingInterval(15, TimeUnit.SECONDS)
            .build();
    private final String server;
    private final String key;
    private final Loop loop;
    private final Listener listener;

    private String name;
    private Status status = Status.OFF;
    private boolean wanted;
    private boolean outdated;
    private int failures;
    private volatile WebSocket socket;
    // Changes with every connection or attempt, to ignore the delayed actions of the old ones
    private int attempt;

    private boolean away;
    private long awaySince;
    private int awayId;

    private List<Friend> friends = Collections.emptyList();
    // By id, the oldest is the first one
    private final Map<String, String> incomingCalls = new LinkedHashMap<>();
    private Friend calling;
    private String pendingInvite;

    private String room;
    private String roomPeer;
    private ReliablePipe pipe;

    /**
     * @param server for example "https://example.com"
     * @param key    a long random text that identifies this user
     */
    public OnlineClient(String server, String key, String name, Loop loop, Listener listener) {
        this.server = server;
        this.key = key;
        this.name = name;
        this.loop = loop;
        this.listener = listener;
    }

    public Status getStatus() {
        return status;
    }

    /** @return true if it is trying to connect and has already failed */
    public boolean isFailing() {
        return status != Status.ONLINE && failures > 0;
    }

    /** @return true if the server needs a newer version of the app */
    public boolean isOutdated() {
        return outdated;
    }

    public List<Friend> getFriends() {
        return friends;
    }

    public boolean isAnyFriendOnline() {
        for (Friend f : friends) if (f.online) return true;
        return false;
    }

    /** @return the friend that has to answer, or null */
    public Friend getCalling() {
        return calling;
    }

    /** @return the id of the friend that wants to connect, or null */
    public String getIncomingCall() {
        return incomingCalls.isEmpty() ? null : incomingCalls.keySet().iterator().next();
    }

    public String getIncomingCallName() {
        return incomingCalls.isEmpty() ? null : incomingCalls.values().iterator().next();
    }

    // Actions of the user

    /** The user has opened or left the app. They are only online while it is open. */
    public void setForeground(boolean foreground) {
        if (foreground) {
            boolean stale = away && System.nanoTime() - awaySince > STALE_MILLIS * 1_000_000;
            away = false;
            awayId++;
            wanted = true;
            if (status == Status.ONLINE && !stale) {
                send("here");
            } else if (status != Status.CONNECTING || failures > 0) {
                failures = 0;
                connect();
            }
        } else if (room == null) {
            disconnect();
        } else if (!away) {
            // The friend waits for a while
            away = true;
            awaySince = System.nanoTime();
            final int id = ++awayId;
            send("away");
            loop.postDelayed(() -> {
                if (id != awayId) return;
                endRoom();
                disconnect();
            }, GRACE_MILLIS);
        }
    }

    public void setName(String newName) {
        name = newName;
        send("name", "name", newName);
    }

    /** Creates a link that can be used once. The answer is {@link Listener#onInvite}. */
    public void requestInvite() {
        if (!send("invite")) listener.onInvite(null);
    }

    /** Becomes a friend of who has created the invitation, as soon as there is a connection. */
    public void acceptInvite(String code) {
        pendingInvite = code;
        send("accept", "code", code);
    }

    public void unfriend(String id) {
        send("unfriend", "id", id);
    }

    public void call(Friend friend) {
        if (room == null && send("call", "id", friend.id)) {
            calling = friend;
            listener.onChanged();
        }
    }

    public void cancelCall() {
        if (calling == null) return;
        calling = null;
        send("cancel");
        listener.onChanged();
    }

    public void answer(String id, boolean accept) {
        if (incomingCalls.remove(id) == null) return;
        send("answer", "id", id, "ok", accept);
        listener.onChanged();
    }

    // Connection

    private void connect() {
        final int id = ++attempt;
        if (socket != null) socket.cancel();
        status = Status.CONNECTING;
        forgetCalls();
        listener.onChanged();

        socket = http.newWebSocket(new Request.Builder().url(server + "/ws").build(), new WebSocketListener() {
            @Override
            public void onOpen(WebSocket webSocket, Response response) {
                run(OnlineClient.this::sendHello);
            }

            @Override
            public void onMessage(WebSocket webSocket, String text) {
                run(() -> onText(text));
            }

            @Override
            public void onMessage(WebSocket webSocket, ByteString bytes) {
                run(() -> {
                    if (pipe != null) pipe.onFrame(bytes.toByteArray());
                });
            }

            @Override
            public void onClosing(WebSocket webSocket, int code, String reason) {
                webSocket.close(1000, null);
                run(() -> onLost(code));
            }

            @Override
            public void onFailure(WebSocket webSocket, Throwable t, Response response) {
                run(() -> onLost(0));
            }

            private void run(Runnable r) {
                loop.post(() -> {
                    if (id == attempt) r.run();
                });
            }
        });
    }

    private void disconnect() {
        attempt++;
        wanted = false;
        failures = 0;
        if (socket != null && !socket.close(1000, null)) socket.cancel();
        socket = null;
        status = Status.OFF;
        friends = Collections.emptyList();
        forgetCalls();
        listener.onChanged();
    }

    private void forgetCalls() {
        incomingCalls.clear();
        calling = null;
    }

    private void onLost(int code) {
        if (code == CLOSE_REPLACED || code == CLOSE_VERSION) {
            // Trying again would not help
            outdated = code == CLOSE_VERSION;
            endRoom();
            disconnect();
            return;
        }
        final int id = ++attempt;
        socket = null;
        boolean wasOnline = status == Status.ONLINE;
        status = Status.CONNECTING;
        friends = Collections.emptyList();
        forgetCalls();
        loop.postDelayed(() -> {
            if (id == attempt && wanted) connect();
        }, RETRY_MILLIS[Math.min(failures, RETRY_MILLIS.length - 1)]);
        failures++;

        if (wasOnline && room != null) {
            final String lostRoom = room;
            loop.postDelayed(() -> {
                if (status != Status.ONLINE && lostRoom.equals(room)) endRoom();
            }, GRACE_MILLIS);
        }
        listener.onChanged();
    }

    private void sendHello() {
        try {
            JSONObject hello = new JSONObject().put("t", "hello").put("v", PROTOCOL)
                    .put("key", key).put("name", name);
            if (room != null) {
                hello.put("room", new JSONObject().put("id", room).put("peer", roomPeer));
            }
            socket.send(hello.toString());
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    /** @return false if there is no connection */
    private boolean send(String type, Object... values) {
        if (status != Status.ONLINE) return false;
        try {
            JSONObject message = new JSONObject().put("t", type);
            for (int i = 0; i < values.length; i += 2) message.put((String) values[i], values[i + 1]);
            return socket.send(message.toString());
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String text(JSONObject m, String field) {
        return m.isNull(field) ? null : m.optString(field);
    }

    private void onText(String text) {
        JSONObject m;
        try {
            m = new JSONObject(text);
        } catch (JSONException e) {
            return;
        }
        String peer = text(m, "name");
        switch (m.optString("t")) {
            case "welcome":
                status = Status.ONLINE;
                failures = 0;
                if (away) send("away");
                if (pendingInvite != null) send("accept", "code", pendingInvite);
                break;
            case "friends":
                List<Friend> list = new ArrayList<>();
                JSONArray array = m.optJSONArray("friends");
                for (int i = 0; array != null && i < array.length(); i++) {
                    JSONObject f = array.optJSONObject(i);
                    list.add(new Friend(f.optString("id"), f.optString("name"),
                            f.optBoolean("online"), f.optBoolean("busy")));
                }
                // The ones that are online first
                Collections.sort(list, (a, b) -> a.online != b.online ? (a.online ? -1 : 1)
                        : a.name.compareToIgnoreCase(b.name));
                friends = Collections.unmodifiableList(list);
                break;
            case "invite":
                String code = text(m, "code");
                listener.onInvite(code == null ? null : server + "/i/" + code);
                return;
            case "accepted":
                pendingInvite = null;
                listener.onAccepted(text(m, "error"), peer);
                return;
            case "added":
                listener.onAdded(peer);
                return;
            case "call":
                incomingCalls.put(m.optString("id"), peer);
                break;
            case "uncall":
                incomingCalls.remove(m.optString("id"));
                break;
            case "refused":
                Friend refused = calling;
                calling = null;
                if (refused != null) listener.onRefused(refused.name, m.optString("reason"));
                break;
            case "start":
                startRoom(m.optString("room"), m.optString("id"), m.optBoolean("host"));
                break;
            case "linked":
                if (pipe != null) pipe.onLinked();
                return;
            case "end":
                if (!m.optString("room").equals(room)) return;
                endRoom();
                if (away) disconnect();
                break;
            default:
                return;
        }
        listener.onChanged();
    }

    // Session with a friend

    private void startRoom(String id, String peer, boolean host) {
        endRoom();
        forgetCalls();
        room = id;
        roomPeer = peer;
        pipe = new ReliablePipe(frame -> {
            // It is called from several threads, and it is sent again if it gets lost
            WebSocket s = socket;
            if (s != null) s.send(ByteString.of(frame));
        });
        listener.onStart(host, pipe.in, pipe.out, () -> loop.post(() -> leaveRoom(id)));
    }

    private void leaveRoom(String id) {
        if (!id.equals(room)) return;
        send("leave", "room", id);
        endRoom();
        if (away) disconnect();
        listener.onChanged();
    }

    private void endRoom() {
        if (pipe != null) pipe.finish();
        pipe = null;
        room = null;
        roomPeer = null;
    }
}
