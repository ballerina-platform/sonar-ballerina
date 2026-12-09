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

import java.util.List;

/**
 * The rules of the platform-neutral rule-info.json, schema version 1. {@link RuleInfoParser} reads the envelope and
 * binds each rule separately, so that an invalid rule is skipped on its own.
 */
final class RuleInfo {

    private RuleInfo() {
    }

    // exceptions and remediationEffort were added in 1.2. Fields the plugin does not use, such as hint, are not bound.
    record Rule(String key, Integer id, String kind, String name, String severity, String description,
                String fullDescription, List<String> exceptions, String remediationEffort, String helpUri,
                List<String> tags, Standards standards, List<Example> examples, Lifecycle lifecycle,
                Extensions extensions) {
    }

    record Standards(List<Integer> cwe, List<Owasp> owasp) {
    }

    record Owasp(Integer year, List<Integer> categories) {
    }

    record Example(String title, List<CodeBlock> noncompliant, List<CodeBlock> compliant) {
    }

    record CodeBlock(String description, String language, String code, String explanation) {
    }

    record Lifecycle(Stage added, Stage deprecated, Stage removed) {
    }

    /**
     * A lifecycle stage, reached once every version it lists is met.
     *
     * @param distribution the lowest distribution version
     * @param scanTool     the lowest scan tool version, or {@code null}
     * @param library      the lowest version of the library that defines the rule, or {@code null}
     * @param reason       why the rule was deprecated or removed, or {@code null}
     * @param replacedBy   the key of the rule that replaces it, or {@code null}
     */
    record Stage(String distribution, String scanTool, String library, String reason, String replacedBy) {
    }

    record Extensions(Sonar sonar) {
    }

    /**
     * The SonarQube values that cannot be derived from the generic fields of a rule.
     *
     * @param title              the rule title in the SonarQube style, or {@code null} to use the rule name
     * @param cleanCodeAttribute the clean code attribute, or {@code null} for the SonarQube default
     * @param impacts            impacts in addition to, or replacing, the one derived from the kind and severity
     * @param remediation        the effort to fix an issue, or {@code null} if unknown
     * @param scope              the kind of sources the rule applies to, or {@code null} for all
     * @param moreInfo           extra links of the rule, or {@code null}
     */
    record Sonar(String title, String cleanCodeAttribute, List<Impact> impacts, Remediation remediation,
                 String scope, List<Link> moreInfo) {
    }

    record Impact(String softwareQuality, String severity) {
    }

    record Remediation(String func, String constantCost, String linearFactor, String linearOffset,
                       String linearDesc) {
    }

    record Link(String title, String url) {
    }
}
