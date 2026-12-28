package com.ainvr.web.service;

import com.ainvr.store.EventStore.AlarmEvent;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 事件识别身份提取（v2.5.0 P2）：从事件的 AI detections 中汇总去重后的身份信息
 * （人脸/家猫个体；含未注册的「陌生人」「未知猫」），供通知、快照归档与 MQTT 复用。
 */
public final class EventIdentities {

    private EventIdentities() {
    }

    /** 一个身份条目：id（未知为空）、名字、kind（person/cat）、是否已注册、相似度分数。 */
    public record Item(String id, String name, String kind, boolean known, double score) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id == null ? "" : id);
            m.put("name", name);
            m.put("kind", kind);
            m.put("known", known);
            m.put("score", score);
            return m;
        }
    }

    /** 按 detection 出现顺序汇总去重身份；无身份字段时返回空列表。 */
    public static List<Item> list(AlarmEvent e) {
        if (e == null) {
            return List.of();
        }
        return list(e.detections());
    }

    public static List<Item> list(List<Map<String, Object>> detections) {
        if (detections == null || detections.isEmpty()) {
            return List.of();
        }
        Map<String, Item> seen = new LinkedHashMap<>();
        for (Map<String, Object> d : detections) {
            if (d == null) {
                continue;
            }
            Object nameObj = d.get("identityName");
            String name = nameObj == null ? "" : String.valueOf(nameObj).trim();
            if (name.isEmpty()) {
                continue;
            }
            String kind = d.get("identityKind") == null ? "" : String.valueOf(d.get("identityKind"));
            String id = d.get("identityId") == null ? "" : String.valueOf(d.get("identityId"));
            boolean known = Boolean.TRUE.equals(d.get("known"));
            double score = 0;
            Object s = d.get("identityScore");
            if (s instanceof Number n) {
                score = n.doubleValue();
            }
            String key = kind + "|" + id + "|" + name;
            Item existing = seen.get(key);
            if (existing == null || (!existing.known() && known)) {
                seen.put(key, new Item(id, name, kind, known, score));
            }
        }
        return new ArrayList<>(seen.values());
    }

    /** 去重身份名列表（按出现顺序）。 */
    public static List<String> names(AlarmEvent e) {
        return namesFromItems(list(e));
    }

    public static List<String> names(List<Map<String, Object>> detections) {
        return namesFromItems(list(detections));
    }

    private static List<String> namesFromItems(List<Item> items) {
        List<String> names = new ArrayList<>();
        for (Item it : items) {
            if (!names.contains(it.name())) {
                names.add(it.name());
            }
        }
        return names;
    }

    /** 用于标题/文案的身份摘要，如「爸爸、未知猫」；无身份时返回空串。 */
    public static String summary(AlarmEvent e) {
        return String.join("、", names(e));
    }

    public static String summary(List<Map<String, Object>> detections) {
        return String.join("、", names(detections));
    }

    public static List<Map<String, Object>> toMaps(List<Item> items) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Item it : items) {
            out.add(it.toMap());
        }
        return out;
    }
}
