package com.onlinejudge.problem.service;

import java.util.List;
import java.util.UUID;

import com.onlinejudge.common.exception.BadRequestException;
import com.onlinejudge.common.exception.NotFoundException;
import com.onlinejudge.common.security.TokenUtils;
import com.onlinejudge.problem.api.dto.TestSetResponse;
import com.onlinejudge.problem.domain.Problem;
import com.onlinejudge.problem.domain.TestCase;
import com.onlinejudge.problem.domain.TestSet;
import com.onlinejudge.problem.repo.ProblemRepository;
import com.onlinejudge.problem.repo.TestCaseRepository;
import com.onlinejudge.problem.repo.TestSetRepository;
import com.onlinejudge.problem.service.TestSetZipParser.ParsedTest;
import com.onlinejudge.problem.storage.TestStorage;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class TestSetService {

    private final ProblemRepository problems;
    private final TestSetRepository testSets;
    private final TestCaseRepository testCases;
    private final TestSetZipParser parser;
    private final TestStorage storage;
    private final ProblemCache cache;
    private final TransactionTemplate transactionTemplate;

    public TestSetService(ProblemRepository problems, TestSetRepository testSets, TestCaseRepository testCases,
                          TestSetZipParser parser, TestStorage storage, ProblemCache cache,
                          TransactionTemplate transactionTemplate) {
        this.problems = problems;
        this.testSets = testSets;
        this.testCases = testCases;
        this.parser = parser;
        this.storage = storage;
        this.cache = cache;
        this.transactionTemplate = transactionTemplate;
    }

    public TestSetResponse upload(UUID problemId, byte[] zipBytes, int sampleCount) {
        Problem problem = problems.findById(problemId).orElseThrow(() -> new NotFoundException("problem not found"));
        List<ParsedTest> parsed = parser.parse(zipBytes);
        if (sampleCount < 0 || sampleCount > parsed.size()) {
            throw new BadRequestException("sampleCount must be between 0 and " + parsed.size());
        }
        int version = testSets.findTopByProblemIdOrderByVersionDesc(problemId)
                .map(set -> set.getVersion() + 1).orElse(1);
        String prefix = "problems/" + problemId + "/v" + version;

        // Objects first, DB pointer second: a crash leaves orphan objects (harmless,
        // unreferenced) but never a test-set row pointing at missing bytes.
        for (ParsedTest test : parsed) {
            storage.put(prefix + "/" + test.ordinal() + ".in", test.input());
            storage.put(prefix + "/" + test.ordinal() + ".out", test.output());
        }
        String checksum = checksumOf(parsed);

        TestSet saved = transactionTemplate.execute(status -> {
            testSets.deactivateAll(problemId);
            TestSet set = new TestSet();
            set.setProblemId(problemId);
            set.setVersion(version);
            set.setStoragePrefix(prefix);
            set.setNumTests(parsed.size());
            set.setChecksum(checksum);
            set.setActive(true);
            testSets.save(set);
            for (ParsedTest test : parsed) {
                TestCase tc = new TestCase();
                tc.setTestSetId(set.getId());
                tc.setOrdinal(test.ordinal());
                tc.setInputKey(prefix + "/" + test.ordinal() + ".in");
                tc.setOutputKey(prefix + "/" + test.ordinal() + ".out");
                tc.setInputSha256(TokenUtils.sha256Hex(test.input()));
                tc.setOutputSha256(TokenUtils.sha256Hex(test.output()));
                tc.setSample(test.ordinal() <= sampleCount);
                testCases.save(tc);
            }
            return set;
        });
        cache.evictProblem(problem.getSlug());
        return TestSetResponse.from(saved);
    }

    private String checksumOf(List<ParsedTest> parsed) {
        StringBuilder manifest = new StringBuilder();
        for (ParsedTest test : parsed) {
            manifest.append(test.ordinal()).append(':')
                    .append(TokenUtils.sha256Hex(test.input())).append(':')
                    .append(TokenUtils.sha256Hex(test.output())).append('\n');
        }
        return TokenUtils.sha256Hex(manifest.toString());
    }
}
