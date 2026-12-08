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

/**
 * Builds the HTML description of an ad hoc rule, which SonarQube shows as is, from the plain text of a report.
 *
 * @since 0.5.0
 */
final class Html {

    private Html() {
    }

    /**
     * Returns the description, escaped, followed by a link to the rule's documentation when it has one.
     *
     * @param description the plain text description
     * @param helpUri     the documentation of the rule, or null
     * @return the HTML description
     */
    static String ruleDescription(String description, String helpUri) {
        String html = escape(description);
        if (helpUri == null || !(helpUri.startsWith("https://") || helpUri.startsWith("http://"))) {
            return html;
        }
        return "<p>" + html + "</p><p><a href=\"" + escape(helpUri) + "\">Learn more about this rule</a></p>";
    }

    static String escape(String text) {
        StringBuilder escaped = new StringBuilder(text.length());
        for (char c : text.toCharArray()) {
            switch (c) {
                case '<' -> escaped.append("&lt;");
                case '>' -> escaped.append("&gt;");
                case '&' -> escaped.append("&amp;");
                case '"' -> escaped.append("&quot;");
                case '\'' -> escaped.append("&#39;");
                default -> escaped.append(c);
            }
        }
        return escaped.toString();
    }
}
