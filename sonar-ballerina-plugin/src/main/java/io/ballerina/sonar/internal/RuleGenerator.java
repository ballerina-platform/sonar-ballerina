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

import io.ballerina.sonar.SonarBallerinaException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.sonar.api.config.Configuration;

import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.io.StringReader;
import java.io.Writer;
import java.net.Authenticator;
import java.net.InetSocketAddress;
import java.net.PasswordAuthentication;
import java.net.ProxySelector;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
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

    static final String CACHE_FILE = "rule-info-v1.json";
    // The request URI and ETag of the cached rule-info.json
    static final String CACHE_INFO_FILE = "rule-info-v1.properties";
    // The cache files written by earlier plugin versions, in formats this version does not read
    static final List<String> LEGACY_CACHE_FILES = List.of("rule-cache.json", "rule-info.json");

    private static final Logger LOGGER = LoggerFactory.getLogger(RuleGenerator.class);

    private static final String RULE_INFO_SOURCE_PATH = "/rule-info/source.properties";
    private static final String BUNDLED_RULE_INFO_PATH = "/rule-info/rule-info.json";
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration FETCH_TIMEOUT = Duration.ofSeconds(30);
    private static final int MAX_RULE_INFO_BYTES = 10 * 1024 * 1024;
    private static final int DEFAULT_HTTPS_PROXY_PORT = 443;
    private static final int DEFAULT_HTTP_PROXY_PORT = 80;
    private static final Path DEFAULT_CACHE_DIR = Paths.get(System.getProperty("user.home"), ".sonar-ballerina");
    private static final RuleGenerator INSTANCE = new RuleGenerator();

    private List<RuleMetadata> rules;
    private Runnable pendingCacheWrite = () -> { };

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
        Cache cache = new Cache(cacheDir.resolve(CACHE_FILE), cacheDir.resolve(CACHE_INFO_FILE), ruleInfoUri);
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
                    cachedRules.get().size(), cache.ruleInfo());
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
                            cachedRules.get().size(), cache.ruleInfo(), cache.uri());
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

    private static Response send(HttpClient httpClient, URI ruleInfoUri, Optional<String> etag)
            throws SonarBallerinaException {
        HttpRequest.Builder request = HttpRequest.newBuilder()
                .GET()
                .uri(ruleInfoUri)
                .timeout(FETCH_TIMEOUT)
                .header("Accept", "application/json");
        etag.ifPresent(value -> request.header("If-None-Match", value));
        try {
            HttpResponse<InputStream> response = httpClient.send(request.build(),
                    HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream body = response.body()) {
                if (response.statusCode() != 200) {
                    return new Response(response.statusCode(), "", Optional.empty());
                }
                byte[] bytes = body.readNBytes(MAX_RULE_INFO_BYTES + 1);
                if (bytes.length > MAX_RULE_INFO_BYTES) {
                    throw new SonarBallerinaException("rule-info.json is larger than " + MAX_RULE_INFO_BYTES
                            + " bytes");
                }
                return new Response(200, new String(bytes, StandardCharsets.UTF_8),
                        response.headers().firstValue("ETag"));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SonarBallerinaException("Interrupted while fetching rule-info.json", e);
        } catch (IOException e) {
            throw new SonarBallerinaException("Failed to fetch rule-info.json", e);
        }
    }

    private static String readRuleInfoFile(String file) throws SonarBallerinaException {
        try {
            Path path = Paths.get(file);
            if (Files.size(path) > MAX_RULE_INFO_BYTES) {
                throw new SonarBallerinaException("The file is larger than " + MAX_RULE_INFO_BYTES + " bytes");
            }
            return Files.readString(path, StandardCharsets.UTF_8);
        } catch (IOException | InvalidPathException e) {
            throw new SonarBallerinaException("Failed to read the file", e);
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
     * fetched from, since another request may resolve other rules under the same ETag.
     *
     * @param ruleInfo the cached rule-info.json
     * @param info     the request URI and ETag of the cached file
     * @param uri      the request URI
     */
    private record Cache(Path ruleInfo, Path info, URI uri) {

        private static final String URI_KEY = "uri";
        private static final String ETAG_KEY = "etag";

        Optional<String> etag() {
            return readInfo().map(info -> info.getProperty(ETAG_KEY)).filter(etag -> !etag.isBlank());
        }

        Optional<List<RuleMetadata>> load() {
            if (!Files.exists(ruleInfo) || readInfo().isEmpty()) {
                return Optional.empty();
            }
            try {
                return Optional.of(RuleInfoParser.parse(Files.readString(ruleInfo, StandardCharsets.UTF_8)));
            } catch (IOException | SonarBallerinaException e) {
                LOGGER.warn("Failed to load the Ballerina rules cached at {}: {}", ruleInfo, describe(e));
                return Optional.empty();
            }
        }

        /**
         * Returns the cache information if the cached file was fetched from the request URI.
         */
        private Optional<Properties> readInfo() {
            if (!Files.exists(info)) {
                return Optional.empty();
            }
            Properties properties = new Properties();
            try (Reader reader = Files.newBufferedReader(info, StandardCharsets.UTF_8)) {
                properties.load(reader);
            } catch (IOException | IllegalArgumentException e) {
                LOGGER.debug("Failed to read the cache information at {}: {}", info, e.getMessage());
                return Optional.empty();
            }
            if (!uri.toString().equals(properties.getProperty(URI_KEY))) {
                LOGGER.debug("Ignoring the rules cached at {}, which were fetched for another request", ruleInfo);
                return Optional.empty();
            }
            return Optional.of(properties);
        }

        void save(String content, Optional<String> etag) {
            Path cacheDir = ruleInfo.getParent();
            Properties properties = new Properties();
            properties.setProperty(URI_KEY, uri.toString());
            etag.ifPresent(value -> properties.setProperty(ETAG_KEY, value));
            try {
                if (cacheDir != null) {
                    Files.createDirectories(cacheDir);
                }
                // Drop the information first, so that a failed write never pairs it with another file
                Files.deleteIfExists(info);
                Files.writeString(ruleInfo, content, StandardCharsets.UTF_8);
                try (Writer writer = Files.newBufferedWriter(info, StandardCharsets.UTF_8)) {
                    properties.store(writer, null);
                }
            } catch (IOException e) {
                LOGGER.warn("Failed to cache the Ballerina rules at {}: {}", ruleInfo, e.getMessage());
                return;
            }
            if (cacheDir != null) {
                LEGACY_CACHE_FILES.forEach(file -> deleteLegacyCache(cacheDir.resolve(file)));
            }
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
