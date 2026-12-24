package com.example.seckill.service;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.example.seckill.common.BizException;
import com.example.seckill.common.ErrorCode;
import com.example.seckill.common.PageResult;
import com.example.seckill.entity.UserCoupon;
import com.example.seckill.mapper.UserCouponMapper;
import com.example.seckill.vo.UserCouponVO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.verifyNoInteractions;

@ExtendWith(MockitoExtension.class)
class UserCouponQueryServiceTest {

    private static final Long USER_ID = 2L;

    @Mock
    private UserCouponMapper userCouponMapper;

    private UserCouponQueryService userCouponQueryService;

    @BeforeEach
    void setUp() {
        userCouponQueryService = new UserCouponQueryService(userCouponMapper);
    }

    @Test
    void listMyCouponsMapsPageAndStatusText() {
        LocalDateTime receivedAt = LocalDateTime.now();
        Page<UserCoupon> page = new Page<>(2, 10, 21);
        page.setRecords(List.of(
                coupon("S1", 0, receivedAt),
                coupon("S2", 1, receivedAt),
                coupon("S3", 2, receivedAt)));

        doReturn(page).when(userCouponMapper).selectPage(any(Page.class), any());

        PageResult<UserCouponVO> result = userCouponQueryService.listMyCoupons(USER_ID, 2, 10);

        assertEquals(3, result.getRecords().size());
        assertEquals(21, result.getTotal());
        assertEquals(2, result.getPage());
        assertEquals(10, result.getSize());
        assertEquals(3, result.getPages());
        assertEquals("未使用", result.getRecords().get(0).getStatusText());
        assertEquals("已使用", result.getRecords().get(1).getStatusText());
        assertEquals("已过期", result.getRecords().get(2).getStatusText());
        assertEquals("S1", result.getRecords().get(0).getOrderNo());
        assertEquals(new BigDecimal("10.00"), result.getRecords().get(0).getFaceValue());
        assertEquals(receivedAt, result.getRecords().get(0).getReceivedAt());
    }

    @Test
    void invalidPaginationIsRejected() {
        BizException pageException = assertThrows(BizException.class,
                () -> userCouponQueryService.listMyCoupons(USER_ID, 0, 10));
        assertEquals(ErrorCode.PARAM_ERROR, pageException.getErrorCode());

        BizException sizeException = assertThrows(BizException.class,
                () -> userCouponQueryService.listMyCoupons(USER_ID, 1, 51));
        assertEquals(ErrorCode.PARAM_ERROR, sizeException.getErrorCode());
        verifyNoInteractions(userCouponMapper);
    }

    @Test
    void nullUserIsRejected() {
        BizException exception = assertThrows(BizException.class,
                () -> userCouponQueryService.listMyCoupons(null, 1, 10));

        assertEquals(ErrorCode.UNAUTHORIZED, exception.getErrorCode());
        verifyNoInteractions(userCouponMapper);
    }

    private UserCoupon coupon(String orderNo, int status, LocalDateTime receivedAt) {
        return UserCoupon.builder()
                .id(10L)
                .userId(USER_ID)
                .couponId(5L)
                .orderNo(orderNo)
                .faceValue(new BigDecimal("10.00"))
                .status(status)
                .receivedAt(receivedAt)
                .build();
    }
}
