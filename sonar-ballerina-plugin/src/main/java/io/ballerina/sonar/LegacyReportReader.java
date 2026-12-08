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

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static io.ballerina.sonar.Constants.BUILT_IN;
import static io.ballerina.sonar.Constants.EXTERNAL;
import static io.ballerina.sonar.Constants.ISSUE_END_LINE;
import static io.ballerina.sonar.Constants.ISSUE_END_LINE_OFFSET;
import static io.ballerina.sonar.Constants.ISSUE_FILE_PATH;
import static io.ballerina.sonar.Constants.ISSUE_MESSAGE;
import static io.ballerina.sonar.Constants.ISSUE_RULE_ID;
import static io.ballerina.sonar.Constants.ISSUE_RULE_KIND;
import static io.ballerina.sonar.Constants.ISSUE_SOURCE;
import static io.ballerina.sonar.Constants.ISSUE_START_LINE;
import static io.ballerina.sonar.Constants.ISSUE_START_LINE_OFFSET;
import static io.ballerina.sonar.JsonFields.integer;
import static io.ballerina.sonar.JsonFields.string;

/**
 * Reads the issues of the JSON array that platform plugins before 0.4.1 write to
 * {@code ballerina-static-code-analysis-results.json}, with 0-based lines and absolute file paths.
 *
 * @since 0.4.1
 */
final class LegacyReportReader {

    private LegacyReportReader() {
    }

    static List<ReportedIssue> read(JsonArray report, InputFileResolver resolver) {
        List<ReportedIssue> issues = new ArrayList<>();
        for (JsonElement element : report) {
            if (!element.isJsonObject()) {
                resolver.skip("it is not a JSON object");
                continue;
            }
            readIssue(element.getAsJsonObject(), resolver).ifPresent(issues::add);
        }
        return issues;
    }

    private static Optional<ReportedIssue> readIssue(JsonObject issue, InputFileResolver resolver) {
        String filePath = string(issue, ISSUE_FILE_PATH);
        String ruleId = string(issue, ISSUE_RULE_ID);
        String message = string(issue, ISSUE_MESSAGE);
        String source = string(issue, ISSUE_SOURCE);
        Integer startLine = integer(issue, ISSUE_START_LINE);
        Integer startLineOffset = integer(issue, ISSUE_START_LINE_OFFSET);
        Integer endLine = integer(issue, ISSUE_END_LINE);
        Integer endLineOffset = integer(issue, ISSUE_END_LINE_OFFSET);
        if (filePath == null || ruleId == null || ruleId.isBlank() || message == null || source == null
                || startLine == null || startLineOffset == null || endLine == null || endLineOffset == null) {
            resolver.skip("it has missing or malformed fields");
            return Optional.empty();
        }
        Origin origin;
        if (BUILT_IN.equals(source)) {
            origin = Origin.BUILT_IN;
        } else if (EXTERNAL.equals(source)) {
            origin = Origin.EXTERNAL;
        } else {
            resolver.skip("its source is neither " + BUILT_IN + " nor " + EXTERNAL);
            return Optional.empty();
        }
        Optional<InputFile> inputFile = resolver.resolveAbsolute(filePath);
        return inputFile.map(file -> new ReportedIssue(ruleId, file,
                new Region(startLine + 1, startLineOffset, endLine + 1, endLineOffset, false), message, origin,
                SarifReportReader.ruleType(string(issue, ISSUE_RULE_KIND)), Severity.MAJOR, ruleId,
                Html.escape(message)));
    }
}
