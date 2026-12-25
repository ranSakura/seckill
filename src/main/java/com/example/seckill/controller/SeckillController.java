package com.example.seckill.controller;

import com.example.seckill.common.Result;
import com.example.seckill.security.UserContext;
import com.example.seckill.service.SeckillService;
import com.example.seckill.vo.SeckillResultVO;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Positive;
import lombok.RequiredArgsConstructor;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 秒杀抢购接口。
 */
@RestController
@RequestMapping("/api/v1/seckill")
@RequiredArgsConstructor
@Validated
@Tag(name = "秒杀抢购", description = "登录用户提交抢购请求，Redis+Lua 预扣后进入 RabbitMQ 异步下单队列")
public class SeckillController {

    private final SeckillService seckillService;

    @PostMapping("/{activityId}/orders")
    @Operation(summary = "提交抢购订单",
            description = "需要登录。单用户任意连续 1 秒内最多 5 次。成功或重复提交均返回 code=0、status=QUEUED；" +
                    "售罄返回 6003，未开始 6001，已结束 6002，限流 4290。")
    public Result<SeckillResultVO> create(
            @Parameter(description = "活动ID") @PathVariable @Positive(message = "活动ID不合法") Long activityId) {
        Long userId = UserContext.require().userId();
        SeckillService.SeckillOutcome outcome = seckillService.seckill(activityId, userId);
        return Result.success(outcome.message(), outcome.data());
    }
}
