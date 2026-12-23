package com.example.seckill.service;

import com.example.seckill.common.ActivityStatus;
import com.example.seckill.entity.Activity;
import com.example.seckill.entity.SeckillCoupon;
import com.example.seckill.vo.ActivityVO;
import org.springframework.stereotype.Component;

/**
 * 活动实体 -> 响应对象组装器，避免查询侧与管理端重复拼装字段。
 */
@Component
public class ActivityAssembler {

    /**
     * @param availableStock 传入时覆盖券表库存（例如管理端刚创建的库存）；为空时使用券表库存
     */
    public ActivityVO toVO(Activity activity, SeckillCoupon coupon, Integer availableStock) {
        ActivityVO.ActivityVOBuilder builder = ActivityVO.builder()
                .id(activity.getId())
                .title(activity.getTitle())
                .description(activity.getDescription())
                .startTime(activity.getStartTime())
                .endTime(activity.getEndTime())
                .status(activity.getStatus())
                .statusText(ActivityStatus.descOf(activity.getStatus()));
        if (coupon != null) {
            builder.couponId(coupon.getId())
                    .couponName(coupon.getName())
                    .faceValue(coupon.getFaceValue())
                    .price(coupon.getPrice())
                    .totalStock(coupon.getTotalStock())
                    .availableStock(availableStock != null ? availableStock : coupon.getAvailableStock());
        }
        return builder.build();
    }
}
