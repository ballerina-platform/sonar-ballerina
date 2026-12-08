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

    private static JsonObject run(List<SarifWriter.Entry> entries) {
        JsonObject sarif = JsonParser.parseString(SarifWriter.write(entries, ROOT)).getAsJsonObject();
        Assert.assertEquals(sarif.get("version").getAsString(), "2.1.0");
        return sarif.getAsJsonArray("runs").get(0).getAsJsonObject();
    }
}
