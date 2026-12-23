package com.example.seckill.common;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * 活动状态。
 */
@Getter
@RequiredArgsConstructor
public enum ActivityStatus {

    DRAFT(0, "草稿"),
    PUBLISHED(1, "已发布"),
    ENDED(2, "已结束");

    private final int code;
    private final String desc;

    public static String descOf(Integer code) {
        if (code == null) {
            return "未知";
        }
        for (ActivityStatus status : values()) {
            if (status.code == code) {
                return status.desc;
            }
        }
        return "未知";
    }
}
