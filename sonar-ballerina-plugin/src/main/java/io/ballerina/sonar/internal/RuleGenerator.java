/*
 * Copyright (c) 2025, WSO2 LLC. (https://www.wso2.com).
 *
 * WSO2 LLC. licenses this file to you under the Apache License,
 * Version 2.0 (the "License"); you may not use this file except
 * in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */

package io.ballerina.sonar.internal;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import io.ballerina.sonar.SonarBallerinaException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.sonar.api.config.Configuration;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.net.Authenticator;
import java.net.InetSocketAddress;
import java.net.PasswordAuthentication;
import java.net.ProxySelector;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

/**
 * Loads the rules of the Ballerina rule repository from the platform-neutral rule-info.json.
 * <p>
 * The file is read from the local path set by the {@value #RULE_INFO_FILE_PROPERTY} server property, for servers
 * without internet access, and otherwise fetched from the Ballerina Central rule-info API bundled at build time. The
 * request asks for every rule up to the distribution and scan tool versions set by the
 * {@value #DISTRIBUTION_PROPERTY} and {@value #SCAN_TOOL_VERSION_PROPERTY} server properties, both {@value #LATEST}
 * by default, including deprecated and removed rules. When the file cannot be loaded, the rules are loaded from the
 * copy cached by the last successful fetch of the same request, and failing that, from the snapshot bundled with the
 * plugin.
 */
public final class RuleGenerator {

    public static final String RULE_INFO_FILE_PROPERTY = "sonar.ballerina.ruleInfoFile";
    public static final String DISTRIBUTION_PROPERTY = "sonar.ballerina.distribution";
    public static final String SCAN_TOOL_VERSION_PROPERTY = "sonar.ballerina.scanToolVersion";
    static final String LATEST = "latest";

    static final String HTTPS_PROXY_HOST_PROPERTY = "https.proxyHost";
    static final String HTTPS_PROXY_PORT_PROPERTY = "https.proxyPort";
    static final String HTTP_PROXY_HOST_PROPERTY = "http.proxyHost";
    static final String HTTP_PROXY_PORT_PROPERTY = "http.proxyPort";
    static final String PROXY_USER_PROPERTY = "http.proxyUser";
    static final String PROXY_PASSWORD_PROPERTY = "http.proxyPassword";

    // The last fetched rule-info.json, with the request URI and ETag it was fetched with
    static final String CACHE_FILE = "rule-info-v1.json";
    // The cache files written by earlier plugin versions, in formats this version does not read
    static final List<String> LEGACY_CACHE_FILES = List.of("rule-cache.json", "rule-info.json");

    private static final Logger LOGGER = LoggerFactory.getLogger(RuleGenerator.class);

    private static final String RULE_INFO_SOURCE_PATH = "/rule-info/source.properties";
    private static final String BUNDLED_RULE_INFO_PATH = "/rule-info/rule-info.json";
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration FETCH_TIMEOUT = Duration.ofSeconds(30);
    private static final int MAX_RULE_INFO_BYTES = 10 * 1024 * 1024;
    // Gson escapes U+2028 and U+2029, which can double the size of a rule-info.json in the cache
    private static final int MAX_CACHE_BYTES = 2 * MAX_RULE_INFO_BYTES + 64 * 1024;
    private static final int DEFAULT_HTTPS_PROXY_PORT = 443;
    private static final int DEFAULT_HTTP_PROXY_PORT = 80;
    private static final Path DEFAULT_CACHE_DIR = Paths.get(System.getProperty("user.home"), ".sonar-ballerina");
    private static final RuleGenerator INSTANCE = new RuleGenerator();

    private List<RuleMetadata> rules;
    private Runnable pendingCacheWrite = () -> { };
    // The deadline of a whole request, including its body; changed only by tests
    Duration fetchTimeout = FETCH_TIMEOUT;

    private RuleGenerator() {
    }

    public static RuleGenerator getInstance() {
        return INSTANCE;
    }

    /**
     * Loads the rules once, and returns the same rules on later calls.
     *
     * @param configuration the server configuration, which sets the local rule-info.json, the requested versions
     *                      and the proxy
     * @return the rules of the Ballerina rule repository
     * @throws SonarBallerinaException if the rules cannot be loaded from any source
     */
    public synchronized List<RuleMetadata> loadRules(Configuration configuration) throws SonarBallerinaException {
        if (rules == null) {
            Optional<String> ruleInfoFile = configuration.get(RULE_INFO_FILE_PROPERTY)
                    .map(String::strip)
                    .filter(path -> !path.isEmpty());
            URI ruleInfoUri = getRuleInfoUri(configuration.get(DISTRIBUTION_PROPERTY),
                    configuration.get(SCAN_TOOL_VERSION_PROPERTY));
            rules = List.copyOf(loadRules(ruleInfoFile, ruleInfoUri, newHttpClient(configuration),
                    DEFAULT_CACHE_DIR));
        }
        return List.copyOf(rules);
    }

