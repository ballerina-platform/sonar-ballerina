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

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import io.ballerina.scan.Issue;
import io.ballerina.scan.PlatformPluginContext;
import io.ballerina.scan.StaticCodeAnalysisPlatformPlugin;
import io.ballerina.toml.api.Toml;
import io.ballerina.toml.semantic.ast.TomlStringValueNode;
import io.ballerina.toml.semantic.ast.TomlValueNode;
import org.apache.commons.lang3.SystemUtils;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static io.ballerina.sonar.Constants.EMPTY_LEGACY_REPORT_FILE;
import static io.ballerina.sonar.Constants.HANDOFF_FILE;
import static io.ballerina.sonar.Constants.LEGACY_REPORT_PATH;
import static io.ballerina.sonar.Constants.PLATFORM_NAME;
import static io.ballerina.sonar.Constants.SARIF_REPORT_PATH;
import static io.ballerina.sonar.Constants.SONAR_SARIF_REPORT_PATHS;

/**
 * Represents the implementation of the {@link StaticCodeAnalysisPlatformPlugin} for reporting issues to SonarQube.
 * It saves the issues as a SARIF report and runs SonarScanner on it. When the server has the Ballerina plugin, the
 * report goes to its sensor, which reports the issues against the Ballerina rules; otherwise, as on SonarQube Cloud or
 * with a Ballerina plugin older than 0.5.0, Sonar's built-in SARIF import reports them as external issues, with a
 * warning. Setting {@code useSarifHandoff = true}
 * in the {@code [[platform]]} table of Scan.toml always hands the report to Sonar's SARIF import, without asking the
 * server. The report is saved in a temporary directory, which is deleted once SonarScanner ends, so the project is
 * left as it was.
 *
 * @since 0.1.0
 */
