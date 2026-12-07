package com.newsfeed.common.messaging.deadletter;

import com.newsfeed.common.messaging.Topics;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.header.Headers;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.KafkaHeaders;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * DLT({topic}.DLT)에 쌓인 메시지를 원래 토픽으로 되돌려 보낸다. 원인을 고친 뒤 운영자가 실행한다.
 *
 * <ul>
 *   <li><b>재처리해도 되는 토픽만.</b> 늦게, 순서가 바뀌어, 여러 번 처리돼도 결과가 같은 컨슈머의 토픽만 허용한다.
 *       post-created는 작성시각을 score로 ZADD하고(순서 무관·멱등) 지워진 글은 읽을 때 거른다. follow-changed는
 *       피드를 지우기만 한다. 이 성질이 없는 토픽을 추가하려면 먼저 그 컨슈머를 따져 봐야 한다.</li>
 *   <li><b>실행 시작 시점까지 쌓인 것만.</b> 시작할 때 각 파티션의 끝 오프셋을 기록하고 그 앞까지만 처리한다.
 *       재처리한 메시지가 또 실패해 DLT로 돌아와도 같은 실행이 다시 집지 않는다.</li>
 *   <li><b>횟수 제한.</b> 재처리할 때마다 {@value #REPLAY_COUNT_HEADER} 헤더를 1 올린다(오류 처리기는 원본 헤더를
 *       DLT에 그대로 옮긴다). 한도에 닿은 메시지는 보내지 않고 보류로 기록한다.</li>
 *   <li><b>보낸 뒤에 진행을 기록한다.</b> 진행 위치는 컨슈머 그룹 {@value #GROUP}의 오프셋이다. 브로커가 받은
 *       것을 확인한 뒤에만 커밋하므로, 중간에 죽으면 일부를 다시 보낼 수 있다(컨슈머가 멱등이라 괜찮다).</li>
 * </ul>
 */
@Component
public class DeadLetterReplayer {

    public static final String REPLAY_COUNT_HEADER = "dlt-replay-count";
    static final String GROUP = "newsfeed-dlt-replay";

    /** 순서·중복·지연에 무관한 컨슈머를 가진 토픽. 새 토픽은 컨슈머를 확인한 뒤에만 넣는다. */
    public static final Set<String> REPLAYABLE = Set.of(Topics.POST_CREATED, Topics.FOLLOW_CHANGED);

    private static final Logger log = LoggerFactory.getLogger(DeadLetterReplayer.class);
    private static final Duration POLL = Duration.ofMillis(500);

    private final ConsumerFactory<String, String> consumerFactory;
    private final KafkaTemplate<String, String> kafkaTemplate;
    private final DeadLetterProperties properties;
    private final MeterRegistry meterRegistry;

    DeadLetterReplayer(ConsumerFactory<String, String> consumerFactory, KafkaTemplate<String, String> kafkaTemplate,
                       DeadLetterProperties properties, MeterRegistry meterRegistry) {
        this.consumerFactory = consumerFactory;
        this.kafkaTemplate = kafkaTemplate;
        this.properties = properties;
        this.meterRegistry = meterRegistry;
    }

    public record ReplayResult(String topic, int replayed, int parked, long remaining) {
    }

    public record Pending(String topic, long count, List<Sample> oldest) {
    }

    public record Sample(int partition, long offset, Instant timestamp, String key, String value,
                         int replayCount, String exception, String exceptionMessage) {
    }

    /**
     * 같은 인스턴스에서 두 실행이 겹치지 않게 한다. 인스턴스가 여러 대면 겹칠 수 있지만, 같은 메시지를 두 번 보낼
     * 뿐이고 컨슈머가 멱등이라 결과는 같다.
     */
    public synchronized ReplayResult replay(String topic, int max) {
        String deadLetter = Topics.deadLetterOf(requireReplayable(topic));
        int replayed = 0;
        int parked = 0;
        Instant deadline = Instant.now().plus(properties.replayTimeout());
        try (Consumer<String, String> consumer = consumer(Math.min(Math.max(max, 1), 500))) {
            Map<TopicPartition, Long> end = assignFromCommitted(consumer, deadLetter);
            Map<TopicPartition, Long> next = new HashMap<>();
            end.keySet().forEach(tp -> next.put(tp, consumer.position(tp)));

            while (replayed + parked < max && !reached(next, end) && Instant.now().isBefore(deadline)) {
                List<CompletableFuture<?>> sends = new ArrayList<>();
                Map<TopicPartition, Long> batchNext = new HashMap<>(next);
                for (ConsumerRecord<String, String> record : consumer.poll(POLL)) {
                    TopicPartition tp = new TopicPartition(record.topic(), record.partition());
                    if (record.offset() >= end.get(tp) || record.offset() < batchNext.get(tp)
                            || replayed + parked + sends.size() >= max) {
                        continue; // 시작 이후에 들어온 것, 또는 이번 실행의 한도를 넘는 것
                    }
                    int count = replayCount(record.headers());
                    if (count >= properties.maxReplays()) {
                        parked++;
                        log.warn("DLT 메시지 보류 (재처리 {}회): {}-{}@{} key={} 원인={}", count, record.topic(),
                                record.partition(), record.offset(), record.key(), header(record.headers(), KafkaHeaders.DLT_EXCEPTION_MESSAGE));
                    } else {
                        sends.add(kafkaTemplate.send(toOriginal(topic, record, count + 1)));
                    }
                    batchNext.put(tp, record.offset() + 1);
                }
                // 브로커가 받은 것을 확인한 뒤에만 진행을 기록한다. 실패하면 기록하지 않고 멈춘다 — 다음 실행이 이어서 한다
                CompletableFuture.allOf(sends.toArray(CompletableFuture[]::new))
                        .get(properties.replayTimeout().toMillis(), TimeUnit.MILLISECONDS);
                replayed += sends.size();
                commit(consumer, batchNext);
                next.putAll(batchNext);
                // 한도 때문에 건너뛴 레코드가 있으면 다음 poll이 그 뒤부터 읽지 않도록 되감는다
                next.forEach(consumer::seek);
            }
            long remaining = end.entrySet().stream().mapToLong(e -> e.getValue() - next.get(e.getKey())).sum();
            record(topic, "replayed", replayed);
            record(topic, "parked", parked);
            log.info("DLT 재처리 {}: 보냄 {}, 보류 {}, 시작 시점 기준 남음 {}", deadLetter, replayed, parked, remaining);
            return new ReplayResult(topic, replayed, parked, remaining);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("DLT 재처리 중단", e);
        } catch (Exception e) {
            throw new IllegalStateException("DLT 재처리 실패 — 확인된 것까지만 기록했다 (보냄 " + replayed + ", 보류 " + parked + ")", e);
        }
    }

    /** 아직 재처리하지 않은 메시지 수와 가장 오래된 것 몇 개. 진행 위치는 바꾸지 않는다. */
    public Pending pending(String topic, int sampleSize) {
        String deadLetter = Topics.deadLetterOf(requireReplayable(topic));
        try (Consumer<String, String> consumer = consumer(Math.max(sampleSize, 1))) {
            Map<TopicPartition, Long> end = assignFromCommitted(consumer, deadLetter);
            long count = end.entrySet().stream().mapToLong(e -> e.getValue() - consumer.position(e.getKey())).sum();
            List<Sample> samples = new ArrayList<>();
            Instant deadline = Instant.now().plusSeconds(5);
            while (count > 0 && samples.size() < Math.min(sampleSize, count) && Instant.now().isBefore(deadline)) {
                for (ConsumerRecord<String, String> r : consumer.poll(POLL)) {
                    if (samples.size() < sampleSize && r.offset() < end.get(new TopicPartition(r.topic(), r.partition()))) {
                        samples.add(new Sample(r.partition(), r.offset(), Instant.ofEpochMilli(r.timestamp()), r.key(), r.value(),
                                replayCount(r.headers()), header(r.headers(), KafkaHeaders.DLT_EXCEPTION_CAUSE_FQCN),
                                header(r.headers(), KafkaHeaders.DLT_EXCEPTION_MESSAGE)));
                    }
                }
            }
            return new Pending(topic, count, samples);
        }
    }

    private static String requireReplayable(String topic) {
        if (!REPLAYABLE.contains(topic)) {
            throw new IllegalArgumentException("재처리할 수 없는 토픽: " + topic + " (가능: " + REPLAYABLE + ")");
        }
        return topic;
    }

    private Consumer<String, String> consumer(int maxPollRecords) {
        Properties overrides = new Properties();
        overrides.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");
        overrides.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, String.valueOf(maxPollRecords));
        overrides.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        return consumerFactory.createConsumer(GROUP, "dlt-replay", null, overrides);
    }

    /** 모든 파티션을 직접 할당하고 커밋된 위치(없으면 처음)로 옮긴다. 반환값은 지금의 끝 오프셋. */
    private static Map<TopicPartition, Long> assignFromCommitted(Consumer<String, String> consumer, String deadLetter) {
        List<TopicPartition> partitions = consumer.partitionsFor(deadLetter).stream()
                .map(p -> new TopicPartition(deadLetter, p.partition())).toList();
        consumer.assign(partitions);
        Map<TopicPartition, OffsetAndMetadata> committed = consumer.committed(Set.copyOf(partitions));
        Map<TopicPartition, Long> beginning = consumer.beginningOffsets(partitions);
        for (TopicPartition tp : partitions) {
            OffsetAndMetadata c = committed.get(tp);
            // 보존 기간이 지나 지워진 오프셋을 가리키면 남아 있는 처음부터
            consumer.seek(tp, c == null ? beginning.get(tp) : Math.max(c.offset(), beginning.get(tp)));
        }
        return consumer.endOffsets(partitions);
    }

    private static boolean reached(Map<TopicPartition, Long> next, Map<TopicPartition, Long> end) {
        return end.entrySet().stream().allMatch(e -> next.get(e.getKey()) >= e.getValue());
    }

    private static void commit(Consumer<String, String> consumer, Map<TopicPartition, Long> next) {
        Map<TopicPartition, OffsetAndMetadata> offsets = new HashMap<>();
        next.forEach((tp, offset) -> offsets.put(tp, new OffsetAndMetadata(offset)));
        consumer.commitSync(offsets);
    }

    /** DLT 진단 헤더(kafka_dlt-*)는 빼고, 이벤트 식별자 등 원래 헤더는 그대로 둔다. */
    private static ProducerRecord<String, String> toOriginal(String topic, ConsumerRecord<String, String> record, int replayCount) {
        ProducerRecord<String, String> out = new ProducerRecord<>(topic, record.key(), record.value());
        for (Header h : record.headers()) {
            if (!h.key().startsWith("kafka_dlt-") && !h.key().equals(REPLAY_COUNT_HEADER)) {
                out.headers().add(h);
            }
        }
        out.headers().add(REPLAY_COUNT_HEADER, String.valueOf(replayCount).getBytes(StandardCharsets.UTF_8));
        return out;
    }

    /**
     * 헤더가 없으면 0. 숫자가 아니거나 음수면 한도에 닿은 것으로 본다 — 예외를 던지면 그 메시지가 실행 전체를
     * 매번 멈추고(poison pill), 음수를 그대로 쓰면 한도를 우회한다. 헤더는 이 도구만 쓰므로 이상한 값은 보류해 사람이 본다.
     */
    private int replayCount(Headers headers) {
        String value = header(headers, REPLAY_COUNT_HEADER);
        if (value == null) {
            return 0;
        }
        try {
            int count = Integer.parseInt(value.trim());
            return count < 0 ? properties.maxReplays() : count;
        } catch (NumberFormatException e) {
            return properties.maxReplays();
        }
    }

    private static String header(Headers headers, String key) {
        Header h = headers.lastHeader(key);
        return h == null ? null : new String(h.value(), StandardCharsets.UTF_8);
    }

    private void record(String topic, String result, int amount) {
        Counter.builder("newsfeed.dead.letter.replay").tag("topic", topic).tag("result", result)
                .description("DLT에서 원래 토픽으로 되돌린(replayed) 또는 횟수 한도로 보류한(parked) 메시지 수")
                .register(meterRegistry).increment(amount);
    }
}
