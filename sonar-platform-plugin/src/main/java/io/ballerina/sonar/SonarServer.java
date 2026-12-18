/*
 *  Copyright (c) 2026, WSO2 LLC. (https://www.wso2.com).
 *
 *  WSO2 LLC. licenses this file to you under the Apache License,
 *  Version 2.0 (the "License"); you may not use this file except
 *  in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing,
 *  software distributed under the License is distributed on an
 *  "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 *  KIND, either express or implied. See the License for the
 *  specific language governing permissions and limitations
 *  under the License.
 */

package io.ballerina.sonar;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.net.ProxySelector;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Asks a SonarQube server which version of the Ballerina plugin it has, if any, which decides how the SARIF report is
 * passed to SonarScanner.
 *
 * @since 0.5.0
 */
class SonarServer {
    static final String PLUGINS_API = "/api/plugins/installed";
    private static final String BALLERINA_PLUGIN_KEY = "ballerina";
    // The first version whose sensor reads the SARIF report instead of running bal scan
    private static final int[] SARIF_SENSOR_VERSION = {0, 5, 0};
    // A version such as 0.5.0, 0.5.0-SNAPSHOT or 0.5.0 (build 12), as /api/plugins/installed gives it
    private static final Pattern VERSION = Pattern.compile("(\\d{1,9})\\.(\\d{1,9})(?:\\.(\\d{1,9}))?\\b.*");
    private static final String SONARCLOUD_HOST = "sonarcloud.io";
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);
    private static final Duration RETRY_DELAY = Duration.ofSeconds(1);

    // Redirects are not followed, since JDK 17 and 21 send the Authorization header on to another host
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(CONNECT_TIMEOUT)
            .followRedirects(HttpClient.Redirect.NEVER)
            .proxy(ProxySelector.getDefault())
            .build();

    /**
     * What the server answered about the Ballerina plugin.
     */
    sealed interface PluginCheck {

        /**
         * The server has the Ballerina plugin.
         *
         * @param version the version of the plugin, which {@link #readsSarifReport(String)} can parse
         */
        record Installed(String version) implements PluginCheck {
        }

        /**
         * The server does not have the Ballerina plugin.
         */
        record NotInstalled() implements PluginCheck {
        }

        /**
         * The server could not be asked, or its answer could not be read.
         *
         * @param reason why the check failed, as a clause
         */
        record Unknown(String reason) implements PluginCheck {
        }
    }

    /**
     * Asks the server whether it has the Ballerina plugin, and which version. SonarQube Cloud has no custom plugins,
     * so it is not asked.
     *
     * @param hostUrl the URL of the server, without a trailing slash
     * @param token   the token to authenticate with, if any
     * @return the answer, which is {@link PluginCheck.Unknown} when the server cannot be asked; SonarScanner then
     *         reports a server it cannot reach or a token it cannot use
     * @throws IllegalStateException when the URL of the server is not a valid http or https URL, or the request is
     *                               interrupted
     */
    PluginCheck ballerinaPlugin(String hostUrl, Optional<String> token) {
        URI host;
        try {
            host = new URI(hostUrl);
        } catch (URISyntaxException ex) {
            throw invalidHostUrl(hostUrl, "is not a valid URL");
        }
        String scheme = host.getScheme();
        if (scheme == null || host.getHost() == null
                || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))) {
            throw invalidHostUrl(hostUrl, "must start with http:// or https://");
        }
        if (isSonarCloud(host)) {
            return new PluginCheck.NotInstalled();
        }
        URI pluginsUri = URI.create(hostUrl + PLUGINS_API);
        HttpRequest.Builder request = HttpRequest.newBuilder(pluginsUri)
                .timeout(REQUEST_TIMEOUT)
                .header("Accept", "application/json")
                .GET();
        // A token is the login with an empty password, which every SonarQube version accepts
        token.ifPresent(value -> request.header("Authorization", "Basic " + Base64.getEncoder()
                .encodeToString((value + ":").getBytes(StandardCharsets.UTF_8))));
        HttpResponse<String> response;
        try {
            response = sendWithRetry(request.build());
        } catch (IOException ex) {
            return new PluginCheck.Unknown("the request to " + pluginsUri + " failed: " + describe(ex));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("The request to " + pluginsUri + " was interrupted", ex);
        }
        int status = response.statusCode();
        if (status == 401 || status == 403) {
            return new PluginCheck.Unknown(pluginsUri + " answered HTTP " + status + ", so the token may be "
                    + "missing, or not allowed to list the plugins of the server");
        }
        if (status >= 300 && status < 400) {
            String location = response.headers().firstValue("Location").orElse("an unknown location");
            return new PluginCheck.Unknown(pluginsUri + " redirected to " + location + ", which is not followed; "
                    + "set sonar.host.url to the URL of the server itself");
        }
        if (status != 200) {
            return new PluginCheck.Unknown(pluginsUri + " answered HTTP " + status);
        }
        Optional<Optional<JsonElement>> plugins = ballerinaPlugin(response.body());
        if (plugins.isEmpty()) {
            return new PluginCheck.Unknown(pluginsUri + " answered with an unexpected response, which is not a "
                    + "list of plugins");
        }
        Optional<JsonElement> plugin = plugins.get();
        if (plugin.isEmpty()) {
            return new PluginCheck.NotInstalled();
        }
        JsonElement version = plugin.get().getAsJsonObject().get("version");
        String versionText = version != null && version.isJsonPrimitive() ? version.getAsString().trim() : "";
        if (!VERSION.matcher(versionText).matches()) {
            return new PluginCheck.Unknown(pluginsUri + " lists the Ballerina plugin without a version that can be "
                    + "read: '" + versionText + "'");
        }
        return new PluginCheck.Installed(versionText);
    }

    // A failed check reports the issues under other rule keys, so a failure that may pass on retry is tried again;
    // a timeout is not, as it already waited long
    private HttpResponse<String> sendWithRetry(HttpRequest request) throws IOException, InterruptedException {
        try {
            HttpResponse<String> response = send(request);
            if (response.statusCode() < 500) {
                return response;
            }
        } catch (HttpTimeoutException ex) {
            throw ex;
        } catch (IOException ex) {
            Thread.sleep(RETRY_DELAY.toMillis());
            return send(request);
        }
        Thread.sleep(RETRY_DELAY.toMillis());
        return send(request);
    }

    private HttpResponse<String> send(HttpRequest request) throws IOException, InterruptedException {
        return httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    /**
     * Returns whether a version of the Ballerina plugin has the sensor that reads the SARIF report. The sensor of an
     * older version runs {@code bal scan} itself and reads only its legacy JSON report.
     *
     * @param version the version, as {@link PluginCheck.Installed} gives it
     * @return whether the plugin reads the SARIF report
     */
    static boolean readsSarifReport(String version) {
        Matcher matcher = VERSION.matcher(version.trim());
        if (!matcher.matches()) {
            return false;
        }
        for (int i = 0; i < SARIF_SENSOR_VERSION.length; i++) {
            String part = matcher.group(i + 1);
            int value = part == null ? 0 : Integer.parseInt(part);
            if (value != SARIF_SENSOR_VERSION[i]) {
                return value > SARIF_SENSOR_VERSION[i];
            }
        }
        return true;
    }

    static boolean isSonarCloud(URI host) {
        String name = host.getHost();
        if (name == null) {
            return false;
        }
        String lowerCaseName = name.toLowerCase(Locale.ROOT);
        return lowerCaseName.equals(SONARCLOUD_HOST) || lowerCaseName.endsWith("." + SONARCLOUD_HOST);
    }

    // Empty when the body is not a list of plugins; otherwise the Ballerina plugin, if the list has it
    private static Optional<Optional<JsonElement>> ballerinaPlugin(String body) {
        JsonElement plugins;
        try {
            JsonElement json = JsonParser.parseString(body);
            plugins = json.isJsonObject() ? json.getAsJsonObject().get("plugins") : null;
        } catch (JsonParseException ex) {
            return Optional.empty();
        }
        if (plugins == null || !plugins.isJsonArray()) {
            return Optional.empty();
        }
        JsonArray pluginArray = plugins.getAsJsonArray();
        for (JsonElement plugin : pluginArray) {
            JsonElement key = plugin.isJsonObject() ? plugin.getAsJsonObject().get("key") : null;
            if (key != null && key.isJsonPrimitive() && BALLERINA_PLUGIN_KEY.equals(key.getAsString())) {
                return Optional.of(Optional.of(plugin));
            }
        }
        return Optional.of(Optional.empty());
    }

    private static IllegalStateException invalidHostUrl(String hostUrl, String problem) {
        return new IllegalStateException("sonar.host.url " + hostUrl + " " + problem);
    }

    private static String describe(IOException ex) {
        return ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
    }
}
