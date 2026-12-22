/*
 * Copyright (c) 2024, WSO2 LLC. (http://www.wso2.org) All Rights Reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 */

package io.ballerina.sonar;

import com.google.gson.JsonElement;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import io.ballerina.sonar.ReportedIssue.Region;
import io.ballerina.sonar.internal.RuleGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.sonar.api.batch.fs.InputFile;
import org.sonar.api.batch.fs.TextRange;
import org.sonar.api.batch.rule.ActiveRule;
import org.sonar.api.batch.rule.Severity;
import org.sonar.api.batch.sensor.Sensor;
import org.sonar.api.batch.sensor.SensorContext;
import org.sonar.api.batch.sensor.SensorDescriptor;
import org.sonar.api.batch.sensor.issue.NewExternalIssue;
import org.sonar.api.batch.sensor.issue.NewIssue;
import org.sonar.api.batch.sensor.issue.NewIssueLocation;
import org.sonar.api.issue.impact.SoftwareQuality;
import org.sonar.api.rule.RuleKey;
import org.sonar.api.rule.RuleScope;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

import static io.ballerina.sonar.Constants.ANALYSIS_RESULTS_FILE_PATH;
import static io.ballerina.sonar.Constants.GENERIC_SARIF_REPORT_PATHS;
import static io.ballerina.sonar.Constants.RULE_REPOSITORY_KEY;
import static io.ballerina.sonar.Constants.SARIF_REPORT_PATH;

/**
 * Reports the issues that {@code bal scan} found, read from its SARIF report, or from the legacy JSON results file of
 * platform plugins before 0.5.0. A rule of the {@code ballerina} repository is reported against it, so that the
 * quality profile applies, and any other rule as an external issue of an ad hoc rule.
 *
 * @since 0.1.0
 */
class BallerinaSensor implements Sensor {
    static final String EXTERNAL_ENGINE_ID = "ballerina_external_analyzer";
    private static final long EXTERNAL_REMEDIATION_MINUTES = 10L;
    private static final String CORE_RULE_PREFIX = "ballerina:";
    private static final Set<String> BALLERINA_ORGS = Set.of("ballerina", "ballerinai", "ballerinax");
    private final Logger logger = LoggerFactory.getLogger(BallerinaSensor.class);
    private final BallerinaLanguage language;
    private final Set<String> bundledRuleKeys;
    private final Set<String> adHocRules = new HashSet<>();

    public BallerinaSensor(BallerinaLanguage language) {
        this(language, RuleGenerator.bundledRuleKeys());
    }

    /**
     * Creates a sensor that knows the given rules of the {@code ballerina} repository, which only tell apart, in the
     * log, an inactive rule that the plugin ships from one that the server may not have.
     *
     * @param language        the Ballerina language
     * @param bundledRuleKeys the keys of the rules bundled with the plugin
     */
    BallerinaSensor(BallerinaLanguage language, Set<String> bundledRuleKeys) {
        this.language = language;
        this.bundledRuleKeys = Set.copyOf(bundledRuleKeys);
    }

    @Override
    public void describe(SensorDescriptor descriptor) {
        descriptor.onlyOnLanguage(language.getKey()).name(language.getName() + " Sensor");
    }

    @Override
    public void execute(SensorContext context) {
        Optional<Path> report = reportPath(context);
        if (report.isEmpty()) {
            return;
        }
        Path reportPath = report.get();
        if (isImportedBySonar(context, reportPath)) {
            logger.warn("Skipping the Ballerina report {}, as {} also imports it; set only {} so that each issue "
                    + "is reported once, against the Ballerina rules", reportPath, GENERIC_SARIF_REPORT_PATHS,
                    SARIF_REPORT_PATH);
            return;
        }
        logger.info("Importing the Ballerina report {}", reportPath);
        JsonElement content = readReport(reportPath);
        InputFileResolver resolver = new InputFileResolver(context.fileSystem(), language.getKey());
        List<ReportedIssue> issues;
        if (content.isJsonArray()) {
            issues = LegacyReportReader.read(content.getAsJsonArray(), resolver);
        } else if (SarifReportReader.isSarif(content)) {
            issues = SarifReportReader.read(content.getAsJsonObject(), resolver);
        } else {
            throw new IllegalStateException("The Ballerina report " + reportPath + " is neither a SARIF 2.1 report "
                    + "nor a JSON array of issues; give the SARIF report that bal scan --report=sarif saves");
        }
        SkippedRules skippedRules = new SkippedRules();
        for (ReportedIssue issue : issues) {
            report(context, issue, resolver, skippedRules);
        }
        resolver.logSkipped(logger);
        skippedRules.log(logger);
    }

