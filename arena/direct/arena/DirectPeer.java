package arena;

import com.badlogic.gdx.utils.JsonValue;
import java.util.function.Predicate;

/** Scripted guest using the same request queue as the game. */
public final class DirectPeer {
    private static final String SHA = "abababababababababababababababababababababababababababababababab";

    private static JsonValue await(ArenaApi api, Predicate<JsonValue> ready) throws Exception {
        long start = System.nanoTime();
        do {
            JsonValue room = api.snapshot();
            if (room != null && ready.test(room)) return room;
            Thread.sleep(10);
        } while (System.nanoTime() - start < 50_000_000_000L);
        throw new AssertionError("Room timed out: " + api.error());
    }

    public static void main(String[] args) throws Exception {
        try (DirectRequest direct = new DirectRequest(Integer.parseInt(args[0]));
             ArenaApi api = new ArenaApi("2", "Guest", direct)) {
            api.command("join", ArenaCompat.map());
            JsonValue room = await(api, r -> "loading".equals(r.getString("phase")));
            if (!SHA.equals(room.get("chart").getString("sha256"))) throw new AssertionError("Chart");
            String round = room.getString("round_id");
            api.command("ready", ArenaCompat.map("round_id", round, "sha256", SHA));
            room = await(api, r -> "countdown".equals(r.getString("phase")));
            await(api, r -> "playing".equals(r.getString("phase")));
            api.command("score", ArenaCompat.map("round_id", round, "exscore", 2));
            await(api, r -> r.get("members").get(0).getInt("exscore") == 0
                    && r.get("members").get(0).getBoolean("finished"));
            api.command("finish", ArenaCompat.map("round_id", round, "exscore", 3));
            room = await(api, r -> !round.equals(r.getString("round_id")));
            if (!api.playerId().equals(room.getString("picker_id"))) throw new AssertionError("Picker");
            String next = room.getString("round_id");
            api.command("pick", ArenaCompat.map("round_id", next, "sha256", SHA, "title", "Next"));
            await(api, r -> !next.equals(r.getString("round_id")) && r.get("members").size == 1);
            api.command("leave", ArenaCompat.map());
            await(api, r -> r.get("members").size == 0);
        }
    }
}
