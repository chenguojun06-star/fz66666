package com.fashion.supplychain.style.helper;

import com.baomidou.mybatisplus.core.toolkit.support.SFunction;
import com.baomidou.mybatisplus.extension.conditions.query.LambdaQueryChainWrapper;
import com.fashion.supplychain.production.entity.ProductionOrder;
import com.fashion.supplychain.style.entity.StyleInfo;
import com.fashion.supplychain.system.entity.User;
import com.fashion.supplychain.system.service.UserService;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.when;

/**
 * D-938：跟单员姓名 ↔ userId 双写过渡回归测试。
 * 重点守护「不猜错人」：唯一匹配才写 ID，同名歧义/无匹配留空，姓名清空同步清空 ID。
 */
@ExtendWith(MockitoExtension.class)
class MerchandiserSyncHelperTest {

    @Mock
    private UserService userService;

    @Mock
    private LambdaQueryChainWrapper<User> chainWrapper;

    @InjectMocks
    private MerchandiserSyncHelper helper;

    @SuppressWarnings("unchecked")
    private void stubQuery(List<User> result) {
        when(userService.lambdaQuery()).thenReturn(chainWrapper);
        doReturn(chainWrapper).when(chainWrapper).eq(any(SFunction.class), any());
        doReturn(chainWrapper).when(chainWrapper).and(any(Consumer.class));
        doReturn(chainWrapper).when(chainWrapper).last(anyString());
        when(chainWrapper.list()).thenReturn(result);
    }

    private User user(Long id, String name, String username) {
        User u = new User();
        u.setId(id);
        u.setName(name);
        u.setUsername(username);
        u.setTenantId(2L);
        return u;
    }

    @Test
    @DisplayName("唯一匹配：按姓名补写 merchandiserId，姓名列不变")
    void syncStyleResolvesUniqueMatch() {
        stubQuery(Collections.singletonList(user(1005L, "李老板", "lilb")));
        StyleInfo style = new StyleInfo();
        style.setTenantId(2L);
        style.setOrderType("李老板");

        helper.syncStyle(style, null);

        assertEquals("李老板", style.getOrderType());
        assertEquals(1005L, style.getMerchandiserId());
    }

    @Test
    @DisplayName("同名歧义：绝不绑定 ID，避免把任务错派给同名的人")
    void syncStyleLeavesIdNullOnAmbiguousName() {
        stubQuery(Arrays.asList(user(1005L, "小张", "zhang1"), user(1006L, "小张", "zhang2")));
        StyleInfo style = new StyleInfo();
        style.setTenantId(2L);
        style.setOrderType("小张");

        helper.syncStyle(style, null);

        assertNull(style.getMerchandiserId());
    }

    @Test
    @DisplayName("姓名清空：ID 同步清空")
    void syncStyleClearsIdWhenNameCleared() {
        StyleInfo style = new StyleInfo();
        style.setTenantId(2L);
        style.setOrderType(null);
        style.setMerchandiserId(1005L);

        helper.syncStyle(style, null);

        assertNull(style.getMerchandiserId());
    }

    @Test
    @DisplayName("历史姓名已不在用户表且姓名未变：保留旧 ID，不误清")
    void syncStyleKeepsLegacyIdWhenNameUnchanged() {
        stubQuery(Collections.emptyList());
        StyleInfo existing = new StyleInfo();
        existing.setTenantId(1L);
        existing.setOrderType("张厂长");
        existing.setMerchandiserId(88L);
        StyleInfo style = new StyleInfo();
        style.setTenantId(1L);
        style.setOrderType("张厂长");
        style.setMerchandiserId(88L);

        helper.syncStyle(style, existing);

        assertEquals(88L, style.getMerchandiserId());
    }

    @Test
    @DisplayName("生产订单保存：同步 merchandiserId")
    void syncProductionOrderResolvesId() {
        stubQuery(Collections.singletonList(user(1005L, "李老板", "lilb")));
        ProductionOrder order = new ProductionOrder();
        order.setTenantId(2L);
        order.setMerchandiser("lilb");

        helper.syncProductionOrder(order);

        assertEquals(1005L, order.getMerchandiserId());
    }

    @Test
    @DisplayName("生产订单改名后无唯一匹配：清空旧 merchandiserId，避免错位")
    void syncProductionOrderClearsStaleIdWhenUnresolved() {
        stubQuery(Collections.emptyList());
        ProductionOrder order = new ProductionOrder();
        order.setTenantId(2L);
        order.setMerchandiser("新跟单员");
        order.setMerchandiserId(1005L);

        helper.syncProductionOrder(order);

        assertNull(order.getMerchandiserId());
    }
}
