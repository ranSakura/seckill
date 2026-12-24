package com.example.seckill.mq;

import com.example.seckill.config.OrderProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.ExchangeBuilder;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.support.converter.DefaultJackson2JavaTypeMapper;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * RabbitMQ 拓扑：异步下单、TTL+DLX 延迟关单与统一死信队列。
 *
 * <p>下单队列和关单队列都显式 basicNack(requeue=false) 后进入同一 DLQ；
 * 延迟队列不直接消费，消息过期后由 x-dead-letter-exchange 路由到关单队列。</p>
 */
@Configuration
public class RabbitConfig {

    public static final String ORDER_EXCHANGE = "seckill.order.exchange";
    public static final String ORDER_QUEUE = "seckill.order.queue";
    public static final String ORDER_ROUTING_KEY = "seckill.order.create";

    public static final String ORDER_DELAY_EXCHANGE = "seckill.order.delay.exchange";
    public static final String ORDER_DELAY_QUEUE = "seckill.order.delay.queue";
    public static final String ORDER_DELAY_ROUTING_KEY = "seckill.order.delay";

    public static final String ORDER_CLOSE_EXCHANGE = "seckill.order.close.exchange";
    public static final String ORDER_CLOSE_QUEUE = "seckill.order.close.queue";
    public static final String ORDER_CLOSE_ROUTING_KEY = "seckill.order.close";

    public static final String DLX_EXCHANGE = "seckill.order.dlx.exchange";
    public static final String DLQ_QUEUE = "seckill.order.dlx.queue";
    public static final String DLQ_ROUTING_KEY = "seckill.order.dead";

    @Bean
    public DirectExchange orderExchange() {
        return ExchangeBuilder.directExchange(ORDER_EXCHANGE).durable(true).build();
    }

    @Bean
    public DirectExchange orderDlxExchange() {
        return ExchangeBuilder.directExchange(DLX_EXCHANGE).durable(true).build();
    }

    @Bean
    public DirectExchange orderDelayExchange() {
        return ExchangeBuilder.directExchange(ORDER_DELAY_EXCHANGE).durable(true).build();
    }

    @Bean
    public DirectExchange orderCloseExchange() {
        return ExchangeBuilder.directExchange(ORDER_CLOSE_EXCHANGE).durable(true).build();
    }

    @Bean
    public Queue orderQueue() {
        return QueueBuilder.durable(ORDER_QUEUE)
                .deadLetterExchange(DLX_EXCHANGE)
                .deadLetterRoutingKey(DLQ_ROUTING_KEY)
                .build();
    }

    @Bean
    public Queue orderDlq() {
        return QueueBuilder.durable(DLQ_QUEUE).build();
    }

    /**
     * 延迟队列：队列级统一 TTL，到期后死信路由到关单交换机。
     *
     * <p>TTL 是队列声明参数；修改 pay-timeout 后必须先删除此队列再重启。
     * 不使用每条消息单独 TTL，避免队头阻塞。</p>
     */
    @Bean
    public Queue orderDelayQueue(OrderProperties orderProperties) {
        long ttlMillis = Math.max(1L, orderProperties.getPayTimeout().toMillis());
        int ttl = (int) Math.min(Integer.MAX_VALUE, ttlMillis);
        return QueueBuilder.durable(ORDER_DELAY_QUEUE)
                .ttl(ttl)
                .deadLetterExchange(ORDER_CLOSE_EXCHANGE)
                .deadLetterRoutingKey(ORDER_CLOSE_ROUTING_KEY)
                .build();
    }

    /**
     * 关单队列：只由延迟消息转入；处理异常 nack 后进入统一 DLQ。
     */
    @Bean
    public Queue orderCloseQueue() {
        return QueueBuilder.durable(ORDER_CLOSE_QUEUE)
                .deadLetterExchange(DLX_EXCHANGE)
                .deadLetterRoutingKey(DLQ_ROUTING_KEY)
                .build();
    }

    @Bean
    public Binding orderBinding(@Qualifier("orderQueue") Queue orderQueue,
                                @Qualifier("orderExchange") DirectExchange orderExchange) {
        return BindingBuilder.bind(orderQueue).to(orderExchange).with(ORDER_ROUTING_KEY);
    }

    @Bean
    public Binding orderDlqBinding(@Qualifier("orderDlq") Queue orderDlq,
                                   @Qualifier("orderDlxExchange") DirectExchange orderDlxExchange) {
        return BindingBuilder.bind(orderDlq).to(orderDlxExchange).with(DLQ_ROUTING_KEY);
    }

    @Bean
    public Binding orderDelayBinding(@Qualifier("orderDelayQueue") Queue orderDelayQueue,
                                     @Qualifier("orderDelayExchange") DirectExchange orderDelayExchange) {
        return BindingBuilder.bind(orderDelayQueue).to(orderDelayExchange).with(ORDER_DELAY_ROUTING_KEY);
    }

    @Bean
    public Binding orderCloseBinding(@Qualifier("orderCloseQueue") Queue orderCloseQueue,
                                     @Qualifier("orderCloseExchange") DirectExchange orderCloseExchange) {
        return BindingBuilder.bind(orderCloseQueue).to(orderCloseExchange).with(ORDER_CLOSE_ROUTING_KEY);
    }

    /**
     * JSON 消息转换器；消费者按方法参数类型反序列化，同时信任业务包。
     * 管理台可以直接看到 JSON 格式的消息体。
     */
    @Bean
    public MessageConverter jacksonAmqpMessageConverter(ObjectMapper objectMapper) {
        Jackson2JsonMessageConverter converter = new Jackson2JsonMessageConverter(objectMapper);
        DefaultJackson2JavaTypeMapper typeMapper = new DefaultJackson2JavaTypeMapper();
        typeMapper.setTrustedPackages("com.example.seckill", "java.util", "java.lang");
        converter.setJavaTypeMapper(typeMapper);
        return converter;
    }
}
