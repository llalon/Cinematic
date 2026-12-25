package de.llalon.cinematic.client.qbittorrent;

import com.squareup.moshi.JsonAdapter;
import com.squareup.moshi.Moshi;
import com.squareup.moshi.Types;
import de.llalon.cinematic.client.qbittorrent.dto.QBittorrentFile;
import de.llalon.cinematic.client.qbittorrent.dto.QBittorrentInfo;
import de.llalon.cinematic.client.qbittorrent.dto.QBittorrentProperties;
import de.llalon.cinematic.client.qbittorrent.exception.QBittorrentApiException;
import de.llalon.cinematic.client.qbittorrent.exception.QBittorrentClientException;
import java.io.IOException;
import java.lang.reflect.Type;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;
import okhttp3.*;

/**
 * Client service for interacting with the qBittorrent WebUI API (v2).
 *
 * qBittorrent is a BitTorrent client with a web interface for remote management.
 * This client provides type-safe access to qBittorrent API endpoints.
 *
 * Authentication is cookie-based - the client automatically logs in and maintains
 * the session cookie for subsequent requests.
 * All API calls are synchronous and blocking.
 *
 * Key features:
 * - Cookie-based session management
 * - Torrent management (list, pause, resume, delete)
 * - Tag-based organization
 * - Torrent properties retrieval
 * - Idempotent operations safe for replay
 *
 * @see <a href="https://github.com/qbittorrent/qBittorrent/wiki/WebUI-API-(qBittorrent-5.0)">qBittorrent WebUI API</a>
 */
@Slf4j
public class QBittorrentClient {

    private static final Pattern PORT_QUALIFIED_SESSION_COOKIE = Pattern.compile("QBT_SID_[0-9]+");

    private final String username;
    private final String password;
    private final OkHttpClient httpClient;
    private final Moshi moshi;
    private final HttpUrl baseUrl;
    private String sessionCookie;

    /**
     * Constructs a new {@code QBittorrentClient}.
     *
     * @param httpClient the OkHttp client to use for requests
     * @param properties the qBittorrent connection properties (URL, username, and password)
     * @param moshi the Moshi instance for JSON deserialization
     * @throws IllegalArgumentException if the URL, username, or password is invalid
     */
    public QBittorrentClient(
            OkHttpClient httpClient,
            de.llalon.cinematic.client.qbittorrent.config.QBittorrentProperties properties,
            Moshi moshi) {
        this.moshi = moshi;
        this.username = properties.getUsername();
        this.password = properties.getPassword();
        this.httpClient = httpClient;
        this.baseUrl = HttpUrl.parse(properties.getUrl());
        if (this.baseUrl == null) {
            throw new IllegalArgumentException("Invalid qBittorrent URL: " + properties.getUrl());
        }
        if (this.username == null || this.username.isEmpty()) {
            throw new IllegalArgumentException("Invalid username: " + properties.getUsername());
        }
        if (this.password == null || this.password.isEmpty()) {
            throw new IllegalArgumentException("Invalid password");
        }
    }

    // ==================== AUTHENTICATION ====================

