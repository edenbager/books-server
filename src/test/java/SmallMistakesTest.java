import com.google.gson.JsonArray;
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
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.Assert.assertEquals;

/**
 * Small mistakes were put into the server on purpose, one at a time, and the other tests missed these.
 * Each test here fails when its mistake is put back.
 */
public class SmallMistakesTest {

    private static HttpServer server;
    private static HttpClient client;
    private static String base;

    /** Keeps the log records of books-logger. */
    private final List<LogRecord> logged = new ArrayList<>();
    private final Handler recorder = new Handler() {
        @Override public void publish(LogRecord r) { logged.add(r); }
        @Override public void flush() { }
        @Override public void close() { }
    };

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
    public void setUp() {
        BooksServer.reset();
        Logger.getLogger("books-logger").addHandler(recorder);
    }

    @After
    public void tearDown() {
        Logger.getLogger("books-logger").removeHandler(recorder);
        BooksServer.reset();
    }

    private static HttpResponse<String> send(String method, String path, String body) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(base + path))
            .timeout(Duration.ofSeconds(5))
            .method(method, HttpRequest.BodyPublishers.ofString(body))
            .build(), HttpResponse.BodyHandlers.ofString());
    }

    private static JsonObject json(HttpResponse<String> response) {
        return JsonParser.parseString(response.body()).getAsJsonObject();
    }

    private static void create(String title, String author, String genre) throws Exception {
        assertEquals(200, send("POST", "/book", "{\"title\":\"" + title + "\",\"author\":\"" + author
            + "\",\"year\":2000,\"price\":10,\"genres\":[\"" + genre + "\"]}").statusCode());
    }

    /** With 3 books the count (2) and the deleted id (1) differ. */
    @Test
    public void deleteReturnsTheCountAndNotTheId() throws Exception {
        for (String title : List.of("A", "B", "C")) create(title, "X", "NOVEL");
        assertEquals(2, json(send("DELETE", "/book?id=1", "")).get("result").getAsInt());
    }

    /** By character code, a capital C comes before a small b. */
    @Test
    public void sortIgnoresCapitalLetters() throws Exception {
        for (String title : List.of("banana", "Apple", "Cherry")) create(title, "X", "NOVEL");
        JsonArray books = json(send("GET", "/books", "")).getAsJsonArray("result");
        List<String> titles = new ArrayList<>();
        books.forEach(b -> titles.add(b.getAsJsonObject().get("title").getAsString()));
        assertEquals(List.of("Apple", "banana", "Cherry"), titles);
    }

    @Test
    public void genreFilterAllowsASpaceAfterTheComma() throws Exception {
        create("Old times", "X", "HISTORY");
        assertEquals(1, json(send("GET", "/books/total?genres=MANGA,%20HISTORY", "")).get("result").getAsInt());
    }

    @Test
    public void queryValueMayHoldAnEqualsSign() {
        assertEquals("x=y", BooksServer.parseQuery("author=x=y").get("author"));
    }

    @Test
    public void manyStalledClientsDoNotBlockTheOthers() throws Exception {
        List<Socket> stalled = new ArrayList<>();
        try {
            for (int i = 0; i < 50; i++) {
                Socket socket = new Socket("localhost", server.getAddress().getPort());
                stalled.add(socket);
                socket.getOutputStream().write(
                    "POST /book HTTP/1.1\r\nHost: x\r\nContent-Length: 100\r\n\r\n{".getBytes(StandardCharsets.US_ASCII));
            }
            Thread.sleep(300);
            assertEquals(200, send("GET", "/books/health", "").statusCode());
        } finally {
            for (Socket socket : stalled) socket.close();
        }
    }

    /** Checks the settings only: waiting for the real timeout would take 30 seconds. */
    @Test
    public void networkSettingsAreOn() {
        assertEquals("true", System.getProperty("sun.net.httpserver.nodelay"));
        assertEquals("30", System.getProperty("sun.net.httpserver.maxReqTime"));
        assertEquals("30", System.getProperty("sun.net.httpserver.maxRspTime"));
    }

    @Test
    public void updateLogsTheNewPrice() throws Exception {
        create("A", "X", "NOVEL");
        logged.clear();
        send("PUT", "/book?id=1&price=60", "");
        assertEquals(1, logged.stream().filter(r -> r.getMessage().contains("price to 60")).count());
    }

    @Test
    public void missingBookIsLoggedAsAnError() throws Exception {
        send("GET", "/book?id=99", "");
        assertEquals(1, logged.size());
        assertEquals(Level.SEVERE, logged.get(0).getLevel());
    }

    @Test
    public void errorTextNamesTheWrongParameter() throws Exception {
        assertEquals("Missing or invalid id parameter", send("PUT", "/book?id=abc&price=60", "").body());
    }

    @Test
    public void jsonAnswersSayTheyAreJson() throws Exception {
        assertEquals("application/json",
            send("GET", "/books/total", "").headers().firstValue("Content-Type").orElse("none"));
    }

    @Test
    public void changingOneLoggerLeavesTheOtherAlone() throws Exception {
        Logger requests = Logger.getLogger("request-logger"), books = Logger.getLogger("books-logger");
        Level before = requests.getLevel(), booksBefore = books.getLevel();
        try {
            send("PUT", "/logs/level?logger-name=request-logger&logger-level=ERROR", "");
            assertEquals(Level.SEVERE, requests.getLevel());
            assertEquals(booksBefore, books.getLevel());
        } finally {
            requests.setLevel(before);
            books.setLevel(booksBefore);
        }
    }

    /** A real bug found on the way: a list with one text in it was read as the text itself. */
    @Test
    public void createRejectsFieldsOfTheWrongType() throws Exception {
        String rest = ",\"year\":2000,\"price\":10,\"genres\":[\"NOVEL\"]}";
        assertEquals(400, send("POST", "/book", "{\"title\":[\"T\"],\"author\":\"A\"" + rest).statusCode());
        assertEquals(400, send("POST", "/book", "{\"title\":\"T\",\"author\":true" + rest).statusCode());
        assertEquals(400, send("POST", "/book",
            "{\"title\":\"T\",\"author\":\"A\",\"year\":[2000],\"price\":10,\"genres\":[\"NOVEL\"]}").statusCode());
    }
}
