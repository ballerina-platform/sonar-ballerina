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

/**
 * {@code Constants} contains the constant variables used within the SonarQube Platform plugin.
 *
 * @since 0.1.0
 */
public final class Constants {
    private Constants() {
    }

    static final String PLATFORM_NAME = "sonarqube";
    // Read by the Ballerina Sensor of the server plugin
    static final String SARIF_REPORT_PATH = "sonar.ballerina.sarifReportPath";
    // Read by Sonar's built-in SARIF import, which reports every result as an external issue
    static final String SONAR_SARIF_REPORT_PATHS = "sonar.sarifReportPaths";
    static final String HANDOFF_FILE = "sonar-handoff.sarif";
    // Read by the sensor of sonar-ballerina-plugin before 0.5.0, which otherwise runs bal scan itself
    static final String LEGACY_REPORT_PATH = "analyzedResultsPath";
    static final String EMPTY_LEGACY_REPORT_FILE = "sonar-handoff-legacy.json";
}
