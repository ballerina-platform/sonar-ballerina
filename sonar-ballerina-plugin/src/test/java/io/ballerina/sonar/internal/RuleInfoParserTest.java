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

import com.google.gson.JsonParser;
import io.ballerina.sonar.SonarBallerinaException;
import org.sonar.api.issue.impact.Severity;
import org.sonar.api.issue.impact.SoftwareQuality;
import org.sonar.api.rule.RuleScope;
import org.sonar.api.rule.RuleStatus;
import org.sonar.api.rules.CleanCodeAttribute;
import org.sonar.api.rules.RuleType;
import org.sonar.api.server.debt.DebtRemediationFunction;
import org.sonar.api.server.rule.RulesDefinition.OwaspTop10;
import org.testng.Assert;
import org.testng.annotations.Test;

import java.util.List;
import java.util.Map;

public class RuleInfoParserTest {

    @Test(description = "The bundled rule-info.json documents every rule in all three description sections")
    void testBundledRuleInfo() throws SonarBallerinaException {
        String bundled = RuleGenerator.readBundledResource("/rule-info/rule-info.json");
        List<RuleMetadata> rules = RuleInfoParser.parse(bundled);
        // The parser skips invalid rules, so check that none was skipped
        Assert.assertEquals(rules.size(),
                JsonParser.parseString(bundled).getAsJsonObject().getAsJsonArray("rules").size());
        for (RuleMetadata rule : rules) {
            Assert.assertNotNull(rule.description().rootCause(), rule.id());
            Assert.assertFalse(rule.description().rootCause().contains("Visit <a"), rule.id() + " is undocumented");
            Assert.assertNotNull(rule.description().howToFix(), rule.id());
            Assert.assertTrue(rule.description().howToFix().contains("data-diff-type=\"noncompliant\"")
                    || rule.description().howToFix().contains("<pre>"), rule.id());
            Assert.assertNotNull(rule.description().resources(), rule.id());
            Assert.assertFalse(rule.impacts().isEmpty(), rule.id());
            Assert.assertNotNull(rule.cleanCodeAttribute(), rule.id());
        }

        RuleMetadata checkpanic = rules.stream().filter(r -> r.id().equals("ballerina:1")).findFirst().orElseThrow();
        Assert.assertEquals(checkpanic.name(), "\"checkpanic\" should not be used");
        Assert.assertEquals(checkpanic.type(), RuleType.CODE_SMELL);
        Assert.assertEquals(checkpanic.severity(), "MINOR");
        Assert.assertEquals(checkpanic.impacts(), Map.of(SoftwareQuality.MAINTAINABILITY, Severity.LOW));
        Assert.assertEquals(checkpanic.cwe(), List.of(248, 636));
        Assert.assertEquals(checkpanic.owaspTop10Y2025(), List.of(OwaspTop10.A10));
        Assert.assertEquals(checkpanic.remediation(), new RuleMetadata.Remediation(
                DebtRemediationFunction.Type.CONSTANT_ISSUE, "10min", null, null));
        Assert.assertEquals(checkpanic.scope(), RuleScope.ALL);
        Assert.assertEquals(checkpanic.status(), RuleStatus.READY);
        Assert.assertEquals(checkpanic.cleanCodeAttribute(), CleanCodeAttribute.COMPLETE);
        Assert.assertEquals(checkpanic.tags(),
                List.of("error-handling", "cwe", "cwe-248", "cwe-636", "owasp-2025-a10"));
    }

