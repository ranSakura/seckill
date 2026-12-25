package com.example.seckill.controller;

import com.example.seckill.common.PageResult;
import com.example.seckill.common.Result;
import com.example.seckill.security.UserContext;
import com.example.seckill.service.OrderPaymentService;
import com.example.seckill.service.OrderQueryService;
import com.example.seckill.vo.OrderVO;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 订单接口：查询、我的订单与模拟支付，仅允许登录用户操作自己的订单。
 */
@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
@Validated
@Tag(name = "订单", description = "订单查询、我的订单与模拟支付（需要登录）")
public class OrderController {

    private final OrderQueryService orderQueryService;
    private final OrderPaymentService orderPaymentService;

    @GetMapping("/orders/{orderNo}")
    @Operation(summary = "查询订单详情",
            description = "查询本人订单。若订单尚未落库且 queued 快照存在，返回 status=QUEUED；" +
                    "他人订单统一返回 4040。")
    public Result<OrderVO> detail(
            @Parameter(description = "订单号")
            @PathVariable @NotBlank(message = "订单号不能为空")
            @Size(max = 64, message = "订单号长度不能超过 64") String orderNo) {
        Long userId = UserContext.require().userId();
        return Result.success(orderQueryService.getOrder(orderNo, userId));
    }

    @GetMapping("/users/me/orders")
    @Operation(summary = "查询我的订单",
            description = "分页返回当前用户已落库的订单，不包含尚在排队中的订单。")
    public Result<PageResult<OrderVO>> myOrders(
            @Parameter(description = "页码，从 1 开始")
            @RequestParam(defaultValue = "1") @Min(value = 1, message = "页码必须大于 0") int page,
            @Parameter(description = "每页条数，1-50")
            @RequestParam(defaultValue = "10")
            @Min(value = 1, message = "每页条数需在 1-50 之间")
            @Max(value = 50, message = "每页条数需在 1-50 之间") int size) {
        Long userId = UserContext.require().userId();
        return Result.success(orderQueryService.listMyOrders(userId, page, size));
    }

    @PostMapping("/orders/{orderNo}/pay")
    @Operation(summary = "模拟支付",
            description = "仅本人、待支付且未超过支付截止时间的订单可支付；支付成功发一张用户券。" +
                    "对已支付订单重复调用幂等返回成功且不重复发券；已关闭或已过期返回 6004。")
    public Result<OrderVO> pay(
            @Parameter(description = "订单号")
            @PathVariable @NotBlank(message = "订单号不能为空")
            @Size(max = 64, message = "订单号长度不能超过 64") String orderNo) {
        Long userId = UserContext.require().userId();
        OrderPaymentService.PaymentResult result = orderPaymentService.payOrder(orderNo, userId);
        String message = result.alreadyPaid() ? "订单已支付，无需重复支付" : "支付成功，优惠券已发放";
        return Result.success(message, orderQueryService.toVO(result.order()));
    }
}
