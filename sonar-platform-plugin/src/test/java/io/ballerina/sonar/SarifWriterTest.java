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
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.ballerina.scan.Issue;
import io.ballerina.scan.Rule;
import io.ballerina.scan.RuleKind;
import io.ballerina.scan.Source;
import io.ballerina.tools.diagnostics.Location;
import io.ballerina.tools.text.LineRange;
import io.ballerina.tools.text.TextRange;
import org.testng.Assert;
import org.testng.annotations.Test;

import java.net.URI;
import java.nio.file.Path;
import java.util.List;

/**
 * Tests the SARIF report that {@link SarifWriter} hands to SonarScanner.
 */
public class SarifWriterTest {
    private static final Path ROOT = Path.of("project root").toAbsolutePath();

    @Test
    public void testWritesRulesOnceWithTheirSource() {
        Path main = ROOT.resolve("main.bal");
        JsonObject run = run(List.of(TestIssues.entry("ballerina:1", "Avoid checkpanic", main),
                TestIssues.entry("ballerina:1", "Avoid checkpanic", main),
                TestIssues.externalEntry("exampleOrg/example_module:1", main)));

        JsonArray rules = run.getAsJsonObject("tool").getAsJsonObject("driver").getAsJsonArray("rules");
        Assert.assertEquals(rules.size(), 2);
        JsonObject coreRule = rules.get(0).getAsJsonObject();
        Assert.assertEquals(coreRule.get("id").getAsString(), "ballerina:1");
        // A rule without a name of its own is named by its description, which is also its short description
        Assert.assertEquals(coreRule.get("name").getAsString(), "Avoid checkpanic");
        Assert.assertFalse(coreRule.getAsJsonObject("properties").has("name"));
        Assert.assertEquals(coreRule.getAsJsonObject("fullDescription").get("text").getAsString(),
                "Avoid checkpanic");
        Assert.assertEquals(coreRule.getAsJsonObject("shortDescription").get("text").getAsString(),
                "Avoid checkpanic");
        Assert.assertEquals(coreRule.getAsJsonObject("properties").get("source").getAsString(), "BUILT_IN");
        Assert.assertEquals(coreRule.getAsJsonObject("properties").get("ruleKind").getAsString(), "CODE_SMELL");
        Assert.assertEquals(coreRule.getAsJsonObject("defaultConfiguration").get("level").getAsString(), "note");
        JsonObject externalRule = rules.get(1).getAsJsonObject();
        Assert.assertEquals(externalRule.getAsJsonObject("properties").get("source").getAsString(), "EXTERNAL");
        Assert.assertEquals(externalRule.getAsJsonObject("properties").get("ruleKind").getAsString(), "BUG");
        Assert.assertEquals(externalRule.getAsJsonObject("defaultConfiguration").get("level").getAsString(),
                "error");
        // Rules without a severity stay MAJOR, as reports before 0.5.0 had them, whatever their level
        Assert.assertEquals(coreRule.getAsJsonObject("properties").get("severity").getAsString(), "MAJOR");
        Assert.assertEquals(externalRule.getAsJsonObject("properties").get("severity").getAsString(), "MAJOR");

        JsonArray results = run.getAsJsonArray("results");
        Assert.assertEquals(results.size(), 3);
        Assert.assertEquals(results.get(1).getAsJsonObject().get("ruleIndex").getAsInt(), 0);
        Assert.assertEquals(results.get(2).getAsJsonObject().get("ruleIndex").getAsInt(), 1);
    }

