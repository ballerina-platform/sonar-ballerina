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

import io.ballerina.scan.Rule;
import io.ballerina.scan.RuleKind;
import io.ballerina.scan.Source;
import io.ballerina.tools.text.LinePosition;
import io.ballerina.tools.text.LineRange;

import java.nio.file.Path;

/**
 * Builds the entries of a SARIF report for tests, at the checkpanic call on line 21 of a file.
 */
final class TestIssues {

    private TestIssues() {
    }

    static SarifWriter.Entry entry(String ruleId, String description, Path file) {
        return new SarifWriter.Entry(rule(ruleId, description, RuleKind.CODE_SMELL), Source.BUILT_IN,
                file.toString(), range(file));
    }

    static SarifWriter.Entry externalEntry(String ruleId, Path file) {
        return new SarifWriter.Entry(rule(ruleId, "external rule", RuleKind.BUG), Source.EXTERNAL,
                file.toString(), range(file));
    }

    private static LineRange range(Path file) {
        return LineRange.from(String.valueOf(file.getFileName()), LinePosition.from(20, 17),
                LinePosition.from(20, 39));
    }

    private static Rule rule(String id, String description, RuleKind kind) {
        return new Rule() {
            @Override
            public String id() {
                return id;
            }

            @Override
            public int numericId() {
                return Integer.parseInt(id.substring(id.lastIndexOf(':') + 1));
            }

            @Override
            public String description() {
                return description;
            }

            @Override
            public RuleKind kind() {
                return kind;
            }
        };
    }
}
