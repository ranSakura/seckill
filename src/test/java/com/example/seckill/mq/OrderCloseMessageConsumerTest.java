package com.example.seckill.mq;

import com.example.seckill.config.OrderProperties;
import com.example.seckill.entity.Order;
import com.example.seckill.service.OrderCloseService;
import com.rabbitmq.client.Channel;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Duration;
import java.time.LocalDateTime;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class OrderCloseMessageConsumerTest {

    private static final long DELIVERY_TAG = 9L;
    private static final String ORDER_NO = "S1";

    @Mock
    private OrderCloseService orderCloseService;
    @Mock
    private Channel channel;

    private OrderCloseMessageConsumer consumer;

    @BeforeEach
    void setUp() {
        OrderProperties properties = new OrderProperties();
        properties.setConsumerMaxAttempts(2);
        properties.setConsumerRetryBackoff(Duration.ofMillis(1));
        consumer = new OrderCloseMessageConsumer(orderCloseService, properties);
    }

    @Test
    void successfulCloseAcks() throws Exception {
        when(orderCloseService.closeOrder(eq(ORDER_NO), any(LocalDateTime.class))).thenReturn(new Order());

        consumer.onMessage(message(), channel, DELIVERY_TAG);

        verify(orderCloseService).closeOrder(eq(ORDER_NO), any(LocalDateTime.class));
        verify(channel).basicAck(DELIVERY_TAG, false);
        verify(channel, never()).basicNack(anyLong(), anyBoolean(), anyBoolean());
    }

    @Test
    void noOpCloseStillAcks() throws Exception {
        when(orderCloseService.closeOrder(eq(ORDER_NO), any(LocalDateTime.class))).thenReturn(null);

        consumer.onMessage(message(), channel, DELIVERY_TAG);

        verify(channel).basicAck(DELIVERY_TAG, false);
        verify(channel, never()).basicNack(anyLong(), anyBoolean(), anyBoolean());
    }

    @Test
    void systemFailureRetriesThenRejectsToDeadLetterQueue() throws Exception {
        doThrow(new RuntimeException("db down"))
                .when(orderCloseService).closeOrder(eq(ORDER_NO), any(LocalDateTime.class));

        consumer.onMessage(message(), channel, DELIVERY_TAG);

        verify(orderCloseService, times(2)).closeOrder(eq(ORDER_NO), any(LocalDateTime.class));
        verify(channel).basicNack(DELIVERY_TAG, false, false);
        verify(channel, never()).basicAck(anyLong(), anyBoolean());
    }

    @Test
    void transientFailureSucceedsOnRetry() throws Exception {
        doThrow(new RuntimeException("transient"))
                .doReturn(new Order())
                .when(orderCloseService).closeOrder(eq(ORDER_NO), any(LocalDateTime.class));

        consumer.onMessage(message(), channel, DELIVERY_TAG);

        verify(orderCloseService, times(2)).closeOrder(eq(ORDER_NO), any(LocalDateTime.class));
        verify(channel).basicAck(DELIVERY_TAG, false);
        verify(channel, never()).basicNack(anyLong(), anyBoolean(), anyBoolean());
    }

    @Test
    void blankOrderNoGoesToDeadLetterQueue() throws Exception {
        OrderCloseMessage invalid = OrderCloseMessage.builder().orderNo(" ").build();

        consumer.onMessage(invalid, channel, DELIVERY_TAG);

        verify(channel).basicNack(DELIVERY_TAG, false, false);
        verify(channel, never()).basicAck(anyLong(), anyBoolean());
        verifyNoInteractions(orderCloseService);
    }

    @Test
    void nullMessageGoesToDeadLetterQueue() throws Exception {
        consumer.onMessage(null, channel, DELIVERY_TAG);

        verify(channel).basicNack(DELIVERY_TAG, false, false);
        verify(channel, never()).basicAck(anyLong(), anyBoolean());
        verifyNoInteractions(orderCloseService);
    }

    private OrderCloseMessage message() {
        return OrderCloseMessage.builder()
                .orderNo(ORDER_NO)
                .expireAt(LocalDateTime.now())
                .build();
    }
}