    /**
     * Returns the report to read: {@code sonar.ballerina.sarifReportPath}, or else the legacy
     * {@code analyzedResultsPath}, resolved against the base directory.
     */
    private Optional<Path> reportPath(SensorContext context) {
        Optional<String> path = context.config().get(SARIF_REPORT_PATH)
                .or(() -> context.config().get(ANALYSIS_RESULTS_FILE_PATH))
                .map(String::trim)
                .filter(value -> !value.isEmpty());
        if (path.isEmpty() && importsBallerinaReport(context)) {
            logger.info("No Ballerina report was given; {} imports the Ballerina issues as external issues",
                    GENERIC_SARIF_REPORT_PATHS);
            return Optional.empty();
        }
        // Reporting no issues would close every open issue and pass the quality gate, so the analysis fails
        if (path.isEmpty()) {
            throw new IllegalStateException("No Ballerina report was given, and " + GENERIC_SARIF_REPORT_PATHS
                    + " lists no report of the Ballerina scan tool; run bal scan --platforms=sonarqube, which runs "
                    + "sonar-scanner with the report, instead of running sonar-scanner directly");
        }
        try {
            return Optional.of(resolve(context, path.get()));
        } catch (InvalidPathException ex) {
            throw new IllegalStateException("The Ballerina report path " + path.get() + " is not a valid path", ex);
        }
    }

    // Only a report of the Ballerina scan tool hands the Ballerina issues to Sonar's import, not another tool's
    private static boolean importsBallerinaReport(SensorContext context) {
        return Arrays.stream(context.config().getStringArray(GENERIC_SARIF_REPORT_PATHS))
                .map(String::trim)
                .filter(value -> !value.isEmpty())
                .anyMatch(value -> {
                    try (Reader reader = Files.newBufferedReader(resolve(context, value), StandardCharsets.UTF_8)) {
                        return SarifReportReader.isBallerinaScanToolReport(JsonParser.parseReader(reader));
                    } catch (IOException | InvalidPathException | JsonParseException ex) {
                        return false;
                    }
                });
    }

    private boolean isImportedBySonar(SensorContext context, Path reportPath) {
        return Arrays.stream(context.config().getStringArray(GENERIC_SARIF_REPORT_PATHS))
                .map(String::trim)
                .filter(value -> !value.isEmpty())
                .anyMatch(value -> {
                    try {
                        return resolve(context, value).equals(reportPath);
                    } catch (InvalidPathException ex) {
                        return false;
                    }
                });
    }

    private static Path resolve(SensorContext context, String path) {
        return context.fileSystem().baseDir().toPath().resolve(path).toAbsolutePath().normalize();
    }