    @Test
    public void testWritesOneBasedRegionAndAbsoluteEncodedUri() {
        Path main = ROOT.resolve("modules").resolve("my mod").resolve("main.bal");
        JsonObject run = run(List.of(TestIssues.entry("ballerina:1", "Avoid checkpanic", main)));

        Assert.assertFalse(run.has("originalUriBaseIds"));
        JsonObject result = run.getAsJsonArray("results").get(0).getAsJsonObject();
        Assert.assertEquals(result.getAsJsonObject("message").get("text").getAsString(), "Avoid checkpanic");
        JsonObject physicalLocation = result.getAsJsonArray("locations").get(0).getAsJsonObject()
                .getAsJsonObject("physicalLocation");
        JsonObject artifactLocation = physicalLocation.getAsJsonObject("artifactLocation");
        String uri = artifactLocation.get("uri").getAsString();
        Assert.assertTrue(uri.startsWith("file:") && uri.endsWith("/modules/my%20mod/main.bal"), uri);
        Assert.assertEquals(Path.of(URI.create(uri)), main.toAbsolutePath().normalize());
        Assert.assertFalse(artifactLocation.has("uriBaseId"));
        JsonObject region = physicalLocation.getAsJsonObject("region");
        Assert.assertEquals(region.get("startLine").getAsInt(), 21);
        Assert.assertEquals(region.get("startColumn").getAsInt(), 18);
        Assert.assertEquals(region.get("endLine").getAsInt(), 21);
        Assert.assertEquals(region.get("endColumn").getAsInt(), 40);
    }

    @Test
    public void testWritesAbsoluteUriForFileOutsideRoot() {
        Path outside = ROOT.resolveSibling("other").resolve("main.bal");
        JsonObject run = run(List.of(TestIssues.entry("ballerina:1", "Avoid checkpanic", outside)));

        JsonObject artifactLocation = run.getAsJsonArray("results").get(0).getAsJsonObject()
                .getAsJsonArray("locations").get(0).getAsJsonObject().getAsJsonObject("physicalLocation")
                .getAsJsonObject("artifactLocation");
        Assert.assertEquals(artifactLocation.get("uri").getAsString(), outside.toUri().toString());
        Assert.assertFalse(artifactLocation.has("uriBaseId"));
    }

    @Test
    public void testWritesIssueTextAsMessage() {
        Path main = ROOT.resolve("main.bal");
        SarifWriter.Entry rule = TestIssues.entry("ballerina:1", "Avoid checkpanic", main);
        JsonObject run = run(List.of(new SarifWriter.Entry(rule.rule(), rule.source(), rule.filePath(),
                rule.lineRange(), "Parameter `retries` is never used. Remove it.")));

        JsonObject result = run.getAsJsonArray("results").get(0).getAsJsonObject();
        Assert.assertEquals(result.getAsJsonObject("message").get("text").getAsString(),
                "Parameter `retries` is never used. Remove it.");
        JsonObject ruleObject = run.getAsJsonObject("tool").getAsJsonObject("driver").getAsJsonArray("rules").get(0)
                .getAsJsonObject();
        Assert.assertEquals(ruleObject.getAsJsonObject("shortDescription").get("text").getAsString(),
                "Avoid checkpanic");
    }

    @Test
    public void testWritesNameDescriptionAndFullDescriptionOfRule() {
        SarifWriter.Entry entry = TestIssues.entry("ballerina:1", "Avoid checkpanic", ROOT.resolve("main.bal"));
        Rule rule = new Rule() {
            @Override
            public String id() {
                return "ballerina:1";
            }

            @Override
            public int numericId() {
                return 1;
            }

            @Override
            public String name() {
                return "`checkpanic` should not be used";
            }

            @Override
            public String description() {
                return "Avoid checkpanic";
            }

            @Override
            public String details() {
                return "`checkpanic` panics on an error.";
            }

            @Override
            public RuleKind kind() {
                return RuleKind.CODE_SMELL;
            }
        };
        JsonObject ruleObject = run(List.of(new SarifWriter.Entry(rule, entry.source(), entry.filePath(),
                entry.lineRange()))).getAsJsonObject("tool").getAsJsonObject("driver").getAsJsonArray("rules").get(0)
                .getAsJsonObject();

        Assert.assertEquals(ruleObject.get("name").getAsString(), "`checkpanic` should not be used");
        Assert.assertEquals(ruleObject.getAsJsonObject("shortDescription").get("text").getAsString(),
                "Avoid checkpanic");
        Assert.assertEquals(ruleObject.getAsJsonObject("fullDescription").get("text").getAsString(),
                "`checkpanic` panics on an error.");
        Assert.assertFalse(ruleObject.getAsJsonObject("properties").has("name"));
    }