    /**
     * Authenticate with qBittorrent and obtain session cookie.
     * This method is called automatically when needed.
     *
     * @throws QBittorrentApiException if authentication fails
     */
    private String login() {
        log.debug("Logging in to qBittorrent");

        HttpUrl url = baseUrl.newBuilder().addPathSegments("api/v2/auth/login").build();

        RequestBody body = new FormBody.Builder()
                .add("username", username)
                .add("password", password)
                .build();

        Request request = new Request.Builder()
                .url(url)
                .post(body)
                .header("Referer", baseUrl.toString())
                .build();

        try (Response response = httpClient.newCall(request).execute()) {
            if (response.code() == 403) {
                String errorBody = response.body() != null ? response.body().string() : "";
                throw new QBittorrentApiException(
                        "Authentication failed: IP may be banned for too many failed login attempts", 403, errorBody);
            }

            if (!response.isSuccessful()) {
                String errorBody = response.body() != null ? response.body().string() : "";
                throw new QBittorrentApiException(
                        "Login failed with HTTP " + response.code(), response.code(), errorBody);
            }

            String responseBody = response.body() != null ? response.body().string() : "";
            if ("Fails.".equals(responseBody.trim())) {
                throw new QBittorrentApiException("Login failed: invalid credentials", response.code(), responseBody);
            }

            List<Cookie> cookies = Cookie.parseAll(response.request().url(), response.headers()).stream()
                    .filter(cookie -> !cookie.value().isEmpty() && cookie.expiresAt() > System.currentTimeMillis())
                    .toList();
            for (Cookie cookie : cookies) {
                if (PORT_QUALIFIED_SESSION_COOKIE.matcher(cookie.name()).matches()) {
                    return cookie.name() + "=" + cookie.value();
                }
            }
            for (Cookie cookie : cookies) {
                if ("SID".equals(cookie.name())) {
                    return cookie.name() + "=" + cookie.value();
                }
            }
            // Older servers can use a configured cookie name. Only accept an unambiguous legacy login.
            if ("Ok.".equals(responseBody.trim()) && cookies.size() == 1) {
                Cookie cookie = cookies.get(0);
                return cookie.name() + "=" + cookie.value();
            }

            throw new QBittorrentApiException(
                    "Login succeeded but no qBittorrent session cookie was received", response.code(), responseBody);
        } catch (IOException e) {
            throw new QBittorrentApiException("Failed to login to qBittorrent", e);
        }
    }

    /**
     * Logout from qBittorrent (invalidate session).
     * Optional - called automatically on JVM shutdown if needed.
     */
    public synchronized void logout() {
        if (sessionCookie == null) {
            return;
        }

        log.debug("Logging out from qBittorrent");

        HttpUrl url = baseUrl.newBuilder().addPathSegments("api/v2/auth/logout").build();

        Request request = new Request.Builder()
                .url(url)
                .post(RequestBody.create("", null))
                .header("Cookie", sessionCookie)
                .header("Referer", baseUrl.toString())
                .build();

        try (Response response = httpClient.newCall(request).execute()) {
            if (response.isSuccessful()) {
                log.debug("Successfully logged out from qBittorrent");
                sessionCookie = null;
            }
        } catch (IOException e) {
            log.warn("Failed to logout from qBittorrent", e);
        }
    }

    /**
     * Ensure we have a valid session cookie, login if needed.
     */
    private synchronized String getSessionCookie(String rejectedCookie) {
        if (sessionCookie == null || Objects.equals(sessionCookie, rejectedCookie)) {
            sessionCookie = null;
            sessionCookie = login();
            log.debug("Successfully logged in to qBittorrent");
        }
        return sessionCookie;
    }

    // ==================== TORRENT MANAGEMENT ====================

    /**
     * Get list of all torrents.
     * Idempotent operation - safe to call multiple times.
     *
     * @return list of all torrents
     */
    public List<QBittorrentInfo> getTorrents() {
        log.debug("Fetching all torrents");
        Type type = Types.newParameterizedType(List.class, QBittorrentInfo.class);
        return get("/api/v2/torrents/info", Map.of(), type);
    }

    /**
     * Get list of torrents with optional filters.
     * Idempotent operation - safe to call multiple times.
     *
     * @param filter Filter by state (all, downloading, seeding, completed, stopped, active, inactive, running, stalled, errored)
     * @param category Filter by category
     * @param tag Filter by tag
     * @return list of filtered torrents
     */
    public List<QBittorrentInfo> getTorrents(String filter, String category, String tag) {
        log.debug("Fetching torrents with filter: {}, category: {}, tag: {}", filter, category, tag);

        HttpUrl.Builder urlBuilder = baseUrl.newBuilder().addPathSegments("api/v2/torrents/info");

        if (filter != null && !filter.isEmpty()) {
            urlBuilder.addQueryParameter("filter", filter);
        }
        if (category != null && !category.isEmpty()) {
            urlBuilder.addQueryParameter("category", category);
        }
        if (tag != null && !tag.isEmpty()) {
            urlBuilder.addQueryParameter("tag", tag);
        }

        Type type = Types.newParameterizedType(List.class, QBittorrentInfo.class);
        return get(urlBuilder.build(), type);
    }

