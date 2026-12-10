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
import com.google.gson.JsonObject;
import io.ballerina.sonar.ReportedIssue.Origin;
import io.ballerina.sonar.ReportedIssue.Region;
import org.sonar.api.batch.fs.InputFile;
import org.sonar.api.batch.rule.Severity;
import org.sonar.api.rules.RuleType;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static io.ballerina.sonar.Constants.BUG;
import static io.ballerina.sonar.Constants.BUILT_IN;
import static io.ballerina.sonar.Constants.EXTERNAL;
import static io.ballerina.sonar.Constants.ISSUE_RULE_KIND;
import static io.ballerina.sonar.Constants.ISSUE_SEVERITY;
import static io.ballerina.sonar.Constants.ISSUE_SOURCE;
import static io.ballerina.sonar.Constants.VULNERABILITY;
import static io.ballerina.sonar.JsonFields.array;
import static io.ballerina.sonar.JsonFields.integer;
import static io.ballerina.sonar.JsonFields.object;
import static io.ballerina.sonar.JsonFields.string;
import static io.ballerina.sonar.JsonFields.text;

/**
 * Reads the issues of a SARIF 2.1 report: the one that {@code bal scan --report=sarif} saves, or the one that the
 * platform plugin hands to SonarScanner, whose rules also say whether they are core rules or an analyzer's.
 *
 * @since 0.5.0
 */
final class SarifReportReader {
    private static final String SARIF_VERSION_PREFIX = "2.1";
    private static final String RULE_NAME = "name";
    private static final String TOOL_NAME = "Ballerina Scan Tool";

    private SarifReportReader() {
    }

    static boolean isSarif(JsonElement content) {
        if (!content.isJsonObject()) {
            return false;
        }
        JsonObject report = content.getAsJsonObject();
        String version = string(report, "version");
        return version != null && version.startsWith(SARIF_VERSION_PREFIX) && array(report, "runs") != null;
    }

    /**
     * Returns whether a report is a SARIF report of the Ballerina scan tool, as {@code bal scan --report=sarif} and the
     * platform plugin write it.
     *
     * @param content the content of the report
     * @return whether a run of the report names the Ballerina scan tool as its driver
     */
    static boolean isBallerinaScanToolReport(JsonElement content) {
        if (!isSarif(content)) {
            return false;
        }
        for (JsonElement run : array(content.getAsJsonObject(), "runs")) {
            if (run.isJsonObject()
                    && TOOL_NAME.equals(string(object(object(run.getAsJsonObject(), "tool"), "driver"), "name"))) {
                return true;
            }
        }
        return false;
    }

    static List<ReportedIssue> read(JsonObject report, InputFileResolver resolver) {
        List<ReportedIssue> issues = new ArrayList<>();
        for (JsonElement run : array(report, "runs")) {
            if (!run.isJsonObject()) {
                resolver.skip("its run is not a JSON object");
                continue;
            }
            readRun(run.getAsJsonObject(), resolver, issues);
        }
        return issues;
    }

    private static void readRun(JsonObject run, InputFileResolver resolver, List<ReportedIssue> issues) {
        JsonArray results = array(run, "results");
        if (results == null) {
            return;
        }
        JsonArray rules = array(object(object(run, "tool"), "driver"), "rules");
        Map<String, JsonObject> rulesById = new HashMap<>();
        if (rules != null) {
            for (JsonElement rule : rules) {
                String id = rule.isJsonObject() ? string(rule.getAsJsonObject(), "id") : null;
                if (id != null) {
                    rulesById.putIfAbsent(id, rule.getAsJsonObject());
                }
            }
        }
        Map<String, URI> baseIds = baseIds(run);
        for (JsonElement result : results) {
            if (!result.isJsonObject()) {
                resolver.skip("it is not a JSON object");
                continue;
            }
            readResult(result.getAsJsonObject(), rules, rulesById, baseIds, resolver).ifPresent(issues::add);
        }
    }

    private static Map<String, URI> baseIds(JsonObject run) {
        Map<String, URI> baseIds = new HashMap<>();
        JsonObject originalUriBaseIds = object(run, "originalUriBaseIds");
        if (originalUriBaseIds == null) {
            return baseIds;
        }
        for (String id : originalUriBaseIds.keySet()) {
            resolveBaseId(originalUriBaseIds, id, new HashSet<>()).ifPresent(base -> baseIds.put(id, base));
        }
        return baseIds;
    }

    /**
     * Resolves a base to an absolute URI, through the bases that a relative base names in its {@code uriBaseId}. A base
     * that is not a URI, does not resolve to an absolute URI or is part of a cycle is left out, so its paths resolve
     * against the base directory.
     */
    private static Optional<URI> resolveBaseId(JsonObject originalUriBaseIds, String id, Set<String> visited) {
        if (!visited.add(id)) {
            return Optional.empty();
        }
        JsonObject location = object(originalUriBaseIds, id);
        String uri = string(location, "uri");
        if (uri == null) {
            return Optional.empty();
        }
        URI base;
        try {
            base = URI.create(uri);
        } catch (IllegalArgumentException ex) {
            return Optional.empty();
        }
        if (base.isAbsolute()) {
            return Optional.of(base);
        }
        String parentId = string(location, "uriBaseId");
        if (parentId == null) {
            return Optional.empty();
        }
        // An opaque parent, such as urn:x, resolves nothing and gives back the relative base
        return resolveBaseId(originalUriBaseIds, parentId, visited)
                .map(parent -> parent.resolve(base))
                .filter(URI::isAbsolute);
    }

