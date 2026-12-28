package com.ainvr.store;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * 身份库（v2.5.0）：家庭成员人脸特征与样本缩略图。
 *
 * <p>存储于数据目录 {@code identities/identities.json}（元数据 + 归一化特征向量）
 * 与 {@code identities/thumbs/<identityId>_<sampleId>.jpg}（样本缩略图）。
 * 识别时不重新训练大模型：每个样本保存一个人脸 embedding，匹配时对同一身份取
 * 样本最大余弦相似度，再按阈值/间隔判定是否命中。</p>
 */
public class IdentityStore {

    private static final Logger log = LoggerFactory.getLogger(IdentityStore.class);

    private static final String IDENTITIES_FILE = "identities.json";
    private static final String THUMBS_DIR = "thumbs";

    public record Sample(String id, float[] embedding, String thumb, String source, long createdAt) {
        public int dim() {
            return embedding == null ? 0 : embedding.length;
        }
    }

    public record Identity(String id, String name, String kind, boolean enabled, Double threshold,
                           List<Sample> samples, long createdAt, long updatedAt) {
        public Identity withSamples(List<Sample> next) {
            return new Identity(id, name, kind, enabled, threshold, List.copyOf(next), createdAt,
                    System.currentTimeMillis());
        }
    }

    /** 识别匹配结果；{@code known=false} 表示陌生/未知人员。 */
    public record MatchResult(boolean known, String identityId, String name, double score,
                              double secondScore, double threshold) {
        public static MatchResult unknown(double score, double secondScore, double threshold) {
            return new MatchResult(false, "", "", score, secondScore, threshold);
        }
    }

    private final Path root;
    private final Path file;
    private final Path thumbsDir;
    private final ObjectMapper mapper = new ObjectMapper();
    private final LinkedHashMap<String, Identity> identities = new LinkedHashMap<>();

    public IdentityStore() {
        this(DataDir.get());
    }

    public IdentityStore(Path dataDir) {
        this.root = dataDir.resolve("identities");
        this.file = root.resolve(IDENTITIES_FILE);
        this.thumbsDir = root.resolve(THUMBS_DIR);
        load();
    }

    public synchronized List<Identity> list() {
        List<Identity> out = new ArrayList<>(identities.values());
        out.sort(Comparator.comparingLong(Identity::createdAt));
        return out;
    }

    public synchronized Optional<Identity> get(String id) {
        return Optional.ofNullable(identities.get(id));
    }

    public synchronized Identity create(String name, String kind) {
        String clean = requireName(name);
        String k = kind == null || kind.isBlank() ? "person" : kind.trim().toLowerCase(java.util.Locale.ROOT);
        if ("pet".equals(k) || "animal".equals(k) || "猫".equals(k)) {
            k = "cat";
        }
        if (!"person".equals(k) && !"cat".equals(k)) {
            throw new IllegalArgumentException("kind 仅支持 person 或 cat");
        }
        String id = "p-" + shortId();
        long now = System.currentTimeMillis();
        Identity rec = new Identity(id, clean, k, true, null, List.of(), now, now);
        identities.put(id, rec);
        save();
        return rec;
    }

    public synchronized Optional<Identity> update(String id, String name, Boolean enabled,
                                                  Double threshold) {
        Identity old = identities.get(id);
        if (old == null) {
            return Optional.empty();
        }
        String clean = name == null ? old.name() : requireName(name);
        boolean en = enabled == null ? old.enabled() : enabled;
        Double th = threshold == null ? old.threshold() : threshold;
        if (th != null && (Double.isNaN(th) || th < 0.30 || th > 0.90)) {
            throw new IllegalArgumentException("threshold 需在 0.30 ~ 0.90 之间");
        }
        Identity updated = new Identity(old.id(), clean, old.kind(), en, th, old.samples(),
                old.createdAt(), System.currentTimeMillis());
        identities.put(id, updated);
        save();
        return Optional.of(updated);
    }

