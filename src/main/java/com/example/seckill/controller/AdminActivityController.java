package com.example.seckill.controller;

import com.example.seckill.common.Result;
import com.example.seckill.dto.CreateActivityRequest;
import com.example.seckill.service.AdminActivityService;
import com.example.seckill.vo.ActivityVO;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 管理端活动接口，需要 ADMIN 角色。
 */
@RestController
@RequestMapping("/api/v1/admin/activities")
@RequiredArgsConstructor
@Tag(name = "管理端活动", description = "创建活动、发布并预热 Redis 库存（需要 ADMIN 角色）")
public class AdminActivityController {

    private final AdminActivityService adminActivityService;

    @PostMapping
    @Operation(summary = "创建活动", description = "需要 ADMIN。活动与优惠券在同一数据库事务中创建，初始状态为草稿 (0)，不写 Redis。")
    public Result<ActivityVO> create(@Valid @RequestBody CreateActivityRequest request) {
        return Result.success(adminActivityService.createActivity(request));
    }

    @PostMapping("/{id}/publish")
    @Operation(summary = "发布活动并预热库存", description = "需要 ADMIN。CAS 将状态从草稿改为已发布，随后预热 seckill:stock:{id} 并清理活动详情缓存。")
    public Result<ActivityVO> publish(@Parameter(description = "活动ID") @PathVariable Long id) {
        return Result.success(adminActivityService.publishActivity(id));
    }
}
