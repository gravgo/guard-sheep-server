package com.bytedance.douyinclouddemo.game;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 一位主播一局玩法的服务端状态。直播伴侣重启客户端不会重建对局，所以按房间维度保存。
 * 单实例内存态；上多实例前需换 Redis。
 */
public class RoomState {

    /** 本场贡献榜权重：送礼按抖币、点赞按次数、有效指令按次数 */
    public static final int WEIGHT_LIKE = 1;
    public static final int WEIGHT_COMMAND = 5;

    public final String roomId;
    public final String anchorOpenId;
    public volatile String nickName = "";
    public final long startedAt = System.currentTimeMillis();

    public final AtomicLong likes = new AtomicLong();
    public final AtomicLong likeBricks = new AtomicLong();
    public final AtomicLong blessing = new AtomicLong();
    public final AtomicLong comments = new AtomicLong();
    public final AtomicLong commands = new AtomicLong();
    public final AtomicLong giftCount = new AtomicLong();
    public final AtomicLong giftCoin = new AtomicLong();

    /** key: sec_openid（缺失时退化为昵称） */
    private final Map<String, Long> contributions = new ConcurrentHashMap<>();
    private final Map<String, String> nickNames = new ConcurrentHashMap<>();

    /** msg_id 去重窗口，LRU 淘汰 */
    private final LinkedHashMap<String, Boolean> seen;

    public RoomState(String roomId, String anchorOpenId) {
        this.roomId = roomId == null ? "" : roomId;
        this.anchorOpenId = anchorOpenId == null ? "" : anchorOpenId;
        this.seen = new LinkedHashMap<String, Boolean>(16, 0.75f, false) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                return size() > GameRules.DEDUP_CAPACITY;
            }
        };
    }

    /** @return true 表示首次出现，false 表示重复消息 */
    public boolean markOnce(String msgId) {
        if (msgId == null || msgId.isEmpty()) return true;
        synchronized (seen) {
            if (seen.containsKey(msgId)) return false;
            seen.put(msgId, Boolean.TRUE);
            return true;
        }
    }

    public void addContribution(String openId, String nickname, long weight) {
        String key = keyOf(openId, nickname);
        if (key.isEmpty() || weight <= 0) return;
        contributions.merge(key, weight, Long::sum);
        if (nickname != null && !nickname.isEmpty()) nickNames.put(key, nickname);
    }

    public static String keyOf(String openId, String nickname) {
        if (openId != null && !openId.isEmpty()) return openId;
        return nickname == null ? "" : nickname;
    }

    public List<Map<String, Object>> topContributors(int n) {
        List<Map.Entry<String, Long>> entries = new ArrayList<>(contributions.entrySet());
        entries.sort(Comparator.comparingLong((Map.Entry<String, Long> e) -> e.getValue()).reversed());
        List<Map<String, Object>> out = new ArrayList<>();
        int i = 0;
        for (Map.Entry<String, Long> e : entries) {
            if (i++ >= n) break;
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("user", nickNames.getOrDefault(e.getKey(), "神秘观众"));
            row.put("value", e.getValue());
            out.add(row);
        }
        return out;
    }

    public Map<String, Object> snapshot() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("room_id", roomId);
        m.put("likes", likes.get());
        m.put("like_bricks", likeBricks.get());
        m.put("blessing", blessing.get());
        m.put("comments", comments.get());
        m.put("commands", commands.get());
        m.put("gift_count", giftCount.get());
        m.put("gift_coin", giftCoin.get());
        m.put("seconds", (System.currentTimeMillis() - startedAt) / 1000);
        m.put("top", topContributors(3));
        return Collections.unmodifiableMap(m);
    }
}
