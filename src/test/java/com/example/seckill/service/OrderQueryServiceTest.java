package com.example.seckill.service;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.example.seckill.common.BizException;
import com.example.seckill.common.ErrorCode;
import com.example.seckill.common.PageResult;
import com.example.seckill.entity.Order;
import com.example.seckill.mapper.OrderMapper;
import com.example.seckill.util.RedisKeys;
import com.example.seckill.vo.OrderVO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class OrderQueryServiceTest {

    private static final Long USER_ID = 2L;
    private static final String ORDER_NO = "S2026122323010100000001";

    @Mock
    private OrderMapper orderMapper;
    @Mock
    private StringRedisTemplate redisTemplate;
    @Mock
    private ValueOperations<String, String> valueOperations;

    private OrderQueryService orderQueryService;

    @BeforeEach
    void setUp() {
        orderQueryService = new OrderQueryService(orderMapper, redisTemplate);
    }

    @Test
    void persistedOwnOrderReturnsDatabaseStatus() {
        when(orderMapper.selectByOrderNo(ORDER_NO)).thenReturn(order());

        OrderVO vo = orderQueryService.getOrder(ORDER_NO, USER_ID);

        assertEquals(ORDER_NO, vo.getOrderNo());
        assertEquals("PENDING", vo.getStatus());
        assertEquals("待支付", vo.getStatusText());
        assertEquals(new BigDecimal("0.01"), vo.getAmount());
        assertEquals(1L, vo.getActivityId());
        assertNotNull(vo.getExpireAt());
        verifyNoInteractions(redisTemplate);
    }

    @Test
    void otherUsersOrderIsHiddenAsNotFound() {
        when(orderMapper.selectByOrderNo(ORDER_NO)).thenReturn(order());

        BizException exception = assertThrows(BizException.class,
                () -> orderQueryService.getOrder(ORDER_NO, 999L));

        assertEquals(ErrorCode.NOT_FOUND, exception.getErrorCode());
        verifyNoInteractions(redisTemplate);
    }

    @Test
    void unpersistedOwnQueuedOrderReturnsQueued() {
        when(orderMapper.selectByOrderNo(ORDER_NO)).thenReturn(null);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get(RedisKeys.queuedOrderKey(ORDER_NO))).thenReturn("2");

        OrderVO vo = orderQueryService.getOrder(ORDER_NO, USER_ID);

        assertEquals(ORDER_NO, vo.getOrderNo());
        assertEquals("QUEUED", vo.getStatus());
        assertEquals("排队中", vo.getStatusText());
        assertNull(vo.getAmount());
    }

    @Test
    void unpersistedQueuedOrderIsHiddenFromOtherUsers() {
        when(orderMapper.selectByOrderNo(ORDER_NO)).thenReturn(null);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get(RedisKeys.queuedOrderKey(ORDER_NO))).thenReturn("2");

        BizException exception = assertThrows(BizException.class,
                () -> orderQueryService.getOrder(ORDER_NO, 999L));

        assertEquals(ErrorCode.NOT_FOUND, exception.getErrorCode());
    }

    @Test
    void redisFailureWhileCheckingQueuedReturnsSystemError() {
        when(orderMapper.selectByOrderNo(ORDER_NO)).thenReturn(null);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get(RedisKeys.queuedOrderKey(ORDER_NO)))
                .thenThrow(new RuntimeException("redis down"));

        BizException exception = assertThrows(BizException.class,
                () -> orderQueryService.getOrder(ORDER_NO, USER_ID));

        assertEquals(ErrorCode.SYSTEM_ERROR, exception.getErrorCode());
    }

    @Test
    void listMyOrdersMapsPageAndStatus() {
        Order order = order();
        Page<Order> page = new Page<>(2, 10, 21);
        page.setRecords(List.of(order));
        doReturn(page).when(orderMapper).selectPage(any(Page.class), any());

        PageResult<OrderVO> result = orderQueryService.listMyOrders(USER_ID, 2, 10);

        assertEquals(1, result.getRecords().size());
        assertEquals(21, result.getTotal());
        assertEquals(2, result.getPage());
        assertEquals(10, result.getSize());
        assertEquals(3, result.getPages());
        assertEquals("PENDING", result.getRecords().get(0).getStatus());
    }

    @Test
    void invalidPaginationIsRejected() {
        BizException pageException = assertThrows(BizException.class,
                () -> orderQueryService.listMyOrders(USER_ID, 0, 10));
        assertEquals(ErrorCode.PARAM_ERROR, pageException.getErrorCode());

        BizException sizeException = assertThrows(BizException.class,
                () -> orderQueryService.listMyOrders(USER_ID, 1, 51));
        assertEquals(ErrorCode.PARAM_ERROR, sizeException.getErrorCode());
        verifyNoInteractions(orderMapper);
    }

    private Order order() {
        Order order = new Order();
        order.setId(10L);
        order.setOrderNo(ORDER_NO);
        order.setUserId(USER_ID);
        order.setActivityId(1L);
        order.setCouponId(5L);
        order.setAmount(new BigDecimal("0.01"));
        order.setStatus(0);
        order.setExpireAt(LocalDateTime.now().plusMinutes(30));
        order.setCreatedAt(LocalDateTime.now());
        return order;
    }
}
