import com.google.gson.JsonObject;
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
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.LogRecord;

import static org.junit.Assert.assertEquals;

/** Regression tests. Each one failed before its fix, except the lock test, which guards the new threads. */
public class EdgeCasesTest {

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

    private static HttpRequest request(String method, String path, String body) {
        return HttpRequest.newBuilder(URI.create(base + path))
            .timeout(Duration.ofSeconds(5))
            .method(method, HttpRequest.BodyPublishers.ofString(body))
            .build();
    }

    private static HttpResponse<String> send(String method, String path, String body) throws Exception {
        return client.send(request(method, path, body), HttpResponse.BodyHandlers.ofString());
    }

    private static String book(String title, String author, String year, String price) {
        return "{\"title\":\"" + title + "\",\"author\":\"" + author + "\",\"year\":" + year
            + ",\"price\":" + price + ",\"genres\":[\"NOVEL\"]}";
    }

    private static int total(String query) throws Exception {
        JsonObject json = JsonParser.parseString(send("GET", "/books/total" + query, "").body()).getAsJsonObject();
        return json.get("result").getAsInt();
    }

    @Test
    public void createRejectsNumbersThatAreNotWholeOrDoNotFit() throws Exception {
        assertEquals(400, send("POST", "/book", book("Fraction", "A", "2000", "19.99")).statusCode());
        assertEquals(400, send("POST", "/book", book("Too big", "A", "2000", "4294967297")).statusCode());
        assertEquals(400, send("POST", "/book", book("Huge", "A", "2000", "9".repeat(500_000))).statusCode());
        assertEquals(400, send("POST", "/book", book("Huge", "A", "2000", "1e999999999")).statusCode());
        assertEquals(400, send("POST", "/book", book("Year", "A", "1965.9", "10")).statusCode());
        assertEquals(0, total(""));
        assertEquals(200, send("POST", "/book", book("Whole", "A", "2000", "5.0")).statusCode());
    }

    @Test
    public void createRejectsBrokenJson() throws Exception {
        assertEquals(400, send("POST", "/book", "{title=T;author=A;year=2000;price=5;genres=[NOVEL]}").statusCode());
        assertEquals(400, send("POST", "/book", book("T", "A", "2000", "5") + " garbage").statusCode());
    }

    @Test
    public void authorFilterHandlesPlusAndAmpersand() throws Exception {
        send("POST", "/book", book("One", "C++ Team", "2000", "10"));
        send("POST", "/book", book("Two", "Simon & Co", "2000", "10"));
        assertEquals(1, total("?author=C%2B%2B%20Team"));
        assertEquals(1, total("?author=Simon%20%26%20Co"));
    }

    /** The filter used to be dropped without a word, so every book came back. */
    @Test
    public void authorFilterWithPercentSignIsNotIgnored() throws Exception {
        send("POST", "/book", book("One", "Someone", "2000", "10"));
        assertEquals(0, total("?author=100%25%20Real"));
    }

    @Test
    public void unknownPathsAre404() throws Exception {
        send("POST", "/book", book("Kept", "A", "2000", "10"));
        assertEquals(404, send("GET", "/bookshop", "").statusCode());
        assertEquals(404, send("GET", "/books/nothing", "").statusCode());
        assertEquals(404, send("DELETE", "/bookXYZ?id=1", "").statusCode());
        assertEquals(1, total(""));
    }

    @Test
    public void oneStalledClientDoesNotBlockTheOthers() throws Exception {
        try (Socket stalled = new Socket("localhost", server.getAddress().getPort())) {
            stalled.getOutputStream().write(
                "POST /book HTTP/1.1\r\nHost: x\r\nContent-Length: 100\r\n\r\n{".getBytes(StandardCharsets.US_ASCII));
            Thread.sleep(300);
            assertEquals(200, send("GET", "/books/health", "").statusCode());
        }
    }

    @Test
    public void aClientThatNeverReadsItsReplyDoesNotBlockTheOthers() throws Exception {
        assertEquals(200, send("POST", "/book", book("x".repeat(9_000_000), "A", "2000", "10")).statusCode());
        try (Socket lazy = new Socket("localhost", server.getAddress().getPort())) {
            lazy.getOutputStream().write("GET /books HTTP/1.1\r\nHost: x\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            Thread.sleep(500);
            assertEquals(200, send("GET", "/books/health", "").statusCode());
        }
    }

    /** Many small requests whose answers are never read: here the headers alone fill the connection. */
    @Test
    public void aClientThatOnlyAsksDoesNotBlockTheOthers() throws Exception {
        byte[] asks = "GET /books/health HTTP/1.1\r\nHost: x\r\n\r\n".repeat(400_000).getBytes(StandardCharsets.US_ASCII);
        try (Socket lazy = new Socket("localhost", server.getAddress().getPort())) {
            Thread writer = new Thread(() -> {
                try { lazy.getOutputStream().write(asks); } catch (IOException closedByTheTest) { }
            });
            writer.start();
            Thread.sleep(8000);  // the server needs a while to fill the connection
            assertEquals(200, send("GET", "/books/health", "").statusCode());
        }
    }

    /** Guards the lock: 16 clients finish sending the same title at the same moment, and exactly one may win. */
    @Test
    public void sameTitleSentAtOnceIsStoredOnce() throws Exception {
        int rounds = 100, clients = 16;
        for (int round = 0; round < rounds; round++) {
            byte[] body = book("Race " + round, "A", "2000", "10").getBytes(StandardCharsets.US_ASCII);
            String head = "POST /book HTTP/1.1\r\nHost: x\r\nConnection: close\r\nContent-Length: " + body.length + "\r\n\r\n";
            List<Socket> sockets = new ArrayList<>();
            for (int i = 0; i < clients; i++) {
                Socket socket = new Socket("localhost", server.getAddress().getPort());
                socket.getOutputStream().write(head.getBytes(StandardCharsets.US_ASCII));
                socket.getOutputStream().write(body, 0, body.length - 1);
                sockets.add(socket);
            }
            for (Socket socket : sockets) socket.getOutputStream().write(body, body.length - 1, 1);
            for (Socket socket : sockets) {
                socket.getInputStream().readAllBytes();   // wait for the reply
                socket.close();
            }
        }
        assertEquals(rounds, total(""));
    }

    @Test
    public void lineBreakInATitleCannotForgeALogLine() {
        String line = new BooksServer.BooksLogFormatter()
            .format(new LogRecord(Level.INFO, "Creating [X\r\n01-01-2026 INFO: fake line]"));
        assertEquals(1, line.lines().count());
    }
}