    @Test(description = "The SonarQube metadata is derived from the generic fields and the sonar extension")
    void testParseRule() throws SonarBallerinaException {
        RuleMetadata rule = RuleInfoParser.parse(ruleInfo("""
                {
                  "key": "ballerina/x:1", "id": 1, "kind": "VULNERABILITY", "name": " Avoid X ",
                  "severity": "HIGH", "description": "Short.", "fullDescription": "Because.",
                  "tags": ["a", " ", "B"], "unknownField": true,
                  "standards": {"cwe": [22, 22], "owasp": [{"year": 2025, "categories": [1, 5]},
                                                           {"year": 2021, "categories": [3]}]},
                  "lifecycle": {"added": {"distribution": "2201.12.0", "library": "2.14.0"}},
                  "extensions": {"other": {}, "sonar": {
                    "title": "X should not be used", "cleanCodeAttribute": "trustworthy", "scope": "Main",
                    "remediation": {"func": "Constant/Issue", "constantCost": "10min"},
                    "impacts": [{"softwareQuality": "RELIABILITY", "severity": "LOW"}]}}
                }
                """)).get(0);
        Assert.assertEquals(rule.id(), "ballerina/x:1");
        Assert.assertEquals(rule.name(), "X should not be used");
        Assert.assertEquals(rule.type(), RuleType.VULNERABILITY);
        Assert.assertEquals(rule.severity(), "CRITICAL");
        Assert.assertEquals(rule.status(), RuleStatus.READY);
        Assert.assertEquals(rule.scope(), RuleScope.MAIN);
        Assert.assertEquals(rule.remediation(), new RuleMetadata.Remediation(
                DebtRemediationFunction.Type.CONSTANT_ISSUE, "10min", null, null));
        Assert.assertEquals(rule.tags(), List.of("a", "b", "cwe", "cwe-22", "owasp-2025-a01", "owasp-2025-a05"));
        Assert.assertEquals(rule.cleanCodeAttribute(), CleanCodeAttribute.TRUSTWORTHY);
        Assert.assertEquals(rule.impacts(), Map.of(SoftwareQuality.SECURITY, Severity.HIGH,
                SoftwareQuality.RELIABILITY, Severity.LOW));
        Assert.assertEquals(rule.cwe(), List.of(22));
        Assert.assertEquals(rule.owaspTop10Y2025(), List.of(OwaspTop10.A1, OwaspTop10.A5));
        Assert.assertEquals(rule.description().rootCause(), "<p>Because.</p>");
        Assert.assertNull(rule.description().howToFix());
        Assert.assertTrue(rule.description().resources().contains("A05 Injection"), rule.description().resources());
    }

    @Test(description = "The severities of the multi-quality rule mode map to the standard experience")
    void testSeverities() throws SonarBallerinaException {
        Map<String, String> expected = Map.of("BLOCKER", "BLOCKER", "HIGH", "CRITICAL", "MEDIUM", "MAJOR",
                "LOW", "MINOR", "INFO", "INFO");
        for (Map.Entry<String, String> severity : expected.entrySet()) {
            RuleMetadata rule = RuleInfoParser.parse(ruleInfo("{\"key\": \"ballerina:1\", \"name\": \"N\", "
                    + "\"kind\": \"BUG\", \"severity\": \"" + severity.getKey() + "\"}")).get(0);
            Assert.assertEquals(rule.severity(), severity.getValue());
            Assert.assertEquals(rule.impacts(), Map.of(SoftwareQuality.RELIABILITY,
                    Severity.valueOf(severity.getKey())));
        }
    }

    @Test(description = "Missing and invalid values fall back to defaults")
    void testDefaults() throws SonarBallerinaException {
        RuleMetadata rule = RuleInfoParser.parse(ruleInfo("""
                {"key": "ballerina:9", "name": "T", "kind": "nope", "severity": "Huge",
                 "tags": ["Error-Handling", "bad tag"], "standards": {"owasp": [{"year": 2025,
                 "categories": [11, 0]}]},
                 "extensions": {"sonar": {"scope": "everywhere", "cleanCodeAttribute": "SHINY",
                   "remediation": {"func": "Constant/Issue", "constantCost": "5 minutes"},
                   "impacts": [{"softwareQuality": "SPEED", "severity": "HIGH"}]}}}
                """)).get(0);
        Assert.assertEquals(rule.name(), "T");
        Assert.assertEquals(rule.type(), RuleType.CODE_SMELL);
        Assert.assertEquals(rule.severity(), "MAJOR");
        Assert.assertEquals(rule.scope(), RuleScope.ALL);
        Assert.assertNull(rule.cleanCodeAttribute());
        Assert.assertNull(rule.remediation());
        Assert.assertEquals(rule.status(), RuleStatus.READY);
        Assert.assertEquals(rule.impacts(), Map.of(SoftwareQuality.MAINTAINABILITY, Severity.MEDIUM));
        Assert.assertTrue(rule.owaspTop10Y2025().isEmpty());
        Assert.assertEquals(rule.tags(), List.of("error-handling"));
        Assert.assertTrue(rule.description().rootCause().contains("https://ballerina.io/learn/scan-rules/"));
    }

    @Test(description = "The description is used when a rule has no full description")
    void testDescriptionFallback() throws SonarBallerinaException {
        RuleMetadata rule = RuleInfoParser.parse(ruleInfo(
                "{\"key\": \"ballerina:1\", \"name\": \"N\", \"description\": \"Short.\", \"fullDescription\": \" \"}"))
                .get(0);
        Assert.assertEquals(rule.description().rootCause(), "<p>Short.</p>");
    }

