/*
 * Copyright (c) 2026, WSO2 LLC. (http://www.wso2.org) All Rights Reserved.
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

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.ballerina.scan.PlatformPluginContext;
import org.apache.commons.lang3.SystemUtils;
import org.testng.Assert;
import org.testng.SkipException;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.Test;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Tests the command that {@link SonarPlatformPlugin} runs to report the issues to SonarQube.
 */
public class SonarPlatformPluginTest {
    private static final String NON_BALLERINA_FILES = "**/*.java,**/*.xml,**/*.yaml,**/*.go,**/*.kt,**/*.js,"
            + "**/*.html,**/*.YAML,**/*.rb,**/*.scala,**/*.py";
    private static final String TEST_DIRECTORIES = "tests/**,modules/*/tests/**";
    private static final String EXCLUSIONS = "-Dsonar.exclusions=" + NON_BALLERINA_FILES + "," + TEST_DIRECTORIES;
    private static final String PROPERTIES_PATH = "conf dir/sonar project.properties";
    private static final Path REPORT = Path.of("report.sarif");
    private static final String BALLERINA_SERVER = plugins("ballerina", "0.5.0 (build 7)");
    private static final String LEGACY_BALLERINA_SERVER = plugins("ballerina", "0.4.0 (build 3)");
    private static final String SERVER_WITHOUT_BALLERINA = plugins("java", "8.20.0.40630");

