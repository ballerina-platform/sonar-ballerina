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

/**
 * Asks a SonarQube server whether the Ballerina plugin is installed, which decides how the SARIF report is passed to
 * SonarScanner.
 *
 * @since 0.4.1
 */
class SonarServer {
    static final String LANGUAGES_API = "/api/languages/list";
    private static final String BALLERINA_LANGUAGE = "ballerina";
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
     * Returns whether the server has the Ballerina plugin, which registers the {@code ballerina} language. SonarQube
     * Cloud has no custom plugins, so it is not asked.
     *
     * @param hostUrl the URL of the server, without a trailing slash
     * @param token   the token to authenticate with, if any
     * @return whether the server has the Ballerina plugin
     * @throws IllegalStateException when the server cannot be asked, since a wrong guess would either report no
     *                               issues or move every issue to a new rule key
     */
    boolean hasBallerinaPlugin(String hostUrl, Optional<String> token) {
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
            return false;
        }
        URI languagesUri = URI.create(hostUrl + LANGUAGES_API);
        HttpRequest.Builder request = HttpRequest.newBuilder(languagesUri)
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
            throw failure(hostUrl, "the request to " + languagesUri + " failed: " + describe(ex)
                    + "; check that sonar.host.url is right and the server is running");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw failure(hostUrl, "the request to " + languagesUri + " was interrupted");
        }
        int status = response.statusCode();
        if (status == 401 || status == 403) {
            throw failure(hostUrl, languagesUri + " answered HTTP " + status + "; the server requires "
                    + "authentication, so set a valid sonar.token, or SONAR_TOKEN");
        }
        if (status >= 300 && status < 400) {
            String location = response.headers().firstValue("Location").orElse("an unknown location");
            throw failure(hostUrl, languagesUri + " redirected to " + location + "; set sonar.host.url to the "
                    + "URL of the server itself");
        }
        if (status != 200) {
            throw failure(hostUrl, languagesUri + " answered HTTP " + status);
        }
        return hasBallerinaLanguage(response.body()).orElseThrow(() -> failure(hostUrl, languagesUri
                + " answered with an unexpected response, which is not a list of languages"));
    }

    static boolean isSonarCloud(URI host) {
        String name = host.getHost();
        if (name == null) {
            return false;
        }
        String lowerCaseName = name.toLowerCase(Locale.ROOT);
        return lowerCaseName.equals(SONARCLOUD_HOST) || lowerCaseName.endsWith("." + SONARCLOUD_HOST);
    }

    private static Optional<Boolean> hasBallerinaLanguage(String body) {
        JsonElement languages;
        try {
            JsonElement json = JsonParser.parseString(body);
            languages = json.isJsonObject() ? json.getAsJsonObject().get("languages") : null;
        } catch (JsonParseException ex) {
            return Optional.empty();
        }
        if (languages == null || !languages.isJsonArray()) {
            return Optional.empty();
        }
        JsonArray languageArray = languages.getAsJsonArray();
        for (JsonElement language : languageArray) {
            JsonElement key = language.isJsonObject() ? language.getAsJsonObject().get("key") : null;
            if (key != null && key.isJsonPrimitive() && BALLERINA_LANGUAGE.equals(key.getAsString())) {
                return Optional.of(true);
            }
        }
        return Optional.of(false);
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
