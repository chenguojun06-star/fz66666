package com.fashion.supplychain.integration.sync.job;

import com.fashion.supplychain.common.UserContext;
import com.fashion.supplychain.integration.ecommerce.orchestration.EcLogisticsAnomalyOrchestrator;
import com.fashion.supplychain.system.entity.Tenant;
import com.fashion.supplychain.system.service.TenantService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@code EcSyncJob.logisticsAnomalyScanJob} 租户上下文回归守护。
 *
 * <p>事故背景：定时任务直接调用 {@code EcLogisticsAnomalyOrchestrator.scanAnomalies()}，
 * 而后者入口有 {@code TenantAssert.assertTenantContext()}，定时线程没有请求上下文 →
 * 每天 02:00 必然失败（线上 7 天 7 次）。修复后必须逐租户绑定上下文、单租户失败隔离、
 * 执行后清理线程上下文。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("EcSyncJob - 物流异常扫描逐租户上下文")
class EcSyncJobLogisticsScanTenantContextTest {

    @Mock
    private TenantService tenantService;

    @Mock
    private EcLogisticsAnomalyOrchestrator logisticsAnomalyOrchestrator;

    private EcSyncJob job;

    @BeforeEach
    void setUp() {
        UserContext.clear();
        job = new EcSyncJob();
        ReflectionTestUtils.setField(job, "tenantService", tenantService);
        ReflectionTestUtils.setField(job, "logisticsAnomalyOrchestrator", logisticsAnomalyOrchestrator);
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    private static Tenant tenant(long id) {
        Tenant t = new Tenant();
        t.setId(id);
        return t;
    }

    @Test
    @DisplayName("逐个租户绑定 tenantId 扫描；单个租户异常不阻断后续租户，结束后清理上下文")
    void scansEachTenantWithOwnContextAndIsolatesFailures() {
        when(tenantService.list()).thenReturn(List.of(tenant(2L), tenant(112L), tenant(116L)));

        List<Long> seenTenantIds = new ArrayList<>();
        when(logisticsAnomalyOrchestrator.scanAnomalies()).thenAnswer(invocation -> {
            Long tid = UserContext.tenantId();
            seenTenantIds.add(tid);
            if (Long.valueOf(112L).equals(tid)) {
                throw new IllegalStateException("模拟单租户扫描失败");
            }
            return Long.valueOf(2L).equals(tid) ? 2 : 1;
        });

        job.logisticsAnomalyScanJob();

        assertThat(seenTenantIds).containsExactly(2L, 112L, 116L);
        verify(logisticsAnomalyOrchestrator, org.mockito.Mockito.times(3)).scanAnomalies();
        assertThat(UserContext.get()).as("定时任务结束后不得残留租户上下文").isNull();
    }

    @Test
    @DisplayName("获取租户列表失败时安全返回，不抛出也不调用扫描器")
    void returnsSafelyWhenTenantListFails() {
        when(tenantService.list()).thenThrow(new RuntimeException("db down"));

        job.logisticsAnomalyScanJob();

        verifyNoInteractions(logisticsAnomalyOrchestrator);
        assertThat(UserContext.get()).isNull();
    }
}
