package com.onlinejudge.worker.service;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class OutputComparatorTest {

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void exactToleratesOnlyTrailingWhitespace() {
        assertThat(OutputComparator.matches(bytes("3\n"), bytes("3"), "EXACT")).isTrue();
        assertThat(OutputComparator.matches(bytes("3"), bytes("3\n\n"), "EXACT")).isTrue();
        assertThat(OutputComparator.matches(bytes(" 3"), bytes("3"), "EXACT")).isFalse();
        assertThat(OutputComparator.matches(bytes("3 4"), bytes("3  4"), "EXACT")).isFalse();
    }

    @Test
    void tokenIgnoresAllWhitespaceLayout() {
        assertThat(OutputComparator.matches(bytes("  3   4 \n\n"), bytes("3 4\n"), "TOKEN")).isTrue();
        assertThat(OutputComparator.matches(bytes("3\t4"), bytes("3\n4"), "TOKEN")).isTrue();
        assertThat(OutputComparator.matches(bytes("3 4"), bytes("4 3"), "TOKEN")).isFalse();
        assertThat(OutputComparator.matches(bytes(""), bytes("\n  "), "TOKEN")).isTrue();
        assertThat(OutputComparator.matches(bytes("3"), bytes(""), "TOKEN")).isFalse();
    }
}
