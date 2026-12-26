package arena;

import java.io.IOException;
import com.fasterxml.jackson.databind.ObjectMapper;

public class ChannelTest {
    public static void main(String[] args) throws Exception {
        ObjectMapper json = new ObjectMapper();
        String frame = ArenaChannel.PREFIX + json.createObjectNode().put("player","p1")
                .put("path","join").set("body",json.createObjectNode());
        ArenaRequest mock = (action, body) -> body;
        if (json.readTree(ArenaChannel.handle(frame,"p1",mock).message).path("status").asInt()!=200)
            throw new AssertionError();
        for (String bad : new String[]{frame.replace("p1","p2"), frame.replace("join","other"),
                "invalid", frame + " ".repeat(16385)}) {
            try {
                ArenaChannel.handle(bad,"p1",mock);
                throw new AssertionError("Unexpected acceptance");
            } catch (IOException expected) { }
        }
        System.out.println("ChannelTest OK");
    }
}
