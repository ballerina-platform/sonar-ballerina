# Changelog

All notable changes to the SonarQube Ballerina plugins are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html). The section of a version is published as the notes of its GitHub release, and of its pre-releases.

## [1.0.0] - 2026-12-23

Works with scan tool 1.0.0 on Ballerina 2201.12.x, and scan tool 1.1.0 on Ballerina 2201.13.2 or later. See [Upgrading from 0.4.0](https://github.com/ballerina-platform/sonar-ballerina#upgrading-from-040).

### Breaking changes

- `sonar.ballerina.ruleInfoUrl` is removed, and so is the fallback to the scan tool repository. The rules are loaded from Ballerina Central at `https://api.central.ballerina.io`. To migrate, remove the property from `conf/sonar.properties`. If the server cannot reach that host, set the new `sonar.ballerina.ruleInfoFile` to the path of a local [`rule-info.json`](https://github.com/ballerina-platform/static-code-analysis-tool/blob/main/scan-command/tool-scan/resources/rule-info.json) of schema version 1. Files in the format of 0.4.0 are rejected. ([#35](https://github.com/ballerina-platform/sonar-ballerina/pull/35))
- The server plugin no longer runs `bal scan`, so an analysis started by `sonar-scanner` alone fails. Run `bal scan --platforms=sonarqube` instead. ([#37](https://github.com/ballerina-platform/sonar-ballerina/pull/37))
- The platform plugin no longer saves `ballerina-static-code-analysis-results.json` in the project. It hands the issues over in a temporary SARIF report, which is deleted once `sonar-scanner` ends. ([#37](https://github.com/ballerina-platform/sonar-ballerina/pull/37), [#42](https://github.com/ballerina-platform/sonar-ballerina/issues/42))

### Added

- 21 rules: `ballerina/crypto:4` to `ballerina/crypto:9`, `ballerina/http:5` to `ballerina/http:18` and `ballerinax/mysql:1`. ([#50](https://github.com/ballerina-platform/sonar-ballerina/pull/50))
- Reporting to a server without the Ballerina plugin, as external issues through Sonar's SARIF import. `useSarifHandoff = true` in `Scan.toml` always reports this way. ([#37](https://github.com/ballerina-platform/sonar-ballerina/pull/37))
- The sensor reads SARIF 2.1 reports, such as those of `bal scan --report=sarif`, given by `sonar.ballerina.sarifReportPath`. ([#37](https://github.com/ballerina-platform/sonar-ballerina/pull/37))
- `sonar.ballerina.distribution` and `sonar.ballerina.scanToolVersion`, which select the rules to load, and support for the proxy set in `conf/sonar.properties`. ([#35](https://github.com/ballerina-platform/sonar-ballerina/pull/35))
- With scan tool 1.1.0, a workspace reports as one SonarQube project.
- Each GitHub release has both JARs and their SHA-256 files. ([#47](https://github.com/ballerina-platform/sonar-ballerina/pull/47))

### Changed

- Each issue shows its own message and a hint on how to fix it, instead of the text of its rule. ([#44](https://github.com/ballerina-platform/sonar-ballerina/issues/44))
- `sonar.sources` defaults to the whole project, with only Ballerina files included. ([#49](https://github.com/ballerina-platform/sonar-ballerina/issues/49))
- Deprecated and removed rules stay registered as deprecated, so that projects on earlier versions keep reporting them. ([#35](https://github.com/ballerina-platform/sonar-ballerina/pull/35))

### Fixed

- A rule with the scope `MAIN` is no longer reported in test files, and one with the scope `TEST` only there. ([#55](https://github.com/ballerina-platform/sonar-ballerina/issues/55))
- On Windows, a missing `sonar-scanner` fails with a message that it must be on the `PATH`, instead of `exit code 1`. ([#54](https://github.com/ballerina-platform/sonar-ballerina/issues/54))
- `sonar.exclusions` and `sonar.test.exclusions` set by the user are added to the platform plugin's own exclusions, instead of being replaced by them. ([#25](https://github.com/ballerina-platform/sonar-ballerina/issues/25))
