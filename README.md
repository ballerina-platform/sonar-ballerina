# Ballerina SonarQube Plugin

## Overview

SonarQube is an open-source code quality and security platform. It analyzes code for issues, tracks metrics, and integrates with CI/CD. This helps developers write cleaner, more secure code. [SonarQube plugins](https://docs.sonarsource.com/sonarqube/latest/extension-guide/developing-a-plugin/supporting-new-languages/) allow developers to extend SonarQube analysis  support for  new languages.The sonar-ballerina plugin extends SonarQube to analyze Ballerina code. It leverages the Ballerina static code analysis tool to identify issues and report them to SonarQube.

## Prerequisites

1. [Ballerina](https://ballerina.io/downloads/) and the
   [Ballerina scan tool](https://central.ballerina.io/ballerina/tool_scan/latest), installed as shown below:

   | Ballerina | Scan tool |
   |---|---|
   | 2201.12.x (Swan Lake Update 12) | 1.0.0 |
   | 2201.13.2 (Swan Lake Update 13) or later | 1.1.0 |

2. A self-managed [SonarQube](https://www.sonarsource.com/products/sonarqube/downloads/) server with Sonar Plugin API
   13.4 or later: SonarQube Community 26.1 or later, or SonarQube Server 2026.1 or later. See
   [Supported SonarQube versions](#supported-sonarqube-versions).

3. [SonarScanner CLI](https://docs.sonarsource.com/sonarqube-community-build/analyzing-source-code/scanners/sonarscanner/)
   7.2 or later. The latest version is recommended.

4. A JDK 21 installation to build the plugins from source, and a Java version supported by your SonarQube release to
   run the server

Both `bal` and `sonar-scanner` must be on the `PATH`.

### Supported SonarQube versions

The plugin is built against Sonar Plugin API 13.4 and tested on SonarQube Community 26.11.

| SonarQube | Supported versions |
|---|---|
| SonarQube Community (formerly Community Build) | 26.1 or later |
| SonarQube Server: Developer, Enterprise and Data Center editions | 2026.1 or later |
| SonarQube Cloud | Not supported, since it does not accept third-party plugins |

The plugin is installed the same way on every supported edition.

## Installing the scan tool

Pull the scan tool from Ballerina Central, and check that it is listed:

```bash
bal tool pull scan
bal tool list
```

The latest version that supports your Ballerina distribution is installed. To move an earlier installation to it, run
`bal tool update scan`. See the
[scan tool guide](https://ballerina.io/learn/scan-tool/) for its other options, such as `--list-rules`,
`--include-rules` and `--exclude-rules`.

## Installing SonarScanner CLI

1. Download the SonarScanner CLI archive for your OS from the
   [SonarScanner CLI page](https://docs.sonarsource.com/sonarqube-community-build/analyzing-source-code/scanners/sonarscanner/),
   and extract it.
2. Add its `bin` directory to the `PATH`, so that `bal scan` can run `sonar-scanner` (`sonar-scanner.bat` on Windows).
3. Check the installation:

   ```bash
   sonar-scanner -v
   ```

The archives for each OS bundle a Java runtime, so the scanner needs no separate Java installation. The server URL,
project key and token are set per project, as shown in
[`sonar-project.properties`](#sonar-projectproperties) and [Analyzing a Ballerina project](#analyzing-a-ballerina-project).

## Installing the plugins

The repository builds two plugins:

| Plugin | Built at | Used by |
|---|---|---|
| `sonar-ballerina-plugin` | `sonar-ballerina-plugin/build/libs/sonar-ballerina-plugin-<version>.jar` | The SonarQube server. It defines the Ballerina language, rules and quality profile, and reports the issues found. |
| `sonar-platform-plugin` | `sonar-platform-plugin/build/libs/sonar-platform-plugin-<version>.jar` | The `bal scan` tool. It saves the issues found and runs `sonar-scanner` to upload them. |

Download both JARs from the assets of a [GitHub release](https://github.com/ballerina-platform/sonar-ballerina/releases), which also has a `.sha256` file for each JAR to check the download with `sha256sum -c sonar-ballerina-plugin-<version>.jar.sha256` (`shasum -a 256 -c` on macOS), or build them from source. The build fetches `io.ballerina.scan:scan-command` from GitHub Packages, so first export your GitHub user name as `packageUser` and a personal access token with the `read:packages` scope as `packagePAT`:

```bash
export packageUser=<github-user-name>
export packagePAT=<github-token>
./gradlew build
```

### Setting up the SonarQube server

1. Extract SonarQube. If your default Java is not a version the SonarQube release supports, set the `SONAR_JAVA_PATH`
   environment variable to the `java` executable of one that is.
2. Copy `sonar-ballerina-plugin-<version>.jar` to `<SONARQUBE_HOME>/extensions/plugins`.
3. Start the server with `<SONARQUBE_HOME>/bin/<OS>/sonar.sh start` (`StartSonar.bat` on Windows), or restart it if it
   is already running. The dashboard is at http://localhost:9000.
4. Create a project in the dashboard and note its project key.
5. Generate a token under **My Account > Security**, for use as `SONAR_TOKEN` below.

Once the plugin is loaded, the Ballerina rules are listed on the **Rules** page of the dashboard. Filter them by the
**Ballerina** language. On SonarQube Community 26.11, they look like this:

![Ballerina rules in SonarQube](docs/images/sonarqube-ballerina-rules.png)

### Setting up the platform plugin

Keep `sonar-platform-plugin-<version>.jar` where your Ballerina projects can refer to it, and register it in their
`Scan.toml` as shown below.

## Configuring a Ballerina project

A Ballerina project needs a `Scan.toml` and a `sonar-project.properties` file to report to SonarQube.

### `Scan.toml`

The scan tool reads `Scan.toml` from the project root. To keep it elsewhere, set its path in `Ballerina.toml`:

```toml
[scan]
configPath = "config/Scan.toml"
```

A `[scan]` table without `configPath` is an error, so leave the table out when `Scan.toml` is at the project root.

In `Scan.toml`, register the SonarQube platform plugin:

```toml
[[platform]]
name = "sonarqube"
path = "/path/to/sonar-platform-plugin-<version>.jar"
# Optional: the sonar-project.properties file to use instead of the one at the project root
sonarProjectPropertiesPath = "/path/to/sonar-project.properties"
# Optional: always report through Sonar's SARIF import, even when the server has the Ballerina plugin
useSarifHandoff = true
```

| Field | Required | Description |
|---|---|---|
| `name` | Yes | Must be `sonarqube`. |
| `path` | Yes | The path of `sonar-platform-plugin-<version>.jar`, as an absolute path, a path relative to the folder of the `Scan.toml` file, or a URL to download it from. When `configPath` is a URL, a relative path is resolved against the project root instead. |
| `sonarProjectPropertiesPath` | No | The path of the properties file, passed to `sonar-scanner` as `project.settings`. A relative path that names an existing file is resolved against the folder of the `Scan.toml` file, or against the project root when `configPath` is a URL. Any other relative path is passed unchanged, and `sonar-scanner` resolves it against the directory `bal scan` runs in. When it is not set, `sonar-scanner` reads `sonar-project.properties` from the directory `bal scan` runs in, so run it from the project root. |
| `useSarifHandoff` | No | `true` to hand the SARIF report of the issues to Sonar's built-in SARIF import (`sonar.sarifReportPaths`), which reports every issue as an external issue that the Ballerina quality profile does not apply to. Defaults to `false`: the issues go to the Ballerina plugin's sensor and are reported against the Ballerina rules, or, when the server does not have the plugin, as on SonarQube Cloud, or has version 0.4.0 or earlier, go to the SARIF import with a warning. When the server cannot be asked which plugins it has, for example because the token is not allowed to list them, the issues also go to the SARIF import with a warning, and `sonar-scanner` still runs. A connection error or an HTTP 5xx answer is retried once first. If the server does have the Ballerina plugin, such a run closes the open Ballerina issues, with their assignments and resolutions, and the next run that reaches the plugin opens them again as new issues. |

### `sonar-project.properties`

Tell `sonar-scanner` which SonarQube server and project to report to:

```properties
sonar.projectKey=my_ballerina_project
sonar.host.url=http://localhost:9000
sonar.projectName=My Ballerina Project
```

| Property | Required | Description |
|---|---|---|
| `sonar.projectKey` | Yes | The unique key of the project in SonarQube. If the project does not exist, the first analysis creates it, but only when the token's user has the Create Projects permission. |
| `sonar.token` | Yes, unless anonymous analysis is allowed | A token to authenticate with the server. Set the `SONAR_TOKEN` environment variable instead, so that the token is not committed. |
| `sonar.host.url` | No | The URL of the SonarQube server. Defaults to `http://localhost:9000`. It is looked up as `sonar-scanner` looks it up: the `SONAR_HOST_URL` environment variable, then the `SONAR_SCANNER_JSON_PARAMS` and `SONARQUBE_SCANNER_PARAMS` environment variables, then this file, then the `conf/sonar-scanner.properties` file of the `sonar-scanner` installation on the `PATH`. `${env.NAME}` and `${property}` placeholders are resolved. `bal scan` asks this server which version of the Ballerina plugin it has, through `/api/plugins/installed`, so set it in one of these places, not in `Scan.toml`. |
| `sonar.projectName` | No | The name shown in SonarQube. Defaults to the project key. |
| `sonar.sources` | No | The files and directories to analyze as source code, separated by commas. When it is not set here, in `SONAR_SCANNER_JSON_PARAMS` or `SONARQUBE_SCANNER_PARAMS`, or in the `conf/sonar-scanner.properties` file of the `sonar-scanner` installation, the platform plugin sets it to `.`, the whole project, and sets `sonar.inclusions` to `**/*.bal` unless it is set in one of these places, so that only Ballerina files are analyzed as source code. Issues in files outside it are skipped with a warning. |

When run through `bal scan`, the platform plugin sets these properties on the `sonar-scanner` command line, which
overrides any value set for them in `sonar-project.properties`:

| Property | Value |
|---|---|
| `sonar.exclusions` | Non-Ballerina files, such as `**/*.java`, `**/*.xml` and `**/*.py`, and the Ballerina test directories `tests/**` and `modules/*/tests/**`. Any exclusions you set for this property in `SONAR_SCANNER_JSON_PARAMS`, `sonar-project.properties` or the `sonar-scanner` installation's `conf/sonar-scanner.properties` are added after them. |
| `sonar.tests` | `.` |
| `sonar.test.inclusions` | `tests/**,modules/*/tests/**`, so that the Ballerina tests are indexed as test code, not as source code. |
| `sonar.test.exclusions` | The same non-Ballerina files as `sonar.exclusions`, with any exclusions you set for this property added after them. |
| `sonar.projectVersion` | The `version` of the `[package]` table in `Ballerina.toml`. It is not set when `Ballerina.toml` has no version. |
| `sonar.ballerina.sarifReportPath` | The path of the SARIF report of the issues found by `bal scan`, which the Ballerina plugin's sensor reads, when the server has the Ballerina plugin 1.0.0 or later, or one of its pre-releases, and `useSarifHandoff` is not `true`. |
| `analyzedResultsPath` | The path of an empty legacy report, when the server has Ballerina plugin 0.4.0 or earlier, or cannot be asked which plugins it has. An older sensor reads this instead of running `bal scan` itself, and the issues go to the SARIF import. |
| `sonar.sarifReportPaths` | The same SARIF report, which Sonar's built-in SARIF import reads, otherwise. Any reports already listed for this property, in `SONAR_SCANNER_JSON_PARAMS`, `sonar-project.properties` or the `sonar-scanner` installation's `conf/sonar-scanner.properties`, are kept, and this report is added after them. |

The issues are saved to `sonar-handoff.sarif` in a temporary directory, which is deleted once `sonar-scanner` ends,
whether it passes or fails, so nothing is left in the project.

## Analyzing a Ballerina project

Set the token generated in SonarQube as the `SONAR_TOKEN` environment variable, then run this command from the project
root:

```bash
bal scan --platforms=sonarqube
```

It analyzes the project, and runs `sonar-scanner` to upload the issues found. Run this command instead of running
`sonar-scanner` yourself: the Ballerina plugin's sensor does not run `bal scan`, so an analysis started by
`sonar-scanner` alone fails, as it has no Ballerina report to read.

Once the analysis is done, the issues appear in the project on the SonarQube server.

### Workspaces

With scan tool 1.1.0 or later, on Ballerina 2201.13.2 or later, a workspace reports to SonarQube as one project.
Declare the `sonarqube` entry in the workspace `Scan.toml`, put `sonar-project.properties` in the workspace root, and
run `bal scan --platforms=sonarqube` from the workspace root. `bal scan` scans every member, then runs `sonar-scanner`
once, with the issues of all the members in one SARIF report.

A workspace scan reports only to the platforms of the workspace `Scan.toml`. A `[[platform]]` entry in a member's own
`Scan.toml` is ignored, with a warning.

To report a member to its own SonarQube project, give it its own `Scan.toml` with the `sonarqube` entry and its own
`sonar-project.properties` with its own `sonar.projectKey`. Then run `bal scan --platforms=sonarqube` from the member's
directory. A member that uses the workspace `Scan.toml`, through `configPath` or by having none of its own, cannot report
on its own: that `sonarqube` entry is for the whole workspace, so `bal scan --platforms=sonarqube` fails there.

Scan tools 0.14.0 and earlier do not allow `[[platform]]` entries in a workspace `Scan.toml`. They run `sonar-scanner` once
for each member that declares the platform, so when run from the workspace root, each member's analysis replaces the
previous one in the same SonarQube project.

## Upgrading from 0.4.0

- Replace both JARs. A server with plugin 1.0.0 still reads the report of platform plugin 0.4.0. A server with plugin
  0.4.0 gets the issues of platform plugin 1.0.0 as external issues, with a warning to upgrade.
- Run `bal scan --platforms=sonarqube` instead of `sonar-scanner`: the server plugin no longer runs `bal scan`, so an
  analysis started by `sonar-scanner` alone fails.
- In a workspace, with scan tool 1.1.0, move the `sonarqube` entry to the workspace `Scan.toml`. See
  [Workspaces](#workspaces).
- `sonar.ballerina.ruleInfoUrl` is no longer read, and has no replacement that takes a URL. Remove it from
  `conf/sonar.properties`:
  - If the server can reach `https://api.central.ballerina.io`, directly or through a [proxy](#proxy), nothing else is
    needed.
  - Otherwise, copy a `rule-info.json` of schema version 1 to the server, and set `sonar.ballerina.ruleInfoFile` to its
    path. A file hosted for 0.4.0 is in the earlier SonarQube format, which is rejected, so replace it with the current
    [`rule-info.json`](https://github.com/ballerina-platform/static-code-analysis-tool/blob/main/scan-command/tool-scan/resources/rule-info.json)
    of the scan tool.

## Rule metadata

The plugin loads its rules, including the "Why is this an issue?", "How can I fix it?" and "More info" sections shown for each rule, from the platform-neutral `rule-info.json` of the Ballerina static code analysis tool. The file is maintained at [`scan-command/tool-scan/resources/rule-info.json`](https://github.com/ballerina-platform/static-code-analysis-tool/blob/main/scan-command/tool-scan/resources/rule-info.json) in the scan tool repository, and its format is documented in [Rule info](https://github.com/ballerina-platform/static-code-analysis-tool/blob/main/docs/static-code-analysis-tool/RuleInfo.md). The plugin derives the SonarQube metadata of each rule from its generic fields and its `sonar` extension.

When SonarQube loads the rules of the plugin, the plugin uses the first of these sources that is available:

1. The local file set by the `sonar.ballerina.ruleInfoFile` property in `conf/sonar.properties`, if set. The plugin then does not call Ballerina Central. Use it on a server without internet access: download `rule-info.json` on a machine that has access, copy it to the server, and set the property to its path.
2. The Ballerina Central rule-info API, which serves every Ballerina rule from a single host, at `https://api.central.ballerina.io/2.0/docs/scan/rule-info`, so that a corporate network needs to allow only `api.central.ballerina.io`. If the copy cached by the last fetch is unchanged, Central responds with HTTP 304 and the plugin uses the cached copy.
3. The copy cached at `~/.sonar-ballerina/rule-info-v1.json` by the last successful fetch, if it was fetched for the same distribution and scan tool versions.
4. The snapshot bundled from `sonar-ballerina-plugin/src/main/rule-info/rule-info.json`, with a warning that the rules may be outdated.

The `scope` of the `sonar` extension of a rule says where the rule is reported: `MAIN` only in source files, `TEST` only in the test files, and `ALL`, the default, in both. It does not apply when Sonar's SARIF import reports the issues.

A source that cannot be read or reached within the timeout, responds with a status other than HTTP 200 or a usable HTTP 304, is larger than 10 MiB, or does not contain valid rules is skipped with a warning. If none of the sources can be loaded, the SonarQube server fails to start.

SonarQube decides when to load the rules. SonarQube 26.11 loads them at server start only when its database is new, or when a plugin, the Ballerina plugin or any other, was added, removed or updated since the last start. Otherwise it keeps the rules already in its database, so a restart alone does not pick up new rules from Ballerina Central, an edited rule file, or a change to a `sonar.ballerina.*` property. When it skips them, `logs/web.log` has the line `No plugin change detected`. Upgrading the Ballerina plugin loads the rules again.

> [!NOTE]
> To use rules newer than the Ballerina Central rule-info API serves, set `sonar.ballerina.ruleInfoFile` to a `rule-info.json` of schema version 1, such as the one packed at `resources/rule-info.json` in the `ballerina/tool_scan` bala from version 1.0.0, or `scan-command/tool-scan/resources/rule-info.json` of the scan tool repository. Files of another schema version, or in the SonarQube format of earlier plugin versions, are rejected.

### Rule versions

The plugin asks Ballerina Central for every rule up to the distribution and scan tool versions set by these properties in `conf/sonar.properties`:

| Property | Default | Description |
|----------|---------|-------------|
| `sonar.ballerina.distribution` | `latest` | The Ballerina distribution, such as `2201.13.0`. |
| `sonar.ballerina.scanToolVersion` | `latest` | The version of the Ballerina scan tool, such as `1.1.0`. |

A SonarQube server analyzes projects on many versions, and drops the issues of a rule it does not know, so set these to the newest versions any project uses, or leave them at `latest`. The response includes deprecated and removed rules. They stay registered as deprecated, with a notice at the top of their description, so projects on earlier versions keep reporting them.

### Proxy

The plugin connects to Ballerina Central through the proxy set for the SonarQube server in `conf/sonar.properties`:

| Property | Description |
|----------|-------------|
| `https.proxyHost`, `https.proxyPort` | The HTTPS proxy, used when set. The port defaults to `443`. |
| `http.proxyHost`, `http.proxyPort` | The HTTP proxy, used when no HTTPS proxy is set. The port defaults to `80`. |
| `http.proxyUser`, `http.proxyPassword` | The credentials sent to the proxy only. |

When none of these are set, the JVM's default proxy settings apply. Java disables Basic authentication for HTTPS tunneling through a proxy by default. To allow it, add `-Djdk.http.auth.tunneling.disabledSchemes=` to `sonar.web.javaAdditionalOpts` in `conf/sonar.properties`. If the proxy inspects TLS traffic, add its CA certificate to the truststore of the Java runtime of the SonarQube server.

### Bundled snapshot

To refresh the bundled snapshot from the scan tool repository, run `./gradlew :sonar-ballerina-plugin:updateRuleInfoSnapshot`, and review the diff before committing it.

## Contribute to Ballerina

As an open-source project, Ballerina welcomes contributions from the community.

For more information, go to the [contribution guidelines](https://github.com/ballerina-platform/ballerina-lang/blob/master/CONTRIBUTING.md).

## Code of conduct

All the contributors are encouraged to read the [Ballerina Code of Conduct](https://ballerina.io/code-of-conduct).

## Useful links

* Chat live with us via our [Discord server](https://discord.gg/ballerinalang).
* Post all technical questions on Stack Overflow with the [#ballerina](https://stackoverflow.com/questions/tagged/ballerina) tag.
