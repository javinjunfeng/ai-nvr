package com.ainvr.web.service;

import com.ainvr.web.service.RecordingIndex.Segment;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

final class RecordingRetention {
    private static final Logger log = LoggerFactory.getLogger(RecordingRetention.class);

    private final RecordingIndex index;
    private final Supplier<Set<String>> writing;

    RecordingRetention(RecordingIndex index, Supplier<Set<String>> writing) {
        this.index = index;
        this.writing = writing;
    }

    int expired(int days) {
        if (days <= 0) {
            return 0;
        }
        long cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(days);
        List<Segment> files = scan();
        Set<String> protectedNames = writing.get();
        int removed = 0;
        for (Segment segment : files) {
            if (index.retired()) {
                break;
            }
            if (segment.lastModified() >= cutoff || protectedNames.contains(segment.file().getName())) {
                continue;
            }
            try {
                if (index.delete(segment.file())) {
                    removed++;
                }
            } catch (IOException failure) {
                log.warn("清理过期录像失败 {}：{}", segment.file(), failure.getMessage());
            }
        }
        return removed;
    }

    int overLimit(long allowedBytes) {
        List<Segment> files = scan();
        long used = files.stream().mapToLong(Segment::size).sum();
        if (used <= allowedBytes) {
            return 0;
        }
        files.sort(Comparator.comparingLong(Segment::lastModified));
        Set<String> protectedNames = writing.get();
        int removed = 0;
        for (Segment segment : files) {
            if (used <= allowedBytes || index.retired()) {
                break;
            }
            if (protectedNames.contains(segment.file().getName())) {
                continue;
            }
            try {
                if (index.delete(segment.file())) {
                    removed++;
                }
                used -= segment.size();
            } catch (IOException failure) {
                log.warn("容量水位清理失败 {}：{}", segment.file(), failure.getMessage());
                break;
            }
        }
        return removed;
    }

    private List<Segment> scan() {
        try {
            return index.scan();
        } catch (IOException failure) {
            log.warn("录像目录扫描失败，跳过本轮清理：{}", failure.getMessage());
            return List.of();
        }
    }
}
