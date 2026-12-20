package com.admin.common.utils;

import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 实时速率统计器
 * <p>
 * 节点每 5 秒上报一次服务增量（{@code /flow/upload}），这里仅在内存中维护一个滑动窗口，
 * 用最近 {@link #WINDOW_SECONDS} 秒的字节数换算速率，不落库、不影响现有流量累计逻辑。
 * <p>
 * 口径与项目一致：上报值已按隧道倍率与单向/双向计费换算，入站对应上报的 d，出站对应 u。
 * 服务重启后窗口清空，实时速率从零重新累积，这是实时指标的正常行为。
 *
 * @since 2.0.7-beta
 */
@Slf4j
@Component
public class RealtimeFlowTracker {

    /**
     * 速率统计窗口（秒）
     */
    public static final int WINDOW_SECONDS = 10;

    private static final long WINDOW_MS = WINDOW_SECONDS * 1000L;

    /**
     * 样本保留时长，窗口的 12 倍，避免节点短暂中断时立刻丢光历史
     */
    private static final long RETENTION_MS = 2 * 60 * 1000L;

    private final ConcurrentHashMap<Long, Bucket> buckets = new ConcurrentHashMap<>();

    /**
     * 记录一次上报增量
     *
     * @param forwardId 转发ID
     * @param userId    用户ID
     * @param userName  用户名（可为空）
     * @param inBytes   入站字节增量
     * @param outBytes  出站字节增量
     */
    public void record(long forwardId, Integer userId, String userName, long inBytes, long outBytes) {
        record(forwardId, userId, userName, inBytes, outBytes, System.currentTimeMillis());
    }

    /**
     * 记录一次上报增量（指定时间戳，便于测试）
     */
    void record(long forwardId, Integer userId, String userName, long inBytes, long outBytes, long timestamp) {
        long safeInBytes = Math.max(inBytes, 0L);
        long safeOutBytes = Math.max(outBytes, 0L);
        if (safeInBytes == 0L && safeOutBytes == 0L) {
            return;
        }
        for (;;) {
            Bucket bucket = buckets.computeIfAbsent(forwardId, key -> new Bucket());
            synchronized (bucket) {
                // cleanup() can remove a stale bucket while a reporter still holds its
                // reference. Retry against the map so the sample is never written to
                // an orphaned bucket.
                if (buckets.get(forwardId) != bucket) {
                    continue;
                }
                // A forward ID can be reassigned after deletion. Do not expose the
                // previous owner's samples to the new owner during the retention window.
                if (!Objects.equals(bucket.userId, userId)) {
                    bucket.samples.clear();
                    bucket.lastReportTime = 0L;
                    bucket.samplesOrdered = true;
                }
                bucket.userId = userId;
                bucket.userName = userName;
                bucket.lastReportTime = Math.max(bucket.lastReportTime, timestamp);
                long previousSampleTime = bucket.samples.isEmpty()
                        ? timestamp
                        : bucket.samples.peekLast().timestamp;
                boolean appendInOrder = bucket.samplesOrdered && timestamp >= previousSampleTime;
                bucket.samples.addLast(new Sample(timestamp, safeInBytes, safeOutBytes));
                trim(bucket, bucket.lastReportTime - RETENTION_MS, appendInOrder);
                return;
            }
        }
    }

    /**
     * 查询当前窗口内的速率
     *
     * @param userId 仅统计指定用户（null 表示全部）
     * @return 按速率降序的转发速率列表
     */
    public List<ForwardRate> currentRates(Integer userId) {
        return currentRates(userId, System.currentTimeMillis());
    }

    /**
     * 查询当前窗口内的速率（指定时间，便于测试）
     */
    List<ForwardRate> currentRates(Integer userId, long now) {
        List<ForwardRate> rates = new ArrayList<>(currentSnapshot(userId, now).getRates());
        rates.sort((a, b) -> Long.compare(b.getTotalRate(), a.getTotalRate()));
        return rates;
    }

    /**
     * 查询当前速率与最近上报时间，共用一次转发桶遍历。
     */
    public RateSnapshot currentSnapshot(Integer userId) {
        return currentSnapshot(userId, System.currentTimeMillis());
    }

    RateSnapshot currentSnapshot(Integer userId, long now) {
        long windowStart = now - WINDOW_MS;
        List<ForwardRate> rates = new ArrayList<>();
        long latestReportTime = 0L;
        for (Map.Entry<Long, Bucket> entry : buckets.entrySet()) {
            Bucket bucket = entry.getValue();
            long inBytes = 0L;
            long outBytes = 0L;
            Integer bucketUserId;
            String bucketUserName;
            synchronized (bucket) {
                bucketUserId = bucket.userId;
                bucketUserName = bucket.userName;
                if (userId != null && !userId.equals(bucketUserId)) {
                    continue;
                }
                for (Sample sample : bucket.samples) {
                    if (sample.timestamp >= windowStart && sample.timestamp <= now) {
                        inBytes = saturatingAdd(inBytes, sample.inBytes);
                        outBytes = saturatingAdd(outBytes, sample.outBytes);
                    }
                    if (sample.timestamp <= now) {
                        latestReportTime = Math.max(latestReportTime, sample.timestamp);
                    }
                }
            }
            long inRate = bytesToRate(inBytes);
            long outRate = bytesToRate(outBytes);
            if (inRate == 0 && outRate == 0) {
                continue;
            }
            rates.add(new ForwardRate(entry.getKey(), bucketUserId, bucketUserName, inRate, outRate));
        }
        Long sampleTime = latestReportTime == 0L ? null : latestReportTime;
        return new RateSnapshot(rates, sampleTime);
    }

    /**
     * 最近一次收到上报的时间
     */
    public Long lastReportTime() {
        return lastReportTime(null);
    }

    public Long lastReportTime(Integer userId) {
        long now = System.currentTimeMillis();
        long latest = 0L;
        for (Bucket bucket : buckets.values()) {
            synchronized (bucket) {
                if (userId == null || userId.equals(bucket.userId)) {
                    for (Sample sample : bucket.samples) {
                        if (sample.timestamp <= now) {
                            latest = Math.max(latest, sample.timestamp);
                        }
                    }
                }
            }
        }
        return latest == 0L ? null : latest;
    }

    /**
     * 清理长时间没有上报的转发，避免转发删除后内存残留
     */
    @Scheduled(fixedDelay = 60_000L)
    public void cleanup() {
        cleanup(System.currentTimeMillis());
    }

    /**
     * 清理指定时间点之前不再上报的转发（便于测试）
     */
    void cleanup(long now) {
        long cutoff = now - RETENTION_MS;
        for (Map.Entry<Long, Bucket> entry : buckets.entrySet()) {
            Bucket bucket = entry.getValue();
            synchronized (bucket) {
                if (bucket.samples.isEmpty() || bucket.lastReportTime < cutoff) {
                    buckets.remove(entry.getKey(), bucket);
                }
            }
        }
    }

    private void trim(Bucket bucket, long cutoff, boolean appendInOrder) {
        if (appendInOrder) {
            while (!bucket.samples.isEmpty() && bucket.samples.peekFirst().timestamp < cutoff) {
                bucket.samples.removeFirst();
            }
            return;
        }

        Iterator<Sample> samples = bucket.samples.iterator();
        boolean ordered = true;
        long previousTimestamp = Long.MIN_VALUE;
        while (samples.hasNext()) {
            Sample sample = samples.next();
            if (sample.timestamp < cutoff) {
                samples.remove();
            } else {
                if (sample.timestamp < previousTimestamp) {
                    ordered = false;
                }
                previousTimestamp = sample.timestamp;
            }
        }
        bucket.samplesOrdered = ordered;
    }

    private long bytesToRate(long bytes) {
        return Math.round(bytes * 1000.0 / WINDOW_MS);
    }

    private static long saturatingAdd(long left, long right) {
        if (right > 0 && left > Long.MAX_VALUE - right) {
            return Long.MAX_VALUE;
        }
        return left + right;
    }

    /**
     * 单个转发的实时速率（字节/秒）
     */
    public static final class ForwardRate {

        private final long forwardId;

        private final Integer userId;

        private final String userName;

        private final long inRate;

        private final long outRate;

        public ForwardRate(long forwardId, Integer userId, String userName, long inRate, long outRate) {
            this.forwardId = forwardId;
            this.userId = userId;
            this.userName = userName;
            this.inRate = inRate;
            this.outRate = outRate;
        }

        public long getForwardId() {
            return forwardId;
        }

        public Integer getUserId() {
            return userId;
        }

        public String getUserName() {
            return userName;
        }

        public long getInRate() {
            return inRate;
        }

        public long getOutRate() {
            return outRate;
        }

        public long getTotalRate() {
            return saturatingAdd(inRate, outRate);
        }

        private static long saturatingAdd(long left, long right) {
            if (right > 0 && left > Long.MAX_VALUE - right) {
                return Long.MAX_VALUE;
            }
            return left + right;
        }
    }

    private static final class Bucket {
        private final Deque<Sample> samples = new ArrayDeque<>();
        private Integer userId;
        private String userName;
        private long lastReportTime;
        private boolean samplesOrdered = true;
    }

    private static final class Sample {
        private final long timestamp;
        private final long inBytes;
        private final long outBytes;

        private Sample(long timestamp, long inBytes, long outBytes) {
            this.timestamp = timestamp;
            this.inBytes = inBytes;
            this.outBytes = outBytes;
        }
    }

    /**
     * 速率查询结果与同一时刻读取的最近上报时间。
     */
    public static final class RateSnapshot {

        private final List<ForwardRate> rates;

        private final Long sampleTime;

        private RateSnapshot(List<ForwardRate> rates, Long sampleTime) {
            this.rates = Collections.unmodifiableList(rates);
            this.sampleTime = sampleTime;
        }

        public static RateSnapshot of(List<ForwardRate> rates, Long sampleTime) {
            return new RateSnapshot(List.copyOf(rates), sampleTime);
        }

        public List<ForwardRate> getRates() {
            return rates;
        }

        public Long getSampleTime() {
            return sampleTime;
        }
    }

}
