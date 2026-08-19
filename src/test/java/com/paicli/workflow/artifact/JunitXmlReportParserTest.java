package com.paicli.workflow.artifact;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class JunitXmlReportParserTest {
    @TempDir
    Path tempDir;

    @Test
    void onlyAcceptsNewOrChangedReports() throws Exception {
        Path reports = tempDir.resolve("target/surefire-reports");
        Files.createDirectories(reports);
        Path report = reports.resolve("TEST-A.xml");
        Files.writeString(report, suite(0));
        JunitXmlReportParser parser = new JunitXmlReportParser();
        List<String> globs = List.of("target/surefire-reports/TEST-*.xml");
        Map<String, JunitXmlReportParser.ReportFingerprint> before = parser.capture(tempDir, globs);

        assertEquals(0, parser.parseFresh(tempDir, globs, before, "cmd").sourceFiles().size());
        Files.writeString(report, suite(1));
        TestReportArtifact fresh = parser.parseFresh(tempDir, globs, before, "cmd");
        assertEquals(1, fresh.sourceFiles().size());
        assertEquals(1, fresh.failures());
    }

    @Test
    void rejectsDoctypeAndExternalEntities() throws Exception {
        Path reports = tempDir.resolve("target/surefire-reports");
        Files.createDirectories(reports);
        Files.writeString(reports.resolve("TEST-X.xml"), """
                <!DOCTYPE testsuite [<!ENTITY xxe SYSTEM "file:///etc/passwd">]>
                <testsuite tests="1"><testcase name="x">&xxe;</testcase></testsuite>
                """);
        JunitXmlReportParser parser = new JunitXmlReportParser();
        assertThrows(IOException.class, () -> parser.parseFresh(tempDir,
                List.of("target/surefire-reports/TEST-*.xml"), Map.of(), "cmd"));
    }

    private static String suite(int failures) {
        return "<testsuite tests=\"1\" failures=\"" + failures + "\" errors=\"0\" skipped=\"0\" time=\"0.1\">"
                + "<testcase classname=\"A\" name=\"x\">"
                + (failures == 0 ? "" : "<failure message=\"boom\"/>")
                + "</testcase></testsuite>";
    }
}
