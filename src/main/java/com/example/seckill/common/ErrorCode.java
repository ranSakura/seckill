package com.example.seckill.common;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * 统一业务错误码。
 *
 * <p>约定：HTTP 状态码统一返回 200，业务结果由响应体中的 code 表达。</p>
 */
@Getter
@RequiredArgsConstructor
public enum ErrorCode {

    SUCCESS(0, "success"),

    PARAM_ERROR(4001, "参数校验失败"),
    UNAUTHORIZED(4010, "未登录或登录已失效"),
    FORBIDDEN(4030, "无权限"),
    NOT_FOUND(4040, "资源不存在"),
    CONFLICT(4090, "请求冲突或重复提交"),
    TOO_MANY_REQUESTS(4290, "请求过于频繁，请稍后重试"),
    SYSTEM_ERROR(5000, "系统异常，请稍后重试"),

    ACTIVITY_NOT_STARTED(6001, "活动未开始"),
    ACTIVITY_ENDED(6002, "活动已结束"),
    STOCK_EMPTY(6003, "优惠券已抢光"),
    ORDER_STATUS_INVALID(6004, "订单状态不允许当前操作");

    private final int code;
    private final String message;
}
