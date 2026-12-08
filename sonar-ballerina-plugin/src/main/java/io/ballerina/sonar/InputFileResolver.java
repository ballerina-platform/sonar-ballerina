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

import org.slf4j.Logger;
import org.sonar.api.batch.fs.FilePredicates;
import org.sonar.api.batch.fs.FileSystem;
import org.sonar.api.batch.fs.InputFile;

import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.FileSystemNotFoundException;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Finds the Ballerina files that a report names, and counts the results that are skipped, so that each kind of
 * problem is logged once instead of failing the analysis.
 *
 * @since 0.4.1
 */
final class InputFileResolver {
    private final FileSystem fileSystem;
    private final String languageKey;
    private final Path baseDir;
    private final Map<Path, Optional<InputFile>> inputFiles = new HashMap<>();
    private final Map<Path, Integer> unmatchedFiles = new LinkedHashMap<>();
    private final Map<String, Integer> skippedResults = new LinkedHashMap<>();
    private int issuesMovedToLine;

    InputFileResolver(FileSystem fileSystem, String languageKey) {
        this.fileSystem = fileSystem;
        this.languageKey = languageKey;
        this.baseDir = fileSystem.baseDir().toPath().toAbsolutePath().normalize();
    }

    /**
     * Finds the file of a SARIF artifact location: an absolute {@code file:} URI, a URI relative to a base in the
     * run's {@code originalUriBaseIds}, or a URI relative to the base directory of the analysis.
     *
     * @param uri       the {@code uri} of the artifact location
     * @param uriBaseId the {@code uriBaseId} of the artifact location, or null
     * @param baseIds   the run's {@code originalUriBaseIds}
     * @return the file, or empty when the analysis has no such Ballerina file
     */
    Optional<InputFile> resolveSarif(String uri, String uriBaseId, Map<String, URI> baseIds) {
        Path path;
        try {
            if (uri.regionMatches(true, 0, "file:", 0, "file:".length())) {
                path = Path.of(URI.create(uri));
            } else {
                URI base = uriBaseId == null ? null : baseIds.get(uriBaseId);
                // A base ID that the run does not map, such as %SRCROOT% from another tool, means the base directory
                Path root = base == null ? baseDir : Path.of(base);
                path = root.resolve(decode(uri));
            }
        } catch (IllegalArgumentException | FileSystemNotFoundException ex) {
            skip("its file URI is not a valid path");
            return Optional.empty();
        }
        return resolve(path);
    }

    /**
     * Finds a file by its absolute path, as the legacy results file gives it.
     *
     * @param absolutePath the absolute path of the file
     * @return the file, or empty when the analysis has no such Ballerina file
     */
    Optional<InputFile> resolveAbsolute(String absolutePath) {
        try {
            return resolve(Path.of(absolutePath));
        } catch (InvalidPathException ex) {
            skip("its file path is not a valid path");
            return Optional.empty();
        }
    }

    private Optional<InputFile> resolve(Path path) {
        Path normalized = path.toAbsolutePath().normalize();
        Optional<InputFile> inputFile = inputFiles.computeIfAbsent(normalized, this::find);
        if (inputFile.isEmpty()) {
            unmatchedFiles.merge(normalized, 1, Integer::sum);
        }
        return inputFile;
    }

    private Optional<InputFile> find(Path path) {
        FilePredicates predicates = fileSystem.predicates();
        // A relative path does not depend on how the base directory is written, such as the case of a drive letter
        String location = path.startsWith(baseDir) ? toSlashes(baseDir.relativize(path)) : null;
        return Optional.ofNullable(fileSystem.inputFile(predicates.and(location != null
                ? predicates.hasRelativePath(location) : predicates.hasAbsolutePath(path.toString()),
                predicates.hasLanguage(languageKey))));
    }

    private static String toSlashes(Path path) {
        List<String> segments = new ArrayList<>();
        path.forEach(segment -> segments.add(segment.toString()));
        return String.join("/", segments);
    }

    // bal scan writes paths as they are, so only a URI with a percent escape, as the platform plugin writes, is decoded
    private static String decode(String uri) {
        if (uri.indexOf('%') < 0) {
            return uri;
        }
        try {
            String path = new URI(uri).getPath();
            return path == null ? uri : path;
        } catch (URISyntaxException ex) {
            return uri;
        }
    }

    /**
     * Counts a result that is skipped, by the kind of problem it has.
     *
     * @param problem the problem, such as "it has no rule ID"
     */
    void skip(String problem) {
        skippedResults.merge(problem, 1, Integer::sum);
    }

    /**
     * Logs one warning for each file that is not part of the analysis, and for each kind of skipped result.
     *
     * @param logger the logger
     */
    void logSkipped(Logger logger) {
        unmatchedFiles.forEach((path, count) -> logger.warn("Skipped {} Ballerina {} in {}, which is not a Ballerina "
                + "file of this analysis; check sonar.sources and sonar.exclusions", count, plural(count), path));
        skippedResults.forEach((problem, count) -> logger.warn("Skipped {} Ballerina {} of the report: {}", count,
                plural(count), problem));
        if (issuesMovedToLine > 0) {
            logger.warn("Reported {} Ballerina {} on their first line, as their range is not in their file",
                    issuesMovedToLine, plural(issuesMovedToLine));
        }
    }

    /**
     * Counts an issue whose range is invalid, which is reported on its first line instead.
     */
    void movedToLine() {
        issuesMovedToLine++;
    }

    private static String plural(int count) {
        return count == 1 ? "issue" : "issues";
    }
}