    private static Optional<ReportedIssue> readResult(JsonObject result, JsonArray rules,
                                                      Map<String, JsonObject> rulesById, Map<String, URI> baseIds,
                                                      InputFileResolver resolver) {
        if (isSuppressed(result)) {
            return Optional.empty();
        }
        JsonObject rule = rule(result, rules, rulesById);
        String ruleId = firstNonBlank(string(result, "ruleId"), string(rule, "id"));
        if (ruleId == null) {
            resolver.skip("it has no rule ID");
            return Optional.empty();
        }
        JsonObject physicalLocation = physicalLocation(result);
        JsonObject artifactLocation = object(physicalLocation, "artifactLocation");
        String uri = string(artifactLocation, "uri");
        if (uri == null) {
            resolver.skip("it has no file");
            return Optional.empty();
        }
        Optional<Region> region = region(object(physicalLocation, "region"));
        if (region.isEmpty()) {
            resolver.skip("it has no start line");
            return Optional.empty();
        }
        Optional<InputFile> inputFile = resolver.resolveSarif(uri, string(artifactLocation, "uriBaseId"), baseIds);
        if (inputFile.isEmpty()) {
            return Optional.empty();
        }

        JsonObject properties = object(rule, "properties");
        String shortDescription = text(rule, "shortDescription");
        String message = firstNonBlank(text(result, "message"), shortDescription, ruleId);
        // The platform plugin of 1.0.0-alpha.1 gives the name in the properties of the rule, not in its name
        String ruleName = firstNonBlank(string(rule, RULE_NAME), string(properties, RULE_NAME), shortDescription,
                ruleId);
        String description = firstNonBlank(text(rule, "fullDescription"), shortDescription, message);
        String level = firstNonBlank(string(result, "level"),
                string(object(rule, "defaultConfiguration"), "level"), "warning");
        Severity severity = sonarSeverity(string(properties, ISSUE_SEVERITY)).orElseGet(() -> severity(level));
        return Optional.of(new ReportedIssue(ruleId, inputFile.get(), region.get(), message,
                origin(string(properties, ISSUE_SOURCE)), ruleType(string(properties, ISSUE_RULE_KIND)),
                severity, ruleName, Html.ruleDescription(description, string(rule, "helpUri"))));
    }

    // A suppression without a status is accepted; one that is rejected or under review does not suppress
    private static boolean isSuppressed(JsonObject result) {
        JsonArray suppressions = array(result, "suppressions");
        if (suppressions == null) {
            return false;
        }
        for (JsonElement suppression : suppressions) {
            if (!suppression.isJsonObject()) {
                continue;
            }
            String status = string(suppression.getAsJsonObject(), "status");
            if (status == null || "accepted".equals(status)) {
                return true;
            }
        }
        return false;
    }

    private static JsonObject rule(JsonObject result, JsonArray rules, Map<String, JsonObject> rulesById) {
        Integer ruleIndex = integer(result, "ruleIndex");
        if (rules != null && ruleIndex != null && ruleIndex >= 0 && ruleIndex < rules.size()
                && rules.get(ruleIndex).isJsonObject()) {
            return rules.get(ruleIndex).getAsJsonObject();
        }
        String ruleId = string(result, "ruleId");
        return ruleId == null || ruleId.isBlank() ? null : rulesById.get(ruleId);
    }

    private static JsonObject physicalLocation(JsonObject result) {
        JsonArray locations = array(result, "locations");
        if (locations == null || locations.isEmpty() || !locations.get(0).isJsonObject()) {
            return null;
        }
        return object(locations.get(0).getAsJsonObject(), "physicalLocation");
    }

    /**
     * Converts a SARIF region, with 1-based lines and columns, to a region with 0-based line offsets. A region
     * without columns covers its first line.
     */
    private static Optional<Region> region(JsonObject region) {
        Integer startLine = integer(region, "startLine");
        if (startLine == null || startLine < 1) {
            return Optional.empty();
        }
        Integer startColumn = integer(region, "startColumn");
        Integer endLine = integer(region, "endLine");
        Integer endColumn = integer(region, "endColumn");
        int lastLine = endLine == null ? startLine : endLine;
        if (startColumn == null || endColumn == null || startColumn < 1 || endColumn < 1 || lastLine < startLine) {
            return Optional.of(new Region(startLine, 0, startLine, 0, true));
        }
        return Optional.of(new Region(startLine, startColumn - 1, lastLine, endColumn - 1, false));
    }

    private static Origin origin(String source) {
        if (BUILT_IN.equals(source)) {
            return Origin.BUILT_IN;
        }
        if (EXTERNAL.equals(source)) {
            return Origin.EXTERNAL;
        }
        return Origin.UNKNOWN;
    }

    static RuleType ruleType(String ruleKind) {
        if (BUG.equals(ruleKind)) {
            return RuleType.BUG;
        }
        if (VULNERABILITY.equals(ruleKind)) {
            return RuleType.VULNERABILITY;
        }
        return RuleType.CODE_SMELL;
    }

    // The severity that the platform plugin writes; other SARIF reports do not have it
    private static Optional<Severity> sonarSeverity(String severity) {
        if (severity == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(Severity.valueOf(severity.trim()));
        } catch (IllegalArgumentException ex) {
            return Optional.empty();
        }
    }

    private static Severity severity(String level) {
        return switch (level) {
            case "error" -> Severity.CRITICAL;
            case "note" -> Severity.MINOR;
            case "none" -> Severity.INFO;
            default -> Severity.MAJOR;
        };
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }
}
