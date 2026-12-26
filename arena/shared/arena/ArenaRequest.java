package arena;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;

/** A request authenticated by the primary IR's existing session. */
@FunctionalInterface
public interface ArenaRequest {
    JsonNode post(String path, JsonNode body) throws IOException;

    final class Failure extends IOException {
        public final int status;
        public Failure(int status, String detail) { super("Arena request failed (" + status + ")"); this.status = status; }
    }
}