    private final List<FakeSonarServer> servers = new ArrayList<>();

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
        servers.forEach(FakeSonarServer::close);
        servers.clear();
    }

    @Test
    public void testUnixCommandPassesEachArgumentWithoutShell() {
        List<String> command = SonarPlatformPlugin.command(false, "sonar-scanner",
                List.of(EXCLUSIONS, "-Dsonar.ballerina.sarifReportPath=/a b/report.sarif",
                        "-Dproject.settings=" + PROPERTIES_PATH));
        Assert.assertEquals(command, List.of("sonar-scanner", EXCLUSIONS,
                "-Dsonar.ballerina.sarifReportPath=/a b/report.sarif", "-Dproject.settings=" + PROPERTIES_PATH));
    }

    @Test
    public void testWindowsCommandQuotesEachArgumentInOneCommandLine() {
        List<String> command = SonarPlatformPlugin.command(true, "sonar-scanner",
                List.of(EXCLUSIONS, "-Dsonar.ballerina.sarifReportPath=C:\\a b\\report.sarif",
                        "-Dproject.settings=a&b.properties"));
        Assert.assertEquals(command, List.of("cmd.exe", "/d", "/s", "/c", "\"sonar-scanner \"" + EXCLUSIONS
                + "\" \"-Dsonar.ballerina.sarifReportPath=C:\\a b\\report.sarif\" "
                + "\"-Dproject.settings=a&b.properties\"\""));
    }

    @Test
    public void testWindowsCommandDoublesTrailingBackslashes() {
        List<String> command = SonarPlatformPlugin.command(true, "sonar-scanner", List.of("-Dx=C:\\a b\\"));
        Assert.assertEquals(command.get(4), "\"sonar-scanner \"-Dx=C:\\a b\\\\\"\"");
    }

    @Test
    public void testWindowsCommandQuotesScannerPathOnly() {
        List<String> command = SonarPlatformPlugin.command(true, "C:\\Program Files\\scanner\\sonar-scanner.bat",
                List.of("-Dx=1"));
        Assert.assertEquals(command.get(4), "\"\"C:\\Program Files\\scanner\\sonar-scanner.bat\" \"-Dx=1\"\"");
    }

    @Test(expectedExceptions = IllegalArgumentException.class)
    public void testWindowsCommandRejectsDoubleQuote() {
        SonarPlatformPlugin.command(true, "sonar-scanner", List.of("-Dx=a\"b"));
    }

    @Test
    public void testOnScanPassesEveryArgumentToScanner() throws IOException {
        Workspace workspace = workspace();
        writeBallerinaToml(workspace.projectDir(), "1.2.3");
        SonarPlatformPlugin plugin = workspace.plugin(0, serverEnvironment(BALLERINA_SERVER));
        plugin.init(context(false, Map.of("sonarProjectPropertiesPath", PROPERTIES_PATH)));
        plugin.onScan(List.of());

        Path report = workspace.report("-Dsonar.ballerina.sarifReportPath=");
        Assert.assertEquals(workspace.arguments(), expectedArguments(
                "-Dsonar.ballerina.sarifReportPath=" + report, "-Dproject.settings=" + PROPERTIES_PATH,
                "-Dsonar.projectVersion=1.2.3"));
        JsonObject sarif = JsonParser.parseString(Files.readString(workspace.handedOff(report),
                StandardCharsets.UTF_8)).getAsJsonObject();
        Assert.assertEquals(sarif.get("version").getAsString(), "2.1.0");
        Assert.assertTrue(sarif.getAsJsonArray("runs").get(0).getAsJsonObject().getAsJsonArray("results")
                .isEmpty());
        workspace.assertLeftNothing("Ballerina.toml");
    }

    @Test
    public void testOnScanHandsReportToSonarWithoutBallerinaPlugin() throws IOException {
        Workspace workspace = workspace();
        SonarPlatformPlugin plugin = workspace.plugin(0, serverEnvironment(SERVER_WITHOUT_BALLERINA));
        plugin.init(context(false, Map.of()));
        plugin.onScan(List.of());

        Path report = workspace.report("-Dsonar.sarifReportPaths=");
        Assert.assertEquals(workspace.arguments(), expectedArguments("-Dsonar.sarifReportPaths=" + report));
        workspace.assertLeftNothing();
    }

    @Test
    public void testOnScanGivesLegacySensorAnEmptyReport() throws IOException {
        Workspace workspace = workspace();
        SonarPlatformPlugin plugin = workspace.plugin(0, serverEnvironment(LEGACY_BALLERINA_SERVER));
        plugin.init(context(false, Map.of()));
        CapturedStreams streams = capture(() -> plugin.onScan(List.of()));

        Path report = workspace.report("-Dsonar.sarifReportPaths=");
        Path legacyReport = report.resolveSibling(Constants.EMPTY_LEGACY_REPORT_FILE);
        Assert.assertEquals(workspace.arguments(),
                expectedArguments("-Dsonar.sarifReportPaths=" + report, "-DanalyzedResultsPath=" + legacyReport));
        Assert.assertEquals(Files.readString(workspace.handedOff(legacyReport), StandardCharsets.UTF_8), "[]");
        Assert.assertTrue(streams.err().contains("has Ballerina plugin 0.4.0 (build 3)"), streams.err());
        workspace.assertLeftNothing();
    }

    @Test
    public void testOnScanDeletesReportsWhenScannerFails() throws IOException {
        Workspace workspace = workspace();
        SonarPlatformPlugin plugin = workspace.plugin(3, serverEnvironment(LEGACY_BALLERINA_SERVER));
        plugin.init(context(false, Map.of()));
        capture(() -> Assert.expectThrows(IllegalStateException.class, () -> plugin.onScan(List.of())));

        Path report = workspace.report("-Dsonar.sarifReportPaths=");
        Assert.assertTrue(Files.isRegularFile(workspace.handedOff(report)));
        Assert.assertTrue(Files.isRegularFile(workspace.handedOff(
                report.resolveSibling(Constants.EMPTY_LEGACY_REPORT_FILE))));
        workspace.assertLeftNothing();
    }

    @Test
    public void testOnScanRunsScannerWhenServerCannotBeChecked() throws IOException {
        Workspace workspace = workspace();
        FakeSonarServer server = FakeSonarServer.start(403, "");
        servers.add(server);
        SonarPlatformPlugin plugin = workspace.plugin(0, Map.of("SONAR_HOST_URL", server.url()));
        plugin.init(context(false, Map.of()));
        CapturedStreams streams = capture(() -> plugin.onScan(List.of()));

        Path report = workspace.report("-Dsonar.sarifReportPaths=");
        Assert.assertEquals(workspace.arguments(), expectedArguments("-Dsonar.sarifReportPaths=" + report,
                "-DanalyzedResultsPath=" + report.resolveSibling(Constants.EMPTY_LEGACY_REPORT_FILE)));
        Assert.assertTrue(streams.err().contains("HTTP 403"), streams.err());
        workspace.assertLeftNothing();
    }

    @Test
    public void testOnScanWithInvalidHostUrlSavesNothing() throws IOException {
        Workspace workspace = workspace();
        SonarPlatformPlugin plugin = workspace.plugin(0, Map.of("SONAR_HOST_URL", "localhost:9000"));
        plugin.init(context(false, Map.of()));

        Assert.expectThrows(IllegalStateException.class, () -> plugin.onScan(List.of()));
        Assert.assertFalse(Files.exists(workspace.argumentsFile()));
        workspace.assertLeftNothing();
    }

    @Test
    public void testOnScanWithoutPropertiesPath() throws IOException {
        Workspace workspace = workspace();
        SonarPlatformPlugin plugin = workspace.plugin(0, serverEnvironment(BALLERINA_SERVER));
        plugin.init(context(false, Map.of()));
        plugin.onScan(List.of());

        Path report = workspace.report("-Dsonar.ballerina.sarifReportPath=");
        Assert.assertEquals(workspace.arguments(), expectedArguments("-Dsonar.ballerina.sarifReportPath=" + report));
    }

    @Test
    public void testOnScanTriggeredByPlatformOnlyWarns() throws IOException {
        Workspace workspace = workspace();
        SonarPlatformPlugin plugin = workspace.plugin(0);
        plugin.init(context(true, Map.of()));
        CapturedStreams streams = capture(() -> plugin.onScan(List.of()));

        Assert.assertFalse(Files.exists(workspace.argumentsFile()));
        Assert.assertTrue(streams.err().contains("upgrade the plugin on the server to 0.5.0"), streams.err());
        workspace.assertLeftNothing();
    }

    @Test
    public void testOnScanWritesScannerOutputToStandardError() throws IOException {
        Workspace workspace = workspace();
        SonarPlatformPlugin plugin = workspace.plugin(0, serverEnvironment(BALLERINA_SERVER));
        plugin.init(context(false, Map.of()));
        CapturedStreams streams = capture(() -> plugin.onScan(List.of()));

        Assert.assertEquals(streams.out(), "");
        Assert.assertEquals(streams.err(), String.join(System.lineSeparator(),
                "scanner stdout", "scanner stderr", ""));
    }

    @Test
    public void testOnScanFailsWhenScannerFails() throws IOException {
        Workspace workspace = workspace();
        SonarPlatformPlugin plugin = workspace.plugin(3, serverEnvironment(BALLERINA_SERVER));
        plugin.init(context(false, Map.of()));
        CapturedStreams streams = capture(() -> {
            IllegalStateException exception = Assert.expectThrows(IllegalStateException.class,
                    () -> plugin.onScan(List.of()));
            Assert.assertEquals(exception.getMessage(), workspace.scanner()
                    + " failed with exit code 3; see its output above for the cause");
        });

        Assert.assertEquals(streams.out(), "");
        Assert.assertEquals(streams.err(), String.join(System.lineSeparator(),
                "scanner stdout", "scanner stderr", ""));
        workspace.assertLeftNothing();
    }

    @Test
    public void testOnScanFailsWithoutScanner() throws IOException {
        Path projectDir = projectDir();
        Path tempDir = projectDir();
        Path missing = projectDir.resolve("missing");
        SonarPlatformPlugin plugin = new SonarPlatformPlugin(missing.toString(), false, projectDir,
                serverEnvironment(BALLERINA_SERVER), tempDir);
        plugin.init(context(false, Map.of()));

        RuntimeException exception = Assert.expectThrows(RuntimeException.class, () -> plugin.onScan(List.of()));
        Assert.assertTrue(exception.getMessage().startsWith("Unable to run " + missing
                + ", which must be on the PATH: "), exception.getMessage());
        assertEmpty(projectDir);
        assertEmpty(tempDir);
    }

    @Test
    public void testOnScanOnWindowsFailsWithoutScanner() throws IOException {
        Path projectDir = projectDir();
        Path tempDir = projectDir();
        Path bin = Files.createDirectory(projectDir().resolve("bin"));
        Files.createFile(bin.resolve("sonar-scanner"));
        SonarPlatformPlugin plugin = new SonarPlatformPlugin("sonar-scanner", true, projectDir,
                Map.of("SONAR_HOST_URL", server(BALLERINA_SERVER).url(), "Path", bin.toString()), tempDir);
        plugin.init(context(false, Map.of()));

        IllegalStateException exception = Assert.expectThrows(IllegalStateException.class,
                () -> plugin.onScan(List.of()));
        Assert.assertTrue(exception.getMessage().startsWith("Unable to run sonar-scanner, which must be on the "
                + "PATH: "), exception.getMessage());
        assertEmpty(projectDir);
        assertEmpty(tempDir);
    }

    @Test
    public void testScannerFoundOnWindows() throws IOException {
        Path bin = Files.createDirectory(projectDir().resolve("bin"));
        SonarPlatformPlugin plugin = new SonarPlatformPlugin("sonar-scanner", true, projectDir(),
                Map.of("Path", "\"" + bin + "\"", "PathExt", ".exe;.bat"));
        Files.createFile(bin.resolve("sonar-scanner.cmd"));
        Assert.assertTrue(plugin.scannerExecutable().isEmpty());

        Files.createFile(bin.resolve("sonar-scanner.bat"));
        Assert.assertEquals(plugin.scannerExecutable().orElseThrow(), bin.resolve("sonar-scanner.bat").toRealPath());
    }

    @Test
    public void testScannerFoundInDirectoryCmdRunsIn() throws IOException {
        Path projectDir = projectDir();
        Path scanner = Files.createFile(projectDir.resolve("sonar-scanner.bat"));
        SonarPlatformPlugin plugin = new SonarPlatformPlugin("sonar-scanner", true, projectDir, Map.of());

        Assert.assertEquals(plugin.scannerExecutable().orElseThrow(), scanner.toRealPath());
    }

    @Test
    public void testScannerInCurrentDirectorySkippedWhenCmdSkipsIt() throws IOException {
        Path projectDir = projectDir();
        Files.createFile(projectDir.resolve("sonar-scanner.bat"));
        Path bin = projectDir();
        Path scanner = Files.createFile(bin.resolve("sonar-scanner.bat"));
        SonarPlatformPlugin plugin = new SonarPlatformPlugin("sonar-scanner", true, projectDir,
                Map.of("NODEFAULTCURRENTDIRECTORYINEXEPATH", "1", "Path", bin.toString()));
        Assert.assertEquals(plugin.scannerExecutable().orElseThrow(), scanner.toRealPath());

        SonarPlatformPlugin currentDirectoryOnPath = new SonarPlatformPlugin("sonar-scanner", true, projectDir,
                Map.of("NoDefaultCurrentDirectoryInExePath", "1", "Path", "."));
        Assert.assertEquals(currentDirectoryOnPath.scannerExecutable().orElseThrow(),
                projectDir.resolve("sonar-scanner.bat").toRealPath());
    }

    @Test
    public void testOnScanOnWindowsRejectsTempDirectoryWithComma() throws IOException {
        Path projectDir = projectDir();
        Path tempDir = Files.createDirectory(projectDir().resolve("scan,cache"));
        SonarPlatformPlugin plugin = new SonarPlatformPlugin("sonar-scanner", true, projectDir,
                serverEnvironment(SERVER_WITHOUT_BALLERINA), tempDir);
        plugin.init(context(false, Map.of()));

        CapturedStreams streams = capture(() -> {
            IllegalStateException exception = Assert.expectThrows(IllegalStateException.class,
                    () -> plugin.onScan(List.of()));
            Assert.assertTrue(exception.getMessage().contains("has a comma"), exception.getMessage());
        });
        Assert.assertTrue(streams.err().contains("does not have the Ballerina plugin"), streams.err());
        assertEmpty(tempDir);
    }

    @Test
    public void testInterruptedServerCheckStopsScan() throws IOException {
        SonarPlatformPlugin plugin = new SonarPlatformPlugin("sonar-scanner", false, projectDir(),
                serverEnvironment(BALLERINA_SERVER));
        plugin.init(context(false, Map.of()));

        Thread.currentThread().interrupt();
        try {
            Assert.expectThrows(IllegalStateException.class, () -> plugin.reportTarget(System.err));
        } finally {
            Assert.assertTrue(Thread.interrupted());
        }
    }

    @Test
    public void testStopScannerStopsItsDescendants() throws IOException, InterruptedException {
        List<String> command = SystemUtils.IS_OS_WINDOWS
                ? List.of("cmd.exe", "/d", "/c", "ping -n 60 127.0.0.1 > nul")
                : List.of("sh", "-c", "sleep 60; :");
        Process process = new ProcessBuilder(command).start();
        List<ProcessHandle> descendants = List.of();
        for (int i = 0; i < 50 && descendants.isEmpty(); i++) {
            Thread.sleep(100);
            descendants = process.descendants().toList();
        }
        Assert.assertFalse(descendants.isEmpty());

        SonarPlatformPlugin.stopScanner(process);
        Assert.assertFalse(process.isAlive());
        Assert.assertTrue(descendants.stream().noneMatch(ProcessHandle::isAlive), descendants.toString());
    }

    @Test
    public void testStopScannerKeepsInterruptStatus() throws IOException {
        Process process = new ProcessBuilder(SystemUtils.IS_OS_WINDOWS
                ? List.of("cmd.exe", "/d", "/c", "ping -n 60 127.0.0.1 > nul")
                : List.of("sleep", "60")).start();

        Thread.currentThread().interrupt();
        SonarPlatformPlugin.stopScanner(process);
        Assert.assertTrue(Thread.interrupted());
        Assert.assertFalse(process.isAlive());
    }

    @Test
    public void testScannerArgumentsUsePackageVersion() throws IOException {
        Path projectDir = projectDir();
        writeBallerinaToml(projectDir, "2.3.0");

        Assert.assertEquals(scannerArguments(projectDir, Map.of()), expectedArguments(
                "-Dsonar.ballerina.sarifReportPath=" + REPORT, "-Dsonar.projectVersion=2.3.0"));
    }

    @Test
    public void testScannerArgumentsOverrideVersionOfDefaultPropertiesFile() throws IOException {
        Path projectDir = projectDir();
        writeBallerinaToml(projectDir, "2.3.0");
        Files.writeString(projectDir.resolve("sonar-project.properties"), "sonar.projectVersion=9.9\n",
                StandardCharsets.UTF_8);

        Assert.assertEquals(scannerArguments(projectDir, Map.of()), expectedArguments(
                "-Dsonar.ballerina.sarifReportPath=" + REPORT, "-Dsonar.projectVersion=2.3.0"));
    }

    @Test
    public void testScannerArgumentsOverrideVersionOfGivenPropertiesFile() throws IOException {
        Path projectDir = projectDir();
        writeBallerinaToml(projectDir, "2.3.0");
        Files.createDirectories(projectDir.resolve("conf dir"));
        Files.writeString(projectDir.resolve(PROPERTIES_PATH), "sonar.projectVersion = 9.9\n",
                StandardCharsets.UTF_8);

        Assert.assertEquals(scannerArguments(projectDir, Map.of("sonarProjectPropertiesPath", PROPERTIES_PATH)),
                expectedArguments("-Dsonar.ballerina.sarifReportPath=" + REPORT,
                        "-Dproject.settings=" + PROPERTIES_PATH, "-Dsonar.projectVersion=2.3.0"));
    }

    @Test
    public void testScannerArgumentsWithoutBallerinaToml() throws IOException {
        Assert.assertEquals(scannerArguments(projectDir(), Map.of()),
                expectedArguments("-Dsonar.ballerina.sarifReportPath=" + REPORT));
    }

    @Test
    public void testScannerArgumentsWithoutPackageVersion() throws IOException {
        Path projectDir = projectDir();
        Files.writeString(projectDir.resolve("Ballerina.toml"), "[package]\norg = \"myorg\"\nname = \"orders\"\n",
                StandardCharsets.UTF_8);

        Assert.assertEquals(scannerArguments(projectDir, Map.of()),
                expectedArguments("-Dsonar.ballerina.sarifReportPath=" + REPORT));
    }

    @Test
    public void testScannerArgumentsKeepSourcesOfDefaultPropertiesFile() throws IOException {
        Path projectDir = projectDir();
        Files.writeString(projectDir.resolve("sonar-project.properties"), "sonar.sources=main.bal,modules\n",
                StandardCharsets.UTF_8);

        assertSourcesNotSet(scannerArguments(projectDir, Map.of()));
    }

    @Test
    public void testScannerArgumentsKeepSourcesOfGivenPropertiesFile() throws IOException {
        Path projectDir = projectDir();
        Files.createDirectories(projectDir.resolve("conf dir"));
        Files.writeString(projectDir.resolve(PROPERTIES_PATH), "sonar.sources = modules\n", StandardCharsets.UTF_8);

        assertSourcesNotSet(scannerArguments(projectDir, Map.of("sonarProjectPropertiesPath", PROPERTIES_PATH)));
    }

    @Test
    public void testScannerArgumentsKeepSourcesOfScannerJsonParams() throws IOException {
        SonarPlatformPlugin plugin = new SonarPlatformPlugin("sonar-scanner", false, projectDir(),
                Map.of("SONAR_SCANNER_JSON_PARAMS", "{\"sonar.sources\": \"modules\"}"));
        plugin.init(context(false, Map.of()));

        assertSourcesNotSet(plugin.scannerArguments(REPORT, SonarPlatformPlugin.ReportTarget.BALLERINA_SENSOR));
    }

    private static void assertSourcesNotSet(List<String> arguments) {
        Assert.assertTrue(arguments.stream().noneMatch(argument -> argument.startsWith("-Dsonar.sources=")
                || argument.startsWith("-Dsonar.inclusions=")), arguments.toString());
        Assert.assertTrue(arguments.contains("-Dsonar.tests=."), arguments.toString());
    }

    @Test
    public void testScannerArgumentsKeepConfiguredInclusions() throws IOException {
        Path projectDir = projectDir();
        Files.writeString(projectDir.resolve("sonar-project.properties"), "sonar.inclusions=**/*.bal,**/*.sql\n",
                StandardCharsets.UTF_8);

        List<String> arguments = scannerArguments(projectDir, Map.of());
        Assert.assertTrue(arguments.contains("-Dsonar.sources=."), arguments.toString());
        Assert.assertTrue(arguments.stream().noneMatch(argument -> argument.startsWith("-Dsonar.inclusions=")),
                arguments.toString());
    }

    @Test
    public void testScannerArgumentsAddExclusionsOfPropertiesFile() throws IOException {
        Path projectDir = projectDir();
        Files.writeString(projectDir.resolve("sonar-project.properties"),
                "sonar.exclusions=utils.bal,generated/**\nsonar.test.exclusions=tests/data/**\n",
                StandardCharsets.UTF_8);

        List<String> arguments = scannerArguments(projectDir, Map.of());
        Assert.assertTrue(arguments.contains(EXCLUSIONS + ",utils.bal,generated/**"), arguments.toString());
        Assert.assertTrue(arguments.contains("-Dsonar.test.exclusions=" + NON_BALLERINA_FILES + ",tests/data/**"),
                arguments.toString());
    }

    @Test
    public void testScannerArgumentsPreferExclusionsOfScannerJsonParams() throws IOException {
        Path projectDir = projectDir();
        Files.writeString(projectDir.resolve("sonar-project.properties"), "sonar.exclusions=utils.bal\n",
                StandardCharsets.UTF_8);
        SonarPlatformPlugin plugin = new SonarPlatformPlugin("sonar-scanner", false, projectDir,
                Map.of("SONAR_SCANNER_JSON_PARAMS", "{\"sonar.exclusions\": \"generated/**\"}"));
        plugin.init(context(false, Map.of()));

        List<String> arguments = plugin.scannerArguments(REPORT, SonarPlatformPlugin.ReportTarget.BALLERINA_SENSOR);
        Assert.assertTrue(arguments.contains(EXCLUSIONS + ",generated/**"), arguments.toString());
    }

    @Test
    public void testExclusionsCmdWouldChangeArePassedAsJsonParams() throws IOException {
        for (String exclusion : List.of("\"generated,code/**\"", "%TEMP%/**")) {
            Path projectDir = projectDir();
            Files.writeString(projectDir.resolve("sonar-project.properties"),
                    "sonar.exclusions=" + exclusion + "\n", StandardCharsets.UTF_8);
            for (String variable : List.of("SONAR_SCANNER_JSON_PARAMS", "SONARQUBE_SCANNER_PARAMS")) {
                SonarPlatformPlugin plugin = new SonarPlatformPlugin("sonar-scanner", true, projectDir,
                        Map.of(variable, "{\"sonar.projectKey\": \"key\"}"));
                plugin.init(context(false, Map.of()));

                List<String> arguments =
                        plugin.scannerArguments(REPORT, SonarPlatformPlugin.ReportTarget.BALLERINA_SENSOR);
                Assert.assertTrue(arguments.stream().noneMatch(text -> text.startsWith("-Dsonar.exclusions=")),
                        arguments.toString());
                Assert.assertTrue(arguments.contains("-Dsonar.test.exclusions=" + NON_BALLERINA_FILES),
                        arguments.toString());
                JsonObject params = JsonParser.parseString(plugin.scannerJsonParams().orElseThrow()).getAsJsonObject();
                Assert.assertEquals(params.get("sonar.projectKey").getAsString(), "key");
                Assert.assertEquals("-Dsonar.exclusions=" + params.get("sonar.exclusions").getAsString(),
                        EXCLUSIONS + "," + exclusion);
                Assert.assertEquals(params.size(), 2);
            }
        }
    }

    @Test
    public void testExclusionsPassedAsArgumentsOnUnix() throws IOException {
        Path projectDir = projectDir();
        Files.writeString(projectDir.resolve("sonar-project.properties"),
                "sonar.exclusions=\"generated,code/**\"\n", StandardCharsets.UTF_8);

        Assert.assertTrue(scannerArguments(projectDir, Map.of())
                .contains(EXCLUSIONS + ",\"generated,code/**\""));
        SonarPlatformPlugin plugin = new SonarPlatformPlugin("sonar-scanner", false, projectDir, Map.of());
        plugin.init(context(false, Map.of()));
        Assert.assertTrue(plugin.scannerJsonParams().isEmpty());
    }

    private static List<String> expectedArguments(String... arguments) {
        List<String> expected = new ArrayList<>(List.of(EXCLUSIONS, "-Dsonar.sources=.",
                "-Dsonar.inclusions=**/*.bal", "-Dsonar.tests=.",
                "-Dsonar.test.inclusions=" + TEST_DIRECTORIES, "-Dsonar.test.exclusions=" + NON_BALLERINA_FILES));
        expected.addAll(List.of(arguments));
        return expected;
    }

    private static List<String> scannerArguments(Path projectDir, Map<String, String> platformArgs) {
        SonarPlatformPlugin plugin = new SonarPlatformPlugin("sonar-scanner", false, projectDir, Map.of());
        plugin.init(context(false, platformArgs));
        return plugin.scannerArguments(REPORT, SonarPlatformPlugin.ReportTarget.BALLERINA_SENSOR);
    }

    @Test
    public void testScannerArgumentsWithoutBallerinaPlugin() throws IOException {
        SonarPlatformPlugin plugin = new SonarPlatformPlugin("sonar-scanner", false, projectDir(), Map.of());
        plugin.init(context(false, Map.of()));

        Assert.assertEquals(plugin.scannerArguments(REPORT, SonarPlatformPlugin.ReportTarget.SARIF_IMPORT),
                expectedArguments("-Dsonar.sarifReportPaths=" + REPORT));
    }

    @Test
    public void testUseSarifHandoffSkipsServerCheck() throws IOException {
        SonarPlatformPlugin plugin = new SonarPlatformPlugin("sonar-scanner", false, projectDir(),
                serverEnvironment(BALLERINA_SERVER));
        plugin.init(context(false, Map.of("useSarifHandoff", "true")));

        CapturedStreams streams = capture(() -> Assert.assertEquals(plugin.reportTarget(System.err),
                SonarPlatformPlugin.ReportTarget.SARIF_IMPORT));
        Assert.assertEquals(streams.err(), "");
        Assert.assertTrue(servers.get(0).requests().isEmpty());
    }

    @Test
    public void testBallerinaPluginUsedWhenUseSarifHandoffIsFalse() throws IOException {
        SonarPlatformPlugin plugin = new SonarPlatformPlugin("sonar-scanner", false, projectDir(),
                serverEnvironment(BALLERINA_SERVER));
        plugin.init(context(false, Map.of("useSarifHandoff", "false")));

        CapturedStreams streams = capture(() -> Assert.assertEquals(plugin.reportTarget(System.err),
                SonarPlatformPlugin.ReportTarget.BALLERINA_SENSOR));
        Assert.assertEquals(streams.err(), "");
    }

    @Test
    public void testFallbackToSarifImportWarns() throws IOException {
        SonarPlatformPlugin plugin = new SonarPlatformPlugin("sonar-scanner", false, projectDir(),
                serverEnvironment(SERVER_WITHOUT_BALLERINA));
        plugin.init(context(false, Map.of()));

        CapturedStreams streams = capture(() -> Assert.assertEquals(plugin.reportTarget(System.err),
                SonarPlatformPlugin.ReportTarget.SARIF_IMPORT));
        Assert.assertTrue(streams.err().startsWith("WARNING: "), streams.err());
        Assert.assertTrue(streams.err().contains("useSarifHandoff = true"), streams.err());
    }

    @Test
    public void testLegacyBallerinaPluginFallsBackToSarifImport() throws IOException {
        SonarPlatformPlugin plugin = new SonarPlatformPlugin("sonar-scanner", false, projectDir(),
                serverEnvironment(LEGACY_BALLERINA_SERVER));
        plugin.init(context(false, Map.of()));

        CapturedStreams streams = capture(() -> Assert.assertEquals(plugin.reportTarget(System.err),
                SonarPlatformPlugin.ReportTarget.SARIF_IMPORT_BESIDE_LEGACY_SENSOR));
        Assert.assertTrue(streams.err().contains("Upgrade the plugin on the server to 0.5.0"), streams.err());
        Assert.assertEquals(servers.get(0).requests(), List.of(SonarServer.PLUGINS_API));
    }

    @Test
    public void testReadsSarifReportFromVersion050() {
        Assert.assertFalse(SonarServer.readsSarifReport("0.4.0"));
        Assert.assertFalse(SonarServer.readsSarifReport("0.4.1-SNAPSHOT"));
        Assert.assertFalse(SonarServer.readsSarifReport("0.4.10 (build 2)"));
        Assert.assertFalse(SonarServer.readsSarifReport("0.3.9 (build 1)"));
        Assert.assertFalse(SonarServer.readsSarifReport("0.4"));
        Assert.assertTrue(SonarServer.readsSarifReport("0.5.0"));
        Assert.assertTrue(SonarServer.readsSarifReport("0.5.0-SNAPSHOT"));
        Assert.assertTrue(SonarServer.readsSarifReport("0.5.1 (build 2)"));
        Assert.assertTrue(SonarServer.readsSarifReport("0.5"));
        Assert.assertTrue(SonarServer.readsSarifReport("0.10.0"));
        Assert.assertTrue(SonarServer.readsSarifReport("1.0.0"));
    }

    @Test
    public void testUnreadablePluginVersionFallsBack() throws IOException {
        String err = uncheckedReportTarget(serverEnvironment(plugins("ballerina", "dev")));
        Assert.assertTrue(err.contains("without a version that can be read: 'dev'"), err);
    }

    @Test
    public void testUnauthorizedServerCheckFallsBack() throws IOException {
        String err = uncheckedReportTarget(Map.of("SONAR_HOST_URL", statusServer(401, "").url()));
        Assert.assertTrue(err.contains("HTTP 401"), err);
    }

    @Test
    public void testForbiddenServerCheckFallsBack() throws IOException {
        String err = uncheckedReportTarget(Map.of("SONAR_HOST_URL", statusServer(403, "").url(),
                "SONAR_TOKEN", "project-analysis-token"));
        Assert.assertTrue(err.contains("HTTP 403"), err);
        Assert.assertTrue(err.contains("not allowed to list the plugins"), err);
    }

    @Test
    public void testServerErrorFallsBackAfterRetry() throws IOException {
        FakeSonarServer server = statusServer(500, "");
        String err = uncheckedReportTarget(Map.of("SONAR_HOST_URL", server.url()));
        Assert.assertTrue(err.contains("HTTP 500"), err);
        Assert.assertEquals(server.requests().size(), 2);
    }

    @Test
    public void testServerErrorRetriedOnce() throws IOException {
        FakeSonarServer server = FakeSonarServer.start(BALLERINA_SERVER, 503, 200);
        servers.add(server);
        SonarPlatformPlugin plugin = new SonarPlatformPlugin("sonar-scanner", false, projectDir(),
                Map.of("SONAR_HOST_URL", server.url()));
        plugin.init(context(false, Map.of()));

        CapturedStreams streams = capture(() -> Assert.assertEquals(plugin.reportTarget(System.err),
                SonarPlatformPlugin.ReportTarget.BALLERINA_SENSOR));
        Assert.assertEquals(streams.err(), "");
        Assert.assertEquals(server.requests().size(), 2);
    }

    @Test
    public void testUnexpectedServerResponseFallsBack() throws IOException {
        String err = uncheckedReportTarget(Map.of("SONAR_HOST_URL", statusServer(200, "<html></html>").url()));
        Assert.assertTrue(err.contains("not a list of plugins"), err);
    }

    @Test
    public void testUnreachableServerFallsBack() throws IOException {
        FakeSonarServer server = statusServer(200, BALLERINA_SERVER);
        String url = server.url();
        server.close();

        String err = uncheckedReportTarget(Map.of("SONAR_HOST_URL", url));
        Assert.assertTrue(err.contains("the request to " + url + SonarServer.PLUGINS_API + " failed"), err);
    }

    @Test
    public void testRedirectIsNotFollowedWithToken() throws IOException {
        FakeSonarServer target = server(BALLERINA_SERVER);
        FakeSonarServer server = FakeSonarServer.start(302, "",
                Map.of("Location", target.url() + SonarServer.PLUGINS_API));
        servers.add(server);

        String err = uncheckedReportTarget(Map.of("SONAR_HOST_URL", server.url(), "SONAR_TOKEN", "secret"));
        Assert.assertTrue(err.contains("redirected to " + target.url()), err);
        Assert.assertTrue(target.requests().isEmpty());
    }

    @Test
    public void testHostUrlWithoutSchemeFailsWithExplanation() throws IOException {
        SonarPlatformPlugin plugin = new SonarPlatformPlugin("sonar-scanner", false, projectDir(),
                Map.of("SONAR_HOST_URL", "localhost:9000"));
        plugin.init(context(false, Map.of()));

        IllegalStateException exception = Assert.expectThrows(IllegalStateException.class,
                () -> plugin.reportTarget(System.err));
        Assert.assertEquals(exception.getMessage(), "sonar.host.url localhost:9000 must start with http:// or "
                + "https://");
    }

    private String uncheckedReportTarget(Map<String, String> environment) throws IOException {
        SonarPlatformPlugin plugin = new SonarPlatformPlugin("sonar-scanner", false, projectDir(), environment);
        plugin.init(context(false, Map.of()));

        CapturedStreams streams = capture(() -> Assert.assertEquals(plugin.reportTarget(System.err),
                SonarPlatformPlugin.ReportTarget.SARIF_IMPORT_BESIDE_LEGACY_SENSOR));
        Assert.assertTrue(streams.err().startsWith("WARNING: unable to check whether the SonarQube server at "),
                streams.err());
        Assert.assertTrue(streams.err().contains("useSarifHandoff = true"), streams.err());
        Assert.assertTrue(streams.err().contains("closes its open Ballerina issues"), streams.err());
        return streams.err();
    }

    private FakeSonarServer statusServer(int status, String body) throws IOException {
        FakeSonarServer server = FakeSonarServer.start(status, body);
        servers.add(server);
        return server;
    }

    private static void assertEmpty(Path dir) throws IOException {
        try (Stream<Path> entries = Files.list(dir)) {
            Assert.assertEquals(entries.toList(), List.of(), "Left in " + dir);
        }
    }

    @Test
    public void testSarifImportKeepsReportsOfOtherTools() throws IOException {
        Path projectDir = projectDir();
        Files.writeString(projectDir.resolve("sonar-project.properties"),
                "sonar.sarifReportPaths=build/semgrep.sarif\n", StandardCharsets.UTF_8);
        SonarPlatformPlugin plugin = new SonarPlatformPlugin("sonar-scanner", false, projectDir, Map.of());
        plugin.init(context(false, Map.of()));

        Assert.assertEquals(plugin.scannerArguments(REPORT, SonarPlatformPlugin.ReportTarget.SARIF_IMPORT),
                expectedArguments("-Dsonar.sarifReportPaths=build/semgrep.sarif," + REPORT));
    }

    @Test
    public void testSarifImportOverridesConfiguredSensorReport() throws IOException {
        Path projectDir = projectDir();
        Files.writeString(projectDir.resolve("sonar-project.properties"),
                "sonar.ballerina.sarifReportPath=build/stale.sarif\n", StandardCharsets.UTF_8);
        SonarPlatformPlugin plugin = new SonarPlatformPlugin("sonar-scanner", false, projectDir, Map.of());
        plugin.init(context(false, Map.of()));

        Assert.assertEquals(plugin.scannerArguments(REPORT, SonarPlatformPlugin.ReportTarget.SARIF_IMPORT),
                expectedArguments("-Dsonar.ballerina.sarifReportPath=" + REPORT,
                        "-Dsonar.sarifReportPaths=" + REPORT));
    }

    @Test
    public void testSarifImportQuotesReportPathWithComma() throws IOException {
        Path projectDir = projectDir();
        Files.writeString(projectDir.resolve("sonar-project.properties"),
                "sonar.sarifReportPaths=build/semgrep.sarif\n", StandardCharsets.UTF_8);
        SonarPlatformPlugin plugin = new SonarPlatformPlugin("sonar-scanner", false, projectDir, Map.of());
        plugin.init(context(false, Map.of()));
        Path report = Path.of("scan,cache", "report.sarif");

        Assert.assertEquals(plugin.scannerArguments(report, SonarPlatformPlugin.ReportTarget.SARIF_IMPORT),
                expectedArguments("-Dsonar.sarifReportPaths=build/semgrep.sarif,\"" + report + "\""));
    }

    @Test
    public void testCsvField() {
        Assert.assertEquals(SonarPlatformPlugin.csvField("/tmp/report.sarif"), "/tmp/report.sarif");
        Assert.assertEquals(SonarPlatformPlugin.csvField("/tmp/a,b/report.sarif"), "\"/tmp/a,b/report.sarif\"");
        Assert.assertEquals(SonarPlatformPlugin.csvField("/tmp/a\"b/r.sarif"), "\"/tmp/a\"\"b/r.sarif\"");
    }

    @Test
    public void testSarifImportKeepsReportsOfScannerInstallation() throws IOException {
        Path bin = scannerInstallation("sonar.sarifReportPaths=build/semgrep.sarif\n", true);
        SonarPlatformPlugin plugin = new SonarPlatformPlugin("sonar-scanner", false, projectDir(),
                Map.of("PATH", bin.toString()));
        plugin.init(context(false, Map.of()));

        Assert.assertEquals(plugin.scannerArguments(REPORT, SonarPlatformPlugin.ReportTarget.SARIF_IMPORT),
                expectedArguments("-Dsonar.sarifReportPaths=build/semgrep.sarif," + REPORT));
    }

    @Test
    public void testSarifImportPrefersReportsOfPropertiesFile() throws IOException {
        Path bin = scannerInstallation("sonar.sarifReportPaths=build/installation.sarif\n", true);
        Path projectDir = projectDir();
        Files.writeString(projectDir.resolve("sonar-project.properties"),
                "sonar.sarifReportPaths=build/project.sarif\n", StandardCharsets.UTF_8);
        SonarPlatformPlugin plugin = new SonarPlatformPlugin("sonar-scanner", false, projectDir,
                Map.of("PATH", bin.toString()));
        plugin.init(context(false, Map.of()));

        Assert.assertEquals(plugin.scannerArguments(REPORT, SonarPlatformPlugin.ReportTarget.SARIF_IMPORT),
                expectedArguments("-Dsonar.sarifReportPaths=build/project.sarif," + REPORT));
    }

    @Test
    public void testNonExecutableScannerOnPathIsSkipped() throws IOException {
        if (SystemUtils.IS_OS_WINDOWS) {
            throw new SkipException("Windows has no executable permission");
        }
        Path first = scannerInstallation("sonar.host.url=https://first.example.com\n", false);
        Path second = scannerInstallation("sonar.host.url=https://second.example.com\n", true);
        SonarPlatformPlugin plugin = new SonarPlatformPlugin("sonar-scanner", false, projectDir(),
                Map.of("PATH", first + File.pathSeparator + second));
        plugin.init(context(false, Map.of()));

        Assert.assertEquals(plugin.hostUrl(), "https://second.example.com");
    }

    @Test
    public void testHostUrlAndTokenFromScannerJsonParams() throws IOException {
        Path projectDir = projectDir();
        Files.writeString(projectDir.resolve("sonar-project.properties"),
                "sonar.host.url=https://file.example.com\nsonar.token=file\n", StandardCharsets.UTF_8);
        SonarPlatformPlugin plugin = new SonarPlatformPlugin("sonar-scanner", false, projectDir, Map.of(
                "SONAR_SCANNER_JSON_PARAMS",
                "{\"sonar.host.url\":\"https://json.example.com\",\"sonar.token\":\"json\"}",
                "SONARQUBE_SCANNER_PARAMS", "{\"sonar.host.url\":\"https://legacy.example.com\"}"));
        plugin.init(context(false, Map.of()));

        Assert.assertEquals(plugin.hostUrl(), "https://json.example.com");
        Assert.assertEquals(plugin.token().orElseThrow(), "json");

        SonarPlatformPlugin direct = new SonarPlatformPlugin("sonar-scanner", false, projectDir, Map.of(
                "SONAR_HOST_URL", "https://env.example.com",
                "SONARQUBE_SCANNER_PARAMS",
                "{\"sonar.host.url\":\"https://legacy.example.com\",\"sonar.token\":\"l\"}"));
        direct.init(context(false, Map.of()));
        Assert.assertEquals(direct.hostUrl(), "https://env.example.com");
        Assert.assertEquals(direct.token().orElseThrow(), "l");
    }

    @Test
    public void testHostUrlAndTokenResolvePlaceholders() throws IOException {
        Path projectDir = projectDir();
        Files.writeString(projectDir.resolve("sonar-project.properties"),
                "sonar.host.url=https://${env.SONAR_ENDPOINT}/${sonar.context}\nsonar.context=sonar\n"
                        + "sonar.token=${sonar.token}\n", StandardCharsets.UTF_8);
        SonarPlatformPlugin plugin = new SonarPlatformPlugin("sonar-scanner", false, projectDir,
                Map.of("SONAR_ENDPOINT", "ci.example.com"));
        plugin.init(context(false, Map.of()));

        Assert.assertEquals(plugin.hostUrl(), "https://ci.example.com/sonar");
        Assert.assertTrue(plugin.token().isEmpty());
    }

    @Test
    public void testHostUrlAndTokenFromScannerInstallation() throws IOException {
        Path bin = scannerInstallation("sonar.host.url=https://scanner.example.com\nsonar.token=scanner\n", true);
        Path projectDir = projectDir();
        SonarPlatformPlugin plugin = new SonarPlatformPlugin("sonar-scanner", false, projectDir,
                Map.of("Path", bin.toString()));
        plugin.init(context(false, Map.of()));

        Assert.assertEquals(plugin.hostUrl(), "https://scanner.example.com");
        Assert.assertEquals(plugin.token().orElseThrow(), "scanner");

        Files.writeString(projectDir.resolve("sonar-project.properties"),
                "sonar.host.url=https://project.example.com\n", StandardCharsets.UTF_8);
        Assert.assertEquals(plugin.hostUrl(), "https://project.example.com");
    }

    @Test(expectedExceptions = IllegalStateException.class,
            expectedExceptionsMessageRegExp = "useSarifHandoff .* must be true or false, not yes")
    public void testInvalidUseSarifHandoff() throws IOException {
        SonarPlatformPlugin plugin = new SonarPlatformPlugin("sonar-scanner", false, projectDir(), Map.of());
        plugin.init(context(false, Map.of("useSarifHandoff", "yes")));

        plugin.reportTarget(System.err);
    }

    @Test
    public void testOnScanWithUseSarifHandoffHandsReportToSonar() throws IOException {
        Workspace workspace = workspace();
        SonarPlatformPlugin plugin = workspace.plugin(0, serverEnvironment(BALLERINA_SERVER));
        plugin.init(context(false, Map.of("useSarifHandoff", "true")));
        plugin.onScan(List.of());

        Path report = workspace.report("-Dsonar.sarifReportPaths=");
        Assert.assertEquals(workspace.arguments(), expectedArguments("-Dsonar.sarifReportPaths=" + report));
        Assert.assertTrue(servers.get(0).requests().isEmpty());
        workspace.assertLeftNothing();
    }

    @Test
    public void testHostUrlAndTokenDefaults() throws IOException {
        SonarPlatformPlugin plugin = new SonarPlatformPlugin("sonar-scanner", false, projectDir(), Map.of());
        plugin.init(context(false, Map.of()));

        Assert.assertEquals(plugin.hostUrl(), "http://localhost:9000");
        Assert.assertTrue(plugin.token().isEmpty());
    }

    @Test
    public void testHostUrlAndTokenFromPropertiesFile() throws IOException {
        Path projectDir = projectDir();
        Files.writeString(projectDir.resolve("sonar-project.properties"),
                "sonar.host.url=https://sonar.example.com/\nsonar.login=legacy\n", StandardCharsets.UTF_8);
        SonarPlatformPlugin plugin = new SonarPlatformPlugin("sonar-scanner", false, projectDir, Map.of());
        plugin.init(context(false, Map.of()));

        Assert.assertEquals(plugin.hostUrl(), "https://sonar.example.com");
        Assert.assertEquals(plugin.token().orElseThrow(), "legacy");
    }

    @Test
    public void testHostUrlAndTokenPreferEnvironmentAndIgnorePlatformArgs() throws IOException {
        Path projectDir = projectDir();
        Files.writeString(projectDir.resolve("sonar-project.properties"),
                "sonar.host.url=https://file.example.com\nsonar.token=file\n", StandardCharsets.UTF_8);
        SonarPlatformPlugin plugin = new SonarPlatformPlugin("sonar-scanner", false, projectDir,
                Map.of("SONAR_HOST_URL", "https://env.example.com", "SONAR_TOKEN", "env"));
        plugin.init(context(false, Map.of("sonar.host.url", "https://args.example.com", "sonar.token", "args")));

        Assert.assertEquals(plugin.hostUrl(), "https://env.example.com");
        Assert.assertEquals(plugin.token().orElseThrow(), "env");
    }

    // Returns the bin directory of a SonarScanner installation whose conf/sonar-scanner.properties has the given text
    private Path scannerInstallation(String properties, boolean executable) throws IOException {
        Path scannerHome = projectDir();
        Path bin = Files.createDirectories(scannerHome.resolve("bin"));
        Path scanner = Files.writeString(bin.resolve("sonar-scanner"), "", StandardCharsets.UTF_8);
        if (executable && !SystemUtils.IS_OS_WINDOWS) {
            Files.setPosixFilePermissions(scanner, PosixFilePermissions.fromString("rwx------"));
        }
        Path conf = Files.createDirectories(scannerHome.resolve("conf"));
        Files.writeString(conf.resolve("sonar-scanner.properties"), properties, StandardCharsets.UTF_8);
        return bin;
    }

    private static String plugins(String key, String version) {
        return "{\"plugins\":[{\"key\":\"" + key + "\",\"name\":\"" + key + "\",\"version\":\"" + version
                + "\"}]}";
    }

    private FakeSonarServer server(String plugins) throws IOException {
        FakeSonarServer server = FakeSonarServer.start(200, plugins);
        servers.add(server);
        return server;
    }

    private Map<String, String> serverEnvironment(String plugins) throws IOException {
        return Map.of("SONAR_HOST_URL", server(plugins).url());
    }

    private Path projectDir() throws IOException {
        Path projectDir = Files.createTempDirectory("sonar platform plugin");
        tempDirs.add(projectDir);
        return projectDir;
    }

    private static void writeBallerinaToml(Path projectDir, String version) throws IOException {
        Files.writeString(projectDir.resolve("Ballerina.toml"), "[package]\norg = \"myorg\"\nname = \"orders\"\n"
                + "version = \"" + version + "\"\n", StandardCharsets.UTF_8);
    }

    private static CapturedStreams capture(Runnable runnable) {
        PrintStream systemOut = System.out;
        PrintStream systemErr = System.err;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
            System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
            runnable.run();
        } finally {
            System.setOut(systemOut);
            System.setErr(systemErr);
        }
        return new CapturedStreams(out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    /**
     * The text written to the standard output and standard error streams.
     *
     * @param out the text written to standard output
     * @param err the text written to standard error
     */
    private record CapturedStreams(String out, String err) {
    }

    private Workspace workspace() throws IOException {
        if (SystemUtils.IS_OS_WINDOWS) {
            throw new SkipException("The fake scanner is a shell script");
        }
        Path root = Files.createTempDirectory("sonar platform plugin");
        tempDirs.add(root);
        return new Workspace(root, Files.createDirectories(root.resolve("project with spaces")),
                root.resolve("arguments.txt"), Files.createDirectories(root.resolve("temp dir")),
                Files.createDirectories(root.resolve("handed off")));
    }

    /**
     * A project directory and a fake scanner that records its arguments, all in paths with spaces. The scanner copies
     * the reports it is given, since the plugin deletes them once the scanner ends.
     *
     * @param root          the temporary directory that holds the others
     * @param projectDir    the directory of the project
     * @param argumentsFile the file the fake scanner writes its arguments to, one per line
     * @param tempDir       the directory the plugin saves its reports in
     * @param handedOffDir  the directory the fake scanner copies the reports to
     */
    private record Workspace(Path root, Path projectDir, Path argumentsFile, Path tempDir, Path handedOffDir) {

        List<String> arguments() throws IOException {
            return Files.readAllLines(argumentsFile, StandardCharsets.UTF_8);
        }

        Path report(String prefix) throws IOException {
            String argument = arguments().stream().filter(text -> text.startsWith(prefix)).findFirst()
                    .orElseThrow(() -> new AssertionError("No argument starts with " + prefix));
            Path report = Path.of(argument.substring(prefix.length()));
            Assert.assertEquals(report.getFileName().toString(), Constants.HANDOFF_FILE);
            Assert.assertEquals(report.getParent().getParent(), tempDir.toAbsolutePath());
            return report;
        }

        Path handedOff(Path report) {
            return handedOffDir.resolve(report.getFileName());
        }

        void assertLeftNothing(String... projectFiles) throws IOException {
            try (Stream<Path> entries = Files.list(projectDir)) {
                Assert.assertEquals(entries.map(path -> projectDir.relativize(path).toString()).sorted().toList(),
                        Stream.of(projectFiles).sorted().toList());
            }
            assertEmpty(tempDir);
        }

        Path scannerDir() {
            return root.resolve("scanner bin");
        }

        Path scanner() {
            return scannerDir().resolve("sonar-scanner");
        }

        SonarPlatformPlugin plugin(int scannerExitCode) throws IOException {
            return plugin(scannerExitCode, Map.of());
        }

        SonarPlatformPlugin plugin(int scannerExitCode, Map<String, String> environment) throws IOException {
            Files.createDirectories(scannerDir());
            Path scanner = scanner();
            Files.writeString(scanner, "#!/bin/sh\n"
                    + "for arg in \"$@\"; do printf '%s\\n' \"$arg\"; done > '" + argumentsFile + "'\n"
                    + "for arg in \"$@\"; do case \"$arg\" in -D*" + Constants.HANDOFF_FILE + "|-D*"
                    + Constants.EMPTY_LEGACY_REPORT_FILE + ") cp \"${arg#*=}\" '" + handedOffDir + "';; esac; "
                    + "done\n"
                    + "echo 'scanner stdout'\n"
                    + "echo 'scanner stderr' >&2\n"
                    + "exit " + scannerExitCode + "\n", StandardCharsets.UTF_8);
            Files.setPosixFilePermissions(scanner, PosixFilePermissions.fromString("rwx------"));
            return new SonarPlatformPlugin(scanner.toString(), false, projectDir, environment, tempDir);
        }
    }

    private static PlatformPluginContext context(boolean initiatedByPlatform, Map<String, String> platformArgs) {
        return new PlatformPluginContext() {
            @Override
            public Map<String, String> platformArgs() {
                return platformArgs;
            }

            @Override
            public boolean initiatedByPlatform() {
                return initiatedByPlatform;
            }
        };
    }
}
