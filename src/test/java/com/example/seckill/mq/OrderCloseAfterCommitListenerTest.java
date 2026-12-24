package com.example.seckill.mq;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class OrderCloseAfterCommitListenerTest {

    @Mock
    private OrderCloseMessageProducer producer;

    private OrderCloseAfterCommitListener listener;

    @BeforeEach
    void setUp() {
        listener = new OrderCloseAfterCommitListener(producer);
    }

    @Test
    void translatesOrderCreatedEventToDelayMessage() {
        LocalDateTime expireAt = LocalDateTime.now().plusSeconds(30);
        when(producer.send(any(OrderCloseMessage.class))).thenReturn(true);

        listener.onOrderCreated(new OrderCreatedEvent("S1", expireAt));

        ArgumentCaptor<OrderCloseMessage> captor = ArgumentCaptor.forClass(OrderCloseMessage.class);
        verify(producer).send(captor.capture());
        assertEquals("S1", captor.getValue().getOrderNo());
        assertEquals(expireAt, captor.getValue().getExpireAt());
    }

    @Test
    void sendFailureDoesNotBreakBusinessFlow() {
        when(producer.send(any(OrderCloseMessage.class))).thenReturn(false);

        assertDoesNotThrow(() -> listener.onOrderCreated(new OrderCreatedEvent("S1", LocalDateTime.now())));
    }
}