    private static JsonElement readReport(Path reportPath) {
        String content;
        try {
            content = Files.readString(reportPath, StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new IllegalStateException("Unable to read the Ballerina report " + reportPath + ": " + ex, ex);
        }
        try {
            return JsonParser.parseString(content);
        } catch (JsonParseException ex) {
            throw new IllegalStateException("The Ballerina report " + reportPath + " is not valid JSON: "
                    + ex.getMessage(), ex);
        }
    }

    private void report(SensorContext context, ReportedIssue issue, InputFileResolver resolver,
                        SkippedRules skippedRules) {
        RuleKey ruleKey = RuleKey.of(RULE_REPOSITORY_KEY, issue.ruleId());
        boolean builtIn = switch (issue.origin()) {
            case BUILT_IN -> true;
            case EXTERNAL -> false;
            case UNKNOWN -> isBallerinaRule(issue.ruleId());
        };
        if (builtIn) {
            ActiveRule activeRule = context.activeRules().find(ruleKey);
            // SonarQube drops the issue of an inactive rule without a word, so it is skipped here and logged
            if (activeRule == null) {
                skippedRules.addInactive(issue.ruleId(), bundledRuleKeys.contains(issue.ruleId()));
                return;
            }
            if (!appliesTo(activeRule, issue.inputFile())) {
                skippedRules.addOutOfScope(issue.ruleId());
                return;
            }
        }
        try {
            if (builtIn) {
                NewIssue newIssue = context.newIssue().forRule(ruleKey);
                newIssue.at(location(newIssue.newLocation(), issue, resolver)).save();
            } else {
                reportExternal(context, issue, resolver);
            }
        } catch (IllegalArgumentException ex) {
            // Thrown by selectLine for a line the file does not have
            resolver.skip("its line is outside its file");
        }
    }

    /**
     * Returns whether a rule is a rule of the {@code ballerina} repository, as the scan tool decides the source of an
     * issue: a core rule {@code ballerina:<n>}, or a rule of an analyzer of the {@code ballerina}, {@code ballerinai}
     * or {@code ballerinax} organization, {@code <org>/<name>:<n>}.
     *
     * @param ruleId the ID of the rule
     * @return whether the rule is a rule of the {@code ballerina} repository
     */
    static boolean isBallerinaRule(String ruleId) {
        int slash = ruleId.indexOf('/');
        if (slash < 0) {
            return ruleId.startsWith(CORE_RULE_PREFIX);
        }
        return BALLERINA_ORGS.contains(ruleId.substring(0, slash));
    }

    private static boolean appliesTo(ActiveRule rule, InputFile file) {
        RuleScope otherScope = file.type() == InputFile.Type.TEST ? RuleScope.MAIN : RuleScope.TEST;
        return !otherScope.name().equals(rule.internalKey());
    }

    /**
     * Counts the issues skipped because their rule does not apply to the kind of their file, or is not active. The
     * latter are split by whether the plugin ships the rule: one it ships is most likely deactivated in the quality
     * profile, and one it does not may be missing from the server.
     */
    private static final class SkippedRules {
        private final Map<String, Integer> shipped = new TreeMap<>();
        private final Map<String, Integer> notShipped = new TreeMap<>();
        private final Map<String, Integer> outOfScope = new TreeMap<>();

        void addInactive(String ruleId, boolean bundled) {
            (bundled ? shipped : notShipped).merge(ruleId, 1, Integer::sum);
        }

        void addOutOfScope(String ruleId) {
            outOfScope.merge(ruleId, 1, Integer::sum);
        }

        void log(Logger logger) {
            if (!outOfScope.isEmpty()) {
                logger.info("Skipped {} Ballerina issues of rules that apply only to main files, or only to test "
                        + "files: {}", total(outOfScope), outOfScope);
            }
            if (!shipped.isEmpty()) {
                logger.info("Skipped {} Ballerina issues of rules that the quality profile does not activate: {}",
                        total(shipped), shipped);
            }
            if (!notShipped.isEmpty()) {
                logger.warn("Skipped {} Ballerina issues of rules that are not active and that this version of the "
                        + "Ballerina plugin does not ship: {}. The server may not have these rules; update the "
                        + "Ballerina plugin on the server, or activate them in the quality profile",
                        total(notShipped), notShipped);
            }
        }

        private static int total(Map<String, Integer> counts) {
            return counts.values().stream().mapToInt(Integer::intValue).sum();
        }
    }

    private void reportExternal(SensorContext context, ReportedIssue issue, InputFileResolver resolver) {
        SoftwareQuality softwareQuality = switch (issue.type()) {
            case BUG -> SoftwareQuality.RELIABILITY;
            case VULNERABILITY -> SoftwareQuality.SECURITY;
            default -> SoftwareQuality.MAINTAINABILITY;
        };
        org.sonar.api.issue.impact.Severity impactSeverity = impactSeverity(issue.severity());
        NewExternalIssue externalIssue = context.newExternalIssue()
                .engineId(EXTERNAL_ENGINE_ID)
                .ruleId(issue.ruleId())
                .type(issue.type())
                .severity(issue.severity())
                .addImpact(softwareQuality, impactSeverity)
                .remediationEffortMinutes(EXTERNAL_REMEDIATION_MINUTES);
        // Built before the ad hoc rule, so that an issue on a line outside its file does not leave a rule behind
        NewIssueLocation location = location(externalIssue.newLocation(), issue, resolver);
        if (adHocRules.add(issue.ruleId())) {
            context.newAdHocRule()
                    .engineId(EXTERNAL_ENGINE_ID)
                    .ruleId(issue.ruleId())
                    .name(issue.ruleName())
                    .type(issue.type())
                    .severity(issue.severity())
                    .addDefaultImpact(softwareQuality, impactSeverity)
                    .description(issue.ruleDescription())
                    .save();
        }
        externalIssue.at(location).save();
    }

    private static NewIssueLocation location(NewIssueLocation location, ReportedIssue issue,
                                             InputFileResolver resolver) {
        InputFile inputFile = issue.inputFile();
        return location.on(inputFile).at(range(inputFile, issue.region(), resolver)).message(issue.message());
    }

    private static TextRange range(InputFile inputFile, Region region, InputFileResolver resolver) {
        if (region.wholeLine()) {
            return inputFile.selectLine(region.startLine());
        }
        try {
            return inputFile.newRange(region.startLine(), region.startOffset(), region.endLine(),
                    region.endOffset());
        } catch (IllegalArgumentException ex) {
            TextRange line = inputFile.selectLine(region.startLine());
            resolver.movedToLine();
            return line;
        }
    }

    private static org.sonar.api.issue.impact.Severity impactSeverity(Severity severity) {
        return switch (severity) {
            case BLOCKER -> org.sonar.api.issue.impact.Severity.BLOCKER;
            case CRITICAL -> org.sonar.api.issue.impact.Severity.HIGH;
            case MAJOR -> org.sonar.api.issue.impact.Severity.MEDIUM;
            case MINOR -> org.sonar.api.issue.impact.Severity.LOW;
            case INFO -> org.sonar.api.issue.impact.Severity.INFO;
        };
    }
}