    public synchronized boolean delete(String id) {
        Identity removed = identities.remove(id);
        if (removed == null) {
            return false;
        }
        for (Sample s : removed.samples()) {
            deleteThumb(s.thumb());
        }
        save();
        return true;
    }

    /** 添加样本：embedding 会被 L2 归一化后保存；缩略图写入 thumbs 目录。 */
    public synchronized Optional<Sample> addSample(String identityId, float[] embedding,
                                                   byte[] thumbJpeg, String source) {
        Identity old = identities.get(identityId);
        if (old == null || embedding == null || embedding.length == 0) {
            return Optional.empty();
        }
        float[] norm = normalize(embedding);
        String sampleId = "s-" + shortId();
        String thumbRel = thumbJpeg == null || thumbJpeg.length == 0 ? ""
                : identityId + "_" + sampleId + ".jpg";
        if (!thumbRel.isEmpty()) {
            try {
                Files.createDirectories(thumbsDir);
                Files.write(thumbsDir.resolve(thumbRel), thumbJpeg);
            } catch (IOException e) {
                log.warn("身份样本缩略图写入失败：{}", e.toString());
                thumbRel = "";
            }
        }
        Sample sample = new Sample(sampleId, norm, thumbRel,
                source == null ? "" : source, System.currentTimeMillis());
        List<Sample> next = new ArrayList<>(old.samples());
        next.add(sample);
        identities.put(identityId, old.withSamples(next));
        save();
        return Optional.of(sample);
    }

    public synchronized Optional<Sample> findSample(String identityId, String sampleId) {
        Identity id = identities.get(identityId);
        if (id == null) {
            return Optional.empty();
        }
        for (Sample s : id.samples()) {
            if (sampleId.equals(s.id())) {
                return Optional.of(s);
            }
        }
        return Optional.empty();
    }

    public synchronized boolean removeSample(String identityId, String sampleId) {
        Identity old = identities.get(identityId);
        if (old == null) {
            return false;
        }
        List<Sample> next = new ArrayList<>(old.samples());
        Sample removed = null;
        for (int i = 0; i < next.size(); i++) {
            if (sampleId.equals(next.get(i).id())) {
                removed = next.remove(i);
                break;
            }
        }
        if (removed == null) {
            return false;
        }
        deleteThumb(removed.thumb());
        identities.put(identityId, old.withSamples(next));
        save();
        return true;
    }