    @Test(description = "Deprecated and removed rules stay registered as deprecated, with a notice")
    void testLifecycle() throws SonarBallerinaException {
        List<RuleMetadata> rules = RuleInfoParser.parse(ruleInfo("""
                {"key": "ballerina:1", "name": "Removed", "fullDescription": "Why.",
                 "lifecycle": {"added": {"distribution": "2201.8.0"},
                   "removed": {"distribution": "2201.14.0", "reason": "The spec rejects it."}}},
                {"key": "ballerina/http:2", "name": "Deprecated",
                 "lifecycle": {"added": {"distribution": "2201.12.0"},
                   "deprecated": {"distribution": "2201.13.0", "scanTool": "0.15.0", "library": "2.15.0",
                                  "replacedBy": "ballerina/http:5"}}}
                """));
        Assert.assertEquals(rules.get(0).status(), RuleStatus.DEPRECATED);
        Assert.assertEquals(rules.get(0).description().rootCause(), "<p><strong>Removed:</strong> this rule is no "
                + "longer reported from Ballerina 2201.14.0. Projects on earlier versions still report it. The spec "
                + "rejects it.</p>\n<p>Why.</p>");
        Assert.assertEquals(rules.get(1).status(), RuleStatus.DEPRECATED);
        Assert.assertTrue(rules.get(1).description().rootCause().startsWith("<p><strong>Deprecated:</strong> this "
                + "rule will be removed. It is deprecated from Ballerina 2201.13.0, scan tool 0.15.0 and "
                + "ballerina/http 2.15.0. Use the rule <code>ballerina/http:5</code> instead.</p>"),
                rules.get(1).description().rootCause());
    }

    @Test(description = "Linear remediation functions are mapped with their gap description")
    void testLinearRemediation() throws SonarBallerinaException {
        List<RuleMetadata> rules = RuleInfoParser.parse(ruleInfo("""
                {"key": "ballerina:1", "name": "L", "extensions": {"sonar": {"remediation":
                  {"func": "Linear", "linearFactor": "2min", "linearDesc": "per param"}}}},
                {"key": "ballerina:2", "name": "O", "extensions": {"sonar": {"remediation":
                  {"func": "Linear with offset", "linearFactor": "2min", "linearOffset": "5min"}}}},
                {"key": "ballerina:3", "name": "M", "extensions": {"sonar": {"remediation": {"func": "Linear"}}}},
                {"key": "ballerina:4", "name": "E", "extensions": {"sonar": {"remediation": {}}}},
                {"key": "ballerina:5", "name": "U", "extensions": {"sonar": {"remediation":
                  {"func": "Square", "constantCost": "5min"}}}}
                """));
        Assert.assertEquals(rules.get(0).remediation(), new RuleMetadata.Remediation(
                DebtRemediationFunction.Type.LINEAR, null, "2min", "per param"));
        Assert.assertEquals(rules.get(1).remediation(), new RuleMetadata.Remediation(
                DebtRemediationFunction.Type.LINEAR_OFFSET, "5min", "2min", null));
        Assert.assertNull(rules.get(2).remediation());
        Assert.assertNull(rules.get(3).remediation());
        Assert.assertNull(rules.get(4).remediation());
    }

    @Test(description = "Rules without a key or name, and duplicate rules, are skipped")
    void testInvalidRulesAreSkipped() throws SonarBallerinaException {
        List<RuleMetadata> rules = RuleInfoParser.parse(ruleInfo("""
                {"name": "No key"}, {"key": "ballerina:1"}, null,
                {"name": "First", "key": "ballerina:2"}, {"name": "Second", "key": "ballerina:2"},
                {"name": "Third", "key": " ballerina:2 "},
                {"key": "ballerina:3", "name": "Bad lifecycle", "lifecycle": []},
                {"key": "ballerina:4", "name": "Bad tags", "tags": "a"}
                """));
        Assert.assertEquals(rules.size(), 1);
        Assert.assertEquals(rules.get(0).name(), "First");
    }

    @Test(description = "Content that is not a rule-info.json of a supported schema version is rejected")
    void testInvalidContent() {
        String rule = "{\"key\": \"ballerina:1\", \"name\": \"N\"}";
        for (String json : List.of("[" + rule + "]", "{", "", "{\"schemaVersion\": \"1.0\"}",
                "{\"schemaVersion\": \"1.0\", \"rules\": []}", "{\"schemaVersion\": \"1.0\", \"rules\": [{}]}",
                "{\"rules\": [" + rule + "]}", "{\"schemaVersion\": \"2.0\", \"rules\": [" + rule + "]}",
                "{\"schemaVersion\": \"10\", \"rules\": [" + rule + "]}",
                "{\"schemaVersion\": \"1.\", \"rules\": [" + rule + "]}",
                "{\"schemaVersion\": 1.0, \"rules\": [" + rule + "]}",
                "{\"schemaVersion\": \"1.0\", \"rules\": {}}")) {
            Assert.assertThrows(SonarBallerinaException.class, () -> RuleInfoParser.parse(json));
        }
    }