    @Test
    public void testIssueTextJoinsMessageAndHint() {
        Assert.assertEquals(SarifWriter.issueText(" Parameter `a` is never used ", " Remove it. "),
                "Parameter `a` is never used. Remove it.");
        Assert.assertEquals(SarifWriter.issueText("Is `a` used?", "Remove it."), "Is `a` used? Remove it.");
        Assert.assertEquals(SarifWriter.issueText("Avoid it!", "Remove it."), "Avoid it! Remove it.");
        Assert.assertEquals(SarifWriter.issueText("Parameter `a` is never used.", "Remove it."),
                "Parameter `a` is never used. Remove it.");
        Assert.assertEquals(SarifWriter.issueText(" Parameter `a` is never used ", null),
                "Parameter `a` is never used");
        Assert.assertEquals(SarifWriter.issueText("Parameter `a` is never used", " "), "Parameter `a` is never used");
        Assert.assertNull(SarifWriter.issueText(null, "Remove it."));
        Assert.assertNull(SarifWriter.issueText(" ", "Remove it."));
    }

    @Test
    public void testIssueWithoutOwnMessageUsesRuleText() {
        SarifWriter.Entry rule = TestIssues.entry("ballerina:1", "Avoid checkpanic", ROOT.resolve("main.bal"));
        Issue issue = new Issue() {
            @Override
            public Location location() {
                return new Location() {
                    @Override
                    public LineRange lineRange() {
                        return rule.lineRange();
                    }

                    @Override
                    public TextRange textRange() {
                        return TextRange.from(0, 1);
                    }
                };
            }

            @Override
            public Rule rule() {
                return rule.rule();
            }

            @Override
            public Source source() {
                return rule.source();
            }
        };

        SarifWriter.Entry entry = SarifWriter.Entry.of(issue);
        Assert.assertEquals(entry.text(), "Avoid checkpanic");
        JsonObject result = run(List.of(entry)).getAsJsonArray("results").get(0).getAsJsonObject();
        Assert.assertEquals(result.getAsJsonObject("message").get("text").getAsString(), "Avoid checkpanic");
    }

    @Test
    public void testIssueOfOlderScanToolKeepsRuleName() {
        SarifWriter.Entry rule = TestIssues.entry("ballerina:1", "Avoid checkpanic", ROOT.resolve("main.bal"));
        Issue issue = new Issue() {
            @Override
            public Location location() {
                return new Location() {
                    @Override
                    public LineRange lineRange() {
                        return rule.lineRange();
                    }

                    @Override
                    public TextRange textRange() {
                        return TextRange.from(0, 1);
                    }
                };
            }

            @Override
            public Rule rule() {
                return rule.rule();
            }

            @Override
            public Source source() {
                return rule.source();
            }

            @Override
            public String message() {
                throw new NoSuchMethodError("io.ballerina.scan.Issue.message()");
            }
        };

        SarifWriter.Entry entry = SarifWriter.Entry.of(issue);
        Assert.assertNull(entry.text());
        JsonObject result = run(List.of(entry)).getAsJsonArray("results").get(0).getAsJsonObject();
        Assert.assertEquals(result.getAsJsonObject("message").get("text").getAsString(), "Avoid checkpanic");
    }

    private static JsonObject run(List<SarifWriter.Entry> entries) {
        JsonObject sarif = JsonParser.parseString(SarifWriter.write(entries, ROOT)).getAsJsonObject();
        Assert.assertEquals(sarif.get("version").getAsString(), "2.1.0");
        return sarif.getAsJsonArray("runs").get(0).getAsJsonObject();
    }
}
