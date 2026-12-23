package com.example.seckill.mq;

import com.example.seckill.common.BizException;
import com.example.seckill.common.ErrorCode;
import com.example.seckill.config.OrderProperties;
import com.example.seckill.entity.Order;
import com.example.seckill.mapper.OrderMapper;
import com.example.seckill.service.OrderCreationService;
import com.example.seckill.service.RedisLuaScripts;
import com.example.seckill.util.RedisKeys;
import com.rabbitmq.client.Channel;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class OrderMessageConsumerTest {

    private static final long DELIVERY_TAG = 7L;
    private static final String ORDER_NO = "S1";

    @Mock
    private OrderCreationService orderCreationService;
    @Mock
    private OrderMapper orderMapper;
    @Mock
    private RedisLuaScripts redisLuaScripts;
    @Mock
    private StringRedisTemplate redisTemplate;
    @Mock
    private Channel channel;

    private OrderMessageConsumer consumer;

    @BeforeEach
    void setUp() {
        OrderProperties properties = new OrderProperties();
        properties.setConsumerMaxAttempts(2);
        properties.setConsumerRetryBackoff(Duration.ofMillis(1));
        consumer = new OrderMessageConsumer(orderCreationService, orderMapper, redisLuaScripts,
                redisTemplate, properties);
    }

    @Test
    void successDeletesQueuedSnapshotAndAcks() throws Exception {
        consumer.onOrderMessage(message(), channel, DELIVERY_TAG);

        verify(orderCreationService).createOrder(any(OrderMessage.class));
        verify(redisTemplate).delete(RedisKeys.queuedOrderKey(ORDER_NO));
        verify(channel).basicAck(DELIVERY_TAG, false);
        verify(channel, never()).basicNack(anyLong(), anyBoolean(), anyBoolean());
        verifyNoInteractions(redisLuaScripts);
    }

    @Test
    void businessFailureCompensatesRedisAndAcks() throws Exception {
        doThrow(new BizException(ErrorCode.STOCK_EMPTY))
                .when(orderCreationService).createOrder(any(OrderMessage.class));
        when(redisLuaScripts.executeRollback(1L, 2L, ORDER_NO)).thenReturn(1L);

        consumer.onOrderMessage(message(), channel, DELIVERY_TAG);

        verify(redisLuaScripts).executeRollback(1L, 2L, ORDER_NO);
        verify(redisTemplate).delete(RedisKeys.queuedOrderKey(ORDER_NO));
        verify(channel).basicAck(DELIVERY_TAG, false);
        verify(channel, never()).basicNack(anyLong(), anyBoolean(), anyBoolean());
    }

    @Test
    void systemFailureRetriesThenRejectsToDeadLetterQueue() throws Exception {
        doThrow(new RuntimeException("db down"))
                .when(orderCreationService).createOrder(any(OrderMessage.class));

        consumer.onOrderMessage(message(), channel, DELIVERY_TAG);

        verify(orderCreationService, times(2)).createOrder(any(OrderMessage.class));
        verify(channel).basicNack(DELIVERY_TAG, false, false);
        verify(channel, never()).basicAck(anyLong(), anyBoolean());
        verify(redisTemplate, never()).delete(anyString());
        verifyNoInteractions(redisLuaScripts);
    }

    @Test
    void transientSystemFailureSucceedsOnRetry() throws Exception {
        doThrow(new RuntimeException("transient"))
                .doNothing()
                .when(orderCreationService).createOrder(any(OrderMessage.class));

        consumer.onOrderMessage(message(), channel, DELIVERY_TAG);

        verify(orderCreationService, times(2)).createOrder(any(OrderMessage.class));
        verify(channel).basicAck(DELIVERY_TAG, false);
        verify(channel, never()).basicNack(anyLong(), anyBoolean(), anyBoolean());
    }

    @Test
    void duplicateOrderNoIsTreatedAsIdempotentSuccess() throws Exception {
        doThrow(new DuplicateKeyException("uk_order_no"))
                .when(orderCreationService).createOrder(any(OrderMessage.class));
        when(orderMapper.selectByOrderNo(ORDER_NO)).thenReturn(new Order());

        consumer.onOrderMessage(message(), channel, DELIVERY_TAG);

        verify(orderMapper).selectByOrderNo(ORDER_NO);
        verify(redisTemplate).delete(RedisKeys.queuedOrderKey(ORDER_NO));
        verify(channel).basicAck(DELIVERY_TAG, false);
        verifyNoInteractions(redisLuaScripts);
    }

    @Test
    void otherUniqueConflictIsCompensatedAsBusinessFailure() throws Exception {
        doThrow(new DuplicateKeyException("uk_user_activity"))
                .when(orderCreationService).createOrder(any(OrderMessage.class));
        when(orderMapper.selectByOrderNo(ORDER_NO)).thenReturn(null);
        when(redisLuaScripts.executeRollback(1L, 2L, ORDER_NO)).thenReturn(0L);

        consumer.onOrderMessage(message(), channel, DELIVERY_TAG);

        verify(redisLuaScripts).executeRollback(1L, 2L, ORDER_NO);
        verify(redisTemplate).delete(RedisKeys.queuedOrderKey(ORDER_NO));
        verify(channel).basicAck(DELIVERY_TAG, false);
    }

    @Test
    void failedCompensationRetriesThenRejectsToDeadLetterQueue() throws Exception {
        doThrow(new BizException(ErrorCode.STOCK_EMPTY))
                .when(orderCreationService).createOrder(any(OrderMessage.class));
        when(redisLuaScripts.executeRollback(1L, 2L, ORDER_NO))
                .thenThrow(new RuntimeException("redis down"));

        consumer.onOrderMessage(message(), channel, DELIVERY_TAG);

        verify(redisLuaScripts, times(2)).executeRollback(1L, 2L, ORDER_NO);
        verify(channel).basicNack(DELIVERY_TAG, false, false);
        verify(channel, never()).basicAck(anyLong(), anyBoolean());
    }

    @Test
    void invalidMessageGoesToDeadLetterQueue() throws Exception {
        OrderMessage invalid = message();
        invalid.setUserId(null);

        consumer.onOrderMessage(invalid, channel, DELIVERY_TAG);

        verify(channel).basicNack(DELIVERY_TAG, false, false);
        verify(channel, never()).basicAck(anyLong(), anyBoolean());
        verifyNoInteractions(orderCreationService);
        verifyNoInteractions(redisLuaScripts);
    }

    private OrderMessage message() {
        return OrderMessage.builder()
                .orderNo(ORDER_NO)
                .userId(2L)
                .activityId(1L)
                .couponId(5L)
                .amount(new BigDecimal("0.01"))
                .createTime(LocalDateTime.now())
                .build();
    }
}
