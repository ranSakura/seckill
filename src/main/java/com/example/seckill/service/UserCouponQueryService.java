package com.example.seckill.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.example.seckill.common.BizException;
import com.example.seckill.common.ErrorCode;
import com.example.seckill.common.PageResult;
import com.example.seckill.common.UserCouponStatus;
import com.example.seckill.entity.UserCoupon;
import com.example.seckill.mapper.UserCouponMapper;
import com.example.seckill.vo.UserCouponVO;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 我的优惠券查询：按领取时间倒序分页。
 */
@Service
@RequiredArgsConstructor
public class UserCouponQueryService {

    private static final int MAX_PAGE_SIZE = 50;

    private final UserCouponMapper userCouponMapper;

    public PageResult<UserCouponVO> listMyCoupons(Long userId, int page, int size) {
        if (userId == null) {
            throw new BizException(ErrorCode.UNAUTHORIZED, "请先登录");
        }
        if (page < 1) {
            throw new BizException(ErrorCode.PARAM_ERROR, "页码必须大于 0");
        }
        if (size < 1 || size > MAX_PAGE_SIZE) {
            throw new BizException(ErrorCode.PARAM_ERROR, "每页条数需在 1-" + MAX_PAGE_SIZE + " 之间");
        }

        LambdaQueryWrapper<UserCoupon> wrapper = Wrappers.<UserCoupon>lambdaQuery()
                .eq(UserCoupon::getUserId, userId)
                .orderByDesc(UserCoupon::getReceivedAt)
                .orderByDesc(UserCoupon::getId);
        Page<UserCoupon> pageResult = userCouponMapper.selectPage(new Page<>(page, size), wrapper);
        List<UserCouponVO> records = pageResult.getRecords().stream().map(this::toVO).toList();
        return PageResult.of(records, pageResult.getTotal(), page, size);
    }

    private UserCouponVO toVO(UserCoupon coupon) {
        return UserCouponVO.builder()
                .orderNo(coupon.getOrderNo())
                .couponId(coupon.getCouponId())
                .faceValue(coupon.getFaceValue())
                .status(coupon.getStatus())
                .statusText(UserCouponStatus.descOf(coupon.getStatus()))
                .receivedAt(coupon.getReceivedAt())
                .build();
    }
}
