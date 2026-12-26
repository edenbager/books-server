import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.junit.Assert.assertEquals;

/** One request may hold a genre a million times. Storing them all let four requests fill a small server's memory. */
public class RepeatedGenresTest {

    private static final HttpClient client = HttpClient.newHttpClient();
    private static HttpServer server;
    private static String base;

    @BeforeClass
    public static void startServer() throws IOException {
        server = BooksServer.start(0);
        base = "http://localhost:" + server.getAddress().getPort();
    }

    @AfterClass
    public static void stopServer() {
        BooksServer.stop(server);
    }

    @Before
    public void cleanState() {
        BooksServer.reset();
    }

    @Test
    public void aRepeatedGenreIsStoredOnce() throws Exception {
        String book = "{\"title\":\"A\",\"author\":\"B\",\"year\":2000,\"price\":10,\"genres\":[\"NOVEL\",\"MANGA\",\"NOVEL\",\"MANGA\",\"NOVEL\"]}";
        assertEquals(200, send(HttpRequest.newBuilder(URI.create(base + "/book")).POST(HttpRequest.BodyPublishers.ofString(book))).statusCode());
        JsonObject answer = JsonParser.parseString(send(HttpRequest.newBuilder(URI.create(base + "/book?id=1"))).body()).getAsJsonObject();
        assertEquals("[\"NOVEL\",\"MANGA\"]", answer.getAsJsonObject("result").getAsJsonArray("genres").toString());
    }

    private static HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
