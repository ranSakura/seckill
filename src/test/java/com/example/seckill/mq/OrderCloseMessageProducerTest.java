package com.example.seckill.mq;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessagePostProcessor;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

@ExtendWith(MockitoExtension.class)
class OrderCloseMessageProducerTest {

    @Mock
    private RabbitTemplate rabbitTemplate;

    private OrderCloseMessageProducer producer;

    @BeforeEach
    void setUp() {
        producer = new OrderCloseMessageProducer(rabbitTemplate);
    }

    @Test
    void validSendUsesDelayTopologyAndSetsMessageId() throws Exception {
        OrderCloseMessage message = OrderCloseMessage.builder()
                .orderNo("S1")
                .expireAt(LocalDateTime.now().plusSeconds(30))
                .build();

        assertTrue(producer.send(message));

        ArgumentCaptor<MessagePostProcessor> postProcessorCaptor =
                ArgumentCaptor.forClass(MessagePostProcessor.class);
        verify(rabbitTemplate).convertAndSend(
                eq(RabbitConfig.ORDER_DELAY_EXCHANGE),
                eq(RabbitConfig.ORDER_DELAY_ROUTING_KEY),
                eq(message),
                postProcessorCaptor.capture());

        Message amqpMessage = MessageBuilder.withBody(new byte[0]).build();
        amqpMessage.getMessageProperties().setMessageId(null);
        Message processed = postProcessorCaptor.getValue().postProcessMessage(amqpMessage);
        assertEquals("S1", processed.getMessageProperties().getMessageId());
    }

    @Test
    void blankMessageIsRejectedWithoutSending() {
        OrderCloseMessage message = OrderCloseMessage.builder().orderNo(" ").build();

        assertFalse(producer.send(message));

        verifyNoInteractions(rabbitTemplate);
    }

    @Test
    void brokerFailureReturnsFalseInsteadOfThrowing() {
        OrderCloseMessage message = OrderCloseMessage.builder()
                .orderNo("S1")
                .expireAt(LocalDateTime.now())
                .build();
        doThrow(new RuntimeException("broker down"))
                .when(rabbitTemplate).convertAndSend(
                        anyString(), anyString(), any(Object.class), any(MessagePostProcessor.class));

        assertFalse(producer.send(message));
    }
}
