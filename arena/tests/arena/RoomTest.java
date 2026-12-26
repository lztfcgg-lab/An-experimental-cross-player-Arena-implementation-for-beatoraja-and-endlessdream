package arena;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

public class RoomTest {
    private static void until(BooleanSupplier done) throws Exception {
        long start = System.nanoTime();
        while (!done.getAsBoolean()) {
            if (System.nanoTime() - start > 5000000000L) throw new AssertionError("Room timeout");
            Thread.sleep(10);
        }
    }

    public static void main(String[] args) throws Exception {
        Class<?> selector = Class.forName("bms.player.beatoraja.select.MusicSelector", false,
                RoomTest.class.getClassLoader());
        selector.getDeclaredField("play");
        selector.getMethod("getBarManager");
        ObjectNode room = new ObjectMapper().createObjectNode();
        room.put("self_id","p1").put("picker_id","p1").put("round_id","r1").put("phase","picking");
        room.putNull("chart").putNull("start_at_ms");
        ObjectNode me = room.putArray("members").addObject();
        me.put("id","p1").put("name","A").put("ready",false).put("finished",false)
                .put("dnf",false).put("exscore",0);
        room.withArray("members").add(me.deepCopy().put("id","p2").put("name","B"));
        String hash = new String(new char[64]).replace((char)0,'a');
        AtomicInteger finishes = new AtomicInteger();
        ArenaRequest mock = (action, body) -> {
            room.put("server_time_ms",System.currentTimeMillis());
            switch (action) {
                case "join": break;
                case "pick":
                    room.put("phase","loading").putObject("chart").put("sha256",body.get("sha256").asText())
                            .put("title","Demo"); break;
                case "ready":
                    me.put("ready",true);
                    room.put("phase","countdown").put("start_at_ms",System.currentTimeMillis()); break;
                case "state":
                    if ("countdown".equals(room.get("phase").asText())) room.put("phase","playing");
                    break;
                case "score": me.put("exscore",body.get("exscore").asInt()); break;
                case "finish":
                    finishes.incrementAndGet();
                    me.put("finished",true);
                    throw new IOException("Simulated lost reply");
                case "leave": room.putArray("members"); break;
                default: throw new AssertionError(action);
            }
            return room;
        };
        try (ArenaApi api = new ArenaApi("p1","A",mock)) {
            api.command("join",ArenaCompat.map());
            until(() -> api.snapshot()!=null);
            api.command("pick",ArenaCompat.map("round_id","r1","sha256",hash,"title","Demo"));
            until(() -> "loading".equals(api.snapshot().getString("phase")));
            api.command("ready",ArenaCompat.map("round_id","r1","sha256",hash));
            until(() -> "playing".equals(api.snapshot().getString("phase")));
            api.command("score",ArenaCompat.map("round_id","r1","exscore",42));
            until(() -> api.snapshot().get("members").child.getInt("exscore")==42);
            api.command("finish",ArenaCompat.map("round_id","r1","exscore",42));
            until(() -> api.snapshot().get("members").child.getBoolean("finished"));
            api.command("leave",ArenaCompat.map());
            until(() -> !api.leaving());
            if (finishes.get()!=1 || api.snapshot().get("members").size!=0) throw new AssertionError();
        }
        System.out.println("RoomTest OK");
    }
}
