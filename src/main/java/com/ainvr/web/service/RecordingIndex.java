package com.ainvr.web.service;

import com.ainvr.record.Mp4SegmentRecorder;
import com.ainvr.web.api.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class RecordingIndex implements Mp4SegmentRecorder.SegmentListener {
    private static final Logger log = LoggerFactory.getLogger(RecordingIndex.class);
    static final Pattern FILE_PATTERN = Pattern.compile("rec-(.+?)-(\\d{3,})-(\\d{8})-(\\d{6})\\.mp4");
    private static final long CACHE_NANOS = TimeUnit.SECONDS.toNanos(3);

    record Segment(File file, long size, long lastModified) {}
    private record ListCache(Map<String, Segment> source, String filter, Set<String> writing,
                             long created, List<Map<String, Object>> rows) {}

    private final File root;
    private final Object scanLock = new Object();
    private final Object deletionLock = new Object();
    private boolean retired;
    private Map<String, Segment> segments = new HashMap<>();
    private Map<String, Segment> changesDuringScan;
    private Map<String, Segment> snapshot;
    private volatile ListCache listCache;
    private volatile FileTime lastScan;
    private volatile boolean ready;

    RecordingIndex(File root) {
        this.root = root;
    }

    File root() {
        return root;
    }

    boolean ready() {
        return ready;
    }

    @Override
    public void onSegmentOpen(String name, File file) {
        update(name, new Segment(file, file.length(), file.lastModified()));
    }

    @Override
    public void onSegmentClose(String name, File file, long size, long lastModified) {
        update(name, new Segment(file, size, lastModified));
    }

    private synchronized void update(String name, Segment segment) {
        if (segment == null) {
            segments.remove(name);
        } else {
            segments.put(name, segment);
        }
        if (changesDuringScan != null) {
            changesDuringScan.put(name, segment);
        }
        snapshot = null;
        listCache = null;
    }

    boolean delete(File file) throws IOException {
        synchronized (deletionLock) {
            if (retired) {
                throw new IOException("录像目录已切换");
            }
            boolean removed = Files.deleteIfExists(file.toPath());
            update(file.getName(), null);
            return removed;
        }
    }

    void retire() {
        synchronized (deletionLock) {
            retired = true;
        }
    }

    boolean retired() {
        synchronized (deletionLock) {
            return retired;
        }
    }

    void refresh() {
        synchronized (scanLock) {
            rebuild();
        }
    }

    private void rebuild() {
        synchronized (this) {
            changesDuringScan = new HashMap<>();
        }
        try {
            FileTime started = directoryTime();
            Map<String, Segment> fresh = new HashMap<>();
            for (Segment segment : scan()) {
                fresh.put(segment.file().getName(), segment);
            }
            synchronized (this) {
                changesDuringScan.forEach((name, change) -> {
                    if (change == null) {
                        fresh.remove(name);
                    } else {
                        fresh.put(name, change);
                    }
                });
                segments = fresh;
                lastScan = started;
                listCache = null;
                snapshot = null;
                ready = true;
            }
        } catch (IOException | RuntimeException failure) {
            log.warn("录像索引刷新失败，保留上次结果：{}", failure.toString());
        } finally {
            synchronized (this) {
                changesDuringScan = null;
            }
        }
    }

    List<Segment> scan() throws IOException {
        List<Segment> found = new ArrayList<>();
        Files.walkFileTree(root.toPath(), Set.of(), 3, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
                if (attributes.isRegularFile() && FILE_PATTERN.matcher(file.getFileName().toString()).matches()) {
                    found.add(new Segment(file.toFile(), attributes.size(), attributes.lastModifiedTime().toMillis()));
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException failure) throws IOException {
                if (!file.equals(root.toPath()) && failure instanceof java.nio.file.NoSuchFileException) {
                    return FileVisitResult.CONTINUE;
                }
                throw failure;
            }
        });
        return found;
    }

    private FileTime directoryTime() {
        try {
            FileTime newest = Files.getLastModifiedTime(root.toPath());
            File[] children = root.listFiles(File::isDirectory);
            if (children != null) {
                for (File child : children) {
                    FileTime modified = Files.getLastModifiedTime(child.toPath());
                    if (modified.compareTo(newest) > 0) {
                        newest = modified;
                    }
                }
            }
            return newest;
        } catch (IOException failure) {
            return null;
        }
    }

    Map<String, Segment> snapshot(boolean required) {
        if (!ready && !required) {
            return Map.of();
        }
        if (!ready || !Objects.equals(lastScan, directoryTime())) {
            synchronized (scanLock) {
                if (!ready || !Objects.equals(lastScan, directoryTime())) {
                    rebuild();
                }
            }
        }
        synchronized (this) {
            if (snapshot == null) {
                snapshot = Map.copyOf(segments);
            }
            return snapshot;
        }
    }

    List<Map<String, Object>> list(String filter, Set<String> writing) {
        Map<String, Segment> current = snapshot(false);
        ListCache cached = listCache;
        if (cached != null && current == cached.source() && Objects.equals(filter, cached.filter())
                && writing.equals(cached.writing()) && System.nanoTime() - cached.created() < CACHE_NANOS) {
            return cached.rows();
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        current.forEach((name, segment) -> {
            Matcher match = FILE_PATTERN.matcher(name);
            if (!match.matches() || filter != null && !filter.isBlank() && !filter.equals(match.group(1))) {
                return;
            }
            rows.add(Map.of("did", match.group(1), "name", name, "size", segment.size(),
                    "lastModified", segment.lastModified(), "path", segment.file().getAbsolutePath(),
                    "recording", writing.contains(name)));
        });
        rows.sort(Comparator.comparingLong((Map<String, Object> row) -> (long) row.get("lastModified")).reversed());
        ListCache fresh = new ListCache(current, filter, Set.copyOf(writing), System.nanoTime(), List.copyOf(rows));
        listCache = fresh;
        return fresh.rows();
    }

    File resolveFile(String name) {
        if (name == null || name.contains("/") || name.contains("\\") || name.contains("..") || !name.endsWith(".mp4")) {
            throw ApiException.badRequest("非法文件名");
        }
        Segment indexed;
        synchronized (this) {
            indexed = segments.get(name);
        }
        if (indexed != null && indexed.file().isFile()) {
            return indexed.file();
        }
        File legacy = new File(root, name);
        if (Files.isRegularFile(legacy.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            return legacy;
        }
        refresh();
        synchronized (this) {
            indexed = segments.get(name);
        }
        if (indexed == null || !indexed.file().isFile()) {
            throw ApiException.notFound("录像文件不存在：" + name);
        }
        return indexed.file();
    }
}
