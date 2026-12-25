package com.example.seckill.controller;

import com.example.seckill.common.Result;
import com.example.seckill.service.ActivityStatsService;
import com.example.seckill.vo.ActivityStatsVO;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Positive;
import lombok.RequiredArgsConstructor;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 管理端活动库存/订单对账接口。
 */
@RestController
@RequestMapping("/api/v1/admin/activities")
@RequiredArgsConstructor
@Validated
@Tag(name = "管理端统计", description = "活动 Redis/数据库库存与订单统计（需要 ADMIN 角色）")
public class AdminStatsController {

    private final ActivityStatsService activityStatsService;

    @GetMapping("/{id}/stats")
    @Operation(summary = "活动库存与订单统计", description = "需要 ADMIN。用于对账验收；Redis 不可用时 redisStock/redisUsers 为 null。")
    public Result<ActivityStatsVO> stats(
            @Parameter(description = "活动ID") @PathVariable @Positive(message = "活动ID不合法") Long id) {
        return Result.success(activityStatsService.getStats(id));
    }
}
