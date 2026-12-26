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
import java.util.Arrays;
import java.util.List;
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

    /** pom.xml gives the tests 256 MB. Keeping 10 MB for each of these 40 clients would not fit. */
    @Test
    public void refusedRequestsDoNotFillTheMemory() throws Exception {
        byte[] request = ("POST /book HTTP/1.1\r\nHost: x\r\nContent-Length: 2000000000\r\n\r\n"
            + " ".repeat(TEN_MB + 1)).getBytes(StandardCharsets.US_ASCII);
        List<Socket> sockets = new ArrayList<>();
        try {
            for (int i = 0; i < 40; i++) {
                Socket socket = new Socket("localhost", server.getAddress().getPort());
                sockets.add(socket);
                socket.setSoTimeout(10_000);
                socket.getOutputStream().write(request);
                assertEquals('H', socket.getInputStream().read());  // the start of "HTTP/1.1 413"
            }
        } finally {
            for (Socket socket : sockets) socket.close();
        }
    }

    /** One request made only of brackets used to take over 1 GB, and a few at once stopped the server for good. */
    @Test
    public void aBodyOfOnlyBracketsDoesNotFillTheMemory() throws Exception {
        assertEquals(400, send("POST", "/book", "[".repeat(TEN_MB)).statusCode());
    }

    /** The same inside a field: a field the server doesn't know, and the genres. */
    @Test
    public void millionsOfSmallValuesDoNotFillTheMemory() throws Exception {
        String objects = "[" + "{},".repeat(3_000_000) + "{}]";
        assertEquals(200, create("\"T\",\"extra\":" + objects, "2000", "5", "[\"NOVEL\"]"));
        assertEquals(400, create("\"U\"", "2000", "5", objects));
    }

    /** Guard: a request of exactly 10 MB is still fine. */
    @Test
    public void aRequestOfExactlyTheLimitIsAccepted() throws Exception {
        String book = book("\"T\"", "2000", "5", "[\"NOVEL\"]");
        assertEquals(200, send("POST", "/book", book + " ".repeat(TEN_MB - book.length())).statusCode());
    }

    // ---------- deep nesting ----------

    private static final String DEEP_LIST = "[".repeat(100_000) + "]".repeat(100_000);
    private static final String DEEP_OBJECT = "{\"a\":".repeat(100_000) + "1" + "}".repeat(100_000);

    @Test
    public void deeplyNestedTitleGetsAnAnswer() throws Exception {
        assertEquals(400, create(DEEP_LIST, "2000", "5", "[\"NOVEL\"]"));
    }

    @Test
    public void deeplyNestedYearGetsAnAnswer() throws Exception {
        assertEquals(400, create("\"T\"", DEEP_OBJECT, "5", "[\"NOVEL\"]"));
    }

    @Test
    public void deeplyNestedPriceGetsAnAnswer() throws Exception {
        assertEquals(400, create("\"T\"", "2000", DEEP_LIST, "[\"NOVEL\"]"));
    }

    @Test
    public void deeplyNestedGenreGetsAnAnswer() throws Exception {
        assertEquals(400, create("\"T\"", "2000", "5", DEEP_LIST));
    }

    @Test
    public void deeplyNestedObjectAsGenresGetsAnAnswer() throws Exception {
        assertEquals(400, create("\"T\"", "2000", "5", DEEP_OBJECT));
    }

    /** Guard: the whole body, an unclosed one, and a field the server doesn't know (ignored, as always). */
    @Test
    public void deepNestingElsewhereGetsAnAnswer() throws Exception {
        assertEquals(400, send("POST", "/book", DEEP_LIST).statusCode());
        assertEquals(400, send("POST", "/book", DEEP_OBJECT).statusCode());
        assertEquals(400, send("POST", "/book", "[".repeat(100_000)).statusCode());
        assertEquals(200, create("\"T\",\"extra\":" + DEEP_LIST, "2000", "5", "[\"NOVEL\"]"));
    }

    // ---------- empty genres, numbers as text ----------

    @Test
    public void aBookNeedsAGenre() throws Exception {
        assertEquals(400, create("\"T\"", "2000", "5", "[]"));
        assertEquals(0, total(""));
    }

    @Test
    public void aCommaAloneIsNotAGenreFilter() throws Exception {
        assertEquals(400, send("GET", "/books?genres=,", "").statusCode());
        assertEquals(400, send("GET", "/books/total?genres=,,", "").statusCode());
    }

    /** Guard: a comma after a real genre always worked, and still does. */
    @Test
    public void aCommaAfterAGenreIsFine() throws Exception {
        create("\"T\"", "2000", "5", "[\"NOVEL\"]");
        assertEquals(1, total("?genres=NOVEL,"));
    }

    @Test
    public void aYearInQuotesIsNotANumber() throws Exception {
        assertEquals(400, create("\"T\"", "\"1965\"", "5", "[\"NOVEL\"]"));
    }

    @Test
    public void aPriceInQuotesIsNotANumber() throws Exception {
        assertEquals(400, create("\"T\"", "1965", "\"5\"", "[\"NOVEL\"]"));
    }

    /** Used to be refused for its length, although it is exactly 5. */
    @Test
    public void aWholeNumberMayHaveManyZeros() throws Exception {
        assertEquals(200, create("\"T\"", "2000", "5." + "0".repeat(25), "[\"NOVEL\"]"));
    }

    // ---------- what no test looked at ----------

    /** Guard: no other test sends a letter outside English. The word is "shalom", written as codes. */
    @Test
    public void hebrewTitleComesBackTheSame() throws Exception {
        String shalom = "\u05e9\u05dc\u05d5\u05dd";
        assertEquals(200, create("\"" + shalom + "\"", "2000", "5", "[\"NOVEL\"]"));
        assertEquals(shalom, JsonParser.parseString(send("GET", "/book?id=1", "").body())
            .getAsJsonObject().getAsJsonObject("result").get("title").getAsString());
    }

    /**
     * Guard: the network settings really work, and not only hold the right values. Without them a reply waits
     * about 40 ms for the client, except the first few. A busy machine makes many of the 31 replies slow, but never
     * all of them, so the sixth fastest is checked. The middle one failed 10 of 20 runs on a busy machine.
     */
    @Test
    public void repliesDoNotWaitForTheClient() throws Exception {
        long[] times = new long[31];
        for (int i = 0; i < times.length; i++) {
            long start = System.nanoTime();
            send("GET", "/books/health", "");
            times[i] = System.nanoTime() - start;
        }
        Arrays.sort(times);
        long sixth = times[5] / 1_000_000;
        assertTrue("the sixth fastest reply took " + sixth + " ms", sixth < 20);
    }
}
