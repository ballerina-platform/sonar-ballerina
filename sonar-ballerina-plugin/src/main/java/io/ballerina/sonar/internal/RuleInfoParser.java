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

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.gson.TypeAdapter;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import com.google.gson.stream.JsonWriter;
import io.ballerina.sonar.SonarBallerinaException;
import io.ballerina.sonar.internal.RuleInfo.Impact;
import io.ballerina.sonar.internal.RuleInfo.Lifecycle;
import io.ballerina.sonar.internal.RuleInfo.Owasp;
import io.ballerina.sonar.internal.RuleInfo.Rule;
import io.ballerina.sonar.internal.RuleInfo.Sonar;
import io.ballerina.sonar.internal.RuleInfo.Stage;
import io.ballerina.sonar.internal.RuleInfo.Standards;
import io.ballerina.sonar.internal.RuleMetadata.Remediation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.sonar.api.issue.impact.Severity;
import org.sonar.api.issue.impact.SoftwareQuality;
import org.sonar.api.rule.RuleScope;
import org.sonar.api.rule.RuleStatus;
import org.sonar.api.rules.CleanCodeAttribute;
import org.sonar.api.rules.RuleType;
import org.sonar.api.server.debt.DebtRemediationFunction;
import org.sonar.api.server.rule.RuleTagFormat;
import org.sonar.api.server.rule.RulesDefinition.OwaspTop10;
import org.sonar.api.utils.Duration;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Parses the platform-neutral rule-info.json into the rules of the Ballerina rule repository, deriving the SonarQube
 * metadata from the generic fields of each rule and its {@code sonar} extension.
 */
public final class RuleInfoParser {

    static final String SUPPORTED_SCHEMA_MAJOR_VERSION = "1";

    private static final Logger LOGGER = LoggerFactory.getLogger(RuleInfoParser.class);
    private static final Pattern SCHEMA_VERSION = Pattern.compile("(0|[1-9]\\d*)\\.(0|[1-9]\\d*)");
    // Gson narrows an out-of-range number to an int, so a CWE or OWASP category such as 4294967297 would become 1
    private static final TypeAdapter<Integer> EXACT_INTEGER = new TypeAdapter<>() {
        @Override
        public void write(JsonWriter out, Integer value) throws IOException {
            out.value(value);
        }

        @Override
        public Integer read(JsonReader in) throws IOException {
            if (in.peek() == JsonToken.NULL) {
                in.nextNull();
                return null;
            }
            try {
                return new BigDecimal(in.nextString()).intValueExact();
            } catch (NumberFormatException | ArithmeticException e) {
                return null;
            }
        }
    };
    private static final Gson GSON = new GsonBuilder().registerTypeAdapter(Integer.class, EXACT_INTEGER).create();
    private static final int OWASP_TOP_10_YEAR = 2025;
    private static final int OWASP_TOP_10_SIZE = 10;
    private static final int HOURS_IN_DAY = 24;

    private RuleInfoParser() {
    }

    /**
     * Parses rule-info.json, skipping a rule that has no key or name, and falling back to defaults for invalid
     * values so that a single bad entry does not stop SonarQube from starting.
     *
     * @param json the content of rule-info.json
     * @return the rules, in the order of the file
     * @throws SonarBallerinaException if the content is not a rule-info.json of a supported schema version, or has
     *                                 no valid rule
     */
    public static List<RuleMetadata> parse(String json) throws SonarBallerinaException {
        try {
            return parse(JsonParser.parseString(json));
        } catch (JsonParseException e) {
            throw new SonarBallerinaException("Failed to parse rule-info.json", e);
        }
    }

    /**
     * Parses rule-info.json that is already read as JSON, as {@link #parse(String)} does.
     *
     * @param root the content of rule-info.json
     * @return the rules, in the order of the file
     * @throws SonarBallerinaException if the content is not a rule-info.json of a supported schema version, or has
     *                                 no valid rule
     */
    static List<RuleMetadata> parse(JsonElement root) throws SonarBallerinaException {
        if (root == null || !root.isJsonObject()) {
            throw new SonarBallerinaException("rule-info.json is not an object with a schemaVersion and rules");
        }
        JsonObject ruleInfo = root.getAsJsonObject();
        checkSchemaVersion(ruleInfo.get("schemaVersion"));
        JsonElement ruleElements = ruleInfo.get("rules");
        if (ruleElements == null || !ruleElements.isJsonArray()) {
            throw new SonarBallerinaException("rule-info.json has no rules");
        }
        List<RuleMetadata> rules = new ArrayList<>();
        Set<String> ruleKeys = new HashSet<>();
        int index = 0;
        for (JsonElement ruleElement : ruleElements.getAsJsonArray()) {
            index++;
            Rule rule;
            try {
                rule = GSON.fromJson(ruleElement, Rule.class);
            } catch (JsonParseException | IllegalStateException | NumberFormatException e) {
                LOGGER.warn("Skipping rule {} in rule-info.json, which is invalid: {}", index, e.getMessage());
                continue;
            }
            if (rule == null || isBlank(rule.key()) || isBlank(rule.name())) {
                LOGGER.warn("Skipping rule {} in rule-info.json, which has no key or name", index);
                continue;
            }
            String key = rule.key().strip();
            if (!ruleKeys.add(key)) {
                LOGGER.warn("Skipping the duplicate rule {} in rule-info.json", key);
                continue;
            }
            rules.add(toRuleMetadata(key, rule));
        }
        if (rules.isEmpty()) {
            throw new SonarBallerinaException("rule-info.json has no valid rules");
        }
        return rules;
    }

