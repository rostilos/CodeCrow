package org.rostilos.codecrow.core.service;

import org.rostilos.codecrow.core.model.branch.Branch;
import org.rostilos.codecrow.core.model.branch.BranchIssue;
import org.rostilos.codecrow.core.model.codeanalysis.CodeAnalysis;
import org.rostilos.codecrow.core.model.codeanalysis.IssueCategory;
import org.rostilos.codecrow.core.model.codeanalysis.IssueSeverity;
import org.rostilos.codecrow.core.persistence.repository.branch.BranchIssueRepository;
import org.rostilos.codecrow.core.persistence.repository.branch.BranchRepository;
import org.rostilos.codecrow.core.persistence.repository.codeanalysis.CodeAnalysisRepository;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

@Service
@Transactional
public class BranchService {

    private final BranchRepository branchRepository;
    private final BranchIssueRepository branchIssueRepository;
    private final CodeAnalysisRepository codeAnalysisRepository;

    public BranchService(BranchRepository branchRepository,
                         BranchIssueRepository branchIssueRepository,
                         CodeAnalysisRepository codeAnalysisRepository) {
        this.branchRepository = branchRepository;
        this.branchIssueRepository = branchIssueRepository;
        this.codeAnalysisRepository = codeAnalysisRepository;
    }

    public Optional<Branch> findByProjectIdAndBranchName(Long projectId, String branchName) {
        return branchRepository.findByProjectIdAndBranchName(projectId, branchName);
    }

    public List<Branch> findByProjectId(Long projectId) {
        return branchRepository.findByProjectId(projectId);
    }

    public List<BranchIssue> findIssuesByBranchId(Long branchId) {
        return branchIssueRepository.findByBranchId(branchId);
    }

    public BranchStats getBranchStats(Long projectId, String branchName) {
        Optional<Branch> branchOpt = branchRepository.findByProjectIdAndBranchName(projectId, branchName);

        if (branchOpt.isEmpty()) {
            return new BranchStats(0, 0, 0, 0, 0, 0, 0, List.of(), Map.of(), null, null);
        }

        Branch branch = branchOpt.get();
        Map<IssueSeverity, Long> severityCounts = new EnumMap<>(IssueSeverity.class);
        Map<IssueCategory, Long> categoryCounts = new EnumMap<>(IssueCategory.class);
        long openCount = 0;
        long resolvedCount = 0;
        for (Object[] row : branchIssueRepository.countByBranchIdGroupedByStatusSeverityAndCategory(branch.getId())) {
            long count = ((Number) row[3]).longValue();
            if ((Boolean) row[0]) {
                resolvedCount += count;
            } else {
                openCount += count;
                if (row[1] != null) severityCounts.merge((IssueSeverity) row[1], count, Long::sum);
                if (row[2] != null) categoryCounts.merge((IssueCategory) row[2], count, Long::sum);
            }
        }

        return new BranchStats(
                openCount,
                severityCounts.getOrDefault(IssueSeverity.HIGH, 0L),
                severityCounts.getOrDefault(IssueSeverity.MEDIUM, 0L),
                severityCounts.getOrDefault(IssueSeverity.LOW, 0L),
                severityCounts.getOrDefault(IssueSeverity.INFO, 0L),
                resolvedCount,
                1L,
                branchIssueRepository.findMostProblematicFiles(branch.getId(), PageRequest.of(0, 10)),
                categoryCounts,
                branch.getUpdatedAt(),
                branch.getCreatedAt()
        );
    }

    public List<CodeAnalysis> getBranchAnalysisHistory(Long projectId, String branchName) {
        return codeAnalysisRepository.findByProjectIdAndBranchName(projectId, branchName);
    }

    public static class BranchStats {
        private final long totalIssues;
        private final long highSeverityCount;
        private final long mediumSeverityCount;
        private final long lowSeverityCount;
        private final long infoSeverityCount;
        private final long resolvedCount;
        private final long totalAnalyses;
        private final List<Object[]> mostProblematicFiles;
        private final Map<IssueCategory, Long> categoryCounts;
        private final java.time.OffsetDateTime lastAnalysisDate;
        private final java.time.OffsetDateTime firstAnalysisDate;

        public BranchStats(long totalIssues, long highSeverityCount, long mediumSeverityCount,
                          long lowSeverityCount, long infoSeverityCount, long resolvedCount, long totalAnalyses,
                          List<Object[]> mostProblematicFiles, Map<IssueCategory, Long> categoryCounts,
                          java.time.OffsetDateTime lastAnalysisDate,
                          java.time.OffsetDateTime firstAnalysisDate) {
            this.totalIssues = totalIssues;
            this.highSeverityCount = highSeverityCount;
            this.mediumSeverityCount = mediumSeverityCount;
            this.lowSeverityCount = lowSeverityCount;
            this.infoSeverityCount = infoSeverityCount;
            this.resolvedCount = resolvedCount;
            this.totalAnalyses = totalAnalyses;
            this.mostProblematicFiles = mostProblematicFiles;
            this.categoryCounts = categoryCounts;
            this.lastAnalysisDate = lastAnalysisDate;
            this.firstAnalysisDate = firstAnalysisDate;
        }

        public long getTotalIssues() { return totalIssues; }
        public long getHighSeverityCount() { return highSeverityCount; }
        public long getMediumSeverityCount() { return mediumSeverityCount; }
        public long getLowSeverityCount() { return lowSeverityCount; }
        public long getInfoSeverityCount() { return infoSeverityCount; }
        public long getResolvedCount() { return resolvedCount; }
        public long getTotalAnalyses() { return totalAnalyses; }
        public Map<IssueCategory, Long> getCategoryCounts() { return categoryCounts; }
        public List<Object[]> getMostProblematicFiles() { return mostProblematicFiles; }
        public java.time.OffsetDateTime getLastAnalysisDate() { return lastAnalysisDate; }
        public java.time.OffsetDateTime getFirstAnalysisDate() { return firstAnalysisDate; }
    }
}

