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

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import io.ballerina.sonar.SonarBallerinaException;
import org.sonar.api.config.Configuration;
import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static io.ballerina.sonar.internal.RuleInfoParserTest.ruleInfo;

public class RuleGeneratorTest {

    private static final String CENTRAL_RULE_INFO = ruleInfo("{\"key\": \"ballerina:1\", \"name\": \"Central\"}");
    private static final String FILE_RULE_INFO = ruleInfo("{\"key\": \"ballerina:1\", \"name\": \"File\"}");
    private static final String SCHEMA_2_RULE_INFO = CENTRAL_RULE_INFO.replace("\"1.0\"", "\"2.0\"")
            .replace("Central", "Schema 2");
    private static final String ETAG = "\"v1\"";

    private final Map<String, String> receivedQueries = new ConcurrentHashMap<>();
    private final Map<String, String> receivedEtags = new ConcurrentHashMap<>();
    private volatile int flakyStatus;
    private volatile String flakyBody;
    private final AtomicInteger etagRequests = new AtomicInteger();
    private final HttpClient httpClient = HttpClient.newHttpClient();
    private HttpServer server;
    private ExecutorService executor;
    private Path cacheDir;

    @BeforeMethod
    void setUp() throws IOException {
        receivedQueries.clear();
        receivedEtags.clear();
        etagRequests.set(0);
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        serve("/central", 200, CENTRAL_RULE_INFO);
        serve("/missing", 404, "Not Found");
        serve("/invalid", 200, "<html></html>");
        serve("/legacy", 200, "[{\"title\": \"Legacy\", \"sqKey\": \"ballerina:1\"}]");
        server.createContext("/etag", exchange -> {
            String ifNoneMatch = exchange.getRequestHeaders().getFirst("If-None-Match");
            receivedEtags.put("/etag", Objects.toString(ifNoneMatch, ""));
            etagRequests.incrementAndGet();
            if (ETAG.equals(ifNoneMatch)) {
                exchange.sendResponseHeaders(304, -1);
                exchange.close();
                return;
            }
            byte[] bytes = CENTRAL_RULE_INFO.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("ETag", ETAG);
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        flakyStatus = 200;
        flakyBody = CENTRAL_RULE_INFO;
        server.createContext("/flaky", exchange -> {
            byte[] bytes = flakyStatus == 200 ? flakyBody.getBytes(StandardCharsets.UTF_8) : new byte[0];
            exchange.sendResponseHeaders(flakyStatus, bytes.length == 0 ? -1 : bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.createContext("/large", exchange -> {
            exchange.sendResponseHeaders(200, 0);
            byte[] chunk = new byte[1024 * 1024];
            try (OutputStream out = exchange.getResponseBody()) {
                for (int i = 0; i < 11; i++) {
                    out.write(chunk);
                }
            } catch (IOException ignore) {
                // The client stops reading once the limit is exceeded
            }
        });
        server.createContext("/stall", exchange -> {
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write("{\"schemaVersion\": ".getBytes(StandardCharsets.UTF_8));
                out.flush();
                Thread.sleep(3000);
            } catch (IOException | InterruptedException ignore) {
                // The client gives up before the body completes
            }
        });
        executor = Executors.newCachedThreadPool();
        server.setExecutor(executor);
        server.start();
        cacheDir = Files.createTempDirectory("sonar-ballerina");
    }

    @AfterMethod
    void tearDown() throws IOException {
        try {
            server.stop(0);
            try (Stream<Path> paths = Files.walk(cacheDir)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(path);
                }
            }
        } finally {
            executor.shutdownNow();
        }
    }

    @Test(description = "The rules are loaded from the rule-info API when it is available")
    void testCentral() throws SonarBallerinaException {
        Assert.assertEquals(load(uri("/central")).get(0).name(), "Central");
    }

    @Test(description = "The rules are loaded from the local file when it is set, without calling the rule-info API")
    void testRuleInfoFile() throws SonarBallerinaException, IOException {
        Path file = Files.writeString(cacheDir.resolve("downloaded.json"), FILE_RULE_INFO);
        List<RuleMetadata> rules = RuleGenerator.getInstance().loadRules(Optional.of(file.toString()), uri("/central"),
                httpClient, cacheDir);
        Assert.assertEquals(rules.get(0).name(), "File");
        Assert.assertFalse(receivedQueries.containsKey("/central"));
        RuleGenerator.getInstance().cacheFetchedRules();
        Assert.assertFalse(Files.exists(cacheDir.resolve(RuleGenerator.CACHE_FILE)));
    }

    @Test(description = "An invalid local file falls back to the cache, then the bundled snapshot")
    void testInvalidRuleInfoFile() throws SonarBallerinaException, IOException {
        Path invalid = Files.writeString(cacheDir.resolve("invalid.json"), "[]");
        for (String file : List.of(invalid.toString(), cacheDir.resolve("missing.json").toString(), "in\0valid")) {
            List<RuleMetadata> rules = RuleGenerator.getInstance().loadRules(Optional.of(file), uri("/central"),
                    httpClient, cacheDir);
            Assert.assertEquals(rules, bundledRules(), file);
            Assert.assertFalse(receivedQueries.containsKey("/central"), file);
        }
        load(uri("/central"));
        RuleGenerator.getInstance().cacheFetchedRules();
        List<RuleMetadata> rules = RuleGenerator.getInstance().loadRules(Optional.of(invalid.toString()),
                uri("/central"), httpClient, cacheDir);
        Assert.assertEquals(rules.get(0).name(), "Central");
    }

    @Test(description = "The rules are loaded from the cache of the last successful fetch when the API fails")
    void testCache() throws SonarBallerinaException {
        load(uri("/flaky"));
        RuleGenerator.getInstance().cacheFetchedRules();
        flakyStatus = 503;
        Assert.assertEquals(load(uri("/flaky")).get(0).name(), "Central");
    }

    @Test(description = "A rule-info.json of schema version 2 is rejected, and the next source is used")
    void testUnsupportedSchemaVersion() throws SonarBallerinaException, IOException {
        Assert.assertTrue(SCHEMA_2_RULE_INFO.contains("\"schemaVersion\": \"2.0\""), SCHEMA_2_RULE_INFO);
        Path file = Files.writeString(cacheDir.resolve("schema-2.json"), SCHEMA_2_RULE_INFO);
        Assert.assertEquals(RuleGenerator.getInstance().loadRules(Optional.of(file.toString()), uri("/central"),
                httpClient, cacheDir), bundledRules());

        load(uri("/flaky"));
        RuleGenerator.getInstance().cacheFetchedRules();
        flakyBody = SCHEMA_2_RULE_INFO;
        Assert.assertEquals(load(uri("/flaky")).get(0).name(), "Central");
        Assert.assertEquals(RuleGenerator.getInstance().loadRules(Optional.of(file.toString()), uri("/flaky"),
                httpClient, cacheDir).get(0).name(), "Central");
    }

    @Test(description = "The cache of another request is not used, since it may hold other rules")
    void testCacheOfAnotherRequest() throws SonarBallerinaException {
        load(uri("/etag"));
        RuleGenerator.getInstance().cacheFetchedRules();
        for (String path : List.of("/missing", "/invalid", "/legacy")) {
            Assert.assertEquals(load(uri(path)), bundledRules(), path);
        }
        load(uri("/etag?distribution=2201.13.0"));
        Assert.assertEquals(receivedEtags.get("/etag"), "");
    }

    @Test(description = "An unchanged response with an unreadable cache is fetched again in full")
    void testEtagWithInvalidCache() throws SonarBallerinaException, IOException {
        load(uri("/etag"));
        RuleGenerator.getInstance().cacheFetchedRules();
        Path cacheFile = cacheDir.resolve(RuleGenerator.CACHE_FILE);
        JsonObject cache = JsonParser.parseString(Files.readString(cacheFile)).getAsJsonObject();
        cache.add("ruleInfo", JsonParser.parseString("{\"schemaVersion\": \"1.0\", \"rules\": []}"));
        Files.writeString(cacheFile, cache.toString());
        Assert.assertEquals(load(uri("/etag")).get(0).name(), "Central");
        Assert.assertEquals(receivedEtags.get("/etag"), "", "the second request is sent without the ETag");
        Assert.assertEquals(etagRequests.get(), 3);
    }

    @Test(description = "A response whose body stalls is abandoned at the deadline")
    void testStalledResponse() throws SonarBallerinaException {
        RuleGenerator generator = RuleGenerator.getInstance();
        Duration fetchTimeout = generator.fetchTimeout;
        generator.fetchTimeout = Duration.ofMillis(500);
        try {
            long start = System.nanoTime();
            Assert.assertEquals(load(uri("/stall")), bundledRules());
            Assert.assertTrue(Duration.ofNanos(System.nanoTime() - start).toMillis() < 2500);
        } finally {
            generator.fetchTimeout = fetchTimeout;
        }
    }

    @Test(description = "A cached ETag that is not a valid header value is not sent")
    void testInvalidCachedEtag() throws SonarBallerinaException, IOException {
        load(uri("/etag"));
        RuleGenerator.getInstance().cacheFetchedRules();
        Path cacheFile = cacheDir.resolve(RuleGenerator.CACHE_FILE);
        JsonObject cache = JsonParser.parseString(Files.readString(cacheFile)).getAsJsonObject();
        cache.addProperty("etag", "bad\netag");
        Files.writeString(cacheFile, cache.toString());
        Assert.assertEquals(load(uri("/etag")).get(0).name(), "Central");
        Assert.assertEquals(receivedEtags.get("/etag"), "");
    }

    @Test(description = "A response larger than the limit is rejected without reading all of it")
    void testLargeResponse() throws SonarBallerinaException {
        Assert.assertEquals(load(uri("/large")), bundledRules());
    }

    @Test(description = "The fetched rules are cached only once they are confirmed as registered")
    void testCacheWaitsForRegistration() throws SonarBallerinaException {
        load(uri("/central"));
        Assert.assertFalse(Files.exists(cacheDir.resolve(RuleGenerator.CACHE_FILE)));

        load(uri("/missing"));
        RuleGenerator.getInstance().cacheFetchedRules();
        Assert.assertFalse(Files.exists(cacheDir.resolve(RuleGenerator.CACHE_FILE)));
    }

    @Test(description = "The ETag of the cached rules is sent, and an unchanged response uses the cache")
    void testEtag() throws SonarBallerinaException, IOException {
        load(uri("/etag"));
        Assert.assertEquals(receivedEtags.get("/etag"), "");
        RuleGenerator.getInstance().cacheFetchedRules();
        JsonObject cache = JsonParser.parseString(Files.readString(cacheDir.resolve(RuleGenerator.CACHE_FILE)))
                .getAsJsonObject();
        Assert.assertEquals(cache.get("etag").getAsString(), ETAG);
        Assert.assertEquals(cache.get("uri").getAsString(), uri("/etag").toString());
        Assert.assertEquals(cache.getAsJsonObject("ruleInfo"), JsonParser.parseString(CENTRAL_RULE_INFO));

        Assert.assertEquals(load(uri("/etag")).get(0).name(), "Central");
        Assert.assertEquals(receivedEtags.get("/etag"), ETAG);
    }

    @Test(description = "An interrupted fetch falls back to the bundled snapshot, and the interrupt flag is restored")
    void testInterruptedFetch() throws SonarBallerinaException {
        Thread.currentThread().interrupt();
        try {
            Assert.assertEquals(load(uri("/central")), bundledRules());
            Assert.assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test(description = "The cache files of earlier plugin versions are deleted once the fetched rules are cached")
    void testLegacyCacheIsDeleted() throws SonarBallerinaException, IOException {
        for (String legacyFile : RuleGenerator.LEGACY_CACHE_FILES) {
            Files.writeString(cacheDir.resolve(legacyFile), "[]");
        }
        load(uri("/central"));
        RuleGenerator.getInstance().cacheFetchedRules();
        Assert.assertTrue(Files.exists(cacheDir.resolve(RuleGenerator.CACHE_FILE)));
        for (String legacyFile : RuleGenerator.LEGACY_CACHE_FILES) {
            Assert.assertFalse(Files.exists(cacheDir.resolve(legacyFile)), legacyFile);
        }
    }

    @Test(description = "The rules are loaded from the bundled snapshot when neither the API nor a cache is available")
    void testBundledSnapshot() throws SonarBallerinaException {
        Assert.assertEquals(load(uri("/missing")), bundledRules());
        Assert.assertFalse(Files.exists(cacheDir.resolve(RuleGenerator.CACHE_FILE)));
    }

    @Test(description = "The API is asked for every rule up to the configured versions, which default to latest")
    void testRuleInfoUri() {
        URI defaults = RuleGenerator.getRuleInfoUri(Optional.empty(), Optional.of(" "));
        Assert.assertEquals(defaults.toString(), "https://api.central.ballerina.io/2.0/docs/scan/rule-info"
                + "?distribution=latest&scanToolVersion=latest&view=all");
        Assert.assertEquals(RuleGenerator.getRuleInfoUri(Optional.of(" 2201.13.0 "), Optional.of("0.14.0"))
                .getRawQuery(), "distribution=2201.13.0&scanToolVersion=0.14.0&view=all");
        Assert.assertEquals(RuleGenerator.getRuleInfoUri(Optional.of("a&b"), Optional.empty()).getRawQuery(),
                "distribution=a%26b&scanToolVersion=latest&view=all");
    }

    @Test(description = "The proxy of the SonarQube server is used, preferring the HTTPS proxy")
    void testProxyAddress() {
        Assert.assertEquals(RuleGenerator.getProxyAddress(config(Map.of())), Optional.empty());
        Assert.assertEquals(RuleGenerator.getProxyAddress(config(Map.of("http.proxyHost", "p", "http.proxyPort",
                "3128"))), Optional.of(InetSocketAddress.createUnresolved("p", 3128)));
        Assert.assertEquals(RuleGenerator.getProxyAddress(config(Map.of("http.proxyHost", "p"))),
                Optional.of(InetSocketAddress.createUnresolved("p", 80)));
        Assert.assertEquals(RuleGenerator.getProxyAddress(config(Map.of("http.proxyHost", "p",
                "https.proxyHost", "s", "https.proxyPort", "nope"))),
                Optional.of(InetSocketAddress.createUnresolved("s", 443)));
    }

    @Test(description = "A client is created without a proxy when neither the server nor the JVM sets one")
    void testNoProxySelector() {
        ProxySelector defaultSelector = ProxySelector.getDefault();
        ProxySelector.setDefault(null);
        try {
            Assert.assertNotNull(RuleGenerator.newHttpClient(config(Map.of())));
        } finally {
            ProxySelector.setDefault(defaultSelector);
        }
    }

    @Test(description = "Requests go through the configured proxy, which receives the credentials")
    void testProxyRequest() throws SonarBallerinaException {
        Map<String, String> proxyAuthorization = new ConcurrentHashMap<>();
        server.createContext("/", exchange -> {
            String authorization = exchange.getRequestHeaders().getFirst("Proxy-Authorization");
            if (authorization == null) {
                exchange.getResponseHeaders().add("Proxy-Authenticate", "Basic realm=\"proxy\"");
                exchange.sendResponseHeaders(407, -1);
                exchange.close();
                return;
            }
            proxyAuthorization.put("value", authorization);
            byte[] bytes = CENTRAL_RULE_INFO.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        Configuration configuration = config(Map.of("http.proxyHost", server.getAddress().getHostString(),
                "http.proxyPort", String.valueOf(server.getAddress().getPort()),
                "http.proxyUser", "user", "http.proxyPassword", "secret"));
        List<RuleMetadata> rules = RuleGenerator.getInstance().loadRules(Optional.empty(),
                URI.create("http://rule-info.invalid/v1"), RuleGenerator.newHttpClient(configuration), cacheDir);
        Assert.assertEquals(rules.get(0).name(), "Central");
        Assert.assertEquals(proxyAuthorization.get("value"), "Basic dXNlcjpzZWNyZXQ=");
    }

    private List<RuleMetadata> load(URI ruleInfoUri) throws SonarBallerinaException {
        return RuleGenerator.getInstance().loadRules(Optional.empty(), ruleInfoUri, httpClient, cacheDir);
    }

    private static List<RuleMetadata> bundledRules() throws SonarBallerinaException {
        return RuleInfoParser.parse(RuleGenerator.readBundledResource("/rule-info/rule-info.json"));
    }

    private static Configuration config(Map<String, String> properties) {
        return new Configuration() {
            @Override
            public Optional<String> get(String key) {
                return Optional.ofNullable(properties.get(key));
            }

            @Override
            public boolean hasKey(String key) {
                return properties.containsKey(key);
            }

            @Override
            public String[] getStringArray(String key) {
                return get(key).map(value -> value.split(",")).orElse(new String[0]);
            }
        };
    }

    private void serve(String path, int status, String body) {
        server.createContext(path, exchange -> {
            receivedQueries.put(path, Objects.toString(exchange.getRequestURI().getRawQuery(), ""));
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
    }

    private URI uri(String path) {
        return URI.create("http://" + server.getAddress().getAddress().getHostAddress() + ":"
                + server.getAddress().getPort() + path);
    }
}
