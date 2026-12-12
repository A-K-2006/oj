package com.onlinejudge.problem.service;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import com.onlinejudge.common.exception.BadRequestException;
import org.springframework.stereotype.Component;

/**
 * Streams zip entries in memory (never extracts to disk, so zip-slip path traversal is
 * structurally impossible) with per-entry and total size caps against zip bombs.
 */
@Component
public class TestSetZipParser {

    public static final int MAX_TESTS = 100;
    public static final long MAX_FILE_BYTES = 4L * 1024 * 1024;
    public static final long MAX_TOTAL_BYTES = 32L * 1024 * 1024;

    private static final Pattern ENTRY_NAME = Pattern.compile("^(\\d{1,3})\\.(in|out)$");

    public record ParsedTest(int ordinal, byte[] input, byte[] output) {
    }

    public List<ParsedTest> parse(byte[] zipBytes) {
        Map<Integer, byte[]> inputs = new TreeMap<>();
        Map<Integer, byte[]> outputs = new TreeMap<>();
        long total = 0;
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipBytes))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if (entry.isDirectory()) {
                    continue;
                }
                Matcher matcher = ENTRY_NAME.matcher(entry.getName());
                if (!matcher.matches()) {
                    throw new BadRequestException("unexpected zip entry: " + entry.getName() + " (expected <ordinal>.in/.out)");
                }
                int ordinal = Integer.parseInt(matcher.group(1));
                byte[] bytes = readCapped(zis);
                total += bytes.length;
                if (total > MAX_TOTAL_BYTES) {
                    throw new BadRequestException("test set exceeds 32MB total");
                }
                Map<Integer, byte[]> target = matcher.group(2).equals("in") ? inputs : outputs;
                if (target.putIfAbsent(ordinal, bytes) != null) {
                    throw new BadRequestException("duplicate entry for ordinal " + ordinal);
                }
                if (inputs.size() > MAX_TESTS || outputs.size() > MAX_TESTS) {
                    throw new BadRequestException("too many tests (max " + MAX_TESTS + ")");
                }
            }
        } catch (IOException e) {
            throw new BadRequestException("unreadable zip archive");
        }
        if (inputs.isEmpty()) {
            throw new BadRequestException("zip contains no tests");
        }
        if (!inputs.keySet().equals(outputs.keySet())) {
            throw new BadRequestException("every .in file needs a matching .out file");
        }
        int n = inputs.size();
        for (int i = 1; i <= n; i++) {
            if (!inputs.containsKey(i)) {
                throw new BadRequestException("ordinals must be contiguous from 1 (missing " + i + ")");
            }
        }
        List<ParsedTest> tests = new ArrayList<>(n);
        for (int i = 1; i <= n; i++) {
            tests.add(new ParsedTest(i, inputs.get(i), outputs.get(i)));
        }
        return tests;
    }

    private byte[] readCapped(ZipInputStream zis) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int read;
        while ((read = zis.read(chunk)) != -1) {
            if (buffer.size() + read > MAX_FILE_BYTES) {
                throw new BadRequestException("test file exceeds 4MB");
            }
            buffer.write(chunk, 0, read);
        }
        return buffer.toByteArray();
    }
}