    private static void checkSchemaVersion(JsonElement schemaVersion) throws SonarBallerinaException {
        if (schemaVersion == null || !schemaVersion.isJsonPrimitive()
                || !schemaVersion.getAsJsonPrimitive().isString()) {
            throw new SonarBallerinaException("rule-info.json has no schemaVersion string");
        }
        String version = schemaVersion.getAsString();
        Matcher matcher = SCHEMA_VERSION.matcher(version);
        if (!matcher.matches()) {
            throw new SonarBallerinaException("Invalid rule-info.json schema version '" + version + "'");
        }
        if (!SUPPORTED_SCHEMA_MAJOR_VERSION.equals(matcher.group(1))) {
            throw new SonarBallerinaException("Unsupported rule-info.json schema version " + version
                    + ". This plugin supports version " + SUPPORTED_SCHEMA_MAJOR_VERSION + ".x");
        }
    }

    private static RuleMetadata toRuleMetadata(String key, Rule rule) {
        Sonar sonar = rule.extensions() == null ? null : rule.extensions().sonar();
        String title = sonar != null && !isBlank(sonar.title()) ? sonar.title().strip() : rule.name().strip();
        RuleType type = parseEnum(RuleType.class, rule.kind(), key, "kind");
        if (type == null) {
            type = RuleType.CODE_SMELL;
        }
        Severity impactSeverity = parseEnum(Severity.class, rule.severity(), key, "severity");
        if (impactSeverity == null) {
            impactSeverity = Severity.MEDIUM;
        }
        Map<SoftwareQuality, Severity> impacts = new EnumMap<>(SoftwareQuality.class);
        if (type != RuleType.SECURITY_HOTSPOT) {
            impacts.put(toSoftwareQuality(type), impactSeverity);
        }
        if (sonar != null) {
            impacts.putAll(parseImpacts(sonar.impacts(), key));
        }

        Standards standards = rule.standards();
        List<Integer> cwe = standards == null || standards.cwe() == null ? List.of()
                : standards.cwe().stream().filter(Objects::nonNull).filter(id -> id > 0).distinct().toList();
        List<OwaspTop10> owasp = standards == null ? List.of() : parseOwaspCategories(standards.owasp(), key);
        Lifecycle lifecycle = rule.lifecycle();
        String helpUri = rule.helpUri();
        return new RuleMetadata(
                key,
                title,
                type,
                toStatus(lifecycle),
                toSonarSeverity(impactSeverity),
                impacts,
                sonar == null ? null : parseEnum(CleanCodeAttribute.class, sonar.cleanCodeAttribute(), key,
                        "clean code attribute"),
                sonar == null ? RuleScope.ALL : parseScope(sonar.scope(), key),
                toRemediation(sonar, rule.remediationEffort(), key),
                toTags(rule.tags(), cwe, owasp, key),
                cwe,
                owasp,
                RuleDescriptionRenderer.render(lifecycleNotice(key, lifecycle),
                        isBlank(rule.fullDescription()) ? rule.description() : rule.fullDescription(),
                        nonBlank(rule.exceptions()), rule.examples(), sonar == null ? null : sonar.moreInfo(),
                        title, helpUri, cwe, owasp));
    }

    /**
     * Keeps deprecated and removed rules registered, so that projects on the versions that still report them keep
     * their issues.
     */
    private static RuleStatus toStatus(Lifecycle lifecycle) {
        if (lifecycle != null && (lifecycle.removed() != null || lifecycle.deprecated() != null)) {
            return RuleStatus.DEPRECATED;
        }
        return RuleStatus.READY;
    }

