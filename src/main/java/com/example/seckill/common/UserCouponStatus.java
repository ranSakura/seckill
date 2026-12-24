package com.example.seckill.common;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * 用户优惠券状态。
 */
@Getter
@RequiredArgsConstructor
public enum UserCouponStatus {

    UNUSED(0, "未使用"),
    USED(1, "已使用"),
    EXPIRED(2, "已过期");

    private final int code;
    private final String desc;

    public static String descOf(Integer code) {
        if (code == null) {
            return "未知";
        }
        for (UserCouponStatus status : values()) {
            if (status.code == code) {
                return status.desc;
            }
        }
        return "未知";
    }

    public static String nameOf(Integer code) {
        if (code == null) {
            return "UNKNOWN";
        }
        for (UserCouponStatus status : values()) {
            if (status.code == code) {
                return status.name();
            }
        }
        return "UNKNOWN";
    }
}
