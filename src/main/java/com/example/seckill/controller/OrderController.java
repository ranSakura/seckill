package com.example.seckill.controller;

import com.example.seckill.common.PageResult;
import com.example.seckill.common.Result;
import com.example.seckill.security.UserContext;
import com.example.seckill.service.OrderQueryService;
import com.example.seckill.vo.OrderVO;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 订单查询接口：仅允许登录用户查询自己的订单。
 */
@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
@Tag(name = "订单查询", description = "单条订单与我的订单分页查询（需要登录）")
public class OrderController {

    private final OrderQueryService orderQueryService;

    @GetMapping("/orders/{orderNo}")
    @Operation(summary = "查询订单详情",
            description = "查询本人订单。若订单尚未落库且 queued 快照存在，返回 status=QUEUED；" +
                    "他人订单统一返回 4040。")
    public Result<OrderVO> detail(
            @Parameter(description = "订单号") @PathVariable String orderNo) {
        Long userId = UserContext.require().userId();
        return Result.success(orderQueryService.getOrder(orderNo, userId));
    }

    @GetMapping("/users/me/orders")
    @Operation(summary = "查询我的订单",
            description = "分页返回当前用户已落库的订单，不包含尚在排队中的订单。")
    public Result<PageResult<OrderVO>> myOrders(
            @Parameter(description = "页码，从 1 开始") @RequestParam(defaultValue = "1") int page,
            @Parameter(description = "每页条数，1-50") @RequestParam(defaultValue = "10") int size) {
        Long userId = UserContext.require().userId();
        return Result.success(orderQueryService.listMyOrders(userId, page, size));
    }
}
