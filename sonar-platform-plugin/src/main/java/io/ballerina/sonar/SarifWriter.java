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

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import io.ballerina.scan.Issue;
import io.ballerina.scan.Rule;
import io.ballerina.scan.Source;
import io.ballerina.scan.internal.IssueImpl;
import io.ballerina.tools.text.LineRange;

import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Writes the issues of a scan as the SARIF 2.1 report that SonarScanner imports. Each rule says whether it is a core
 * rule or an analyzer's, and the file of each result is relative to {@code %SRCROOT%}, which the run maps to the
 * project directory.
 *
 * @since 0.4.1
 */
final class SarifWriter {
    static final String SRCROOT = "%SRCROOT%";
    private static final String SARIF_VERSION = "2.1.0";
    private static final String SARIF_SCHEMA = "https://www.schemastore.org/schemas/json/sarif-2.1.0.json";
    private static final String TOOL_NAME = "Ballerina Scan Tool";

    private SarifWriter() {
    }

    /**
     * An issue to write: its rule, where the rule comes from, and where the issue is.
     *
     * @param rule      the rule
     * @param source    whether the rule is a core rule or an analyzer's
     * @param filePath  the path of the file the issue is in
     * @param lineRange the 0-based range of the issue
     */
    record Entry(Rule rule, Source source, String filePath, LineRange lineRange) {

        static Entry of(Issue issue) {
            String filePath = issue instanceof IssueImpl issueImpl
                    ? issueImpl.filePath() : issue.location().lineRange().fileName();
            return new Entry(issue.rule(), issue.source(), filePath, issue.location().lineRange());
        }
    }

    static List<Entry> entries(List<Issue> issues) {
        List<Entry> entries = new ArrayList<>(issues.size());
        issues.forEach(issue -> entries.add(Entry.of(issue)));
        return entries;
    }

    /**
     * Returns the SARIF report of the given issues.
     *
     * @param issues the issues
     * @param root   the project directory, which {@code %SRCROOT%} stands for
     * @return the report, as JSON
     */
    static String write(List<Entry> issues, Path root) {
        Path normalizedRoot = root.toAbsolutePath().normalize();
        JsonArray rules = new JsonArray();
        Map<String, Integer> ruleIndexes = new HashMap<>();
        JsonArray results = new JsonArray();
        for (Entry issue : issues) {
            Rule rule = issue.rule();
            Integer ruleIndex = ruleIndexes.get(rule.id());
            if (ruleIndex == null) {
                ruleIndex = rules.size();
                ruleIndexes.put(rule.id(), ruleIndex);
                rules.add(ruleObject(issue));
            }
            results.add(result(issue, ruleIndex, normalizedRoot));
        }

        JsonObject driver = new JsonObject();
        driver.addProperty("name", TOOL_NAME);
        driver.add("rules", rules);
        JsonObject tool = new JsonObject();
        tool.add("driver", driver);
        JsonObject srcRoot = new JsonObject();
        String rootUri = normalizedRoot.toUri().toString();
        srcRoot.addProperty("uri", rootUri.endsWith("/") ? rootUri : rootUri + "/");
        JsonObject originalUriBaseIds = new JsonObject();
        originalUriBaseIds.add(SRCROOT, srcRoot);
        JsonObject run = new JsonObject();
        run.add("tool", tool);
        run.add("originalUriBaseIds", originalUriBaseIds);
        run.add("results", results);
        JsonArray runs = new JsonArray();
        runs.add(run);

        JsonObject sarif = new JsonObject();
        sarif.addProperty("version", SARIF_VERSION);
        sarif.addProperty("$schema", SARIF_SCHEMA);
        sarif.add("runs", runs);
        return new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(sarif);
    }

