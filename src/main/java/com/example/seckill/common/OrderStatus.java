package com.example.seckill.common;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * 数据库订单状态。
 */
@Getter
@RequiredArgsConstructor
public enum OrderStatus {

    PENDING(0, "待支付"),
    PAID(1, "已支付"),
    CLOSED(2, "已关闭");

    private final int code;
    private final String desc;

    public static String descOf(Integer code) {
        if (code == null) {
            return "未知";
        }
        for (OrderStatus status : values()) {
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
        for (OrderStatus status : values()) {
            if (status.code == code) {
                return status.name();
            }
        }
        return "UNKNOWN";
    }
}