    /**
     * Returns the Markdown notice shown at the top of the description of a deprecated or removed rule.
     */
    static String lifecycleNotice(String key, Lifecycle lifecycle) {
        if (lifecycle == null) {
            return null;
        }
        if (lifecycle.removed() != null) {
            return notice(key, lifecycle.removed(), "**Removed:** this rule is no longer reported from ",
                    ". Projects on earlier versions still report it.");
        }
        if (lifecycle.deprecated() != null) {
            return notice(key, lifecycle.deprecated(), "**Deprecated:** this rule will be removed. It is deprecated "
                    + "from ", ".");
        }
        return null;
    }

    private static String notice(String key, Stage stage, String prefix, String suffix) {
        List<String> versions = new ArrayList<>();
        if (!isBlank(stage.distribution())) {
            versions.add("Ballerina " + stage.distribution().strip());
        }
        if (!isBlank(stage.scanTool())) {
            versions.add("scan tool " + stage.scanTool().strip());
        }
        int separator = key.lastIndexOf(':');
        if (!isBlank(stage.library()) && separator > 0) {
            versions.add(key.substring(0, separator) + " " + stage.library().strip());
        }
        StringBuilder notice = new StringBuilder();
        if (versions.isEmpty()) {
            notice.append(prefix, 0, prefix.lastIndexOf(" from ")).append(suffix);
        } else {
            notice.append(prefix).append(joinVersions(versions)).append(suffix);
        }
        if (!isBlank(stage.reason())) {
            notice.append(' ').append(stage.reason().strip());
        }
        if (!isBlank(stage.replacedBy())) {
            notice.append(" Use the rule `").append(stage.replacedBy().strip()).append("` instead.");
        }
        return notice.toString();
    }

    private static String joinVersions(List<String> versions) {
        if (versions.size() == 1) {
            return versions.get(0);
        }
        return String.join(", ", versions.subList(0, versions.size() - 1)) + " and " + versions.get(
                versions.size() - 1);
    }

    /**
     * Returns the tags of the rule followed by the tags of its security standards. A tag that SonarQube would
     * reject is skipped, since SonarQube fails to start on it.
     */
    private static List<String> toTags(List<String> tags, List<Integer> cwe, List<OwaspTop10> owasp, String key) {
        Set<String> derived = new LinkedHashSet<>();
        for (String tag : nonBlank(tags)) {
            String normalized = tag.toLowerCase(Locale.ROOT);
            if (RuleTagFormat.isValid(normalized)) {
                derived.add(normalized);
            } else {
                LOGGER.warn("Ignoring the invalid tag '{}' of the rule {}", tag, key);
            }
        }
        if (!cwe.isEmpty()) {
            derived.add("cwe");
            cwe.forEach(id -> derived.add("cwe-" + id));
        }
        owasp.forEach(category -> derived.add(String.format(Locale.ROOT, "owasp-%d-a%02d", OWASP_TOP_10_YEAR,
                Integer.parseInt(category.name().substring(1)))));
        return List.copyOf(derived);
    }

    /**
     * Returns the remediation of the {@code sonar} extension, or else the constant cost of the remediation effort of
     * the rule, as the scan tool documents it for SonarQube.
     */
    private static Remediation toRemediation(Sonar sonar, String remediationEffort, String key) {
        Remediation remediation = sonar == null ? null : parseRemediation(sonar.remediation(), key);
        if (remediation != null) {
            return remediation;
        }
        RemediationEffort effort = parseEnum(RemediationEffort.class, remediationEffort, key, "remediation effort");
        return effort == null ? null
                : new Remediation(DebtRemediationFunction.Type.CONSTANT_ISSUE, effort.duration, null, null);
    }

    private static Remediation parseRemediation(RuleInfo.Remediation remediation, String key) {
        if (remediation == null) {
            return null;
        }
        String constantCost = strip(remediation.constantCost());
        String linearFactor = strip(remediation.linearFactor());
        String linearOffset = strip(remediation.linearOffset());
        String linearDesc = strip(remediation.linearDesc());
        String func = remediation.func() == null ? "" : remediation.func().strip().toLowerCase(Locale.ROOT);
        if (func.isEmpty() && constantCost == null && linearFactor == null && linearOffset == null) {
            return null;
        }
        String missingField;
        switch (func) {
            case "constant/issue", "" -> missingField = constantCost == null ? "constantCost" : null;
            case "linear" -> missingField = linearFactor == null ? "linearFactor" : null;
            case "linear with offset" -> missingField = linearFactor == null ? "linearFactor"
                    : linearOffset == null ? "linearOffset" : null;
            default -> {
                LOGGER.warn("Ignoring the remediation of the rule {}, since its func '{}' is not 'Constant/Issue', "
                        + "'Linear' or 'Linear with offset'", key, remediation.func());
                return null;
            }
        }
        if (missingField != null) {
            LOGGER.warn("Ignoring the remediation of the rule {}, since it has no {}", key, missingField);
            return null;
        }
        Remediation parsed = switch (func) {
            case "linear" -> new Remediation(DebtRemediationFunction.Type.LINEAR, null, linearFactor, linearDesc);
            case "linear with offset" -> new Remediation(DebtRemediationFunction.Type.LINEAR_OFFSET, linearOffset,
                    linearFactor, linearDesc);
            default -> new Remediation(DebtRemediationFunction.Type.CONSTANT_ISSUE, constantCost, null, null);
        };
        for (String effort : new String[]{parsed.baseEffort(), parsed.gapMultiplier()}) {
            if (effort != null && !isValidEffort(effort)) {
                LOGGER.warn("Ignoring the remediation of the rule {}, since its effort '{}' is invalid", key, effort);
                return null;
            }
        }
        return parsed;
    }

