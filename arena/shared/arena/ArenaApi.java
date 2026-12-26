package arena;

import com.badlogic.gdx.utils.JsonReader;
import com.badlogic.gdx.utils.JsonValue;
import com.fasterxml.jackson.databind.ObjectMapper;
import arena.ArenaRequest.Failure;
import java.io.IOException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** A login has one ordered request stream. Game frames only read published snapshots. */
public final class ArenaApi implements AutoCloseable {
    private final ArenaRequest sessionRequest;
    private final String playerId, playerName;
    public ArenaApi(String id, String name, ArenaRequest session) {
        this.playerId = java.util.Objects.requireNonNull(id);
        this.playerName = java.util.Objects.requireNonNull(name);
        this.sessionRequest = java.util.Objects.requireNonNull(session);
    }

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long NS_PER_MS = 1_000_000;
    private static final Pattern CHART_HASH = Pattern.compile("[0-9a-fA-F]{64}");
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "Arena requests");
        thread.setDaemon(true);
        return thread;
    });
    private final Set<String> pending = new HashSet<>();
    private volatile JsonValue state;
    private volatile long receivedAt;
    private volatile String error = "";
    private volatile long clockOffsetMs;
    private long bestRtt, calibrated;
    private volatile long lastActive;
    private long nextPoll;
    private ScheduledFuture<?> polling;
    private boolean closed;
    private volatile boolean joining, leaving;
    private boolean isMember(JsonValue room) {
        if (room == null) return false;
        for (JsonValue m = room.get("members").child; m != null; m = m.next)
            if (playerId.equals(m.getString("id"))) return true;
        return false;
    }

    public String playerId() { return playerId; }
    public String playerName() { return playerName; }
    public String error() { return error; }
    public long serverNowMs() { return System.nanoTime() / NS_PER_MS + clockOffsetMs; }
    long snapshotAgeMs() { return (System.nanoTime() - receivedAt) / NS_PER_MS; }

    public boolean joining() { return joining; }
    boolean leaving() { return leaving; }

    public JsonValue snapshot() {
        JsonValue room = state;
        if (room != null) {
            long now = System.nanoTime();
            if (now - lastActive >= 250 * NS_PER_MS) lastActive = now;
        }
        return room;
    }

    // Only called under the session lock. No heartbeat runs outside a room.
    private void stopPolling() {
        if (polling != null) polling.cancel(false);
        polling = null;
    }

    private void updatePolling(boolean member, String action, long now) {
        if (!member) {
            stopPolling();
            return;
        }
        // Prioritize READY and countdown. Score replies contain the entire room,
        // so leave time for the next score before polling quiet sections.
        int intervalMs;
        switch (state.getString("phase")) {
            case "loading":
            case "countdown": intervalMs = 200; break;
            case "playing": intervalMs = "score".equals(action) ? 500 : 400; break;
            default: intervalMs = 700;
        }
        nextPoll = now + intervalMs * NS_PER_MS;
        if (polling == null && !closed) {
            lastActive = now;
            polling = worker.scheduleWithFixedDelay(this::poll, 100, 100, TimeUnit.MILLISECONDS);
        }
    }

    private void poll() {
        long now = System.nanoTime();
        if (leaving || now < nextPoll || now - lastActive > 10_000 * NS_PER_MS) return;
        try {
            update("state", ArenaCompat.map());
            synchronized (this) {
                if (networkError) error = "";
                networkError = false;
            }
        } catch (Exception ex) {
            synchronized (this) {
                networkError = true;
                error = message(ex);
                nextPoll = System.nanoTime() + 1000 * NS_PER_MS;
            }
        }
    }

    private boolean networkError;

    public synchronized void command(String action, Map<String, Object> payload) {
        if (closed || leaving || !pending.add(action)) return;
        if ("join".equals(action)) {
            joining = true;
            error = "";
        } else if ("leave".equals(action)) {
            // Release the selector even if the server has gone offline. Earlier
            // replies must not resurrect this membership while leave is queued.
            leaving = true;
            state = null;
            stopPolling();
        }
        Map<String, Object> body = new HashMap<>(payload);
        worker.execute(() -> {
            try {
                sendCommand(action, body);
                error = "";
                networkError = false;
            } catch (Exception ex) {
                error = "leave".equals(action) ? "Left locally. Server did not confirm." : message(ex);
                networkError = !(ex instanceof Failure) || ((Failure)ex).status >= 500;
                nextPoll = 0;
            } finally {
                synchronized (ArenaApi.this) {
                    pending.remove(action);
                    if ("join".equals(action)) joining = false;
                    if ("leave".equals(action)) leaving = false;
                }
            }
        });
    }

    private void sendCommand(String action, Map<String, Object> body) throws IOException {
        boolean terminal = "finish".equals(action) || "dnf".equals(action);
        // Leave clears the local snapshot immediately. Keep a result queued
        // before it in FIFO order, but don't hold up leave with recovery calls.
        if (terminal && !needsResult(body.get("round_id")) && !leaving) return;
        try {
            update(action, body);
        } catch (IOException ex) {
            // A fresh score will supersede this sample. Do not hold up finish/DNF.
            if ("score".equals(action) || "leave".equals(action)) throw ex;
            if (terminal && leaving) return;
            int status = ex instanceof Failure ? ((Failure) ex).status : 0;
            if (terminal && (status == 0 || status >= 500 || status == 409)) {
                // A lost reply can hide a successful result or even a round change.
                // Check the authoritative snapshot before sending this result again.
                update("state", ArenaCompat.map());
                if (!needsResult(body.get("round_id"))) return;
            }
            if (status != 0 && status < 500) {
                Object hash = body.get("sha256");
                if (!"pick".equals(action) || (status != 400 && status != 422)
                        || !(hash instanceof String) || hash.equals(body.get("title"))) throw ex;
                // Some BMS titles contain non-printable characters. Retry once
                // with the exact chart hash as the label, as BMZ does.
                body.put("title", hash);
            }
            update(action, body);
        }
    }

    private boolean needsResult(Object round) {
        JsonValue room = state;
        if (room == null || !room.getString("round_id").equals(round)) return false;
        for (JsonValue m = room.get("members").child; m != null; m = m.next)
            if (playerId.equals(m.getString("id"))) return !m.getBoolean("finished") && !m.getBoolean("dnf");
        return false;
    }

    private void update(String action, Map<String, ?> body) throws IOException {
        String path = action;
        long before = System.nanoTime();
        JsonValue value = new JsonReader().parse(sessionRequest.post(path, JSON.valueToTree(body)).toString());
        long after = System.nanoTime();
        validateRoom(value);
        long serverMs = value.getLong("server_time_ms");
        boolean member = isMember(value);
        synchronized (this) {
            if (closed || (leaving && !"leave".equals(action))) return;
            if (leaving && member) throw new IOException("Server retained Arena membership");
            long rtt = after - before;
            if (calibrated == 0 || after - calibrated > 30_000 * NS_PER_MS || rtt < bestRtt) {
                clockOffsetMs = serverMs - (before + rtt / 2) / NS_PER_MS;
                bestRtt = rtt;
                calibrated = after;
            }
            receivedAt = after;
            state = value;
            updatePolling(member, action, after);
        }
    }

    // Reject incomplete responses on the background worker. The render hook must never
    // be disabled because one snapshot omitted a field it needs to draw or start.
    private void validateRoom(JsonValue room) throws IOException {
        JsonValue members = room.get("members");
        String phase = room.getString("phase", "");
        boolean picking = "picking".equals(phase);
        boolean timed = "countdown".equals(phase) || "playing".equals(phase);
        JsonValue start = room.get("start_at_ms");
        if (!playerId.equals(room.getString("self_id", "")) || room.getString("round_id", "").isEmpty()
                || (!picking && !timed && !"loading".equals(phase))
                || !room.has("server_time_ms") || !room.get("server_time_ms").isLong()
                || members == null || !members.isArray() || members.size > 8
                || (timed ? start == null || !start.isLong() : start != null && !start.isNull())
                || !validChart(room.get("chart"), picking))
            throw new IOException("Invalid Arena room");
        Set<String> ids = new HashSet<>();
        for (JsonValue m = members.child; m != null; m = m.next) {
            String id = m.getString("id", "");
            if (id.isEmpty() || !ids.add(id) || !m.has("name") || !m.get("name").isString()
                    || !m.has("ready") || !m.get("ready").isBoolean()
                    || !m.has("finished") || !m.get("finished").isBoolean()
                    || !m.has("dnf") || !m.get("dnf").isBoolean()
                    || !m.has("exscore") || !m.get("exscore").isLong()
                    || m.getLong("exscore") < 0 || m.getLong("exscore") > Integer.MAX_VALUE)
                throw new IOException("Invalid Arena member");
        }
    }

    private static boolean validChart(JsonValue chart, boolean picking) {
        if (picking) return chart == null || chart.isNull();
        return chart != null && chart.isObject() && chart.has("title") && chart.get("title").isString()
                && CHART_HASH.matcher(chart.getString("sha256", "")).matches();
    }

    public synchronized void close() {
        closed = true;
        worker.shutdownNow();
    }

    private static String message(Exception ex) {
        return ex instanceof Failure ? ex.getMessage() : "Arena connection failed (" + ex.getClass().getSimpleName() + ")";
    }

}