    @Test(description = "A CWE or OWASP category out of the int range is ignored rather than narrowed")
    void testOutOfRangeNumbers() throws SonarBallerinaException {
        RuleMetadata rule = RuleInfoParser.parse(ruleInfo("""
                {"key": "ballerina:1", "name": "N", "standards": {"cwe": [4294967318, 22, 1.5, -1],
                 "owasp": [{"year": 2025, "categories": [4294967297, 3]}]}}
                """)).get(0);
        Assert.assertEquals(rule.cwe(), List.of(22));
        Assert.assertEquals(rule.owaspTop10Y2025(), List.of(OwaspTop10.A3));
    }

    @Test(description = "Later minor versions of the schema are accepted")
    void testMinorSchemaVersion() throws SonarBallerinaException {
        Assert.assertEquals(RuleInfoParser.parse("{\"schemaVersion\": \"1.7\", \"distribution\": \"2201.13.0\", "
                + "\"rules\": [{\"key\": \"ballerina:1\", \"name\": \"N\"}]}").size(), 1);
    }

    @Test(description = "A rule of schema version 1.2 lists its exceptions and takes its remediation from its "
            + "remediation effort unless the sonar extension gives one")
    void testSchemaVersion12() throws SonarBallerinaException {
        List<RuleMetadata> rules = RuleInfoParser.parse("""
                {"schemaVersion": "1.2", "rules": [
                  {"key": "ballerina/http:1", "id": 1, "kind": "VULNERABILITY", "severity": "MEDIUM",
                   "name": "HTTP resources should not use the \\"default\\" accessor",
                   "description": "One sentence.", "fullDescription": "Why.",
                   "exceptions": ["Not in `tests`.", " "],
                   "message": "This resource accepts every HTTP method.", "hint": "Use a specific accessor.",
                   "remediationEffort": "EASY",
                   "extensions": {"sonar": {"cleanCodeAttribute": "TRUSTWORTHY"}}},
                  {"key": "ballerina:2", "name": "N", "remediationEffort": "complex",
                   "extensions": {"sonar": {"remediation": {"func": "Constant/Issue", "constantCost": "2h"}}}},
                  {"key": "ballerina:3", "name": "N", "remediationEffort": "COMPLEX",
                   "extensions": {"sonar": {"remediation": {"func": "Linear"}}}},
                  {"key": "ballerina:4", "name": "N", "remediationEffort": "HUGE"},
                  {"key": "ballerina:5", "name": "N", "exceptions": []}
                ]}
                """);
        Assert.assertEquals(rules.size(), 5);
        RuleMetadata http = rules.get(0);
        Assert.assertEquals(http.name(), "HTTP resources should not use the \"default\" accessor");
        Assert.assertEquals(http.description().rootCause(),
                "<p>Why.</p>\n<h3>Exceptions</h3>\n<ul>\n<li>Not in <code>tests</code>.</li>\n</ul>");
        Assert.assertEquals(http.remediation(), new RuleMetadata.Remediation(
                DebtRemediationFunction.Type.CONSTANT_ISSUE, "10min", null, null));
        Assert.assertEquals(rules.get(1).remediation(), new RuleMetadata.Remediation(
                DebtRemediationFunction.Type.CONSTANT_ISSUE, "2h", null, null));
        Assert.assertEquals(rules.get(2).remediation(), new RuleMetadata.Remediation(
                DebtRemediationFunction.Type.CONSTANT_ISSUE, "1d", null, null));
        Assert.assertNull(rules.get(3).remediation());
        Assert.assertNull(rules.get(4).remediation());
        Assert.assertFalse(rules.get(4).description().rootCause().contains("Exceptions"));
    }

    @Test(description = "Each remediation effort maps to the constant cost documented for SonarQube")
    void testRemediationEfforts() throws SonarBallerinaException {
        Map<String, String> expected = Map.of("TRIVIAL", "5min", "EASY", "10min", "MEDIUM", "20min", "MAJOR", "1h",
                "HIGH", "3h", "COMPLEX", "1d");
        for (Map.Entry<String, String> effort : expected.entrySet()) {
            RuleMetadata rule = RuleInfoParser.parse(ruleInfo("{\"key\": \"ballerina:1\", \"name\": \"N\", "
                    + "\"remediationEffort\": \"" + effort.getKey() + "\"}")).get(0);
            Assert.assertEquals(rule.remediation(), new RuleMetadata.Remediation(
                    DebtRemediationFunction.Type.CONSTANT_ISSUE, effort.getValue(), null, null), effort.getKey());
        }
    }

    static String ruleInfo(String rules) {
        return "{\"schemaVersion\": \"1.0\", \"rules\": [" + rules + "]}";
    }
}
