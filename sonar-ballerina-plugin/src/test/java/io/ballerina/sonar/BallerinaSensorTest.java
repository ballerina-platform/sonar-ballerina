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

import com.sonarsource.scanner.engine.sensor.test.fixtures.SensorContextTester;
import org.sonar.api.batch.fs.InputFile;
import org.sonar.api.batch.fs.TextRange;
import org.sonar.api.batch.rule.ActiveRule;
import org.sonar.api.batch.rule.ActiveRules;
import org.sonar.api.batch.rule.Severity;
import org.sonar.api.batch.sensor.issue.ExternalIssue;
import org.sonar.api.batch.sensor.issue.Issue;
import org.sonar.api.batch.sensor.issue.IssueLocation;
import org.sonar.api.batch.sensor.rule.AdHocRule;
import org.sonar.api.issue.impact.SoftwareQuality;
import org.sonar.api.rule.RuleKey;
import org.sonar.api.rules.RuleType;
import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.Test;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * {@code BallerinaSensorTest} is the test class for the {@link BallerinaSensor}.
 *
 * @since 0.1.0
 */
public class BallerinaSensorTest extends AbstractSensorTest {
    private static final String LEGACY_REPORT = "ballerina-static-code-analysis-results.json";
    private static final String SARIF_REPORT = "report.sarif";

    private final List<Path> tempDirs = new ArrayList<>();