    private static JsonObject ruleObject(Entry issue) {
        Rule rule = issue.rule();
        JsonObject ruleObject = new JsonObject();
        ruleObject.addProperty("id", rule.id());
        if (rule.helpUri() != null) {
            ruleObject.addProperty("helpUri", rule.helpUri());
        }
        ruleObject.add("shortDescription", text(rule.description()));
        if (rule.details() != null && !rule.details().equals(rule.description())) {
            ruleObject.add("fullDescription", text(rule.details()));
        }
        JsonObject defaultConfiguration = new JsonObject();
        defaultConfiguration.addProperty("level", level(rule));
        ruleObject.add("defaultConfiguration", defaultConfiguration);
        JsonObject properties = new JsonObject();
        if (rule.name() != null && !rule.name().equals(rule.description())) {
            properties.addProperty("name", rule.name());
        }
        properties.addProperty("ruleKind", rule.kind().toString());
        properties.addProperty("source", issue.source().toString());
        // The SARIF level loses severities, such as BLOCKER, so the sensor reads the Sonar severity from here
        properties.addProperty("severity", sonarSeverity(rule));
        ruleObject.add("properties", properties);
        return ruleObject;
    }

    private static JsonObject result(Entry issue, int ruleIndex, Path root) {
        Rule rule = issue.rule();
        JsonObject result = new JsonObject();
        result.addProperty("ruleId", rule.id());
        result.addProperty("ruleIndex", ruleIndex);
        result.addProperty("level", level(rule));
        // SonarQube shows the message as the issue's title, so it is the rule's short name
        result.add("message", text(rule.name()));

        JsonObject artifactLocation = new JsonObject();
        String relativePath = relativePath(issue.filePath(), root);
        if (relativePath != null) {
            artifactLocation.addProperty("uri", relativePath);
            artifactLocation.addProperty("uriBaseId", SRCROOT);
        } else {
            artifactLocation.addProperty("uri", Path.of(issue.filePath()).toAbsolutePath().toUri().toString());
        }
        LineRange lineRange = issue.lineRange();
        JsonObject region = new JsonObject();
        region.addProperty("startLine", lineRange.startLine().line() + 1);
        region.addProperty("startColumn", lineRange.startLine().offset() + 1);
        region.addProperty("endLine", lineRange.endLine().line() + 1);
        region.addProperty("endColumn", lineRange.endLine().offset() + 1);
        JsonObject physicalLocation = new JsonObject();
        physicalLocation.add("artifactLocation", artifactLocation);
        physicalLocation.add("region", region);
        JsonObject location = new JsonObject();
        location.add("physicalLocation", physicalLocation);
        JsonArray locations = new JsonArray();
        locations.add(location);
        result.add("locations", locations);
        return result;
    }

    /**
     * Returns the URI of a file relative to the root, or null when the file is outside it.
     */
    static String relativePath(String filePath, Path root) {
        Path path;
        try {
            path = Path.of(filePath).toAbsolutePath().normalize();
        } catch (InvalidPathException ex) {
            return null;
        }
        if (!path.startsWith(root) || path.equals(root)) {
            return null;
        }
        List<String> segments = new ArrayList<>();
        root.relativize(path).forEach(segment -> segments.add(segment.toString()));
        try {
            return new URI(null, null, String.join("/", segments), null).getRawPath();
        } catch (URISyntaxException ex) {
            return null;
        }
    }

    /**
     * Returns the SARIF level of a rule: from its severity, or for a rule without one, from its kind, as
     * {@code bal scan} reports it.
     */
    private static String level(Rule rule) {
        if (rule.severity() != null) {
            return switch (rule.severity()) {
                case BLOCKER, HIGH -> "error";
                case MEDIUM -> "warning";
                case LOW -> "note";
                case INFO -> "none";
            };
        }
        return switch (rule.kind()) {
            case BUG -> "error";
            case VULNERABILITY -> "warning";
            case CODE_SMELL -> "note";
        };
    }

    /**
     * Returns the SonarQube severity of a rule. A rule without a severity is MAJOR, as reports before 0.4.1 had it.
     */
    private static String sonarSeverity(Rule rule) {
        if (rule.severity() == null) {
            return "MAJOR";
        }
        return switch (rule.severity()) {
            case BLOCKER -> "BLOCKER";
            case HIGH -> "CRITICAL";
            case MEDIUM -> "MAJOR";
            case LOW -> "MINOR";
            case INFO -> "INFO";
        };
    }

    private static JsonObject text(String value) {
        JsonObject message = new JsonObject();
        message.addProperty("text", value);
        return message;
    }
}