    public synchronized byte[] sampleThumb(String identityId, String sampleId) {
        Sample s = findSample(identityId, sampleId).orElse(null);
        if (s == null || s.thumb() == null || s.thumb().isBlank()) {
            return null;
        }
        Path p = thumbsDir.resolve(s.thumb()).normalize();
        if (!p.startsWith(thumbsDir) || !Files.isRegularFile(p)) {
            return null;
        }
        try {
            return Files.readAllBytes(p);
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * 与身份库比对：每个身份取其样本最大余弦相似度；top1 达到阈值且领先 top2
     * 达到 margin 才判定为已知身份，否则返回未知。
     */
    public synchronized MatchResult match(float[] embedding, double defaultThreshold, double margin) {
        return match(embedding, defaultThreshold, margin, null);
    }

    /**
     * 与身份库比对：可按 kind 限定（person / cat）；每个身份取其样本最大余弦相似度；
     * top1 达到阈值且领先 top2 达到 margin 才判定为已知身份，否则返回未知。
     */
    public synchronized MatchResult match(float[] embedding, double defaultThreshold, double margin,
                                          String kind) {
        if (embedding == null || embedding.length == 0) {
            return MatchResult.unknown(0, 0, defaultThreshold);
        }
        float[] probe = normalize(embedding);
        String bestId = "";
        String bestName = "";
        double bestScore = -1;
        double bestThreshold = defaultThreshold;
        double secondScore = -1;
        for (Identity id : identities.values()) {
            if (!id.enabled() || id.samples().isEmpty()) {
                continue;
            }
            if (kind != null && !kind.equals(id.kind())) {
                continue;
            }
            double score = -1;
            for (Sample s : id.samples()) {
                if (s.embedding() == null || s.embedding().length != probe.length) {
                    continue;
                }
                double dot = dot(probe, s.embedding());
                if (dot > score) {
                    score = dot;
                }
            }
            if (score < 0) {
                continue;
            }
            if (score > bestScore) {
                secondScore = bestScore;
                bestScore = score;
                bestId = id.id();
                bestName = id.name();
                bestThreshold = id.threshold() == null ? defaultThreshold : id.threshold();
            } else if (score > secondScore) {
                secondScore = score;
            }
        }
        double second = Math.max(0, secondScore);
        double top = Math.max(0, bestScore);
        boolean known = bestScore >= 0 && top >= bestThreshold && (secondScore < 0 || top - second >= margin);
        if (known) {
            return new MatchResult(true, bestId, bestName, top, second, bestThreshold);
        }
        return MatchResult.unknown(top, second, bestThreshold);
    }

    /** 某类身份（person / cat）是否已存在启用且带样本的身份。 */
    public synchronized boolean hasKind(String kind) {
        for (Identity id : identities.values()) {
            if (id.enabled() && !id.samples().isEmpty() && kind.equals(id.kind())) {
                return true;
            }
        }
        return false;
    }

    /** 余弦相似度（两个向量均已归一化）。 */
    public static double dot(float[] a, float[] b) {
        int n = Math.min(a.length, b.length);
        double sum = 0;
        for (int i = 0; i < n; i++) {
            sum += a[i] * b[i];
        }
        return sum;
    }

    public static float[] normalize(float[] v) {
        double norm = 0;
        for (float x : v) {
            norm += (double) x * x;
        }
        norm = Math.sqrt(norm);
        float[] out = new float[v.length];
        if (norm < 1e-12) {
            return out;
        }
        for (int i = 0; i < v.length; i++) {
            out[i] = (float) (v[i] / norm);
        }
        return out;
    }

    private static String requireName(String name) {
        String clean = name == null ? "" : name.trim();
        if (clean.isEmpty()) {
            throw new IllegalArgumentException("姓名不能为空");
        }
        if (clean.length() > 32) {
            throw new IllegalArgumentException("姓名长度不能超过 32 个字符");
        }
        return clean;
    }

    private static String shortId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    }

    private void deleteThumb(String rel) {
        if (rel == null || rel.isBlank()) {
            return;
        }
        try {
            Path p = thumbsDir.resolve(rel).normalize();
            if (p.startsWith(thumbsDir)) {
                Files.deleteIfExists(p);
            }
        } catch (Exception e) {
            log.debug("缩略图删除失败 {}：{}", rel, e.toString());
        }
    }

    private void load() {
        if (!Files.isRegularFile(file)) {
            return;
        }
        try {
            List<Identity> list = mapper.readValue(Files.readAllBytes(file),
                    new TypeReference<List<Identity>>() {});
            if (list != null) {
                for (Identity id : list) {
                    if (id != null && id.id() != null && !id.id().isBlank()) {
                        identities.put(id.id(), new Identity(id.id(), id.name(), id.kind(),
                                id.enabled(), id.threshold(),
                                id.samples() == null ? List.of() : id.samples(),
                                id.createdAt(), id.updatedAt()));
                    }
                }
            }
        } catch (Exception e) {
            log.warn("身份库读取失败，按空库处理：{}", e.toString());
        }
    }

    private void save() {
        Path tmp = file.resolveSibling(IDENTITIES_FILE + ".tmp");
        try {
            Files.createDirectories(root);
            Files.write(tmp, mapper.writeValueAsBytes(new ArrayList<>(identities.values())));
            try {
                Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException unsupported) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception e) {
            log.warn("身份库保存失败：{}", e.toString());
        }
    }
}
