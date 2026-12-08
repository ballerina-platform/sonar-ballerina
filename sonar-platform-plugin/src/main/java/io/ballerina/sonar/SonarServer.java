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

    // Redirects are not followed, since JDK 17 and 21 send the Authorization header on to another host
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(CONNECT_TIMEOUT)
            .followRedirects(HttpClient.Redirect.NEVER)
            .proxy(ProxySelector.getDefault())
            .build();

    /**
     * Returns the version of the Ballerina plugin that the server has, if it has one. SonarQube Cloud has no custom
     * plugins, so it is not asked.
     *
     * @param hostUrl the URL of the server, without a trailing slash
     * @param token   the token to authenticate with, if any
     * @return the version of the Ballerina plugin, which {@link #readsSarifReport(String)} can parse
     * @throws IllegalStateException when the server cannot be asked, since a wrong guess would either fail the
     *                               analysis or move every issue to a new rule key
     */
    Optional<String> ballerinaPluginVersion(String hostUrl, Optional<String> token) {
        URI host;
        try {
            host = new URI(hostUrl);
        } catch (URISyntaxException ex) {
            throw failure(hostUrl, "sonar.host.url " + hostUrl + " is not a valid URL");
        }
        String scheme = host.getScheme();
        if (scheme == null || host.getHost() == null
                || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))) {
            throw failure(hostUrl, "sonar.host.url " + hostUrl + " must start with http:// or https://");
        }
        if (isSonarCloud(host)) {
            return Optional.empty();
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
            response = httpClient.send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (IOException ex) {
            throw failure(hostUrl, "the request to " + pluginsUri + " failed: " + describe(ex)
                    + "; check that sonar.host.url is right and the server is running");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw failure(hostUrl, "the request to " + pluginsUri + " was interrupted");
        }
        int status = response.statusCode();
        if (status == 401 || status == 403) {
            throw failure(hostUrl, pluginsUri + " answered HTTP " + status + "; the server requires "
                    + "authentication, so set a valid sonar.token, or SONAR_TOKEN");
        }
        if (status >= 300 && status < 400) {
            String location = response.headers().firstValue("Location").orElse("an unknown location");
            throw failure(hostUrl, pluginsUri + " redirected to " + location + "; set sonar.host.url to the "
                    + "URL of the server itself");
        }
        if (status != 200) {
            throw failure(hostUrl, pluginsUri + " answered HTTP " + status);
        }
        Optional<JsonElement> plugin = ballerinaPlugin(response.body()).orElseThrow(() -> failure(hostUrl,
                pluginsUri + " answered with an unexpected response, which is not a list of plugins"));
        if (plugin.isEmpty()) {
            return Optional.empty();
        }
        JsonElement version = plugin.get().getAsJsonObject().get("version");
        String versionText = version != null && version.isJsonPrimitive() ? version.getAsString().trim() : "";
        if (!VERSION.matcher(versionText).matches()) {
            throw failure(hostUrl, pluginsUri + " lists the Ballerina plugin without a version that can be read: '"
                    + versionText + "'");
        }
        return Optional.of(versionText);
    }

    /**
     * Returns whether a version of the Ballerina plugin has the sensor that reads the SARIF report. The sensor of an
     * older version runs {@code bal scan} itself and reads only its legacy JSON report.
     *
     * @param version the version, as {@link #ballerinaPluginVersion(String, Optional)} returns it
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

    private static IllegalStateException failure(String hostUrl, String reason) {
        return new IllegalStateException("Unable to check whether the SonarQube server at " + hostUrl
                + " has the Ballerina plugin: " + reason + ". To report without this check, set "
                + SonarPlatformPlugin.USE_SARIF_HANDOFF_ARG + " = true in the [[platform]] table of Scan.toml, "
                + "which reports the issues through Sonar's SARIF import as external issues");
    }

    private static String describe(IOException ex) {
        return ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
    }
}
