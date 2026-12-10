package org.ngengine.platform.android;

import static org.junit.Assert.*;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.junit.Test;

public class AndroidHttpStreamTest {

    @Test
    public void readsAChunkSentAfterTheResponseIsReturned() throws Exception {
        var sendTail = new CountDownLatch(1);
        try (var server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            server.setSoTimeout(5000);
            var serving = new FutureTask<Void>(() -> {
                try (var socket = server.accept()) {
                    socket.setSoTimeout(5000);
                    var request = new java.io.BufferedReader(new java.io.InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                    for (String line; (line = request.readLine()) != null && !line.isEmpty();) {
                        // Consume request headers before sending the first body byte.
                    }
                    var wire = socket.getOutputStream();
                    wire.write("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n1\r\na\r\n".getBytes(StandardCharsets.US_ASCII));
                    wire.flush();
                    if (!sendTail.await(5, TimeUnit.SECONDS)) throw new IOException("Body was not handed to the caller");
                    wire.write("2\r\nbc\r\n0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                    wire.flush();
                }
                return null;
            });
            var worker = new Thread(serving, "HTTP chunked response fixture");
            worker.setDaemon(true);
            worker.start();
            var connection = (HttpURLConnection) new URL("http://127.0.0.1:" + server.getLocalPort()).openConnection();
            connection.setConnectTimeout(5000);
            connection.setReadTimeout(5000);
            try (var body = AndroidThreadedPlatform.openStreamResponse(connection).body()) {
                assertEquals('a', body.read());
                sendTail.countDown();
                assertArrayEquals(new byte[] { 'b', 'c' }, body.readAllBytes());
            } finally {
                sendTail.countDown();
                connection.disconnect();
            }
            serving.get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    public void closesTheConnectionOnceEvenIfClosingTheErrorBodyThrows() throws Exception {
        var connection = new TestConnection(new ByteArrayInputStream(new byte[] { 4 }) {
            @Override
            public void close() throws IOException {
                throw new IOException("broken close");
            }
        });
        var response = AndroidThreadedPlatform.openStreamResponse(connection);
        assertEquals(404, response.statusCode());
        assertFalse(response.status());
        assertEquals(4, response.body().read());
        assertEquals(0, connection.disconnects);
        assertThrows(IOException.class, response.body()::close);
        response.body().close();
        assertEquals(1, connection.disconnects);
    }

    @Test
    public void anAbsentErrorBodyClosesTheConnectionImmediately() throws Exception {
        var connection = new TestConnection(null);
        try (var responseBody = AndroidThreadedPlatform.openStreamResponse(connection).body()) {
            assertEquals(1, connection.disconnects);
            assertEquals(-1, responseBody.read());
        }
    }

    private static final class TestConnection extends HttpURLConnection {
        private final InputStream errorBody;
        private int disconnects;

        private TestConnection(InputStream errorBody) throws Exception {
            super(new URL("https://example.test/"));
            this.errorBody = errorBody;
        }

        @Override public int getResponseCode() { return 404; }
        @Override public Map<String, java.util.List<String>> getHeaderFields() { return Map.of(); }
        @Override public InputStream getErrorStream() { return errorBody; }
        @Override public void disconnect() { disconnects++; }
        @Override public boolean usingProxy() { return false; }
        @Override public void connect() {}
    }
}