    private static boolean isValidEffort(String effort) {
        try {
            Duration.decode(effort, HOURS_IN_DAY);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static Map<SoftwareQuality, Severity> parseImpacts(List<Impact> impacts, String key) {
        Map<SoftwareQuality, Severity> parsed = new EnumMap<>(SoftwareQuality.class);
        if (impacts == null) {
            return parsed;
        }
        for (Impact impact : impacts) {
            if (impact == null) {
                continue;
            }
            SoftwareQuality quality = parseEnum(SoftwareQuality.class, impact.softwareQuality(), key,
                    "software quality");
            Severity severity = parseEnum(Severity.class, impact.severity(), key, "impact severity");
            if (quality != null && severity != null) {
                parsed.put(quality, severity);
            }
        }
        return parsed;
    }

    private static RuleScope parseScope(String scope, String key) {
        if (isBlank(scope)) {
            return RuleScope.ALL;
        }
        return switch (scope.strip().toUpperCase(Locale.ROOT)) {
            case "ALL" -> RuleScope.ALL;
            case "MAIN" -> RuleScope.MAIN;
            case "TEST", "TESTS" -> RuleScope.TEST;
            default -> {
                LOGGER.warn("Ignoring the invalid scope '{}' of the rule {}", scope, key);
                yield RuleScope.ALL;
            }
        };
    }

    private static List<OwaspTop10> parseOwaspCategories(List<Owasp> owasp, String key) {
        if (owasp == null) {
            return List.of();
        }
        List<OwaspTop10> parsed = new ArrayList<>();
        for (Owasp entry : owasp) {
            if (entry == null || entry.year() == null || entry.year() != OWASP_TOP_10_YEAR
                    || entry.categories() == null) {
                continue;
            }
            for (Integer category : entry.categories()) {
                if (category == null || category < 1 || category > OWASP_TOP_10_SIZE) {
                    LOGGER.warn("Ignoring the invalid OWASP Top 10 category '{}' of the rule {}", category, key);
                    continue;
                }
                OwaspTop10 value = OwaspTop10.valueOf("A" + category);
                if (!parsed.contains(value)) {
                    parsed.add(value);
                }
            }
        }
        return parsed;
    }

    private static <E extends Enum<E>> E parseEnum(Class<E> enumType, String value, String key, String field) {
        if (isBlank(value)) {
            return null;
        }
        try {
            return Enum.valueOf(enumType, value.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            LOGGER.warn("Ignoring the invalid {} '{}' of the rule {}", field, value, key);
            return null;
        }
    }

    static SoftwareQuality toSoftwareQuality(RuleType type) {
        return switch (type) {
            case BUG -> SoftwareQuality.RELIABILITY;
            case VULNERABILITY, SECURITY_HOTSPOT -> SoftwareQuality.SECURITY;
            case CODE_SMELL -> SoftwareQuality.MAINTAINABILITY;
        };
    }

    /**
     * Maps the severity of the multi-quality rule mode, which rule-info.json uses, to the severity of the standard
     * experience.
     */
    private static String toSonarSeverity(Severity severity) {
        return switch (severity) {
            case BLOCKER -> org.sonar.api.rule.Severity.BLOCKER;
            case HIGH -> org.sonar.api.rule.Severity.CRITICAL;
            case MEDIUM -> org.sonar.api.rule.Severity.MAJOR;
            case LOW -> org.sonar.api.rule.Severity.MINOR;
            case INFO -> org.sonar.api.rule.Severity.INFO;
        };
    }

    private enum RemediationEffort {
        TRIVIAL("5min"),
        EASY("10min"),
        MEDIUM("20min"),
        MAJOR("1h"),
        HIGH("3h"),
        COMPLEX("1d");

        private final String duration;

        RemediationEffort(String duration) {
            this.duration = duration;
        }
    }

    private static List<String> nonBlank(List<String> values) {
        return values == null ? List.of() : values.stream().filter(v -> !isBlank(v)).map(String::strip).toList();
    }

    private static String strip(String value) {
        return isBlank(value) ? null : value.strip();
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