    /**
     * Get generic properties of a torrent.
     *
     * @param hash Torrent hash
     * @return torrent properties
     */
    public QBittorrentProperties getTorrentProperties(String hash) {
        log.debug("Fetching properties for torrent: {}", hash);
        return get("/api/v2/torrents/properties", Map.of("hash", hash), QBittorrentProperties.class);
    }

    /**
     * Get files of a torrent.
     *
     * @param hash Torrent hash
     * @return list of torrent files
     */
    public List<QBittorrentFile> getTorrentFiles(String hash) {
        log.debug("Fetching files for torrent: {}", hash);
        Type type = Types.newParameterizedType(List.class, QBittorrentFile.class);
        return get("/api/v2/torrents/files", Map.of("hash", hash), type);
    }

    /**
     * Pause one or more torrents.
     * Idempotent operation - pausing an already paused torrent is safe.
     *
     * @param hashes Collection of torrent hashes, or a singleton with "all" for all torrents
     */
    public void pauseTorrents(Collection<String> hashes) {
        String hashesParam = joinHashes(hashes);
        log.debug("Pausing torrents: {}", hashesParam);
        postTorrentAction("stop", "pause", hashesParam);
    }

    /**
     * Resume one or more torrents.
     * Idempotent operation - resuming an already active torrent is safe.
     *
     * @param hashes Collection of torrent hashes, or a singleton with "all" for all torrents
     */
    public void resumeTorrents(Collection<String> hashes) {
        String hashesParam = joinHashes(hashes);
        log.debug("Resuming torrents: {}", hashesParam);
        postTorrentAction("start", "resume", hashesParam);
    }

    private void postTorrentAction(String action, String legacyAction, String hashes) {
        Map<String, String> params = Map.of("hashes", hashes);
        try {
            post("/api/v2/torrents/" + action, params);
        } catch (QBittorrentApiException e) {
            // qBittorrent 4.x has only the legacy endpoint.
            if (!Integer.valueOf(404).equals(e.getStatusCode())) {
                throw e;
            }
            post("/api/v2/torrents/" + legacyAction, params);
        }
    }

    /**
     * Delete one or more torrents.
     * NOT idempotent - calling on already deleted torrent may fail.
     *
     * @param hashes Collection of torrent hashes, or a singleton with "all" for all torrents
     * @param deleteFiles If true, delete downloaded data as well
     */
    public void deleteTorrents(Collection<String> hashes, boolean deleteFiles) {
        String hashesParam = joinHashes(hashes);
        log.debug("Deleting torrents: {} (deleteFiles: {})", hashesParam, deleteFiles);
        post("/api/v2/torrents/delete", Map.of("hashes", hashesParam, "deleteFiles", String.valueOf(deleteFiles)));
    }

    /**
     * Recheck one or more torrents.
     *
     * @param hashes Collection of torrent hashes, or a singleton with "all" for all torrents
     */
    public void recheckTorrents(Collection<String> hashes) {
        String hashesParam = joinHashes(hashes);
        log.debug("Rechecking torrents: {}", hashesParam);
        post("/api/v2/torrents/recheck", Map.of("hashes", hashesParam));
    }

    /**
     * Reannounce one or more torrents.
     *
     * @param hashes Collection of torrent hashes, or a singleton with "all" for all torrents
     */
    public void reannounceTorrents(Collection<String> hashes) {
        String hashesParam = joinHashes(hashes);
        log.debug("Reannouncing torrents: {}", hashesParam);
        post("/api/v2/torrents/reannounce", Map.of("hashes", hashesParam));
    }

    /**
     * Set one or more torrents to maximum priority (top of queue).
     * Idempotent operation - setting already top-priority torrent is safe.
     * Requires queueing to be enabled.
     *
     * @param hashes Collection of torrent hashes, or a singleton with "all" for all torrents
     */
    public void setTopPriority(Collection<String> hashes) {
        String hashesParam = joinHashes(hashes);
        log.debug("Setting top priority for torrents: {}", hashesParam);
        post("/api/v2/torrents/topPrio", Map.of("hashes", hashesParam));
    }