    @AfterMethod
    public void tearDown() throws IOException {
        for (Path tempDir : tempDirs) {
            try (Stream<Path> paths = Files.walk(tempDir)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(path);
                }
            }
        }
        tempDirs.clear();
    }

    @Test(description = "Test the BallerinaSensor with the legacy results file")
    void testLegacyReport() throws IOException {
        Path projectDir = project();
        String report = Files.readString(testResources.resolve("ballerina-project-with-report")
                        .resolve(LEGACY_REPORT + ".template"), StandardCharsets.UTF_8)
                .replace("__file_path__", projectDir.resolve("main.bal").toAbsolutePath().toString()
                        .replace("\\", "\\\\"));
        Path reportFile = Files.writeString(projectDir.resolve(LEGACY_REPORT), report, StandardCharsets.UTF_8);
        SensorContextTester context = context(projectDir, "ballerina-1",
                "ballerina-example_module_static_code_analyzer-1", "ballerinax-example_module_static_code_analyzer-1");
        context.settings().setProperty("analyzedResultsPath", reportFile.toString());

        sensor().execute(context);

        List<Issue> issues = context.allIssues().stream().toList();
        Assert.assertEquals(issues.size(), 3);
        assertIssue(issues.get(0), "ballerina:ballerina-1", "Avoid checkpanic", 21, 17, 21, 39);
        assertIssue(issues.get(1), "ballerina:ballerina-example_module_static_code_analyzer-1", "rule 1",
                17, 0, 22, 1);
        assertIssue(issues.get(2), "ballerina:ballerinax-example_module_static_code_analyzer-1", "rule 1",
                17, 0, 22, 1);
        List<AdHocRule> adHocRules = context.allAdHocRules().stream().toList();
        Assert.assertEquals(adHocRules.size(), 1);
        AdHocRule adHocRule = adHocRules.get(0);
        Assert.assertEquals(adHocRule.severity(), Severity.MAJOR);
        Assert.assertEquals(adHocRule.type(), RuleType.CODE_SMELL);
        Assert.assertEquals(adHocRule.defaultImpacts(), Map.of(SoftwareQuality.MAINTAINABILITY,
                org.sonar.api.issue.impact.Severity.MEDIUM));
        Assert.assertEquals(adHocRule.name(), "exampleOrg-example_module_static_code_analyzer-1");
        Assert.assertEquals(adHocRule.description(), "rule 1");
        Assert.assertEquals(adHocRule.engineId(), BallerinaSensor.EXTERNAL_ENGINE_ID);
        Assert.assertEquals(adHocRule.ruleId(), "exampleOrg-example_module_static_code_analyzer-1");
        List<ExternalIssue> externalIssues = context.allExternalIssues().stream().toList();
        Assert.assertEquals(externalIssues.size(), 1);
        ExternalIssue externalIssue = externalIssues.get(0);
        Assert.assertEquals(externalIssue.severity(), Severity.MAJOR);
        Assert.assertEquals(externalIssue.type(), RuleType.CODE_SMELL);
        Assert.assertEquals(externalIssue.engineId(), BallerinaSensor.EXTERNAL_ENGINE_ID);
        assertLocation(externalIssue.primaryLocation(), "rule 1", 17, 0, 22, 1);
    }

    @Test(description = "Test the BallerinaSensor with the SARIF report that the platform plugin hands off")
    void testSarifReport() throws IOException {
        Path projectDir = project();
        Path reportFile = Files.writeString(projectDir.resolve(SARIF_REPORT), """
                {
                  "version": "2.1.0",
                  "runs": [{
                    "tool": {"driver": {"name": "Ballerina Scan Tool", "rules": [
                      {"id": "ballerina:1", "shortDescription": {"text": "Avoid checkpanic"},
                       "properties": {"ruleKind": "CODE_SMELL", "source": "BUILT_IN"}},
                      {"id": "exampleOrg/example:1", "name": "Example rule",
                       "shortDescription": {"text": "Avoid <this>"},
                       "fullDescription": {"text": "Avoid <this> & that"},
                       "helpUri": "https://example.com/rules/1",
                       "defaultConfiguration": {"level": "error"},
                       "properties": {"ruleKind": "BUG", "source": "EXTERNAL"}}
                    ]}},
                    "originalUriBaseIds": {"%SRCROOT%": {"uri": "__root__"}},
                    "results": [
                      {"ruleId": "ballerina:1", "ruleIndex": 0, "message": {"text": "Avoid checkpanic"},
                       "locations": [{"physicalLocation": {
                         "artifactLocation": {"uri": "main.bal", "uriBaseId": "%SRCROOT%"},
                         "region": {"startLine": 21, "startColumn": 18, "endLine": 21, "endColumn": 40}}}]},
                      {"ruleId": "exampleOrg/example:1", "ruleIndex": 1, "message": {"text": "Example rule"},
                       "locations": [{"physicalLocation": {
                         "artifactLocation": {"uri": "main.bal", "uriBaseId": "%SRCROOT%"},
                         "region": {"startLine": 17}}}]},
                      {"ruleId": "ballerina:1", "ruleIndex": 0, "message": {"text": "Avoid checkpanic"},
                       "suppressions": [{"kind": "inSource"}],
                       "locations": [{"physicalLocation": {
                         "artifactLocation": {"uri": "main.bal", "uriBaseId": "%SRCROOT%"},
                         "region": {"startLine": 21, "startColumn": 18, "endLine": 21, "endColumn": 40}}}]},
                      {"ruleId": "ballerina:1", "ruleIndex": 0, "message": {"text": "Avoid checkpanic"},
                       "locations": [{"physicalLocation": {
                         "artifactLocation": {"uri": "other.bal", "uriBaseId": "%SRCROOT%"},
                         "region": {"startLine": 1}}}]}
                    ]
                  }]
                }
                """.replace("__root__", projectDir.toAbsolutePath().toUri().toString()), StandardCharsets.UTF_8);
        SensorContextTester context = context(projectDir);
        context.settings().setProperty(Constants.SARIF_REPORT_PATH, reportFile.toString());

        sensor().execute(context);

        List<Issue> issues = context.allIssues().stream().toList();
        Assert.assertEquals(issues.size(), 1);
        assertIssue(issues.get(0), "ballerina:ballerina:1", "Avoid checkpanic", 21, 17, 21, 39);
        AdHocRule adHocRule = context.allAdHocRules().iterator().next();
        Assert.assertEquals(adHocRule.name(), "Example rule");
        Assert.assertEquals(adHocRule.type(), RuleType.BUG);
        Assert.assertEquals(adHocRule.severity(), Severity.CRITICAL);
        Assert.assertEquals(adHocRule.description(), "<p>Avoid &lt;this&gt; &amp; that</p>"
                + "<p><a href=\"https://example.com/rules/1\">Learn more about this rule</a></p>");
        List<ExternalIssue> externalIssues = context.allExternalIssues().stream().toList();
        Assert.assertEquals(externalIssues.size(), 1);
        Assert.assertEquals(externalIssues.get(0).ruleId(), "exampleOrg/example:1");
        Assert.assertEquals(externalIssues.get(0).impacts(), Map.of(SoftwareQuality.RELIABILITY,
                org.sonar.api.issue.impact.Severity.HIGH));
        TextRange line = externalIssues.get(0).primaryLocation().textRange();
        Assert.assertNotNull(line);
        Assert.assertEquals(line.start().line(), 17);
        Assert.assertEquals(line.end().line(), 17);
    }

    @Test(description = "Test that a base chained to another base is resolved, and that only accepted "
            + "suppressions suppress a result")
    void testSarifReportWithChainedBaseAndSuppressionStatus() throws IOException {
        Path projectDir = project().toAbsolutePath();
        URI root = Objects.requireNonNull(projectDir.getParent()).toUri();
        Path reportFile = Files.writeString(projectDir.resolve(SARIF_REPORT), """
                {
                  "version": "2.1.0",
                  "runs": [{
                    "tool": {"driver": {"name": "Ballerina Scan Tool", "rules": [
                      {"id": "ballerina:1", "properties": {"ruleKind": "CODE_SMELL", "source": "BUILT_IN"}}
                    ]}},
                    "originalUriBaseIds": {
                      "ROOT": {"uri": "__root__"},
                      "PROJECT": {"uri": "__project__", "uriBaseId": "ROOT"},
                      "LOOP": {"uri": "loop/", "uriBaseId": "LOOP"}
                    },
                    "results": [
                      {"ruleId": "ballerina:1", "message": {"text": "Rejected"},
                       "suppressions": [{"kind": "external", "status": "rejected"}],
                       "locations": [{"physicalLocation": {
                         "artifactLocation": {"uri": "main.bal", "uriBaseId": "PROJECT"},
                         "region": {"startLine": 21, "startColumn": 18, "endLine": 21, "endColumn": 40}}}]},
                      {"ruleId": "ballerina:1", "message": {"text": "Accepted"},
                       "suppressions": [{"kind": "external", "status": "accepted"}],
                       "locations": [{"physicalLocation": {
                         "artifactLocation": {"uri": "main.bal", "uriBaseId": "PROJECT"},
                         "region": {"startLine": 21, "startColumn": 18, "endLine": 21, "endColumn": 40}}}]},
                      {"ruleId": "ballerina:1", "message": {"text": "Cycle"},
                       "locations": [{"physicalLocation": {
                         "artifactLocation": {"uri": "main.bal", "uriBaseId": "LOOP"},
                         "region": {"startLine": 21, "startColumn": 18, "endLine": 21, "endColumn": 40}}}]}
                    ]
                  }]
                }
                """.replace("__root__", root.toString())
                .replace("__project__", root.relativize(projectDir.toUri()).toString()), StandardCharsets.UTF_8);
        SensorContextTester context = context(projectDir);
        context.settings().setProperty(Constants.SARIF_REPORT_PATH, reportFile.toString());

        sensor().execute(context);

        List<Issue> issues = context.allIssues().stream().toList();
        Assert.assertEquals(issues.size(), 2);
        assertIssue(issues.get(0), "ballerina:ballerina:1", "Rejected", 21, 17, 21, 39);
        assertIssue(issues.get(1), "ballerina:ballerina:1", "Cycle", 21, 17, 21, 39);
    }

    @Test(description = "Test that a rule of a report without a source is classified by its ID as the scan tool "
            + "classifies it, so that an inactive Ballerina rule is never reported as an external issue")
    void testSarifReportWithoutSource() throws IOException {
        Path projectDir = project();
        Path reportFile = Files.writeString(projectDir.resolve(SARIF_REPORT), """
                {
                  "version": "2.1.0",
                  "runs": [{
                    "tool": {"driver": {"name": "Ballerina Scan Tool", "rules": [
                      {"id": "ballerina:1", "shortDescription": {"text": "Avoid checkpanic"},
                       "properties": {"ruleKind": "CODE_SMELL"}},
                      {"id": "ballerina:999", "shortDescription": {"text": "A deactivated rule"},
                       "properties": {"ruleKind": "CODE_SMELL"}},
                      {"id": "ballerinax/example:1", "shortDescription": {"text": "An analyzer rule"},
                       "properties": {"ruleKind": "CODE_SMELL"}},
                      {"id": "exampleOrg/example:1", "shortDescription": {"text": "An external rule"},
                       "properties": {"ruleKind": "CODE_SMELL"}}
                    ]}},
                    "results": [
                      {"ruleId": "ballerina:1", "ruleIndex": 0, "message": {"text": "Avoid checkpanic"},
                       "locations": [{"physicalLocation": {"artifactLocation": {"uri": "main.bal"},
                         "region": {"startLine": 21, "startColumn": 18, "endLine": 21, "endColumn": 40}}}]},
                      {"ruleId": "ballerina:999", "ruleIndex": 1, "message": {"text": "A deactivated rule"},
                       "locations": [{"physicalLocation": {"artifactLocation": {"uri": "main.bal"},
                         "region": {"startLine": 21, "startColumn": 18, "endLine": 21, "endColumn": 40}}}]},
                      {"ruleId": "ballerinax/example:1", "ruleIndex": 2, "message": {"text": "An analyzer rule"},
                       "locations": [{"physicalLocation": {"artifactLocation": {"uri": "main.bal"},
                         "region": {"startLine": 17}}}]},
                      {"ruleId": "exampleOrg/example:1", "ruleIndex": 3, "message": {"text": "An external rule"},
                       "locations": [{"physicalLocation": {"artifactLocation": {"uri": "main.bal"},
                         "region": {"startLine": 17}}}]}
                    ]
                  }]
                }
                """, StandardCharsets.UTF_8);
        SensorContextTester context = context(projectDir, "ballerina:1", "ballerinax/example:1");
        context.settings().setProperty(Constants.SARIF_REPORT_PATH, reportFile.toString());

        sensor().execute(context);

        List<Issue> issues = context.allIssues().stream().toList();
        Assert.assertEquals(issues.size(), 2);
        assertIssue(issues.get(0), "ballerina:ballerina:1", "Avoid checkpanic", 21, 17, 21, 39);
        Assert.assertEquals(issues.get(1).ruleKey().toString(), "ballerina:ballerinax/example:1");
        List<ExternalIssue> externalIssues = context.allExternalIssues().stream().toList();
        Assert.assertEquals(externalIssues.size(), 1);
        Assert.assertEquals(externalIssues.get(0).ruleId(), "exampleOrg/example:1");
    }

    @Test(description = "Test that a built-in issue of a rule the quality profile does not activate is skipped, "
            + "whether or not the plugin ships the rule, and is not reported as an external issue")
    void testInactiveBuiltInRulesAreSkipped() throws IOException {
        Path projectDir = project();
        Path reportFile = Files.writeString(projectDir.resolve(SARIF_REPORT), """
                {
                  "version": "2.1.0",
                  "runs": [{
                    "tool": {"driver": {"name": "Ballerina Scan Tool", "rules": [
                      {"id": "ballerina:1", "properties": {"ruleKind": "CODE_SMELL", "source": "BUILT_IN"}},
                      {"id": "ballerina:999", "properties": {"ruleKind": "CODE_SMELL", "source": "BUILT_IN"}}
                    ]}},
                    "results": [
                      {"ruleId": "ballerina:1", "ruleIndex": 0, "message": {"text": "Deactivated"},
                       "locations": [{"physicalLocation": {"artifactLocation": {"uri": "main.bal"},
                         "region": {"startLine": 17}}}]},
                      {"ruleId": "ballerina:999", "ruleIndex": 1, "message": {"text": "Not on the server"},
                       "locations": [{"physicalLocation": {"artifactLocation": {"uri": "main.bal"},
                         "region": {"startLine": 17}}}]}
                    ]
                  }]
                }
                """, StandardCharsets.UTF_8);
        SensorContextTester context = context(projectDir, new String[0]);
        context.settings().setProperty(Constants.SARIF_REPORT_PATH, reportFile.toString());

        sensor().execute(context);

        Assert.assertTrue(context.allIssues().isEmpty());
        Assert.assertTrue(context.allExternalIssues().isEmpty());
        Assert.assertTrue(context.allAdHocRules().isEmpty());
    }

    @Test(description = "Test that a rule with the scope MAIN is not reported in test files, that a rule with the "
            + "scope TEST is reported only there, and that any other rule is reported in both")
    void testRulesAreReportedInTheirScope() throws IOException {
        Path projectDir = project();
        Files.createDirectory(projectDir.resolve("tests"));
        Files.copy(projectDir.resolve("main.bal"), projectDir.resolve("tests").resolve("main_test.bal"));
        Map<String, String> scopes = new HashMap<>(Map.of("ballerina:1", "MAIN", "ballerina:2", "TEST",
                "ballerina:3", "ALL"));
        scopes.put("ballerina:4", null);
        String results = scopes.keySet().stream().sorted()
                .flatMap(ruleId -> Stream.of("main.bal", "tests/main_test.bal").map(file -> """
                        {"ruleId": "__rule__", "message": {"text": "Message"},
                         "locations": [{"physicalLocation": {"artifactLocation": {"uri": "__file__"},
                           "region": {"startLine": 17}}}]}""".replace("__rule__", ruleId).replace("__file__", file)))
                .collect(Collectors.joining(","));
        Path reportFile = Files.writeString(projectDir.resolve(SARIF_REPORT), """
                {"version": "2.1.0", "runs": [{"tool": {"driver": {"name": "Ballerina Scan Tool"}},
                 "results": [__results__]}]}""".replace("__results__", results), StandardCharsets.UTF_8);
        SensorContextTester context = context(projectDir);
        context.fileSystem().add(createInputFileFromPath(projectDir, "tests/main_test.bal", InputFile.Type.TEST));
        Map<RuleKey, String> internalKeys = new HashMap<>();
        scopes.forEach((ruleId, scope) -> internalKeys.put(RuleKey.of(Constants.RULE_REPOSITORY_KEY, ruleId), scope));
        context.setActiveRules(new TestActiveRules(internalKeys));
        context.settings().setProperty(Constants.SARIF_REPORT_PATH, reportFile.toString());

        sensor().execute(context);

        Assert.assertEquals(context.allIssues().stream()
                        .map(issue -> issue.ruleKey().rule() + " " + issue.primaryLocation().inputComponent().key())
                        .sorted().toList(),
                List.of("ballerina:1 moduleKey:main.bal", "ballerina:2 moduleKey:tests/main_test.bal",
                        "ballerina:3 moduleKey:main.bal", "ballerina:3 moduleKey:tests/main_test.bal",
                        "ballerina:4 moduleKey:main.bal", "ballerina:4 moduleKey:tests/main_test.bal"));
        Assert.assertTrue(context.allExternalIssues().isEmpty());
    }

    @Test(description = "Test that a rule ID is a Ballerina rule as the scan tool decides the source of an issue")
    void testIsBallerinaRule() {
        Assert.assertTrue(BallerinaSensor.isBallerinaRule("ballerina:1"));
        Assert.assertTrue(BallerinaSensor.isBallerinaRule("ballerina/http:1"));
        Assert.assertTrue(BallerinaSensor.isBallerinaRule("ballerinai/example:2"));
        Assert.assertTrue(BallerinaSensor.isBallerinaRule("ballerinax/example:3"));
        Assert.assertFalse(BallerinaSensor.isBallerinaRule("exampleOrg/example:1"));
        Assert.assertFalse(BallerinaSensor.isBallerinaRule("ballerinaxyz/example:1"));
        Assert.assertFalse(BallerinaSensor.isBallerinaRule("ballerinax:1"));
    }

    @Test(description = "Test that a blank rule ID skips the result, that a blank rule name falls back to the rule "
            + "ID, and that the severity the platform plugin writes is preferred over the level")
    void testSarifReportWithBlankRuleFieldsAndSeverity() throws IOException {
        Path projectDir = project();
        Path reportFile = Files.writeString(projectDir.resolve(SARIF_REPORT), """
                {
                  "version": "2.1.0",
                  "runs": [{
                    "tool": {"driver": {"name": "Ballerina Scan Tool", "rules": [
                      {"id": "exampleOrg/example:1", "name": "", "shortDescription": {"text": ""},
                       "defaultConfiguration": {"level": "error"},
                       "properties": {"name": " ", "ruleKind": "BUG", "source": "EXTERNAL",
                                      "severity": "BLOCKER"}}
                    ]}},
                    "results": [
                      {"ruleId": "", "message": {"text": "No rule"},
                       "locations": [{"physicalLocation": {"artifactLocation": {"uri": "main.bal"},
                         "region": {"startLine": 17}}}]},
                      {"ruleId": "exampleOrg/example:1", "ruleIndex": 0, "message": {"text": ""},
                       "locations": [{"physicalLocation": {"artifactLocation": {"uri": "main.bal"},
                         "region": {"startLine": 17}}}]}
                    ]
                  }]
                }
                """, StandardCharsets.UTF_8);
        SensorContextTester context = context(projectDir);
        context.settings().setProperty(Constants.SARIF_REPORT_PATH, reportFile.toString());

        sensor().execute(context);

        Assert.assertTrue(context.allIssues().isEmpty());
        List<AdHocRule> adHocRules = context.allAdHocRules().stream().toList();
        Assert.assertEquals(adHocRules.size(), 1);
        Assert.assertEquals(adHocRules.get(0).name(), "exampleOrg/example:1");
        Assert.assertEquals(adHocRules.get(0).severity(), Severity.BLOCKER);
        List<ExternalIssue> externalIssues = context.allExternalIssues().stream().toList();
        Assert.assertEquals(externalIssues.size(), 1);
        Assert.assertEquals(externalIssues.get(0).primaryLocation().message(), "exampleOrg/example:1");
    }

    @Test(description = "Test that the name of a rule is preferred over the name in its properties, which the "
            + "platform plugin of 1.0.0-alpha.1 writes and which is still read, and that the short description is the "
            + "last fallback before the rule ID")
    void testSarifReportRuleNameSources() throws IOException {
        Path projectDir = project();
        Path reportFile = Files.writeString(projectDir.resolve(SARIF_REPORT), """
                {
                  "version": "2.1.0",
                  "runs": [{
                    "tool": {"driver": {"name": "Ballerina Scan Tool", "rules": [
                      {"id": "exampleOrg/example:1", "name": "Name", "shortDescription": {"text": "Description"},
                       "properties": {"name": "Legacy name", "ruleKind": "BUG", "source": "EXTERNAL"}},
                      {"id": "exampleOrg/example:2", "shortDescription": {"text": "Description"},
                       "properties": {"name": "Legacy name", "ruleKind": "BUG", "source": "EXTERNAL"}},
                      {"id": "exampleOrg/example:3", "shortDescription": {"text": "Description"},
                       "properties": {"ruleKind": "BUG", "source": "EXTERNAL"}}
                    ]}},
                    "results": [
                      {"ruleId": "exampleOrg/example:1", "ruleIndex": 0, "message": {"text": "Issue"},
                       "locations": [{"physicalLocation": {"artifactLocation": {"uri": "main.bal"},
                         "region": {"startLine": 17}}}]},
                      {"ruleId": "exampleOrg/example:2", "ruleIndex": 1, "message": {"text": "Issue"},
                       "locations": [{"physicalLocation": {"artifactLocation": {"uri": "main.bal"},
                         "region": {"startLine": 17}}}]},
                      {"ruleId": "exampleOrg/example:3", "ruleIndex": 2, "message": {"text": "Issue"},
                       "locations": [{"physicalLocation": {"artifactLocation": {"uri": "main.bal"},
                         "region": {"startLine": 17}}}]}
                    ]
                  }]
                }
                """, StandardCharsets.UTF_8);
        SensorContextTester context = context(projectDir);
        context.settings().setProperty(Constants.SARIF_REPORT_PATH, reportFile.toString());

        sensor().execute(context);

        Map<String, String> names = context.allAdHocRules().stream()
                .collect(Collectors.toMap(AdHocRule::ruleId, AdHocRule::name));
        Assert.assertEquals(names, Map.of("exampleOrg/example:1", "Name", "exampleOrg/example:2", "Legacy name",
                "exampleOrg/example:3", "Description"));
    }

    @Test(description = "Test that a base under an opaque URI resolves against the base directory, and that a "
            + "plain path with '#' is not cut as a URI fragment")
    void testSarifReportWithOpaqueBaseAndPlainPath() throws IOException {
        Path projectDir = project();
        Files.copy(projectDir.resolve("main.bal"), projectDir.resolve("main#1.bal"));
        Path reportFile = Files.writeString(projectDir.resolve(SARIF_REPORT), """
                {
                  "version": "2.1.0",
                  "runs": [{
                    "tool": {"driver": {"name": "Ballerina Scan Tool", "rules": [
                      {"id": "ballerina:1", "properties": {"ruleKind": "CODE_SMELL", "source": "BUILT_IN"}}
                    ]}},
                    "originalUriBaseIds": {
                      "URN": {"uri": "urn:scan:root"},
                      "CHILD": {"uri": "src/", "uriBaseId": "URN"}
                    },
                    "results": [
                      {"ruleId": "ballerina:1", "message": {"text": "Opaque base"},
                       "locations": [{"physicalLocation": {
                         "artifactLocation": {"uri": "main.bal", "uriBaseId": "CHILD"},
                         "region": {"startLine": 21, "startColumn": 18, "endLine": 21, "endColumn": 40}}}]},
                      {"ruleId": "ballerina:1", "message": {"text": "Plain path"},
                       "locations": [{"physicalLocation": {"artifactLocation": {"uri": "main#1.bal"},
                         "region": {"startLine": 21, "startColumn": 18, "endLine": 21, "endColumn": 40}}}]}
                    ]
                  }]
                }
                """, StandardCharsets.UTF_8);
        SensorContextTester context = context(projectDir);
        context.fileSystem().add(createInputFileFromPath(projectDir, "main#1.bal"));
        context.settings().setProperty(Constants.SARIF_REPORT_PATH, reportFile.toString());

        sensor().execute(context);

        List<Issue> issues = context.allIssues().stream().toList();
        Assert.assertEquals(issues.size(), 2);
        assertIssue(issues.get(0), "ballerina:ballerina:1", "Opaque base", 21, 17, 21, 39);
        assertIssue(issues.get(1), "ballerina:ballerina:1", "Plain path", 21, 17, 21, 39);
    }

    @Test(description = "Test that the BallerinaSensor skips a report that sonar.sarifReportPaths also imports")
    void testSkipsReportImportedBySonar() throws IOException {
        Path projectDir = project();
        Path reportFile = Files.writeString(projectDir.resolve(SARIF_REPORT), "not read", StandardCharsets.UTF_8);
        SensorContextTester context = context(projectDir);
        context.settings().setProperty(Constants.SARIF_REPORT_PATH, reportFile.toString());
        context.settings().setProperty(Constants.GENERIC_SARIF_REPORT_PATHS, "other.sarif, " + SARIF_REPORT);

        sensor().execute(context);

        Assert.assertTrue(context.allIssues().isEmpty());
        Assert.assertTrue(context.allExternalIssues().isEmpty());
    }

    @Test(description = "Test that the BallerinaSensor reports nothing when sonar.sarifReportPaths imports a report "
            + "of the Ballerina scan tool, as useSarifHandoff = true sets it")
    void testNoReportWhenSonarImportsBallerinaReport() throws IOException {
        Path projectDir = project();
        Files.writeString(projectDir.resolve("other.sarif"), sarifOf("Semgrep"), StandardCharsets.UTF_8);
        Files.writeString(projectDir.resolve("handoff.sarif"), sarifOf("Ballerina Scan Tool"), StandardCharsets.UTF_8);
        SensorContextTester context = context(projectDir);
        context.settings().setProperty(Constants.GENERIC_SARIF_REPORT_PATHS, "other.sarif, handoff.sarif");

        sensor().execute(context);

        Assert.assertTrue(context.allIssues().isEmpty());
        Assert.assertTrue(context.allExternalIssues().isEmpty());
    }

    @Test(description = "Test that the BallerinaSensor fails when sonar.sarifReportPaths lists only reports of other "
            + "tools, instead of reporting no Ballerina issues")
    void testFailsWhenSonarImportsOnlyOtherReports() throws IOException {
        Path projectDir = project();
        Files.writeString(projectDir.resolve("other.sarif"), sarifOf("Semgrep"), StandardCharsets.UTF_8);
        SensorContextTester context = context(projectDir);
        context.settings().setProperty(Constants.GENERIC_SARIF_REPORT_PATHS, "other.sarif, missing.sarif");

        IllegalStateException e = Assert.expectThrows(IllegalStateException.class,
                () -> sensor().execute(context));
        Assert.assertTrue(e.getMessage().contains("lists no report of the Ballerina scan tool"), e.getMessage());
    }

    @Test(description = "Test that a relative path is taken as it is, since bal scan does not percent-encode it, and "
            + "that an absolute file URI, as the platform plugin writes it, is decoded")
    void testSarifReportRelativePathIsNotDecoded() throws IOException {
        Path projectDir = project();
        Files.copy(projectDir.resolve("main.bal"), projectDir.resolve("main%20copy.bal"));
        Files.copy(projectDir.resolve("main.bal"), projectDir.resolve("main copy.bal"));
        String encodedUri = projectDir.resolve("main copy.bal").toAbsolutePath().toUri().toString();
        Path reportFile = Files.writeString(projectDir.resolve(SARIF_REPORT), """
                {
                  "version": "2.1.0",
                  "runs": [{
                    "tool": {"driver": {"name": "Ballerina Scan Tool", "rules": [
                      {"id": "ballerina:1", "properties": {"ruleKind": "CODE_SMELL", "source": "BUILT_IN"}}
                    ]}},
                    "results": [
                      {"ruleId": "ballerina:1", "message": {"text": "Plain"},
                       "locations": [{"physicalLocation": {"artifactLocation": {"uri": "main%20copy.bal"},
                         "region": {"startLine": 17}}}]},
                      {"ruleId": "ballerina:1", "message": {"text": "Encoded"},
                       "locations": [{"physicalLocation": {"artifactLocation": {"uri": "__encoded_uri__"},
                         "region": {"startLine": 17}}}]}
                    ]
                  }]
                }
                """.replace("__encoded_uri__", encodedUri), StandardCharsets.UTF_8);
        SensorContextTester context = context(projectDir);
        context.fileSystem().add(createInputFileFromPath(projectDir, "main%20copy.bal"));
        context.fileSystem().add(createInputFileFromPath(projectDir, "main copy.bal"));
        context.settings().setProperty(Constants.SARIF_REPORT_PATH, reportFile.toString());

        sensor().execute(context);

        List<Issue> issues = context.allIssues().stream().toList();
        Assert.assertEquals(issues.size(), 2);
        Assert.assertEquals(issues.get(0).primaryLocation().inputComponent().key(), "moduleKey:main%20copy.bal");
        Assert.assertEquals(issues.get(1).primaryLocation().inputComponent().key(), "moduleKey:main copy.bal");
    }

    private static String sarifOf(String toolName) {
        return "{\"version\": \"2.1.0\", \"runs\": [{\"tool\": {\"driver\": {\"name\": \"" + toolName
                + "\"}}, \"results\": []}]}";
    }

    @Test(description = "Test that the BallerinaSensor fails without a report, instead of reporting no issues")
    void testFailsWithoutReport() throws IOException {
        SensorContextTester context = context(project());

        IllegalStateException e = Assert.expectThrows(IllegalStateException.class,
                () -> sensor().execute(context));
        Assert.assertTrue(e.getMessage().contains("run bal scan --platforms=sonarqube"), e.getMessage());
    }

    @Test(description = "Test that the BallerinaSensor fails on a report that is neither SARIF nor legacy")
    void testFailsOnUnknownReport() throws IOException {
        Path projectDir = project();
        Path reportFile = Files.writeString(projectDir.resolve(SARIF_REPORT), "{\"runs\": 1}",
                StandardCharsets.UTF_8);
        SensorContextTester context = context(projectDir);
        context.settings().setProperty(Constants.SARIF_REPORT_PATH, reportFile.toString());

        IllegalStateException e = Assert.expectThrows(IllegalStateException.class,
                () -> sensor().execute(context));
        Assert.assertTrue(e.getMessage().contains("is neither a SARIF 2.1 report"), e.getMessage());
    }

    private Path project() throws IOException {
        Path projectDir = Files.createTempDirectory("ballerina project");
        tempDirs.add(projectDir);
        Files.copy(testResources.resolve("ballerina-project-with-report").resolve("main.bal"),
                projectDir.resolve("main.bal"));
        return projectDir;
    }

    private SensorContextTester context(Path projectDir) {
        return context(projectDir, "ballerina:1");
    }

    private SensorContextTester context(Path projectDir, String... activeRuleIds) {
        SensorContextTester context = SensorContextTester.create(projectDir);
        context.fileSystem().add(createInputFileFromPath(projectDir, "main.bal"));
        context.setActiveRules(new TestActiveRules(Arrays.stream(activeRuleIds)
                .collect(Collectors.toMap(ruleId -> RuleKey.of(Constants.RULE_REPOSITORY_KEY, ruleId),
                        ruleId -> "ALL"))));
        return context;
    }

    private BallerinaSensor sensor() {
        return new BallerinaSensor(language(), Set.of("ballerina:1"));
    }

    private static void assertIssue(Issue issue, String ruleKey, String message, int startLine,
                                    int startLineOffset, int endLine, int endLineOffset) {
        Assert.assertEquals(issue.ruleKey().toString(), ruleKey);
        assertLocation(issue.primaryLocation(), message, startLine, startLineOffset, endLine, endLineOffset);
    }

    private static void assertLocation(IssueLocation location, String message, int startLine,
                                       int startLineOffset, int endLine, int endLineOffset) {
        Assert.assertEquals(location.message(), message);
        TextRange textRange = location.textRange();
        Assert.assertNotNull(textRange);
        Assert.assertEquals(textRange.start().line(), startLine);
        Assert.assertEquals(textRange.start().lineOffset(), startLineOffset);
        Assert.assertEquals(textRange.end().line(), endLine);
        Assert.assertEquals(textRange.end().lineOffset(), endLineOffset);
    }

    private record TestActiveRules(Map<RuleKey, String> internalKeys) implements ActiveRules {
        @Override
        public ActiveRule find(RuleKey ruleKey) {
            return internalKeys.containsKey(ruleKey) ? new TestActiveRule(ruleKey, internalKeys.get(ruleKey)) : null;
        }

        @Override
        public Collection<ActiveRule> findAll() {
            return internalKeys.keySet().stream().map(this::find).toList();
        }

        @Override
        public Collection<ActiveRule> findByRepository(String repository) {
            return findAll().stream().filter(rule -> rule.ruleKey().repository().equals(repository)).toList();
        }

        @Override
        public Collection<ActiveRule> findByLanguage(String language) {
            return findAll();
        }

        @Override
        public ActiveRule findByInternalKey(String repository, String internalKey) {
            return null;
        }
    }

    private record TestActiveRule(RuleKey ruleKey, String internalKey) implements ActiveRule {
        @Override
        public String severity() {
            return Severity.MAJOR.name();
        }

        @Override
        public String language() {
            return "ballerina";
        }

        @Override
        public String param(String key) {
            return null;
        }

        @Override
        public Map<String, String> params() {
            return Map.of();
        }

        @Override
        public String templateRuleKey() {
            return null;
        }

        @Override
        public String qpKey() {
            return "ballerina-profile";
        }
    }
}
