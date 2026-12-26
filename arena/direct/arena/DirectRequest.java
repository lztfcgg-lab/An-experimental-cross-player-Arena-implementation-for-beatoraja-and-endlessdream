package arena;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.*;
import java.net.*;

/** One guest per connection. The host assigns the identity. */
public final class DirectRequest implements ArenaRequest, Closeable {
    private final Socket socket = new Socket();
    private final ObjectMapper mapper = new ObjectMapper();
    private final InputStream input;

    public DirectRequest(int port) throws IOException {
        try {
            socket.connect(new InetSocketAddress(InetAddress.getByName("localhost"), port), 4000);
            socket.setSoTimeout(5000);
            input = new BufferedInputStream(socket.getInputStream());
        } catch (IOException e) {
            socket.close();
            throw e;
        }
    }

    @Override public synchronized JsonNode post(String action, JsonNode body) throws IOException {
        try {
            byte[] frame = mapper.writeValueAsBytes(mapper.createObjectNode()
                    .put("action", action).set("data", body));
            if (frame.length >= 8192) throw new Failure(400, "Frame too large");
            OutputStream out = socket.getOutputStream();
            out.write(frame);
            out.write(10);
            out.flush();
            ByteArrayOutputStream reply = new ByteArrayOutputStream();
            while (reply.size() < 16384) {
                int b = input.read();
                if (b < 0) throw new EOFException();
                if (b == 10) {
                    JsonNode result = mapper.readTree(reply.toByteArray());
                    if (result.has("error")) throw new Failure(result.get("error").asInt(), "");
                    return result;
                }
                reply.write(b);
            }
            throw new IOException("Reply too large");
        } catch (Failure e) {
            throw e;
        } catch (IOException e) {
            close();
            throw e;
        }
    }

    @Override public void close() throws IOException { socket.close(); }
}
