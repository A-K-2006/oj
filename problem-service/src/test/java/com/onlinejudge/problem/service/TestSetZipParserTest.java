package com.onlinejudge.problem.service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import com.onlinejudge.common.exception.BadRequestException;
import com.onlinejudge.problem.service.TestSetZipParser.ParsedTest;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class TestSetZipParserTest {

    private final TestSetZipParser parser = new TestSetZipParser();

    @Test
    void parsesContiguousPairsInOrder() {
        byte[] zip = zip("2.in", "b", "1.out", "x", "1.in", "a", "2.out", "y");
        List<ParsedTest> tests = parser.parse(zip);
        assertThat(tests).hasSize(2);
        assertThat(tests.get(0).ordinal()).isEqualTo(1);
        assertThat(new String(tests.get(0).input(), StandardCharsets.UTF_8)).isEqualTo("a");
        assertThat(new String(tests.get(1).output(), StandardCharsets.UTF_8)).isEqualTo("y");
    }

    @Test
    void rejectsMissingOutputPair() {
        assertThatThrownBy(() -> parser.parse(zip("1.in", "a")))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("matching .out");
    }

    @Test
    void rejectsNonContiguousOrdinals() {
        assertThatThrownBy(() -> parser.parse(zip("1.in", "a", "1.out", "b", "3.in", "c", "3.out", "d")))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("contiguous");
    }

    @Test
    void rejectsUnexpectedEntryNames() {
        assertThatThrownBy(() -> parser.parse(zip("../evil.in", "a", "1.out", "b")))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("unexpected zip entry");
    }

    @Test
    void rejectsDuplicateOrdinals() {
        // ZipOutputStream forbids identical entry names, so duplicate the ordinal
        // via a zero-padded name instead: "01.in" and "1.in" both parse to ordinal 1.
        assertThatThrownBy(() -> parser.parse(zip("1.in", "a", "01.in", "b", "1.out", "c")))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("duplicate");
    }

    @Test
    void rejectsOversizedEntry() {
        byte[] big = new byte[(int) TestSetZipParser.MAX_FILE_BYTES + 1];
        assertThatThrownBy(() -> parser.parse(zip("1.in", big, "1.out", "x")))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("4MB");
    }

    @Test
    void rejectsEmptyArchive() {
        assertThatThrownBy(() -> parser.parse(zip()))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("no tests");
    }

    public static byte[] zip(Object... nameContentPairs) {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(buffer)) {
            for (int i = 0; i < nameContentPairs.length; i += 2) {
                zos.putNextEntry(new ZipEntry((String) nameContentPairs[i]));
                Object content = nameContentPairs[i + 1];
                zos.write(content instanceof byte[] bytes ? bytes : ((String) content).getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return buffer.toByteArray();
    }
}
