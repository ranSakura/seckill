package com.example.seckill.service;

import com.example.seckill.common.OrderStatus;
import com.example.seckill.config.OrderProperties;
import com.example.seckill.entity.Order;
import com.example.seckill.mapper.OrderMapper;
import com.example.seckill.mapper.SeckillCouponMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class OrderCloseServiceTest {

    private static final String ORDER_NO = "S1";

    @Mock
    private OrderMapper orderMapper;
    @Mock
    private SeckillCouponMapper seckillCouponMapper;
    @Mock
    private RedisLuaScripts redisLuaScripts;

    private OrderProperties orderProperties;
    private OrderCloseService orderCloseService;

    @BeforeEach
    void setUp() {
        orderProperties = new OrderProperties();
        orderProperties.setConsumerMaxAttempts(1);
        orderProperties.setConsumerRetryBackoff(Duration.ofMillis(1));
        orderCloseService = new OrderCloseService(orderMapper, seckillCouponMapper,
                redisLuaScripts, orderProperties);
    }

    @Test
    void expiredPendingOrderClosesRestoresDbAndRedis() {
        LocalDateTime now = LocalDateTime.now();
        Order order = order();
        when(orderMapper.closeIfUnpaid(ORDER_NO, now)).thenReturn(1);
        when(orderMapper.selectByOrderNo(ORDER_NO)).thenReturn(order);
        when(seckillCouponMapper.increaseStock(5L, 1L)).thenReturn(1);
        when(redisLuaScripts.executeRestoreStock(1L, ORDER_NO)).thenReturn(1L);

        Order result = orderCloseService.closeOrder(ORDER_NO, now);

        assertNotNull(result);
        assertEquals(OrderStatus.CLOSED.getCode(), result.getStatus());
        assertEquals(now, result.getClosedAt());
        verify(orderMapper).closeIfUnpaid(ORDER_NO, now);
        verify(seckillCouponMapper).increaseStock(5L, 1L);
        verify(redisLuaScripts).executeRestoreStock(1L, ORDER_NO);
    }

    @Test
    void alreadyPaidOrClosedOrderIsNoOp() {
        LocalDateTime now = LocalDateTime.now();
        when(orderMapper.closeIfUnpaid(ORDER_NO, now)).thenReturn(0);

        Order result = orderCloseService.closeOrder(ORDER_NO, now);

        assertNull(result);
        verify(orderMapper, never()).selectByOrderNo(ORDER_NO);
        verifyNoInteractions(seckillCouponMapper, redisLuaScripts);
    }

    @Test
    void stockRestoreFailureThrowsToRollbackClose() {
        LocalDateTime now = LocalDateTime.now();
        when(orderMapper.closeIfUnpaid(ORDER_NO, now)).thenReturn(1);
        when(orderMapper.selectByOrderNo(ORDER_NO)).thenReturn(order());
        when(seckillCouponMapper.increaseStock(5L, 1L)).thenReturn(0);

        assertThrows(IllegalStateException.class, () -> orderCloseService.closeOrder(ORDER_NO, now));

        verifyNoInteractions(redisLuaScripts);
    }

    @Test
    void redisFailureIsRetriedAndDoesNotUndoCommittedClose() {
        orderProperties.setConsumerMaxAttempts(2);
        when(orderMapper.closeIfUnpaid(eq(ORDER_NO), any(LocalDateTime.class))).thenReturn(1);
        when(orderMapper.selectByOrderNo(ORDER_NO)).thenReturn(order());
        when(seckillCouponMapper.increaseStock(5L, 1L)).thenReturn(1);
        when(redisLuaScripts.executeRestoreStock(1L, ORDER_NO))
                .thenThrow(new RuntimeException("redis down"));

        Order result = orderCloseService.closeOrder(ORDER_NO, LocalDateTime.now());

        assertNotNull(result);
        verify(redisLuaScripts, times(2)).executeRestoreStock(1L, ORDER_NO);
    }

    @Test
    void redisIdempotentMarkerDoesNotRetry() {
        orderProperties.setConsumerMaxAttempts(2);
        when(orderMapper.closeIfUnpaid(eq(ORDER_NO), any(LocalDateTime.class))).thenReturn(1);
        when(orderMapper.selectByOrderNo(ORDER_NO)).thenReturn(order());
        when(seckillCouponMapper.increaseStock(5L, 1L)).thenReturn(1);
        when(redisLuaScripts.executeRestoreStock(1L, ORDER_NO)).thenReturn(0L);

        assertNotNull(orderCloseService.closeOrder(ORDER_NO, LocalDateTime.now()));

        verify(redisLuaScripts, times(1)).executeRestoreStock(1L, ORDER_NO);
    }

    @Test
    void missingStockKeySkipsRetryAndReturnsClosedOrder() {
        orderProperties.setConsumerMaxAttempts(2);
        when(orderMapper.closeIfUnpaid(eq(ORDER_NO), any(LocalDateTime.class))).thenReturn(1);
        when(orderMapper.selectByOrderNo(ORDER_NO)).thenReturn(order());
        when(seckillCouponMapper.increaseStock(5L, 1L)).thenReturn(1);
        when(redisLuaScripts.executeRestoreStock(1L, ORDER_NO)).thenReturn(2L);

        assertNotNull(orderCloseService.closeOrder(ORDER_NO, LocalDateTime.now()));

        verify(redisLuaScripts, times(1)).executeRestoreStock(1L, ORDER_NO);
    }

    @Test
    void blankOrderNoIsIgnored() {
        assertNull(orderCloseService.closeOrder(" ", LocalDateTime.now()));
        verifyNoInteractions(orderMapper, seckillCouponMapper, redisLuaScripts);
    }

    @Test
    void redisRestoreRunsOnlyAfterTransactionCommit() {
        when(orderMapper.closeIfUnpaid(eq(ORDER_NO), any(LocalDateTime.class))).thenReturn(1);
        when(orderMapper.selectByOrderNo(ORDER_NO)).thenReturn(order());
        when(seckillCouponMapper.increaseStock(5L, 1L)).thenReturn(1);
        when(redisLuaScripts.executeRestoreStock(1L, ORDER_NO)).thenReturn(1L);

        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            Order result = orderCloseService.closeOrder(ORDER_NO, LocalDateTime.now());
            assertNotNull(result);

            verify(redisLuaScripts, never()).executeRestoreStock(anyLong(), anyString());
            List<TransactionSynchronization> synchronizations =
                    TransactionSynchronizationManager.getSynchronizations();
            assertEquals(1, synchronizations.size());

            synchronizations.forEach(TransactionSynchronization::afterCommit);

            verify(redisLuaScripts).executeRestoreStock(1L, ORDER_NO);
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
        assertTrue(true);
    }

    private Order order() {
        Order order = new Order();
        order.setId(10L);
        order.setOrderNo(ORDER_NO);
        order.setUserId(2L);
        order.setActivityId(1L);
        order.setCouponId(5L);
        order.setStatus(OrderStatus.PENDING.getCode());
        order.setExpireAt(LocalDateTime.now().minusMinutes(1));
        return order;
    }
}
