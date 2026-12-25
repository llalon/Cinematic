package de.llalon.cinematic.client.qbittorrent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.squareup.moshi.Moshi;
import de.llalon.cinematic.client.qbittorrent.config.QBittorrentProperties;
import de.llalon.cinematic.client.qbittorrent.exception.QBittorrentApiException;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Queue;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import org.junit.jupiter.api.Test;

class QBittorrentClientTests {

    private static final String BASE_URL = "http://qbittorrent.test:8080/qbt/";

    private final Queue<Response.Builder> responses = new ArrayDeque<>();
    private final Queue<Request> requests = new ArrayDeque<>();
    private final QBittorrentClient client = new QBittorrentClient(
            new OkHttpClient.Builder()
                    .addInterceptor(chain -> {
                        Request request = chain.request();
                        requests.add(request);
                        return responses.remove().request(request).build();
                    })
                    .build(),
            QBittorrentProperties.builder()
                    .url(BASE_URL)
                    .username("user")
                    .password("password")
                    .build(),
            new Moshi.Builder().build());

    @Test
    void reusesPortQualifiedCookieThroughProxyAndRefreshesExpiredSession() throws Exception {
        responses.add(response(204, "")
                .addHeader("Set-Cookie", "proxy=ignored; Path=/")
                .addHeader("Set-Cookie", "QBT_SID_1=initial; HttpOnly; Path=/"));
        responses.add(response(200, "[]"));
        responses.add(response(403, ""));
        responses.add(response(204, "").addHeader("Set-Cookie", "QBT_SID_1=refreshed; HttpOnly; Path=/"));
        responses.add(response(204, ""));
        responses.add(response(204, ""));
        responses.add(response(204, ""));

        assertTrue(client.getTorrents().isEmpty());
        client.pauseTorrents(List.of("first", "second"));
        client.resumeTorrents(List.of("all"));
        client.logout();

        assertRequest("POST", "auth/login", null);
        assertRequest("GET", "torrents/info", "QBT_SID_1=initial");
        assertRequest("POST", "torrents/stop", "QBT_SID_1=initial");
        assertRequest("POST", "auth/login", null);
        Request retry = assertRequest("POST", "torrents/stop", "QBT_SID_1=refreshed");
        Buffer body = new Buffer();
        retry.body().writeTo(body);
        assertEquals("hashes=first%7Csecond", body.readUtf8());
        assertRequest("POST", "torrents/start", "QBT_SID_1=refreshed");
        assertRequest("POST", "auth/logout", "QBT_SID_1=refreshed");
    }

    @Test
    void supportsLegacyCookieAndTorrentControls() {
        responses.add(response(200, "Ok.").addHeader("Set-Cookie", "SID=legacy; Path=/"));
        responses.add(response(404, ""));
        responses.add(response(200, ""));
        responses.add(response(404, ""));
        responses.add(response(200, ""));

        client.pauseTorrents(List.of("all"));
        client.resumeTorrents(List.of("all"));

        assertRequest("POST", "auth/login", null);
        assertRequest("POST", "torrents/stop", "SID=legacy");
        assertRequest("POST", "torrents/pause", "SID=legacy");
        assertRequest("POST", "torrents/start", "SID=legacy");
        assertRequest("POST", "torrents/resume", "SID=legacy");
    }

    @Test
    void preservesStatusWhenLoginReturnsNoSessionCookie() {
        responses.add(response(204, "").addHeader("Set-Cookie", "proxy=unrelated; Path=/"));
        QBittorrentApiException error = assertThrows(QBittorrentApiException.class, client::getTorrents);

        assertEquals(204, error.getStatusCode());
        assertTrue(error.getMessage().contains("session cookie"));
        assertEquals(1, requests.size());
    }

    @Test
    void reportsLegacyLoginFailure() {
        responses.add(response(200, "Fails."));
        QBittorrentApiException error = assertThrows(QBittorrentApiException.class, client::getTorrents);

        assertEquals(200, error.getStatusCode());
        assertEquals("Fails.", error.getResponseBody());
        assertTrue(error.getMessage().contains("invalid credentials"));
        assertEquals(1, requests.size());
    }

    @Test
    void acceptsConfiguredCookieOnLegacyLogin() {
        responses.add(response(200, "Ok.").addHeader("Set-Cookie", "custom_session=legacy; Path=/"));
        responses.add(response(200, "[]"));

        assertTrue(client.getTorrents().isEmpty());
        assertRequest("POST", "auth/login", null);
        assertRequest("GET", "torrents/info", "custom_session=legacy");
    }

    private Response.Builder response(int code, String body) {
        return new Response.Builder()
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("")
                .body(ResponseBody.create(body, null));
    }

    private Request assertRequest(String method, String endpoint, String cookie) {
        Request request = requests.poll();
        assertNotNull(request);
        assertEquals(method, request.method());
        assertEquals("/qbt/api/v2/" + endpoint, request.url().encodedPath());
        assertEquals(BASE_URL, request.header("Referer"));
        assertEquals(cookie, request.header("Cookie"));
        return request;
    }
}
