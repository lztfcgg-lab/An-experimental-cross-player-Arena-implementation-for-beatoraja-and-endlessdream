package arena;

import bms.player.beatoraja.ir.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.Set;

/**
 * 0.8.9 has a fixed worker protocol. Reserve a prefixed request on its string
 * version method for this plugin only. The worker keeps the IR session and can
 * delegate allowed actions to the injected session.
 */
public final class ArenaChannel {
    private static final ObjectMapper JSON = new ObjectMapper();
    public static final String PREFIX = "ArenaBridge/1 ";
    private static final Set<String> ROUTES = Set.of(
            "join", "leave", "state", "pick",
            "ready", "score", "finish", "dnf");

    private ArenaChannel() {}

    public static void attach(String irName) {
        boolean worker = StackWalker.getInstance().walk(frames -> frames.anyMatch(frame ->
                frame.getClassName().equals("bms.player.beatoraja.ir.IRWorkerMain")));
        if (!worker) WorkerBootstrap.start(irName, ArenaChannel::client);
    }

    // Called only from ArenaApi's background executor, never from render().
    static ArenaRequest client(IRConnection connection, String playerId) {
        return (path, body) -> {
            JsonNode request = JSON.createObjectNode()
                    .put("player", playerId).put("path", path).set("body", body);
            IRResponse<IRVersionInfo> response = connection.getVersionInfo(PREFIX + request);
            IRVersionInfo reply = response.getData();
            if (!response.isSucceeded() || reply == null || !PREFIX.equals(reply.version))
                throw new IOException("Arena worker unavailable");
            JsonNode envelope = JSON.readTree(reply.message);
            int status = envelope.path("status").asInt();
            if (status != 200)
                throw new ArenaRequest.Failure(status, envelope.path("error").asText("Arena request failed"));
            return envelope.required("data");
        };
    }

    public static IRVersionInfo handle(String frame, String playerId, ArenaRequest session) throws IOException {
        if (frame == null || !frame.startsWith(PREFIX) || playerId == null || playerId.isEmpty() || frame.length() > 16384)
            throw new IOException("Invalid Arena session or frame");
        JsonNode request = JSON.readTree(frame.substring(PREFIX.length()));
        String path = request.path("path").asText();
        if (!playerId.equals(request.path("player").asText()) || !ROUTES.contains(path)
                || !request.path("body").isObject())
            throw new IOException("Invalid Arena request");
        var envelope = JSON.createObjectNode();
        try {
            envelope.put("status", 200).set("data", session.post(path, request.get("body")));
        } catch (ArenaRequest.Failure failure) {
            envelope.put("status", failure.status).put("error", failure.getMessage());
        }
        return new IRVersionInfo(PREFIX, envelope.toString(), "");
    }
}
