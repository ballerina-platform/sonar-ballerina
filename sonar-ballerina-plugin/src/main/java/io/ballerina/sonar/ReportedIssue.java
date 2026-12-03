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

import org.sonar.api.batch.fs.InputFile;
import org.sonar.api.batch.rule.Severity;
import org.sonar.api.rules.RuleType;

/**
 * An issue read from a {@code bal scan} report, matched to its file, before it is reported to SonarQube.
 *
 * @param ruleId          the rule ID, which is the key of the rule in the {@code ballerina} repository
 * @param inputFile       the file the issue is in
 * @param region          where the issue is in the file
 * @param message         the message of the issue
 * @param origin          whether the rule is a core rule, an analyzer's rule, or to be decided by its key
 * @param type            the type of the rule, used when it is reported as an external issue
 * @param severity        the severity, used when it is reported as an external issue
 * @param ruleName        the name of the ad hoc rule, used when it is reported as an external issue
 * @param ruleDescription the HTML description of the ad hoc rule, used when it is reported as an external issue
 * @since 0.4.1
 */
record ReportedIssue(String ruleId, InputFile inputFile, Region region, String message, Origin origin,
                     RuleType type, Severity severity, String ruleName, String ruleDescription) {

    /**
     * Where a rule comes from.
     */
    enum Origin {
        /** A core rule of the scan tool, reported against the {@code ballerina} repository. */
        BUILT_IN,
        /** An analyzer's rule, reported as an external issue. */
        EXTERNAL,
        /** Reported against the {@code ballerina} repository only if the repository has the rule. */
        UNKNOWN
    }

    /**
     * A range of a file, with 1-based lines and 0-based line offsets.
     *
     * @param startLine   the first line
     * @param startOffset the offset in the first line
     * @param endLine     the last line
     * @param endOffset   the offset in the last line, after the issue
     * @param wholeLine   whether the report gives no columns, so that the issue covers its first line
     */
    record Region(int startLine, int startOffset, int endLine, int endOffset, boolean wholeLine) {
    }
}
