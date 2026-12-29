package org.rostilos.codecrow.core.persistence.repository.job;

import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Query;

import java.lang.reflect.Method;
import java.time.OffsetDateTime;

import static org.assertj.core.api.Assertions.assertThat;

class JobRepositoryRecoveryQueryTest {

    @Test
    void onlyPrAndBranchAnalysisCanBeRedispatched() throws Exception {
        for (String sql : java.util.List.of(
                query("findRecoverableWebhookJobs", OffsetDateTime.class, Pageable.class),
                query("claimRecoverableWebhookJob", Long.class, OffsetDateTime.class, OffsetDateTime.class))) {
            assertGenericWebhookTypes(sql);
            assertThat(sql).doesNotContain("JobType.ANALYZE_COMMAND", "JobType.REVIEW_COMMAND");
        }
    }

    @Test
    void failureSelectionAndUpdateAlsoCoverInactivePrCommands() throws Exception {
        for (String sql : java.util.List.of(
                query("findAbandonedWebhookJobs", OffsetDateTime.class, Pageable.class),
                query("failAbandonedWebhookJob", Long.class, OffsetDateTime.class, OffsetDateTime.class, String.class))) {
            assertGenericWebhookTypes(sql);
            assertThat(sql).contains("JobType.ANALYZE_COMMAND", "JobType.REVIEW_COMMAND", "AnalysisLock");
        }
    }

    private static String query(String methodName, Class<?>... parameters)
            throws Exception {
        Method method = JobRepository.class.getDeclaredMethod(methodName, parameters);
        Query annotation = method.getAnnotation(Query.class);
        assertThat(annotation).as("@Query on %s", methodName).isNotNull();
        return annotation.value();
    }

    private static void assertGenericWebhookTypes(String query) {
        assertThat(query)
                .contains("JobTriggerSource.WEBHOOK")
                .contains("JobType.PR_ANALYSIS")
                .contains("JobType.BRANCH_ANALYSIS")
                .doesNotContain("JobType.BRANCH_RECONCILIATION")
                .doesNotContain("JobType.REPOSITORY_INDEX_BUILD")
                .doesNotContain("JobType.MANUAL_ANALYSIS")
                .doesNotContain("JobType.REPO_SYNC")
                .doesNotContain("JobType.SUMMARIZE_COMMAND")
                .doesNotContain("JobType.ASK_COMMAND")
                .doesNotContain("JobType.QA_DOC_COMMAND")
                .doesNotContain("JobType.IGNORED_COMMENT");
    }
}
