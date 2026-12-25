import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import org.junit.After;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import java.io.IOException;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.Scanner;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Requests that are too big, too deep or half empty. Each test failed before its fix, except the ones marked
 * "Guard": those passed from the start, and fail when the thing they guard is broken.
 */
public class LimitsTest {

    private static final int TEN_MB = 10_000_000;

    private static HttpServer server;
    private static HttpClient client;
    private static String base;

    @BeforeClass
    public static void startServer() throws IOException {
        server = BooksServer.start(0);
        base = "http://localhost:" + server.getAddress().getPort();
        client = HttpClient.newHttpClient();
    }

    @AfterClass
    public static void stopServer() {
        BooksServer.stop(server);
    }

    @Before
    @After
    public void cleanState() {
        BooksServer.reset();
    }

    private static HttpResponse<String> send(String method, String path, String body) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(base + path))
            .timeout(Duration.ofSeconds(10))
            .method(method, HttpRequest.BodyPublishers.ofString(body))
            .build(), HttpResponse.BodyHandlers.ofString());
    }

    /** The values are raw JSON, so a text needs its own quotes. */
    private static String book(String title, String year, String price, String genres) {
        return "{\"title\":" + title + ",\"author\":\"A\",\"year\":" + year + ",\"price\":" + price
            + ",\"genres\":" + genres + "}";
    }

    private static int create(String title, String year, String price, String genres) throws Exception {
        return send("POST", "/book", book(title, year, price, genres)).statusCode();
    }

    private static int total(String query) throws Exception {
        return JsonParser.parseString(send("GET", "/books/total" + query, "").body())
            .getAsJsonObject().get("result").getAsInt();
    }

    // ---------- size ----------

    /** The client promises 2 GB. The answer comes while it is still sending. */
    @Test
    public void tooBigARequestIsRefusedWhileItIsStillBeingSent() throws Exception {
        try (Socket socket = new Socket("localhost", server.getAddress().getPort())) {
            socket.setSoTimeout(10_000);
            socket.getOutputStream().write(("POST /book HTTP/1.1\r\nHost: x\r\nContent-Length: 2000000000\r\n\r\n"
                + " ".repeat(TEN_MB + 1)).getBytes(StandardCharsets.US_ASCII));
            Scanner reply = new Scanner(socket.getInputStream(), StandardCharsets.US_ASCII);
            assertTrue(reply.nextLine().startsWith("HTTP/1.1 413"));
            assertEquals("over 10 MB", reply.findWithinHorizon("over 10 MB", 0));
        }
    }

    /**
     * This client reads only after it sent everything, so a server that hangs up early would wipe its answer.
     * The end of the big body looks like a new request, and must not be run as one.
     */
    @Test
    public void theRestOfATooBigRequestIsThrownAway() throws Exception {
        assertEquals(200, create("\"Kept\"", "2000", "5", "[\"NOVEL\"]"));
        String body = " ".repeat(3 * TEN_MB) + "DELETE /book?id=1 HTTP/1.1\r\nHost: x\r\n\r\n";
        try (Socket socket = new Socket("localhost", server.getAddress().getPort())) {
            socket.setSoTimeout(10_000);
            socket.getOutputStream().write(("POST /book HTTP/1.1\r\nHost: x\r\nContent-Length: " + body.length()
                + "\r\n\r\n" + body + "GET /books/health HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n")
                .getBytes(StandardCharsets.US_ASCII));
            String replies = new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
            assertTrue(replies, replies.startsWith("HTTP/1.1 413"));
            assertTrue(replies, replies.endsWith("OK"));  // the real next request, on the same connection
        }
        assertEquals(1, total(""));
    }

    /** Guard: a request of exactly 10 MB is still fine. */
    @Test
    public void aRequestOfExactlyTheLimitIsAccepted() throws Exception {
        String book = book("\"T\"", "2000", "5", "[\"NOVEL\"]");
        assertEquals(200, send("POST", "/book", book + " ".repeat(TEN_MB - book.length())).statusCode());
    }
}