    /**
     * Returns the keys of the rules in the snapshot of rule-info.json bundled with the plugin. The sensor runs on the
     * analysis machine, which does not see the rules the server fetched, so it uses these to tell a rule of the
     * repository from one that the server does not have.
     *
     * @return the rule keys, or an empty set when the snapshot cannot be read
     */
    public static Set<String> bundledRuleKeys() {
        try {
            return RuleInfoParser.parse(readBundledResource(BUNDLED_RULE_INFO_PATH)).stream()
                    .map(RuleMetadata::id)
                    .collect(Collectors.toUnmodifiableSet());
        } catch (SonarBallerinaException e) {
            LOGGER.warn("Failed to read the bundled Ballerina rules: {}", describe(e));
            return Set.of();
        }
    }

    /**
     * Caches the fetched rule-info.json. Call it only after SonarQube has registered the rules, so that a file it
     * rejects never replaces a good cache.
     */
    public synchronized void cacheFetchedRules() {
        pendingCacheWrite.run();
        pendingCacheWrite = () -> { };
    }

    synchronized List<RuleMetadata> loadRules(Optional<String> ruleInfoFile, URI ruleInfoUri, HttpClient httpClient,
                                              Path cacheDir) throws SonarBallerinaException {
        pendingCacheWrite = () -> { };
        Cache cache = new Cache(cacheDir.resolve(CACHE_FILE), ruleInfoUri);
        String failedSource;
        if (ruleInfoFile.isPresent()) {
            failedSource = ruleInfoFile.get();
            try {
                List<RuleMetadata> fileRules = RuleInfoParser.parse(readRuleInfoFile(ruleInfoFile.get()));
                LOGGER.info("Loaded {} Ballerina rules from {}, set by {}", fileRules.size(), ruleInfoFile.get(),
                        RULE_INFO_FILE_PROPERTY);
                return fileRules;
            } catch (SonarBallerinaException e) {
                LOGGER.warn("Failed to load the Ballerina rules from {}, set by {}: {}", ruleInfoFile.get(),
                        RULE_INFO_FILE_PROPERTY, describe(e));
            }
        } else {
            failedSource = ruleInfoUri.toString();
            Optional<List<RuleMetadata>> fetchedRules = fetchRules(httpClient, cache);
            if (fetchedRules.isPresent()) {
                return fetchedRules.get();
            }
        }

        Optional<List<RuleMetadata>> cachedRules = cache.load();
        if (cachedRules.isPresent()) {
            LOGGER.warn("Loaded {} Ballerina rules from the copy cached at {} by the last successful fetch",
                    cachedRules.get().size(), cache.file());
            return cachedRules.get();
        }

        List<RuleMetadata> bundledRules = RuleInfoParser.parse(readBundledResource(BUNDLED_RULE_INFO_PATH));
        LOGGER.warn("Failed to load rule-info.json from {}. Loaded {} Ballerina rules from the snapshot bundled with "
                + "the plugin, which may be outdated", failedSource, bundledRules.size());
        return bundledRules;
    }

