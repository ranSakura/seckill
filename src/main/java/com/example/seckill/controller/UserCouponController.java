package com.example.seckill.controller;

import com.example.seckill.common.PageResult;
import com.example.seckill.common.Result;
import com.example.seckill.security.UserContext;
import com.example.seckill.service.UserCouponQueryService;
import com.example.seckill.vo.UserCouponVO;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.RequiredArgsConstructor;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 我的优惠券接口，仅允许登录用户访问自己的券。
 */
@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
@Validated
@Tag(name = "优惠券", description = "我的优惠券查询（需要登录）")
public class UserCouponController {

    private final UserCouponQueryService userCouponQueryService;

    @GetMapping("/users/me/coupons")
    @Operation(summary = "查询我的优惠券",
            description = "分页返回当前用户已领取的优惠券，按领取时间倒序；支付成功后自动发券。")
    public Result<PageResult<UserCouponVO>> myCoupons(
            @Parameter(description = "页码，从 1 开始")
            @RequestParam(defaultValue = "1") @Min(value = 1, message = "页码必须大于 0") int page,
            @Parameter(description = "每页条数，1-50")
            @RequestParam(defaultValue = "10")
            @Min(value = 1, message = "每页条数需在 1-50 之间")
            @Max(value = 50, message = "每页条数需在 1-50 之间") int size) {
        Long userId = UserContext.require().userId();
        return Result.success(userCouponQueryService.listMyCoupons(userId, page, size));
    }
}
