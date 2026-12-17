package com.fashion.supplychain.intelligence.job;

import com.fashion.supplychain.common.UserContext;
import com.fashion.supplychain.system.orchestration.SystemIssueCollectorOrchestrator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * {@code DataConsistencyPatrolJob.systemIssuePatrol} 超管上下文回归守护。
 *
 * <p>事故背景：{@code SystemIssueCollectorOrchestrator.collect()} 明确要求
 * {@code UserContext.isSuperAdmin()}，但定时任务没有请求上下文 → 每半小时被拒绝一次
 * （线上 7 天 336 次），系统问题看板长期为空。修复后定时任务显式构造超管上下文，
 * 且异常/结束时必须清理，避免污染调度线程。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("DataConsistencyPatrolJob - 系统问题巡检超管上下文")
class DataConsistencyPatrolJobSystemIssueContextTest {

    @Mock
    private SystemIssueCollectorOrchestrator systemIssueCollectorOrchestrator;

    private DataConsistencyPatrolJob job;

    @BeforeEach
    void setUp() {
        UserContext.clear();
        job = new DataConsistencyPatrolJob();
        ReflectionTestUtils.setField(job, "enabled", true);
        ReflectionTestUtils.setField(job, "systemIssueCollectorOrchestrator", systemIssueCollectorOrchestrator);
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    @Test
    @DisplayName("执行 collect 时具备超管上下文，结束后清理")
    void runsCollectWithSuperAdminContextAndClearsAfter() {
        AtomicReference<UserContext> captured = new AtomicReference<>();
        doAnswer(invocation -> {
            captured.set(UserContext.get());
            return null;
        }).when(systemIssueCollectorOrchestrator).collect();

        job.systemIssuePatrol();

        assertThat(captured.get()).isNotNull();
        assertThat(captured.get().getSuperAdmin()).isTrue();
        assertThat(captured.get().getTenantId()).isNull();
        assertThat(UserContext.get()).as("巡检结束后不得残留系统上下文").isNull();
    }

    @Test
    @DisplayName("collect 抛异常时也要清理上下文，不影响调度线程后续任务")
    void clearsContextEvenWhenCollectFails() {
        doThrow(new IllegalStateException("collect boom")).when(systemIssueCollectorOrchestrator).collect();

        job.systemIssuePatrol();

        verify(systemIssueCollectorOrchestrator).collect();
        assertThat(UserContext.get()).isNull();
    }

    @Test
    @DisplayName("任务禁用时不构造上下文也不调用 collect")
    void disabledSkipsCollect() {
        ReflectionTestUtils.setField(job, "enabled", false);

        job.systemIssuePatrol();

        verifyNoInteractions(systemIssueCollectorOrchestrator);
        assertThat(UserContext.get()).isNull();
    }
}
