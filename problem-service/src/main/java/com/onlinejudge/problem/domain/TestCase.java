package com.onlinejudge.problem.domain;

import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;

@Entity
@Table(name = "test_cases", uniqueConstraints = @UniqueConstraint(columnNames = {"test_set_id", "ordinal"}))
public class TestCase {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(name = "test_set_id", nullable = false)
    private UUID testSetId;

    @Column(nullable = false)
    private int ordinal;

    @Column(name = "input_key", nullable = false)
    private String inputKey;

    @Column(name = "output_key", nullable = false)
    private String outputKey;

    @Column(name = "input_sha256", nullable = false)
    private String inputSha256;

    @Column(name = "output_sha256", nullable = false)
    private String outputSha256;

    @Column(name = "is_sample", nullable = false)
    private boolean sample;

    public UUID getId() {
        return id;
    }

    public UUID getTestSetId() {
        return testSetId;
    }

    public void setTestSetId(UUID testSetId) {
        this.testSetId = testSetId;
    }

    public int getOrdinal() {
        return ordinal;
    }

    public void setOrdinal(int ordinal) {
        this.ordinal = ordinal;
    }

    public String getInputKey() {
        return inputKey;
    }

    public void setInputKey(String inputKey) {
        this.inputKey = inputKey;
    }

    public String getOutputKey() {
        return outputKey;
    }

    public void setOutputKey(String outputKey) {
        this.outputKey = outputKey;
    }

    public String getInputSha256() {
        return inputSha256;
    }

    public void setInputSha256(String inputSha256) {
        this.inputSha256 = inputSha256;
    }

    public String getOutputSha256() {
        return outputSha256;
    }

    public void setOutputSha256(String outputSha256) {
        this.outputSha256 = outputSha256;
    }

    public boolean isSample() {
        return sample;
    }

    public void setSample(boolean sample) {
        this.sample = sample;
    }
}