    private Optional<List<RuleMetadata>> fetchRules(HttpClient httpClient, Cache cache) {
        boolean interrupted = false;
        try {
            Optional<String> cachedEtag = cache.etag();
            Response response = send(httpClient, cache.uri(), cachedEtag);
            if (response.statusCode() == 304 && cachedEtag.isPresent()) {
                Optional<List<RuleMetadata>> cachedRules = cache.load();
                if (cachedRules.isPresent()) {
                    LOGGER.info("Loaded {} Ballerina rules from the copy cached at {}, which is unchanged at {}",
                            cachedRules.get().size(), cache.file(), cache.uri());
                    return cachedRules;
                }
                response = send(httpClient, cache.uri(), Optional.empty());
            }
            if (response.statusCode() != 200) {
                throw new SonarBallerinaException("Unexpected status code " + response.statusCode());
            }
            String ruleInfo = response.body();
            List<RuleMetadata> fetchedRules = RuleInfoParser.parse(ruleInfo);
            Optional<String> etag = response.etag();
            pendingCacheWrite = () -> cache.save(ruleInfo, etag);
            LOGGER.info("Loaded {} Ballerina rules from {}", fetchedRules.size(), cache.uri());
            return Optional.of(fetchedRules);
        } catch (SonarBallerinaException e) {
            LOGGER.warn("Failed to load the Ballerina rules from {}: {}", cache.uri(), describe(e));
            // A set interrupt flag fails later reads at once, so clear it until the rules are loaded
            interrupted = Thread.interrupted();
            return Optional.empty();
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private Response send(HttpClient httpClient, URI ruleInfoUri, Optional<String> etag)
            throws SonarBallerinaException {
        HttpRequest.Builder request = HttpRequest.newBuilder()
                .GET()
                .uri(ruleInfoUri)
                .timeout(fetchTimeout)
                .header("Accept", "application/json");
        etag.ifPresent(value -> request.header("If-None-Match", value));
        // The request timeout ends at the response headers, so the body is read under a deadline of its own
        CompletableFuture<HttpResponse<byte[]>> response = httpClient.sendAsync(request.build(),
                info -> info.statusCode() == 200 ? new LimitedBodySubscriber(MAX_RULE_INFO_BYTES)
                        : HttpResponse.BodySubscribers.replacing(new byte[0]));
        try {
            HttpResponse<byte[]> result = response.get(fetchTimeout.toMillis(), TimeUnit.MILLISECONDS);
            if (result.statusCode() != 200) {
                return new Response(result.statusCode(), "", Optional.empty());
            }
            return new Response(200, new String(result.body(), StandardCharsets.UTF_8),
                    result.headers().firstValue("ETag"));
        } catch (InterruptedException e) {
            response.cancel(true);
            Thread.currentThread().interrupt();
            throw new SonarBallerinaException("Interrupted while fetching rule-info.json", e);
        } catch (TimeoutException e) {
            response.cancel(true);
            throw new SonarBallerinaException("Timed out after " + fetchTimeout.toSeconds()
                    + " seconds while fetching rule-info.json", e);
        } catch (ExecutionException e) {
            throw new SonarBallerinaException("Failed to fetch rule-info.json", e.getCause());
        }
    }

    private static String readRuleInfoFile(String file) throws SonarBallerinaException {
        try {
            return readBounded(Paths.get(file), MAX_RULE_INFO_BYTES);
        } catch (IOException | InvalidPathException e) {
            throw new SonarBallerinaException("Failed to read the file", e);
        }
    }

    private static String readBounded(Path path, int maxBytes) throws IOException, SonarBallerinaException {
        try (InputStream in = Files.newInputStream(path)) {
            byte[] bytes = in.readNBytes(maxBytes + 1);
            if (bytes.length > maxBytes) {
                throw new SonarBallerinaException("The file is larger than " + maxBytes + " bytes");
            }
            return new String(bytes, StandardCharsets.UTF_8);
        }
    }

    private static void deleteLegacyCache(Path legacyCachePath) {
        try {
            Files.deleteIfExists(legacyCachePath);
        } catch (IOException e) {
            LOGGER.debug("Failed to delete the legacy rule cache at {}: {}", legacyCachePath, e.getMessage());
        }
    }

    /**
     * Returns the URL of the rule-info API with the requested versions. A blank version counts as not set.
     */
    static URI getRuleInfoUri(Optional<String> distribution, Optional<String> scanToolVersion) {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("distribution", orLatest(distribution));
        params.put("scanToolVersion", orLatest(scanToolVersion));
        params.put("view", "all");
        String query = params.entrySet().stream()
                .map(param -> encode(param.getKey()) + "=" + encode(param.getValue()))
                .collect(Collectors.joining("&"));
        return URI.create(getBundledRuleInfoUrl() + "?" + query);
    }

    private static String orLatest(Optional<String> version) {
        return version.map(String::strip).filter(v -> !v.isEmpty()).orElse(LATEST);
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String getBundledRuleInfoUrl() {
        Properties source = new Properties();
        try {
            source.load(new StringReader(readBundledResource(RULE_INFO_SOURCE_PATH)));
        } catch (SonarBallerinaException | IOException e) {
            throw new IllegalStateException("Failed to read the source of rule-info.json from "
                    + RULE_INFO_SOURCE_PATH, e);
        }
        String url = source.getProperty("url");
        if (url == null || url.isBlank()) {
            throw new IllegalStateException("Failed to find 'url' in " + RULE_INFO_SOURCE_PATH);
        }
        return url.strip();
    }

    /**
     * Creates the HTTP client for the rule-info API, with the proxy of the SonarQube server when one is set in
     * sonar.properties, and the JVM's default proxy otherwise.
     */
    static HttpClient newHttpClient(Configuration configuration) {
        HttpClient.Builder builder = HttpClient.newBuilder()
                .connectTimeout(CONNECT_TIMEOUT)
                .followRedirects(HttpClient.Redirect.NORMAL);
        getProxyAddress(configuration).map(ProxySelector::of).ifPresent(builder::proxy);
        Optional<String> user = configuration.get(PROXY_USER_PROPERTY).filter(u -> !u.isBlank());
        if (user.isPresent()) {
            char[] password = configuration.get(PROXY_PASSWORD_PROPERTY).orElse("").toCharArray();
            builder.authenticator(new ProxyAuthenticator(user.get(), password));
        }
        return builder.build();
    }

    static Optional<InetSocketAddress> getProxyAddress(Configuration configuration) {
        Optional<String> httpsHost = configuration.get(HTTPS_PROXY_HOST_PROPERTY).filter(h -> !h.isBlank());
        if (httpsHost.isPresent()) {
            return Optional.of(InetSocketAddress.createUnresolved(httpsHost.get().strip(),
                    getPort(configuration, HTTPS_PROXY_PORT_PROPERTY, DEFAULT_HTTPS_PROXY_PORT)));
        }
        return configuration.get(HTTP_PROXY_HOST_PROPERTY)
                .filter(h -> !h.isBlank())
                .map(host -> InetSocketAddress.createUnresolved(host.strip(),
                        getPort(configuration, HTTP_PROXY_PORT_PROPERTY, DEFAULT_HTTP_PROXY_PORT)));
    }

    private static int getPort(Configuration configuration, String property, int defaultPort) {
        Optional<String> port = configuration.get(property).map(String::strip).filter(p -> !p.isEmpty());
        if (port.isEmpty()) {
            return defaultPort;
        }
        try {
            int parsed = Integer.parseInt(port.get());
            if (parsed > 0 && parsed <= 65_535) {
                return parsed;
            }
        } catch (NumberFormatException ignore) {
        }
        LOGGER.warn("Ignoring the invalid {} '{}' and using {}", property, port.get(), defaultPort);
        return defaultPort;
    }

    static String readBundledResource(String path) throws SonarBallerinaException {
        try (InputStream in = RuleGenerator.class.getResourceAsStream(path)) {
            if (in == null) {
                throw new SonarBallerinaException("Failed to find the bundled resource at " + path);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new SonarBallerinaException("Failed to read the bundled resource at " + path, e);
        }
    }

    private static String describe(Exception e) {
        Throwable cause = e.getCause();
        return cause == null || cause.getMessage() == null ? e.getMessage() : e.getMessage() + ": " + cause;
    }

    private record Response(int statusCode, String body, Optional<String> etag) {
    }

    /**
     * The copy of rule-info.json cached by the last successful fetch, which is used only for the request URI it was
     * fetched from, since another request may resolve other rules under the same ETag. The file holds the URI, the
     * ETag and the rules together, and is replaced in one move, so that a failed write keeps the previous copy.
     *
     * @param file the cache file
     * @param uri  the request URI
     */
    private record Cache(Path file, URI uri) {

        private static final String URI_KEY = "uri";
        private static final String ETAG_KEY = "etag";
        private static final String RULE_INFO_KEY = "ruleInfo";

        Optional<String> etag() {
            return read().map(cache -> cache.get(ETAG_KEY))
                    .filter(JsonElement::isJsonPrimitive)
                    .map(JsonElement::getAsString)
                    .filter(etag -> !etag.isBlank())
                    .filter(Cache::isValidHeaderValue);
        }

        // HttpRequest.Builder rejects a header value with a control character, before any fallback can run
        private static boolean isValidHeaderValue(String value) {
            return value.chars().allMatch(c -> c == '\t' || (c >= 0x20 && c != 0x7f));
        }

        Optional<List<RuleMetadata>> load() {
            Optional<JsonObject> cache = read();
            if (cache.isEmpty()) {
                return Optional.empty();
            }
            try {
                return Optional.of(RuleInfoParser.parse(cache.get().get(RULE_INFO_KEY)));
            } catch (SonarBallerinaException e) {
                LOGGER.warn("Failed to load the Ballerina rules cached at {}: {}", file, describe(e));
                return Optional.empty();
            }
        }

        /**
         * Returns the cache if it was fetched from the request URI.
         */
        private Optional<JsonObject> read() {
            if (!Files.exists(file)) {
                return Optional.empty();
            }
            JsonElement cache;
            try {
                cache = JsonParser.parseString(readBounded(file, MAX_CACHE_BYTES));
            } catch (IOException | SonarBallerinaException | JsonParseException e) {
                LOGGER.warn("Failed to read the Ballerina rules cached at {}: {}", file, e.getMessage());
                return Optional.empty();
            }
            JsonElement cachedUri = cache.isJsonObject() ? cache.getAsJsonObject().get(URI_KEY) : null;
            if (cachedUri == null || !cachedUri.isJsonPrimitive() || !uri.toString().equals(cachedUri.getAsString())) {
                LOGGER.debug("Ignoring the rules cached at {}, which were fetched for another request", file);
                return Optional.empty();
            }
            return Optional.of(cache.getAsJsonObject());
        }

        void save(String content, Optional<String> etag) {
            Path cacheDir = file.toAbsolutePath().getParent();
            if (cacheDir == null) {
                LOGGER.warn("Failed to cache the Ballerina rules at {}, which has no parent directory", file);
                return;
            }
            JsonObject cache = new JsonObject();
            cache.addProperty(URI_KEY, uri.toString());
            etag.ifPresent(value -> cache.addProperty(ETAG_KEY, value));
            cache.add(RULE_INFO_KEY, JsonParser.parseString(content));
            Path staged = null;
            try {
                Files.createDirectories(cacheDir);
                staged = Files.createTempFile(cacheDir, CACHE_FILE, ".tmp");
                byte[] serialized = cache.toString().getBytes(StandardCharsets.UTF_8);
                if (serialized.length > MAX_CACHE_BYTES) {
                    LOGGER.warn("Keeping the previous cache at {}, since the fetched rules exceed {} bytes when cached",
                            file, MAX_CACHE_BYTES);
                    return;
                }
                Files.write(staged, serialized);
                try {
                    Files.move(staged, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(staged, file, StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (IOException e) {
                LOGGER.warn("Failed to cache the Ballerina rules at {}: {}", file, e.getMessage());
                return;
            } finally {
                deleteQuietly(staged);
            }
            LEGACY_CACHE_FILES.forEach(legacyFile -> deleteLegacyCache(cacheDir.resolve(legacyFile)));
        }

        private static void deleteQuietly(Path path) {
            if (path == null) {
                return;
            }
            try {
                Files.deleteIfExists(path);
            } catch (IOException e) {
                LOGGER.debug("Failed to delete {}: {}", path, e.getMessage());
            }
        }
    }

    /**
     * Collects a response body of up to a limit, and fails once the body exceeds it, without reading the rest.
     */
    private static final class LimitedBodySubscriber implements HttpResponse.BodySubscriber<byte[]> {

        private final int maxBytes;
        private final CompletableFuture<byte[]> body = new CompletableFuture<>();
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        private Flow.Subscription subscription;

        private LimitedBodySubscriber(int maxBytes) {
            this.maxBytes = maxBytes;
        }

        @Override
        public CompletionStage<byte[]> getBody() {
            return body;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(List<ByteBuffer> items) {
            if (body.isDone()) {
                return;
            }
            for (ByteBuffer item : items) {
                if (buffer.size() + item.remaining() > maxBytes) {
                    if (subscription != null) {
                        subscription.cancel();
                    }
                    body.completeExceptionally(new IOException("rule-info.json is larger than " + maxBytes
                            + " bytes"));
                    return;
                }
                byte[] bytes = new byte[item.remaining()];
                item.get(bytes);
                buffer.write(bytes, 0, bytes.length);
            }
        }

        @Override
        public void onError(Throwable throwable) {
            body.completeExceptionally(throwable);
        }

        @Override
        public void onComplete() {
            body.complete(buffer.toByteArray());
        }
    }

    /**
     * Answers only the proxy's authentication challenges, so that the proxy credentials are never sent to the
     * rule-info API.
     */
    private static final class ProxyAuthenticator extends Authenticator {

        private final String user;
        private final char[] password;

        private ProxyAuthenticator(String user, char[] password) {
            this.user = user;
            this.password = password.clone();
        }

        @Override
        protected PasswordAuthentication getPasswordAuthentication() {
            if (getRequestorType() != RequestorType.PROXY) {
                return null;
            }
            return new PasswordAuthentication(user, password.clone());
        }
    }
}