    /**
     * Set one or more torrents to minimum priority (bottom of queue).
     * Idempotent operation - setting already bottom-priority torrent is safe.
     * Requires queueing to be enabled.
     *
     * @param hashes Collection of torrent hashes, or a singleton with "all" for all torrents
     */
    public void setBottomPriority(Collection<String> hashes) {
        String hashesParam = joinHashes(hashes);
        log.debug("Setting bottom priority for torrents: {}", hashesParam);
        post("/api/v2/torrents/bottomPrio", Map.of("hashes", hashesParam));
    }

    /**
     * Increase priority of one or more torrents.
     * Idempotent operation - safe to call multiple times.
     * Requires queueing to be enabled.
     *
     * @param hashes Collection of torrent hashes, or a singleton with "all" for all torrents
     */
    public void increasePriority(Collection<String> hashes) {
        String hashesParam = joinHashes(hashes);
        log.debug("Increasing priority for torrents: {}", hashesParam);
        post("/api/v2/torrents/increasePrio", Map.of("hashes", hashesParam));
    }

    /**
     * Decrease priority of one or more torrents.
     * Idempotent operation - safe to call multiple times.
     * Requires queueing to be enabled.
     *
     * @param hashes Collection of torrent hashes, or a singleton with "all" for all torrents
     */
    public void decreasePriority(Collection<String> hashes) {
        String hashesParam = joinHashes(hashes);
        log.debug("Decreasing priority for torrents: {}", hashesParam);
        post("/api/v2/torrents/decreasePrio", Map.of("hashes", hashesParam));
    }

    // ==================== CATEGORIES ====================

    /**
     * Get all categories.
     *
     * @return map of category name to category info
     */
    public Map<String, Object> getAllCategories() {
        log.debug("Fetching all categories");
        Type type = Types.newParameterizedType(Map.class, String.class, Object.class);
        return get("/api/v2/torrents/categories", Map.of(), type);
    }

    /**
     * Set torrent category.
     * Idempotent operation - safe to set same category multiple times.
     *
     * @param hashes Collection of torrent hashes, or a singleton with "all" for all torrents
     * @param category Category name
     */
    public void setTorrentCategory(Collection<String> hashes, String category) {
        String hashesParam = joinHashes(hashes);
        log.debug("Setting category {} for torrents: {}", category, hashesParam);
        post(
                "/api/v2/torrents/setCategory",
                Map.of(
                        "hashes", hashesParam,
                        "category", category));
    }

    // ==================== TAGS ====================

    /**
     * Get all tags.
     *
     * @return list of all tags
     */
    public List<String> getAllTags() {
        log.debug("Fetching all tags");
        Type type = Types.newParameterizedType(List.class, String.class);
        return get("/api/v2/torrents/tags", Map.of(), type);
    }

    /**
     * Add tags to torrents.
     * Idempotent operation - adding existing tags is safe.
     *
     * @param hashes Collection of torrent hashes, or a singleton with "all" for all torrents
     * @param tags Collection of tags
     */
    public void addTorrentTags(Collection<String> hashes, Collection<String> tags) {
        String hashesParam = joinHashes(hashes);
        String tagsParam = joinTags(tags);
        log.debug("Adding tags {} to torrents: {}", tagsParam, hashesParam);
        post(
                "/api/v2/torrents/addTags",
                Map.of(
                        "hashes", hashesParam,
                        "tags", tagsParam));
    }

    /**
     * Remove tags from torrents.
     * Idempotent operation - removing non-existent tags is safe.
     *
     * @param hashes Collection of torrent hashes, or a singleton with "all" for all torrents
     * @param tags Collection of tags
     */
    public void removeTorrentTags(Collection<String> hashes, Collection<String> tags) {
        String hashesParam = joinHashes(hashes);
        String tagsParam = joinTags(tags);
        log.debug("Removing tags {} from torrents: {}", tagsParam, hashesParam);
        post(
                "/api/v2/torrents/removeTags",
                Map.of(
                        "hashes", hashesParam,
                        "tags", tagsParam));
    }

    /**
     * Create new tags.
     * Idempotent operation - creating existing tags is safe.
     *
     * @param tags Collection of tags
     */
    public void createTags(Collection<String> tags) {
        String tagsParam = joinTags(tags);
        log.debug("Creating tags: {}", tagsParam);
        post("/api/v2/torrents/createTags", Map.of("tags", tagsParam));
    }

