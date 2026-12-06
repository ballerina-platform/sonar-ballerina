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
import org.sonar.api.batch.fs.TextRange;
import org.sonar.api.batch.rule.Severity;
import org.sonar.api.batch.sensor.issue.ExternalIssue;
import org.sonar.api.batch.sensor.issue.Issue;
import org.sonar.api.batch.sensor.issue.IssueLocation;
import org.sonar.api.batch.sensor.rule.AdHocRule;
import org.sonar.api.issue.impact.SoftwareQuality;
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
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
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
        SensorContextTester context = context(projectDir);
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
                      {"id": "exampleOrg/example:1", "shortDescription": {"text": "Avoid <this>"},
                       "fullDescription": {"text": "Avoid <this> & that"},
                       "helpUri": "https://example.com/rules/1",
                       "defaultConfiguration": {"level": "error"},
                       "properties": {"name": "Example rule", "ruleKind": "BUG", "source": "EXTERNAL"}}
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

    @Test(description = "Test that a rule of the bal scan report without a source is reported against the "
            + "ballerina repository only when the repository has it")
    void testSarifReportOfScanTool() throws IOException {
        Path projectDir = project();
        Path reportFile = Files.writeString(projectDir.resolve(SARIF_REPORT), """
                {
                  "version": "2.1.0",
                  "runs": [{
                    "tool": {"driver": {"name": "Ballerina Scan Tool", "rules": [
                      {"id": "ballerina:1", "shortDescription": {"text": "Avoid checkpanic"},
                       "properties": {"ruleKind": "CODE_SMELL"}},
                      {"id": "ballerina:999", "shortDescription": {"text": "A newer rule"},
                       "properties": {"ruleKind": "CODE_SMELL"}}
                    ]}},
                    "results": [
                      {"ruleId": "ballerina:1", "ruleIndex": 0, "message": {"text": "Avoid checkpanic"},
                       "locations": [{"physicalLocation": {"artifactLocation": {"uri": "main.bal"},
                         "region": {"startLine": 21, "startColumn": 18, "endLine": 21, "endColumn": 40}}}]},
                      {"ruleId": "ballerina:999", "ruleIndex": 1, "message": {"text": "A newer rule"},
                       "locations": [{"physicalLocation": {"artifactLocation": {"uri": "main.bal"},
                         "region": {"startLine": 21, "startColumn": 18, "endLine": 21, "endColumn": 40}}}]}
                    ]
                  }]
                }
                """, StandardCharsets.UTF_8);
        SensorContextTester context = context(projectDir);
        context.settings().setProperty(Constants.SARIF_REPORT_PATH, reportFile.toString());

        sensor().execute(context);

        List<Issue> issues = context.allIssues().stream().toList();
        Assert.assertEquals(issues.size(), 1);
        assertIssue(issues.get(0), "ballerina:ballerina:1", "Avoid checkpanic", 21, 17, 21, 39);
        List<ExternalIssue> externalIssues = context.allExternalIssues().stream().toList();
        Assert.assertEquals(externalIssues.size(), 1);
        Assert.assertEquals(externalIssues.get(0).ruleId(), "ballerina:999");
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

    @Test(description = "Test that the BallerinaSensor reports nothing without a report")
    void testWithoutReport() throws IOException {
        SensorContextTester context = context(project());

        sensor().execute(context);

        Assert.assertTrue(context.allIssues().isEmpty());
        Assert.assertTrue(context.allExternalIssues().isEmpty());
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
        SensorContextTester context = SensorContextTester.create(projectDir);
        context.fileSystem().add(createInputFileFromPath(projectDir, "main.bal"));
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
}
