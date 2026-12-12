package com.onlinejudge.worker.service;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

public final class OutputComparator {

    private OutputComparator() {
    }

    public static boolean matches(byte[] actual, byte[] expected, String comparisonMode) {
        String a = new String(actual, StandardCharsets.UTF_8);
        String e = new String(expected, StandardCharsets.UTF_8);
        if ("TOKEN".equalsIgnoreCase(comparisonMode)) {
            return tokens(a).equals(tokens(e));
        }
        return a.stripTrailing().equals(e.stripTrailing());
    }

    private static List<String> tokens(String text) {
        String trimmed = text.strip();
        return trimmed.isEmpty() ? List.of() : Arrays.asList(trimmed.split("\\s+"));
    }
}
