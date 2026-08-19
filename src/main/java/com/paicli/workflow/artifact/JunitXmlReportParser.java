package com.paicli.workflow.artifact;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;

import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

public final class JunitXmlReportParser {
    public record ReportFingerprint(long size, long lastModifiedMillis, String sha256) {
    }

    public Map<String, ReportFingerprint> capture(Path projectRoot, List<String> globs) throws IOException {
        Path root = projectRoot.toAbsolutePath().normalize();
        Map<String, ReportFingerprint> result = new LinkedHashMap<>();
        for (Path file : matchingFiles(root, globs)) {
            byte[] bytes = Files.readAllBytes(file);
            result.put(relative(root, file), new ReportFingerprint(bytes.length,
                    Files.getLastModifiedTime(file).toMillis(), ArtifactContracts.sha256(bytes)));
        }
        return Map.copyOf(result);
    }

    public TestReportArtifact parseFresh(Path projectRoot, List<String> globs,
                                         Map<String, ReportFingerprint> before,
                                         String commandArtifactId) throws IOException {
        Path root = projectRoot.toAbsolutePath().normalize();
        List<Path> fresh = new ArrayList<>();
        for (Path file : matchingFiles(root, globs)) {
            String path = relative(root, file);
            byte[] bytes = Files.readAllBytes(file);
            ReportFingerprint current = new ReportFingerprint(bytes.length,
                    Files.getLastModifiedTime(file).toMillis(), ArtifactContracts.sha256(bytes));
            if (!current.equals((before == null ? Map.<String, ReportFingerprint>of() : before).get(path))) {
                fresh.add(file);
            }
        }
        fresh.sort(Comparator.comparing(Path::toString));
        int tests = 0;
        int failures = 0;
        int errors = 0;
        int skipped = 0;
        long duration = 0;
        List<TestReportArtifact.FailedCase> failedCases = new ArrayList<>();
        List<String> sources = new ArrayList<>();
        for (Path file : fresh) {
            ParsedReport parsed = parse(file);
            tests += parsed.tests();
            failures += parsed.failures();
            errors += parsed.errors();
            skipped += parsed.skipped();
            duration += parsed.durationMillis();
            failedCases.addAll(parsed.failedCases());
            sources.add(relative(root, file));
        }
        failedCases.sort(Comparator.comparing(TestReportArtifact.FailedCase::className)
                .thenComparing(TestReportArtifact.FailedCase::name));
        return new TestReportArtifact(commandArtifactId, sources, tests, failures, errors, skipped,
                duration, failedCases);
    }

    private ParsedReport parse(Path file) throws IOException {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
            var builder = factory.newDocumentBuilder();
            builder.setErrorHandler(new org.xml.sax.ErrorHandler() {
                @Override
                public void warning(SAXParseException exception) throws SAXException {
                    throw exception;
                }

                @Override
                public void error(SAXParseException exception) throws SAXException {
                    throw exception;
                }

                @Override
                public void fatalError(SAXParseException exception) throws SAXException {
                    throw exception;
                }
            });
            Document document = builder.parse(file.toFile());
            Element root = document.getDocumentElement();
            List<Element> suites = new ArrayList<>();
            if ("testsuite".equals(root.getTagName())) {
                suites.add(root);
            } else {
                NodeList nodes = root.getElementsByTagName("testsuite");
                for (int i = 0; i < nodes.getLength(); i++) {
                    if (nodes.item(i) instanceof Element suite) {
                        suites.add(suite);
                    }
                }
            }
            int tests = 0;
            int failures = 0;
            int errors = 0;
            int skipped = 0;
            long duration = 0;
            List<TestReportArtifact.FailedCase> failedCases = new ArrayList<>();
            for (Element suite : suites) {
                tests += intAttr(suite, "tests");
                failures += intAttr(suite, "failures");
                errors += intAttr(suite, "errors");
                skipped += intAttr(suite, "skipped");
                duration += durationMillis(suite.getAttribute("time"));
                NodeList cases = suite.getElementsByTagName("testcase");
                for (int i = 0; i < cases.getLength(); i++) {
                    if (cases.item(i) instanceof Element testCase) {
                        collectFailure(testCase, "failure", failedCases);
                        collectFailure(testCase, "error", failedCases);
                    }
                }
            }
            return new ParsedReport(tests, failures, errors, skipped, duration, failedCases);
        } catch (ParserConfigurationException | SAXException e) {
            throw new IOException("Invalid or unsafe JUnit XML report: " + file, e);
        }
    }

    private static void collectFailure(Element testCase, String tag,
                                       List<TestReportArtifact.FailedCase> target) {
        NodeList failures = testCase.getElementsByTagName(tag);
        if (failures.getLength() == 0 || !(failures.item(0) instanceof Element failure)) {
            return;
        }
        String message = failure.getAttribute("message");
        if (message.isBlank()) {
            message = failure.getTextContent();
        }
        if (message.length() > 1000) {
            message = message.substring(0, 1000);
        }
        target.add(new TestReportArtifact.FailedCase(testCase.getAttribute("classname"),
                testCase.getAttribute("name"), tag, message));
    }

    private static List<Path> matchingFiles(Path root, List<String> globs) throws IOException {
        if (globs == null || globs.isEmpty() || !Files.exists(root)) {
            return List.of();
        }
        List<Pattern> matchers = globs.stream()
                .map(JunitXmlReportParser::globPattern)
                .toList();
        try (var walk = Files.walk(root)) {
            return walk.filter(Files::isRegularFile)
                    .filter(file -> {
                        String relative = root.relativize(file).toString().replace('\\', '/');
                        return matchers.stream().anyMatch(matcher -> matcher.matcher(relative).matches());
                    })
                    .sorted(Comparator.comparing(Path::toString))
                    .toList();
        }
    }

    private static Pattern globPattern(String glob) {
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

    private static String relative(Path root, Path file) {
        return root.relativize(file.toAbsolutePath().normalize()).toString().replace('\\', '/');
    }

    private static int intAttr(Element element, String name) {
        try {
            String value = element.getAttribute(name);
            return value == null || value.isBlank() ? 0 : Integer.parseInt(value);
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private static long durationMillis(String seconds) {
        try {
            return seconds == null || seconds.isBlank() ? 0 : Math.round(Double.parseDouble(seconds) * 1000);
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private record ParsedReport(int tests, int failures, int errors, int skipped, long durationMillis,
                                List<TestReportArtifact.FailedCase> failedCases) {
    }
}
