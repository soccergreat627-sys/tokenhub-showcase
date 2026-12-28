package com.tokenhub.packs;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

@Slf4j
@Component
@ConditionalOnProperty(name="tokenhub.jobs", matchIfMissing=true)
public class PackWorker {
    private final JdbcTemplate db;
    private final PackService packs;
    private final String broker, topic;
    private final ExecutorService workers = Executors.newFixedThreadPool(2);
    private volatile boolean running = true;

    public PackWorker(JdbcTemplate db, PackService packs, @Value("${tokenhub.packs.broker}") String broker,
                      @Value("${tokenhub.packs.topic}") String topic) {
        this.db=db;
        this.packs=packs;
        this.broker=broker;
        this.topic=topic;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        workers.submit(() -> restart(this::publish));
        workers.submit(() -> restart(this::consume));
    }

    private void restart(Runnable loop) {
        while (running) {
            try { loop.run(); }
            catch (RuntimeException failure) {
                if (!running) return;
                log.warn("Pack worker restarting: {}",failure.toString());
                sleep(3000);
            }
        }
    }

    // Lease before publish. Repeated failures back off without abandoning a paid-out entitlement.
    boolean lease(String orderId) {
        return db.update("""
            update pack_orders
            set next_send=timestampadd(second,
                case when sends<2 then 15 when sends=2 then 30 when sends=3 then 60 else 120 end,now(3)),
                sends=sends+1
            where id=? and credited_at is null and next_send<=now(3)
            """,orderId)==1;
    }

    private void publish() {
        var producer = new KafkaProducer<String,String>(Map.of("bootstrap.servers",broker,
            "acks","all","max.block.ms",3000,"delivery.timeout.ms",10000,"request.timeout.ms",5000),
            new StringSerializer(),new StringSerializer());
        try {
            while (running) {
                var due = db.queryForList("""
                    select id from pack_orders where credited_at is null and next_send<=now(3)
                    order by next_send limit 100
                    """,String.class);
                for (String id: due) {
                    if (!running) return;
                    if (lease(id)) {
                        producer.send(new ProducerRecord<>(topic,id,id),(meta,ex)->{
                            if (ex!=null) log.warn("Will retry pack order {}: {}",id,ex.toString());
                        });
                    }
                }
                if (due.size()<100) sleep(500);
            }
        } finally { producer.close(Duration.ofSeconds(3)); }
    }

    private void consume() {
        var consumer = new KafkaConsumer<String,String>(Map.of("bootstrap.servers",broker,
            "group.id",topic+".credit","auto.offset.reset","earliest","enable.auto.commit",false,
            "max.poll.records",50,"session.timeout.ms",12000,"heartbeat.interval.ms",3000),new StringDeserializer(),new StringDeserializer());
        try {
            consumer.subscribe(List.of(topic));
            while (running) {
                var records=consumer.poll(Duration.ofMillis(500));
                for (var record: records) {
                    // Only order IDs travel through Kafka. Always load the user and amount from MySQL.
                    String id=record.value();
                    if (id==null || !id.matches("[A-Z0-9]{26}") || !id.equals(record.key())) {
                        log.warn("Ignoring invalid pack record at {}:{}:{}",record.topic(),record.partition(),record.offset());
                        continue;
                    }
                    try { packs.deliver(id); }
                    catch (RuntimeException e) {
                        // A bad wallet must not block its whole partition. MySQL still schedules this order.
                        log.error("Order {} still pending, will retry from DB",id,e);
                    }
                }
                if (!records.isEmpty()) consumer.commitSync(Duration.ofSeconds(5));
            }
        } finally { consumer.close(Duration.ofSeconds(3)); }
    }

    private void sleep(long millis) {
        try { Thread.sleep(millis); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); running=false; }
    }

    @PreDestroy
    public void stop() throws InterruptedException {
        running=false;
        workers.shutdown();
        if (!workers.awaitTermination(10,TimeUnit.SECONDS)) workers.shutdownNow();
    }
}
