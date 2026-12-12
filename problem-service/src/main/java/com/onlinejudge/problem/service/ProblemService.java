package com.onlinejudge.problem.service;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import com.fasterxml.jackson.core.type.TypeReference;
import com.onlinejudge.common.exception.ConflictException;
import com.onlinejudge.common.exception.NotFoundException;
import com.onlinejudge.common.security.Role;
import com.onlinejudge.problem.api.dto.CreateProblemRequest;
import com.onlinejudge.problem.api.dto.InternalProblemResponse;
import com.onlinejudge.problem.api.dto.InternalTestSetResponse;
import com.onlinejudge.problem.api.dto.PageResponse;
import com.onlinejudge.problem.api.dto.ProblemDetailResponse;
import com.onlinejudge.problem.api.dto.ProblemSummaryResponse;
import com.onlinejudge.problem.api.dto.SampleResponse;
import com.onlinejudge.problem.api.dto.TestSetResponse;
import com.onlinejudge.problem.api.dto.UpdateProblemRequest;
import com.onlinejudge.problem.domain.ComparisonMode;
import com.onlinejudge.problem.domain.Difficulty;
import com.onlinejudge.problem.domain.Problem;
import com.onlinejudge.problem.domain.Tag;
import com.onlinejudge.problem.domain.TestCase;
import com.onlinejudge.problem.domain.TestSet;
import com.onlinejudge.problem.repo.ProblemRepository;
import com.onlinejudge.problem.repo.TagRepository;
import com.onlinejudge.problem.repo.TestCaseRepository;
import com.onlinejudge.problem.repo.TestSetRepository;
import com.onlinejudge.problem.storage.TestStorage;
import jakarta.persistence.criteria.Join;
import jakarta.persistence.criteria.Predicate;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ProblemService {

    private final ProblemRepository problems;
    private final TagRepository tags;
    private final TestSetRepository testSets;
    private final TestCaseRepository testCases;
    private final TestStorage storage;
    private final ProblemCache cache;

    public ProblemService(ProblemRepository problems, TagRepository tags, TestSetRepository testSets,
                          TestCaseRepository testCases, TestStorage storage, ProblemCache cache) {
        this.problems = problems;
        this.tags = tags;
        this.testSets = testSets;
        this.testCases = testCases;
        this.storage = storage;
        this.cache = cache;
    }

    @Transactional
    public ProblemDetailResponse create(CreateProblemRequest request, UUID adminId) {
        if (problems.existsBySlug(request.slug())) {
            throw new ConflictException("slug already exists");
        }
        Problem problem = new Problem();
        problem.setSlug(request.slug());
        problem.setTitle(request.title());
        problem.setStatementMd(request.statementMd());
        problem.setDifficulty(request.difficulty());
        problem.setTimeLimitMs(request.timeLimitMs() == null ? 2000 : request.timeLimitMs());
        problem.setMemoryLimitKb(request.memoryLimitKb() == null ? 262144 : request.memoryLimitKb());
        problem.setComparisonMode(request.comparisonMode() == null ? ComparisonMode.EXACT : request.comparisonMode());
        problem.setPublished(request.published() == null || request.published());
        problem.setCreatedBy(adminId);
        problem.setTags(resolveTags(request.tags()));
        problems.save(problem);
        return detailOf(problem, List.of(), null);
    }

    @Transactional
    public ProblemDetailResponse update(UUID id, UpdateProblemRequest request) {
        Problem problem = problems.findById(id).orElseThrow(() -> new NotFoundException("problem not found"));
        if (request.title() != null) {
            problem.setTitle(request.title());
        }
        if (request.statementMd() != null) {
            problem.setStatementMd(request.statementMd());
        }
        if (request.difficulty() != null) {
            problem.setDifficulty(request.difficulty());
        }
        if (request.timeLimitMs() != null) {
            problem.setTimeLimitMs(request.timeLimitMs());
        }
        if (request.memoryLimitKb() != null) {
            problem.setMemoryLimitKb(request.memoryLimitKb());
        }
        if (request.comparisonMode() != null) {
            problem.setComparisonMode(request.comparisonMode());
        }
        if (request.tags() != null) {
            problem.setTags(resolveTags(request.tags()));
        }
        if (request.published() != null) {
            problem.setPublished(request.published());
        }
        cache.evictProblem(problem.getSlug());
        return detailOf(problem, samplesOf(problem), activeVersion(problem));
    }

    @Transactional(readOnly = true)
    public ProblemDetailResponse detailBySlug(String slug, Role role) {
        ProblemDetailResponse cached = cache.get(cache.detailKey(slug), ProblemDetailResponse.class);
        if (cached != null) {
            return cached;
        }
        Problem problem = problems.findBySlug(slug).orElseThrow(() -> new NotFoundException("problem not found"));
        if (!problem.isPublished() && role != Role.ADMIN) {
            throw new NotFoundException("problem not found");
        }
        ProblemDetailResponse detail = detailOf(problem, samplesOf(problem), activeVersion(problem));
        if (problem.isPublished()) {
            cache.put(cache.detailKey(slug), detail);
        }
        return detail;
    }

    @Transactional(readOnly = true)
    public PageResponse<ProblemSummaryResponse> list(Difficulty difficulty, String tag, int page, int size) {
        String key = cache.listKey(String.valueOf(difficulty), String.valueOf(tag), page, size);
        PageResponse<ProblemSummaryResponse> cached = cache.get(key,
                new TypeReference<PageResponse<ProblemSummaryResponse>>() {
                });
        if (cached != null) {
            return cached;
        }
        Specification<Problem> spec = (root, query, cb) -> {
            List<Predicate> predicates = new ArrayList<>();
            predicates.add(cb.isTrue(root.get("published")));
            if (difficulty != null) {
                predicates.add(cb.equal(root.get("difficulty"), difficulty));
            }
            if (tag != null && !tag.isBlank()) {
                Join<Problem, Tag> join = root.join("tags");
                predicates.add(cb.equal(join.get("name"), tag));
                query.distinct(true);
            }
            return cb.and(predicates.toArray(new Predicate[0]));
        };
        Page<Problem> result = problems.findAll(spec, PageRequest.of(page, size, Sort.by("slug")));
        PageResponse<ProblemSummaryResponse> response =
                PageResponse.from(result.map(ProblemSummaryResponse::from));
        cache.put(key, response);
        return response;
    }

    @Transactional(readOnly = true)
    public List<TestSetResponse> testSets(UUID problemId) {
        if (!problems.existsById(problemId)) {
            throw new NotFoundException("problem not found");
        }
        return testSets.findByProblemIdOrderByVersionDesc(problemId).stream().map(TestSetResponse::from).toList();
    }

    @Transactional(readOnly = true)
    public InternalProblemResponse internalProblem(UUID id) {
        Problem problem = problems.findById(id).orElseThrow(() -> new NotFoundException("problem not found"));
        TestSet active = testSets.findByProblemIdAndActiveTrue(id).orElse(null);
        return new InternalProblemResponse(problem.getId(), problem.getTimeLimitMs(), problem.getMemoryLimitKb(),
                problem.getComparisonMode(),
                active == null ? null : active.getId(),
                active == null ? null : active.getStoragePrefix(),
                active == null ? 0 : active.getNumTests(),
                problem.isPublished());
    }

    @Transactional(readOnly = true)
    public InternalTestSetResponse internalTestSet(UUID id) {
        TestSet set = testSets.findById(id).orElseThrow(() -> new NotFoundException("test set not found"));
        List<InternalTestSetResponse.InternalTestCase> cases = testCases.findByTestSetIdOrderByOrdinal(id).stream()
                .map(tc -> new InternalTestSetResponse.InternalTestCase(tc.getOrdinal(), tc.getInputKey(),
                        tc.getOutputKey(), tc.getInputSha256(), tc.getOutputSha256(), tc.isSample()))
                .toList();
        return new InternalTestSetResponse(set.getId(), set.getProblemId(), set.getVersion(),
                set.getStoragePrefix(), set.getChecksum(), cases);
    }

    private ProblemDetailResponse detailOf(Problem problem, List<SampleResponse> samples, Integer version) {
        return new ProblemDetailResponse(problem.getId(), problem.getSlug(), problem.getTitle(),
                problem.getStatementMd(), problem.getDifficulty(), problem.getTimeLimitMs(),
                problem.getMemoryLimitKb(), problem.getComparisonMode(),
                problem.getTags().stream().map(Tag::getName).sorted().toList(), samples, version);
    }

    private List<SampleResponse> samplesOf(Problem problem) {
        return testSets.findByProblemIdAndActiveTrue(problem.getId())
                .map(set -> testCases.findByTestSetIdAndSampleTrueOrderByOrdinal(set.getId()).stream()
                        .map(tc -> new SampleResponse(tc.getOrdinal(),
                                new String(storage.get(tc.getInputKey()), StandardCharsets.UTF_8),
                                new String(storage.get(tc.getOutputKey()), StandardCharsets.UTF_8)))
                        .toList())
                .orElse(List.of());
    }

    private Integer activeVersion(Problem problem) {
        return testSets.findByProblemIdAndActiveTrue(problem.getId()).map(TestSet::getVersion).orElse(null);
    }

    private Set<Tag> resolveTags(List<String> names) {
        Set<Tag> resolved = new HashSet<>();
        if (names == null) {
            return resolved;
        }
        for (String name : names) {
            String normalized = name.toLowerCase().trim();
            resolved.add(tags.findByName(normalized).orElseGet(() -> {
                Tag tag = new Tag();
                tag.setName(normalized);
                return tags.save(tag);
            }));
        }
        return resolved;
    }
}