    /**
     * Delete tags.
     *
     * @param tags Collection of tags
     */
    public void deleteTags(Collection<String> tags) {
        String tagsParam = joinTags(tags);
        log.debug("Deleting tags: {}", tagsParam);
        post("/api/v2/torrents/deleteTags", Map.of("tags", tagsParam));
    }
    /**
     * Join torrent hashes with | as required by qBittorrent API.
     */
    private String joinHashes(Collection<String> hashes) {
        if (hashes == null || hashes.isEmpty()) {
            throw new IllegalArgumentException("hashes collection must not be null or empty");
        }
        // If "all" is present, use it directly
        if (hashes.size() == 1 && "all".equals(hashes.iterator().next())) {
            return "all";
        }
        return String.join("|", hashes);
    }

    /**
     * Join tags with , as required by qBittorrent API.
     */
    private String joinTags(Collection<String> tags) {
        if (tags == null || tags.isEmpty()) {
            throw new IllegalArgumentException("tags collection must not be null or empty");
        }
        return String.join(",", tags);
    }

    // ==================== HTTP HELPERS ====================

    /**
     * Execute GET request with path and query parameters.
     */
    private <T> T get(String path, Map<String, String> params, Type responseType) {
        HttpUrl.Builder urlBuilder = baseUrl.newBuilder().addPathSegments(path.replaceFirst("^/", ""));
        params.forEach(urlBuilder::addQueryParameter);
        return get(urlBuilder.build(), responseType);
    }

    /**
     * Execute GET request with full URL.
     */
    private <T> T get(HttpUrl url, Type responseType) {
        Request request = new Request.Builder().url(url).get().build();
        log.debug("GET {}", url);

        try (Response response = executeAuthenticated(request)) {
            return handleResponse(response, responseType);
        } catch (IOException e) {
            throw new QBittorrentApiException("GET request failed: " + url, e);
        }
    }

    /**
     * Execute POST request with form parameters.
     */
    private void post(String path, Map<String, String> params) {
        HttpUrl url = baseUrl.newBuilder()
                .addPathSegments(path.replaceFirst("^/", ""))
                .build();

        FormBody.Builder formBuilder = new FormBody.Builder();
        params.forEach(formBuilder::add);

        Request request =
                new Request.Builder().url(url).post(formBuilder.build()).build();
        log.debug("POST {} with params: {}", url, params);

        try (Response response = executeAuthenticated(request)) {
            if (!response.isSuccessful()) {
                String errorBody = response.body() != null ? response.body().string() : "";
                throw new QBittorrentApiException(
                        "POST request failed with HTTP " + response.code() + ": " + url, response.code(), errorBody);
            }
        } catch (IOException e) {
            throw new QBittorrentApiException("POST request failed: " + url, e);
        }
    }

    private Response executeAuthenticated(Request request) throws IOException {
        String cookie = getSessionCookie(null);
        Request.Builder requestBuilder = request.newBuilder().header("Referer", baseUrl.toString());
        Response response = httpClient
                .newCall(requestBuilder.header("Cookie", cookie).build())
                .execute();
        if (response.code() != 403 && response.code() != 401) {
            return response;
        }

        response.close();
        log.debug("Authentication failed, re-authenticating");
        String refreshedCookie = getSessionCookie(cookie);
        return httpClient
                .newCall(requestBuilder.header("Cookie", refreshedCookie).build())
                .execute();
    }

    /**
     * Handle HTTP response and deserialize JSON.
     */
    private <T> T handleResponse(Response response, Type responseType) throws IOException {
        if (!response.isSuccessful()) {
            String errorBody = response.body() != null ? response.body().string() : "";
            throw new QBittorrentApiException(
                    "Request failed with HTTP " + response.code(), response.code(), errorBody);
        }

        if (response.body() == null) {
            throw new QBittorrentApiException("Response body is null", response.code(), "");
        }

        String responseBody = response.body().string();
        log.debug("Response: {}", responseBody);

        try {
            JsonAdapter<T> adapter = (JsonAdapter<T>) moshi.adapter(responseType);
            return adapter.fromJson(responseBody);
        } catch (IOException e) {
            log.error("Failed to parse qBittorrent response", e);
            throw new QBittorrentClientException("Failed to parse qBittorrent response", e);
        }
    }
}
