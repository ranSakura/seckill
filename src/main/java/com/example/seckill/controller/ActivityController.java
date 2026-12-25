package com.example.seckill.controller;

import com.example.seckill.common.PageResult;
import com.example.seckill.common.Result;
import com.example.seckill.service.ActivityService;
import com.example.seckill.vo.ActivityVO;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Positive;
import lombok.RequiredArgsConstructor;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 公开活动查询接口。
 */
@RestController
@RequestMapping("/api/v1/activities")
@RequiredArgsConstructor
@Validated
@Tag(name = "活动查询", description = "公开的秒杀活动列表与详情")
public class ActivityController {

    private final ActivityService activityService;

    @GetMapping
    @Operation(summary = "分页查询活动列表", description = "公开接口。仅返回已发布/已结束的活动，不包含草稿。")
    public Result<PageResult<ActivityVO>> list(
            @Parameter(description = "页码，从 1 开始")
            @RequestParam(defaultValue = "1") @Min(value = 1, message = "页码必须大于 0") int page,
            @Parameter(description = "每页条数，1-50")
            @RequestParam(defaultValue = "10")
            @Min(value = 1, message = "每页条数需在 1-50 之间")
            @Max(value = 50, message = "每页条数需在 1-50 之间") int size) {
        return Result.success(activityService.listActivities(page, size));
    }

    @GetMapping("/{id}")
    @Operation(summary = "查询活动详情", description = "公开接口。优先读 Redis 活动详情缓存，空值缓存防穿透，剩余库存以 seckill:stock:{id} 为准。")
    public Result<ActivityVO> detail(
            @Parameter(description = "活动ID") @PathVariable @Positive(message = "活动ID不合法") Long id) {
        return Result.success(activityService.getActivityDetail(id));
    }
}
