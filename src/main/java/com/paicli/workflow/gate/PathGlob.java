package com.paicli.workflow.gate;

import java.util.List;
import java.util.regex.Pattern;

final class PathGlob {
    private PathGlob() {
    }

    static boolean matchesAny(String path, List<String> globs) {
        String normalized = path == null ? "" : path.replace('\\', '/');
        return globs != null && globs.stream().anyMatch(glob -> compile(glob).matcher(normalized).matches());
    }

    private static Pattern compile(String glob) {
        String value = glob == null ? "" : glob.replace('\\', '/');
        StringBuilder regex = new StringBuilder("^");
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch == '*') {
                if (i + 1 < value.length() && value.charAt(i + 1) == '*') {
                    i++;
                    if (i + 1 < value.length() && value.charAt(i + 1) == '/') {
                        i++;
                        regex.append("(?:.*/)?");
                    } else {
                        regex.append(".*");
                    }
                } else {
                    regex.append("[^/]*");
                }
            } else if (ch == '?') {
                regex.append("[^/]");
            } else {
                if (".()[]{}+$^|\\".indexOf(ch) >= 0) {
                    regex.append('\\');
                }
                regex.append(ch);
            }
        }
        return Pattern.compile(regex.append('$').toString());
    }
}
