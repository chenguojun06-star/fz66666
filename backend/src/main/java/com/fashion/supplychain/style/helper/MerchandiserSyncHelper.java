package com.fashion.supplychain.style.helper;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fashion.supplychain.production.entity.ProductionOrder;
import com.fashion.supplychain.style.entity.StyleInfo;
import com.fashion.supplychain.system.entity.User;
import com.fashion.supplychain.system.service.UserService;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * D-938：跟单员姓名 ↔ userId 双写同步器。
 *
 * <p>历史数据全链路按姓名传递（StyleInfo.orderType / ProductionOrder.merchandiser），
 * 直接切 ID 会打断打印、历史单据和前端展示。本组件在保存链路中保持「姓名 + ID」双写：
 * <ul>
 *   <li>前端只传姓名 → 同租户内唯一匹配 t_user 时补写 merchandiserId</li>
 *   <li>前端同时传 ID 与姓名 → 以姓名解析结果为准，避免脏 ID 与显示姓名错位</li>
 *   <li>姓名清空 → 同步清空 ID</li>
 *   <li>匹配不到或有同名歧义 → ID 留空，绝不猜错人，且不影响主保存流程</li>
 * </ul>
 */
@Component
@Slf4j
public class MerchandiserSyncHelper {

    @Autowired(required = false)
    private UserService userService;

    /** 同租户内按 name 或 username 唯一匹配用户 ID；歧义/无匹配返回 null */
    public Long resolveUserIdByName(Long tenantId, String name) {
        if (tenantId == null || !StringUtils.hasText(name) || userService == null) return null;
        try {
            String key = name.trim();
            List<User> users = userService.lambdaQuery()
                    .eq(User::getTenantId, tenantId)
                    .and(w -> w.eq(User::getName, key).or().eq(User::getUsername, key))
                    .last("LIMIT 2")
                    .list();
            if (users == null || users.size() != 1) {
                if (users != null && users.size() > 1) {
                    log.warn("[MerchandiserSync] 同租户存在同名用户，不自动绑定: tenantId={}, name={}", tenantId, key);
                }
                return null;
            }
            return users.get(0).getId();
        } catch (Exception e) {
            log.warn("[MerchandiserSync] 按姓名解析用户ID失败（不影响保存）: tenantId={}, name={}, err={}",
                    tenantId, name, e.getMessage());
            return null;
        }
    }

    /** 按 ID 反查同租户用户姓名；失败返回 null */
    public String resolveNameByUserId(Long tenantId, Long userId) {
        if (tenantId == null || userId == null || userService == null) return null;
        try {
            User user = userService.getOne(new LambdaQueryWrapper<User>()
                    .eq(User::getTenantId, tenantId)
                    .eq(User::getId, userId)
                    .last("LIMIT 1"), false);
            if (user == null) return null;
            return StringUtils.hasText(user.getName()) ? user.getName() : user.getUsername();
        } catch (Exception e) {
            log.warn("[MerchandiserSync] 按ID解析姓名失败（不影响保存）: tenantId={}, userId={}, err={}",
                    tenantId, userId, e.getMessage());
            return null;
        }
    }

    /** 款式保存前双写：姓名列不变，同步 merchandiserId */
    public void syncStyle(StyleInfo style, StyleInfo existing) {
        if (style == null) return;
        Long tenantId = style.getTenantId() != null ? style.getTenantId()
                : (existing != null ? existing.getTenantId() : null);
        String name = StringUtils.hasText(style.getOrderType())
                ? style.getOrderType().trim()
                : (existing != null ? existing.getOrderType() : null);
        if (!StringUtils.hasText(name)) {
            // 姓名为空（含显式清空）→ ID 同步清空
            style.setMerchandiserId(null);
            return;
        }
        Long resolved = resolveUserIdByName(tenantId, name);
        if (resolved != null) {
            style.setMerchandiserId(resolved);
        } else if (style.getMerchandiserId() != null && existing != null
                && name.equals(existing.getOrderType())
                && style.getMerchandiserId().equals(existing.getMerchandiserId())) {
            // 姓名未变且旧 ID 有效（例如历史姓名已不在用户表）→ 保留旧 ID，不误清
            return;
        } else {
            style.setMerchandiserId(null);
        }
    }

    /** 生产订单保存前双写：从款式或自身姓名同步 merchandiserId */
    public void syncProductionOrder(ProductionOrder order) {
        if (order == null) return;
        String name = StringUtils.hasText(order.getMerchandiser()) ? order.getMerchandiser().trim() : null;
        if (!StringUtils.hasText(name)) {
            order.setMerchandiserId(null);
            return;
        }
        Long resolved = resolveUserIdByName(order.getTenantId(), name);
        if (resolved != null) {
            order.setMerchandiserId(resolved);
        }
    }
}
