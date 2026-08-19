package com.paicli.tool;

import java.nio.file.Path;
import java.util.List;

interface CodeSearchEngine {
    CodeSearchResult search(CodeSearchRequest request);

    /**
     * Tool responses use forward slashes as a stable path protocol on every host OS.
     * The returned value can still be passed back to {@code Path} APIs on Windows.
     */
    static String portablePath(Path path) {
        String separator = path.getFileSystem().getSeparator();
        return "/".equals(separator) ? path.toString() : path.toString().replace(separator, "/");
    }

    static String portablePath(String path, Path fileSystemAnchor) {
        String separator = fileSystemAnchor.getFileSystem().getSeparator();
        return "/".equals(separator) ? path : path.replace(separator, "/");
    }
}

record CodeSearchRequest(
        String query,
        Path root,
        Path projectRoot,
        String glob,
        boolean regex,
        boolean caseSensitive,
        int contextLines,
        int maxResults,
        int headLimit
) {}

record CodeSearchResult(
        String engine,
        List<GrepMatch> matches,
        boolean partial,
        String partialReason
) {}

record ContextLine(int lineNumber, String text) {}

record GrepMatch(String file, int lineNumber, List<ContextLine> context) {}