public class SonarPlatformPlugin implements StaticCodeAnalysisPlatformPlugin {
    private static final String SCANNER = "sonar-scanner";
    private static final String PROJECT_VERSION = "sonar.projectVersion";
    private static final String PROPERTIES_PATH_ARG = "sonarProjectPropertiesPath";
    static final String USE_SARIF_HANDOFF_ARG = "useSarifHandoff";
    private static final String DEFAULT_PROPERTIES_FILE = "sonar-project.properties";
    private static final String SOURCES = "sonar.sources";
    private static final Duration STOP_TIMEOUT = Duration.ofSeconds(10);
    private static final String INCLUSIONS = "sonar.inclusions";
    private static final String EXCLUSIONS = "sonar.exclusions";
    private static final String TEST_EXCLUSIONS = "sonar.test.exclusions";
    private static final String HOST_URL = "sonar.host.url";
    private static final String TOKEN = "sonar.token";
    private static final String LEGACY_TOKEN = "sonar.login";
    private static final String HOST_URL_ENV = "SONAR_HOST_URL";
    private static final String TOKEN_ENV = "SONAR_TOKEN";
    private static final String JSON_PARAMS_ENV = "SONAR_SCANNER_JSON_PARAMS";
    private static final String LEGACY_JSON_PARAMS_ENV = "SONARQUBE_SCANNER_PARAMS";
    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([^}]+)}");
    private static final String ENV_PLACEHOLDER_PREFIX = "env.";
    private static final String DEFAULT_HOST_URL = "http://localhost:9000";
    private static final String PATH_ENV = "PATH";
    private static final String PATH_EXTENSIONS_ENV = "PATHEXT";
    private static final String NO_CURRENT_DIRECTORY_ENV = "NoDefaultCurrentDirectoryInExePath";
    private static final String DEFAULT_PATH_EXTENSIONS = ".COM;.EXE;.BAT;.CMD";
    private static final Path SCANNER_PROPERTIES_FILE = Path.of("conf", "sonar-scanner.properties");
    private static final Pattern PLAIN_COMMAND_NAME = Pattern.compile("[A-Za-z0-9._-]+");
    private static final String NON_BALLERINA_FILES = String.join(",", "**/*.java", "**/*.xml", "**/*.yaml",
            "**/*.go", "**/*.kt", "**/*.js", "**/*.html", "**/*.YAML", "**/*.rb", "**/*.scala", "**/*.py");
    private static final String TEST_DIRECTORIES = String.join(",", "tests/**", "modules/*/tests/**");
    private static final String HANDOFF_DIRECTORY_PREFIX = "ballerina-sonar-handoff-";

    private final String scanner;
    private final boolean windows;
    private final Path projectDir;
    private final SonarServer sonarServer;
    private final Map<String, String> environment;
    private final Path tempDir;
    private PlatformPluginContext platformPluginContext;

    public SonarPlatformPlugin() {
        this(SCANNER, SystemUtils.IS_OS_WINDOWS, Path.of(System.getProperty("user.dir")), System.getenv());
    }

    SonarPlatformPlugin(String scanner, boolean windows, Path projectDir, Map<String, String> environment) {
        this(scanner, windows, projectDir, environment, Path.of(System.getProperty("java.io.tmpdir")));
    }

    SonarPlatformPlugin(String scanner, boolean windows, Path projectDir, Map<String, String> environment,
                        Path tempDir) {
        this.scanner = scanner;
        this.windows = windows;
        this.projectDir = projectDir;
        this.sonarServer = new SonarServer();
        this.environment = Map.copyOf(environment);
        this.tempDir = tempDir;
    }

    @Override
    public String platform() {
        return PLATFORM_NAME;
    }

    @Override
    public void init(PlatformPluginContext platformPluginContext) {
        this.platformPluginContext = platformPluginContext;
    }

    @Override
    public void onScan(List<Issue> issues) {
        // Only the sensor of sonar-ballerina-plugin before 0.5.0 runs bal scan, and it cannot read this report; the
        // scanner is not run, since that sensor would run bal scan again
        PrintStream log = System.err;
        if (platformPluginContext.initiatedByPlatform()) {
            log.println("WARNING: the issues are not reported to SonarQube, as this scan was started by "
                    + "another platform. The sensor of sonar-ballerina-plugin before 0.5.0 cannot read the report of "
                    + "this platform plugin, so upgrade the plugin on the server to 0.5.0 or later, and run "
                    + "bal scan --platforms=sonarqube instead of sonar-scanner.");
            return;
        }
        ReportTarget target = reportTarget(log);
        Path handoffDir = createHandoffDirectory();
        try {
            if (windows && target != ReportTarget.BALLERINA_SENSOR && handoffDir.toString().indexOf(',') >= 0) {
                throw new IllegalStateException("Unable to pass the SARIF report to SonarScanner from the temporary "
                        + "directory " + handoffDir + ", as its path has a comma. Set the TMP and TEMP environment "
                        + "variables to a directory whose path has no comma.");
            }
            Path report = saveReport(issues, handoffDir);
            if (target == ReportTarget.SARIF_IMPORT_BESIDE_LEGACY_SENSOR) {
                saveEmptyLegacyReport(emptyLegacyReport(report));
            }
            ProcessBuilder processBuilder = new ProcessBuilder(command(windows, scanner,
                    scannerArguments(report, target)))
                    .directory(projectDir.toFile())
                    .redirectErrorStream(true)
                    .redirectInput(ProcessBuilder.Redirect.INHERIT);
            scannerJsonParams().ifPresent(json -> processBuilder.environment().put(JSON_PARAMS_ENV, json));
            runScanner(processBuilder, log);
        } finally {
            deleteHandoffDirectory(handoffDir, log);
        }
    }

    /**
     * Where the SARIF report goes.
     */
    enum ReportTarget {
        /** The sensor of the Ballerina plugin, 0.5.0 or later. */
        BALLERINA_SENSOR,
        /** Sonar's SARIF import. */
        SARIF_IMPORT,
        /** Sonar's SARIF import, beside an older Ballerina sensor that is given an empty legacy report. */
        SARIF_IMPORT_BESIDE_LEGACY_SENSOR
    }

    /**
     * Returns where the report goes. With {@code useSarifHandoff = true}, it goes to Sonar's SARIF import without
     * asking the server; otherwise it goes there, with a warning, only when the server does not have the Ballerina
     * plugin, or has one older than 0.5.0, whose sensor cannot read the report. When the server cannot be asked, it
     * goes there too, with a warning, beside an empty legacy report, which every server accepts; SonarScanner then
     * reports a server it cannot reach or a token it cannot use.
     *
     * @param log the stream to write the warning to
     * @return where the report goes
     * @throws IllegalStateException when {@code sonar.host.url} is not a valid http or https URL
     */
    ReportTarget reportTarget(PrintStream log) {
        if (useSarifHandoff()) {
            return ReportTarget.SARIF_IMPORT;
        }
        String hostUrl = hostUrl();
        SonarServer.PluginCheck check = sonarServer.ballerinaPlugin(hostUrl, token());
        if (check instanceof SonarServer.PluginCheck.Unknown unknown) {
            log.println("WARNING: unable to check whether the SonarQube server at " + hostUrl + " has the "
                    + "Ballerina plugin: " + unknown.reason() + ". Sonar's SARIF import reports the Ballerina issues "
                    + "as external issues, which the Ballerina quality profile does not apply to. If the server has "
                    + "the Ballerina plugin, SonarQube closes its open Ballerina issues, with their assignments and "
                    + "resolutions, and opens them again as new issues on the next run that reaches the plugin. Set "
                    + USE_SARIF_HANDOFF_ARG + " = true in the [[platform]] table of Scan.toml to use the SARIF "
                    + "import without this check.");
            return ReportTarget.SARIF_IMPORT_BESIDE_LEGACY_SENSOR;
        }
        if (!(check instanceof SonarServer.PluginCheck.Installed installed)) {
            log.println("WARNING: " + hostUrl + " does not have the Ballerina plugin, so Sonar's SARIF import "
                    + "reports the Ballerina issues as external issues, which the Ballerina quality profile does not "
                    + "apply to. Install the plugin, or set " + USE_SARIF_HANDOFF_ARG + " = true in the [[platform]] "
                    + "table of Scan.toml to use the SARIF import deliberately.");
            return ReportTarget.SARIF_IMPORT;
        }
        if (SonarServer.readsSarifReport(installed.version())) {
            return ReportTarget.BALLERINA_SENSOR;
        }
        log.println("WARNING: " + hostUrl + " has Ballerina plugin " + installed.version() + ", which cannot read "
                + "the report of this platform plugin, so Sonar's SARIF import reports the Ballerina issues as "
                + "external issues, which the Ballerina quality profile does not apply to. Upgrade the plugin on the "
                + "server to 0.5.0 or later.");
        return ReportTarget.SARIF_IMPORT_BESIDE_LEGACY_SENSOR;
    }

    private boolean useSarifHandoff() {
        String value = platformPluginContext.platformArgs().get(USE_SARIF_HANDOFF_ARG);
        if (value == null || value.isBlank()) {
            return false;
        }
        return switch (value.trim().toLowerCase(Locale.ROOT)) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalStateException(USE_SARIF_HANDOFF_ARG + " in the [[platform]] table of "
                    + "Scan.toml must be true or false, not " + value);
        };
    }

    /**
     * Builds the arguments of the scanner. As {@code -D} arguments, they override any value in the properties file.
     * The package version in {@code Ballerina.toml} becomes {@code sonar.projectVersion}. The Ballerina test
     * directories are indexed as test code, and left out of the main code, since a file cannot be both. The Ballerina
     * files of the whole project are the main code, unless the user has set {@code sonar.sources}, or
     * {@code sonar.inclusions} to choose other files. The exclusions the user has set are added to the default ones.
     *
     * @param report the SARIF report of the issues found
     * @param target where the report goes
     * @return the arguments of the scanner
     */
    List<String> scannerArguments(Path report, ReportTarget target) {
        List<String> scannerArguments = new ArrayList<>();
        addExclusions(scannerArguments, EXCLUSIONS);
        if (configured(SOURCES).isEmpty()) {
            scannerArguments.add("-D" + SOURCES + "=.");
            if (configured(INCLUSIONS).isEmpty()) {
                scannerArguments.add("-D" + INCLUSIONS + "=**/*.bal");
            }
        }
        scannerArguments.add("-Dsonar.tests=.");
        scannerArguments.add("-Dsonar.test.inclusions=" + TEST_DIRECTORIES);
        addExclusions(scannerArguments, TEST_EXCLUSIONS);
        if (target == ReportTarget.BALLERINA_SENSOR) {
            scannerArguments.add("-D" + SARIF_REPORT_PATH + "=" + report);
        } else {
            if (configured(SARIF_REPORT_PATH).isPresent()) {
                scannerArguments.add("-D" + SARIF_REPORT_PATH + "=" + report);
            }
            String otherReports = configured(SONAR_SARIF_REPORT_PATHS).orElse("").trim();
            String reportField = csvField(report.toString());
            scannerArguments.add("-D" + SONAR_SARIF_REPORT_PATHS + "="
                    + (otherReports.isEmpty() ? reportField : otherReports + "," + reportField));
        }
        // Without a report, the older sensor runs bal scan itself, which ends in this plugin and fails the analysis
        if (target == ReportTarget.SARIF_IMPORT_BESIDE_LEGACY_SENSOR) {
            scannerArguments.add("-D" + LEGACY_REPORT_PATH + "=" + emptyLegacyReport(report));
        }
        String sonarProjectPropertiesPath = platformPluginContext.platformArgs().get(PROPERTIES_PATH_ARG);
        if (sonarProjectPropertiesPath != null) {
            scannerArguments.add("-Dproject.settings=" + sonarProjectPropertiesPath);
        }
        packageVersion().ifPresent(version -> scannerArguments.add("-D" + PROJECT_VERSION + "=" + version));
        return scannerArguments;
    }

    private void addExclusions(List<String> scannerArguments, String property) {
        String exclusions = exclusions(property);
        if (!changedByCmd(exclusions)) {
            scannerArguments.add("-D" + property + "=" + exclusions);
        }
    }

    private String exclusions(String property) {
        String defaults = EXCLUSIONS.equals(property)
                ? NON_BALLERINA_FILES + "," + TEST_DIRECTORIES : NON_BALLERINA_FILES;
        return configured(property).map(value -> defaults + "," + value.trim()).orElse(defaults);
    }

    // cmd cannot take a double quote in a quoted argument, and expands %NAME% in one
    private boolean changedByCmd(String value) {
        return windows && (value.indexOf('"') >= 0 || value.indexOf('%') >= 0);
    }

    /**
     * Returns the {@code SONAR_SCANNER_JSON_PARAMS} to run the scanner with, when there are exclusions that
     * {@code cmd} would change on the command line. They are added to the parameters already set, which SonarScanner
     * reads from {@code SONARQUBE_SCANNER_PARAMS} only when {@code SONAR_SCANNER_JSON_PARAMS} is not set.
     */
    Optional<String> scannerJsonParams() {
        List<String> properties = Stream.of(EXCLUSIONS, TEST_EXCLUSIONS)
                .filter(property -> changedByCmd(exclusions(property)))
                .toList();
        if (properties.isEmpty()) {
            return Optional.empty();
        }
        String json = Stream.of(JSON_PARAMS_ENV, LEGACY_JSON_PARAMS_ENV)
                .map(environment::get)
                .filter(value -> value != null && !value.isBlank())
                .findFirst()
                .orElse("{}");
        JsonObject params;
        try {
            params = JsonParser.parseString(json).getAsJsonObject();
        } catch (JsonParseException | IllegalStateException ex) {
            // SonarScanner reports a value that is not a JSON object when it starts
            return Optional.empty();
        }
        properties.forEach(property -> params.addProperty(property, exclusions(property)));
        return Optional.of(params.toString());
    }

    static String csvField(String value) {
        if (value.indexOf(',') < 0 && value.indexOf('"') < 0 && value.indexOf('\n') < 0 && value.indexOf('\r') < 0) {
            return value;
        }
        return "\"" + value.replace("\"", "\"\"") + "\"";
    }

    /**
     * Runs the scanner and copies its output to the given stream. Standard output of {@code bal scan} holds only
     * the scan results, so the scanner must not write to it.
     */
    private void runScanner(ProcessBuilder processBuilder, PrintStream log) {
        // cmd.exe always starts, and exits with code 1 when it cannot find the scanner
        if (windows && scannerExecutable().isEmpty()) {
            throw new IllegalStateException("Unable to run " + scanner + ", which must be on the PATH: no such "
                    + "command was found");
        }
        Process process;
        try {
            process = processBuilder.start();
        } catch (IOException ex) {
            throw new RuntimeException("Unable to run " + scanner + ", which must be on the PATH: " + ex.getMessage(),
                    ex);
        }
        try (InputStream scannerOutput = process.getInputStream()) {
            scannerOutput.transferTo(log);
            log.flush();
            int exitCode = process.waitFor();
            if (exitCode != 0) {
                throw new IllegalStateException(scanner + " failed with exit code " + exitCode
                        + "; see its output above for the cause");
            }
        } catch (IOException ex) {
            stopScanner(process);
            throw new RuntimeException(ex);
        } catch (InterruptedException ex) {
            stopScanner(process);
            Thread.currentThread().interrupt();
            throw new RuntimeException(ex);
        }
    }

    static void stopScanner(Process process) {
        List<ProcessHandle> processes = new ArrayList<>(process.descendants().toList());
        processes.add(process.toHandle());
        processes.forEach(ProcessHandle::destroy);
        boolean interrupted = Thread.interrupted();
        try {
            for (ProcessHandle handle : processes) {
                try {
                    handle.onExit().get(STOP_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                } catch (TimeoutException | ExecutionException ex) {
                    handle.destroyForcibly();
                } catch (InterruptedException ex) {
                    interrupted = true;
                    handle.destroyForcibly();
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Builds the command that runs the scanner with the given arguments, without a shell on Unix, so that each
     * argument reaches the scanner as is.
     *
     * <p>On Windows, the scanner is a batch file, which only {@code cmd} can run, and {@code cmd} finds it on the
     * {@code PATH} through {@code PATHEXT}. {@code cmd /s /c} runs the text inside the outer quotes as one command
     * line, so each argument is quoted to keep spaces and the characters {@code cmd} treats specially.
     *
     * @param windows   whether the command runs on Windows
     * @param scanner   the scanner executable
     * @param arguments the arguments of the scanner
     * @return the command
     */
    static List<String> command(boolean windows, String scanner, List<String> arguments) {
        List<String> command = new ArrayList<>();
        if (!windows) {
            command.add(scanner);
            command.addAll(arguments);
            return command;
        }
        String scannerForCmd = PLAIN_COMMAND_NAME.matcher(scanner).matches() ? scanner : quoteForCmd(scanner);
        StringBuilder commandLine = new StringBuilder("\"").append(scannerForCmd);
        arguments.forEach(argument -> commandLine.append(' ').append(quoteForCmd(argument)));
        commandLine.append('"');
        command.add("cmd.exe");
        command.add("/d");
        command.add("/s");
        command.add("/c");
        command.add(commandLine.toString());
        return command;
    }

    private static String quoteForCmd(String argument) {
        if (argument.indexOf('"') >= 0) {
            throw new IllegalArgumentException("Unable to pass an argument with a double quote to the scanner: "
                    + argument);
        }
        // A backslash before the closing quote would escape it, so trailing backslashes are doubled
        int end = argument.length();
        while (end > 0 && argument.charAt(end - 1) == '\\') {
            end--;
        }
        return "\"" + argument + argument.substring(end) + "\"";
    }

    private Optional<String> packageVersion() {
        Path ballerinaToml = projectDir.resolve("Ballerina.toml");
        if (!Files.isRegularFile(ballerinaToml)) {
            return Optional.empty();
        }
        Optional<TomlValueNode> version;
        try {
            version = Toml.read(ballerinaToml).get("package.version");
        } catch (IOException | RuntimeException ex) {
            return Optional.empty();
        }
        return version.filter(TomlStringValueNode.class::isInstance)
                .map(node -> ((TomlStringValueNode) node).getValue().trim())
                .filter(value -> !value.isEmpty());
    }

    /**
     * Returns the URL of the server, looked up only where SonarScanner looks for it, so that the server asked is the
     * one SonarScanner reports to: see {@link #configured(String)}, below the {@code SONAR_HOST_URL} environment
     * variable, or else the URL SonarScanner defaults to. The platform arguments are not read, since SonarScanner
     * does not get them.
     */
    String hostUrl() {
        String hostUrl = setting(HOST_URL, HOST_URL_ENV).orElse(DEFAULT_HOST_URL);
        return hostUrl.endsWith("/") ? hostUrl.substring(0, hostUrl.length() - 1) : hostUrl;
    }

    Optional<String> token() {
        return setting(TOKEN, TOKEN_ENV).or(() -> setting(LEGACY_TOKEN, null));
    }

    // A direct environment variable, such as SONAR_HOST_URL, overrides the JSON parameters, as in SonarScanner
    private Optional<String> setting(String property, String environmentVariable) {
        Optional<String> value = Optional.ofNullable(environmentVariable == null
                        ? null : environment.get(environmentVariable))
                .filter(text -> !text.isBlank())
                .or(() -> configured(property));
        return value.map(text -> resolvePlaceholders(text, new HashSet<>(Set.of(property))).trim())
                .filter(text -> !text.isEmpty());
    }

    /**
     * Returns a property as SonarScanner layers its sources, before the command line: the
     * {@code SONAR_SCANNER_JSON_PARAMS} environment variable, the deprecated {@code SONARQUBE_SCANNER_PARAMS}, the
     * properties file and the {@code conf/sonar-scanner.properties} file of the SonarScanner installation. Placeholders
     * are left as they are.
     */
    private Optional<String> configured(String property) {
        return Stream.of(JSON_PARAMS_ENV, LEGACY_JSON_PARAMS_ENV)
                .map(name -> jsonParams(name).getProperty(property))
                .filter(value -> value != null && !value.isBlank())
                .findFirst()
                .or(() -> Stream.of(projectProperties(), scannerProperties())
                        .map(properties -> properties.getProperty(property))
                        .filter(value -> value != null && !value.isBlank())
                        .findFirst());
    }

    /**
     * Resolves {@code ${env.NAME}} to an environment variable and {@code ${property}} to another property, as
     * SonarScanner does; one that is not set, or that refers back to itself, becomes empty.
     */
    private String resolvePlaceholders(String value, Set<String> resolving) {
        Matcher matcher = PLACEHOLDER.matcher(value);
        StringBuilder resolved = new StringBuilder();
        while (matcher.find()) {
            String key = matcher.group(1);
            String replacement;
            if (key.startsWith(ENV_PLACEHOLDER_PREFIX)) {
                replacement = environment.getOrDefault(key.substring(ENV_PLACEHOLDER_PREFIX.length()), "");
            } else if (resolving.add(key)) {
                replacement = configured(key).map(text -> resolvePlaceholders(text, resolving)).orElse("");
                resolving.remove(key);
            } else {
                replacement = "";
            }
            matcher.appendReplacement(resolved, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(resolved);
        return resolved.toString();
    }

    // A value that is not a JSON object of strings is ignored here; SonarScanner reports it when it starts
    private Properties jsonParams(String environmentVariable) {
        Properties properties = new Properties();
        String json = environment.get(environmentVariable);
        if (json == null || json.isBlank()) {
            return properties;
        }
        try {
            JsonElement parsed = JsonParser.parseString(json);
            if (parsed.isJsonObject()) {
                parsed.getAsJsonObject().entrySet().stream()
                        .filter(entry -> entry.getValue().isJsonPrimitive())
                        .forEach(entry -> properties.setProperty(entry.getKey(), entry.getValue().getAsString()));
            }
        } catch (JsonParseException ex) {
            return properties;
        }
        return properties;
    }

    /**
     * Reads the properties file that SonarScanner reads: {@code project.settings}, which SonarScanner resolves against
     * the directory it runs in, or else {@code sonar-project.properties} there.
     */
    private Properties projectProperties() {
        String path = platformPluginContext.platformArgs().get(PROPERTIES_PATH_ARG);
        return loadProperties(projectDir.resolve(path != null ? path : DEFAULT_PROPERTIES_FILE));
    }

    /**
     * Reads the {@code conf/sonar-scanner.properties} file of the SonarScanner installation that runs: the one the
     * scanner command names, or else the first on the {@code PATH}, with links resolved.
     */
    private Properties scannerProperties() {
        return scannerExecutable()
                .map(Path::getParent)
                .map(Path::getParent)
                .map(home -> loadProperties(home.resolve(SCANNER_PROPERTIES_FILE)))
                .orElseGet(Properties::new);
    }

    Optional<Path> scannerExecutable() {
        Path scannerPath;
        try {
            scannerPath = Path.of(scanner);
        } catch (InvalidPathException ex) {
            return Optional.empty();
        }
        List<Path> candidates = new ArrayList<>();
        if (scannerPath.getParent() != null) {
            candidates.add(projectDir.resolve(scannerPath));
        } else {
            List<String> extensions = windows ? pathExtensions() : List.of("");
            if (windows && !environmentHasIgnoringCase(NO_CURRENT_DIRECTORY_ENV)) {
                extensions.forEach(extension -> candidates.add(projectDir.resolve(scanner + extension)));
            }
            for (String directory : environmentIgnoringCase(PATH_ENV).split(File.pathSeparator)) {
                String entry = windows ? directory.replace("\"", "") : directory;
                if (entry.isBlank()) {
                    continue;
                }
                try {
                    Path dir = projectDir.resolve(entry.trim());
                    extensions.forEach(extension -> candidates.add(dir.resolve(scanner + extension)));
                } catch (InvalidPathException ex) {
                    // A PATH entry that is not a path cannot hold the scanner
                }
            }
        }
        for (Path candidate : candidates) {
            // Unix skips a file that cannot be run, and runs the next one on the PATH
            if (Files.isRegularFile(candidate) && (windows || Files.isExecutable(candidate))) {
                try {
                    return Optional.of(candidate.toRealPath());
                } catch (IOException ex) {
                    return Optional.of(candidate);
                }
            }
        }
        return Optional.empty();
    }

    private List<String> pathExtensions() {
        String extensions = environmentIgnoringCase(PATH_EXTENSIONS_ENV);
        return Stream.of((extensions.isBlank() ? DEFAULT_PATH_EXTENSIONS : extensions).split(";"))
                .map(extension -> extension.trim().toLowerCase(Locale.ROOT))
                .filter(extension -> !extension.isEmpty())
                .toList();
    }

    // Windows names the variable Path, and the copied environment no longer ignores the case of names
    private String environmentIgnoringCase(String name) {
        return environment.entrySet().stream()
                .filter(entry -> entry.getKey().equalsIgnoreCase(name))
                .map(Map.Entry::getValue)
                .findFirst()
                .orElse("");
    }

    private boolean environmentHasIgnoringCase(String name) {
        return environment.keySet().stream().anyMatch(name::equalsIgnoreCase);
    }

    private static Properties loadProperties(Path propertiesFile) {
        Properties properties = new Properties();
        if (Files.isRegularFile(propertiesFile)) {
            try (Reader reader = Files.newBufferedReader(propertiesFile, StandardCharsets.UTF_8)) {
                properties.load(reader);
            } catch (IOException | IllegalArgumentException ex) {
                // An unreadable file is left to SonarScanner, which reports it
            }
        }
        return properties;
    }

    private static Path emptyLegacyReport(Path report) {
        return report.resolveSibling(EMPTY_LEGACY_REPORT_FILE);
    }

    private static void saveEmptyLegacyReport(Path destination) {
        try {
            Files.writeString(destination, "[]", StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new IllegalStateException("Unable to save the empty legacy report " + destination + ": "
                    + ex.getMessage(), ex);
        }
    }

    private Path saveReport(List<Issue> issues, Path handoffDir) {
        Path destination = handoffDir.resolve(HANDOFF_FILE);
        try {
            Files.writeString(destination, SarifWriter.write(SarifWriter.entries(issues), projectDir),
                    StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new IllegalStateException("Unable to save the SARIF report " + destination + ": "
                    + ex.getMessage(), ex);
        }
        return destination;
    }

    private Path createHandoffDirectory() {
        try {
            return Files.createTempDirectory(tempDir, HANDOFF_DIRECTORY_PREFIX).toAbsolutePath();
        } catch (IOException ex) {
            throw new IllegalStateException("Unable to create a temporary directory for the SARIF report in "
                    + tempDir + ": " + ex.getMessage(), ex);
        }
    }

    private static void deleteHandoffDirectory(Path handoffDir, PrintStream log) {
        try (Stream<Path> paths = Files.walk(handoffDir)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        } catch (IOException | UncheckedIOException ex) {
            log.println("WARNING: unable to delete the temporary directory " + handoffDir + ": " + ex.getMessage());
        }
    }
}
