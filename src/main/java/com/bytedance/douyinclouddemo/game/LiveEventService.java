package com.bytedance.douyinclouddemo.game;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import lombok.extern.slf4j.Slf4j;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * 直播间事件中枢：平台原始 payload → 玩法事件 → 抖音云 websocket 网关 → 主播端客户端。
 * 客户端只需要按 kind 渲染，不需要理解平台协议。
 */
@Service
@Slf4j
public class LiveEventService {

    private static final MediaType JSON_TYPE = MediaType.parse("application/json; charset=utf-8");
    /** 抖音云内网直连网关，模板给的内网域名，公网不可达 */
    private static final String WS_PUSH_URL = "http://ws-push.dyc.ivolces.com/ws/live_interaction/push_data";

    private final OkHttpClient http = new OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(3, TimeUnit.SECONDS)
            .build();

    /** 推送不阻塞平台 ack，平台要求 2s 内返回 2XX，连续失败会熔断 */
    private final ExecutorService pushPool = Executors.newFixedThreadPool(4);

    private final Map<String, RoomState> roomsByRoom = new ConcurrentHashMap<>();
    private final Map<String, String> roomByAnchor = new ConcurrentHashMap<>();

    // ---------------------------------------------------------------- 对局生命周期

    public RoomState startGame(String roomId, String anchorOpenId, String nickName) {
        RoomState state = roomsByRoom.compute(roomId, (k, old) -> {
            if (old != null && old.anchorOpenId.equals(anchorOpenId)) {
                return old; // 幂等：同一主播重复 start 不重置进度
            }
            return new RoomState(roomId, anchorOpenId);
        });
        if (!nickName.isEmpty()) state.nickName = nickName;
        roomByAnchor.put(anchorOpenId, roomId);
        log.info("开局 room={} anchor={} nick={}", roomId, anchorOpenId, nickName);

        JSONObject control = new JSONObject();
        control.put("type", "start");
        control.put("room_id", roomId);
        control.put("nick_name", nickName);
        push(anchorOpenId, "live_control", "start-" + roomId, control);
        return state;
    }

    public RoomState finishGame(String anchorOpenId) {
        String roomId = roomByAnchor.get(anchorOpenId);
        if (roomId == null) {
            log.warn("收局时找不到直播间 anchor={}", anchorOpenId);
            return null;
        }
        RoomState state = roomsByRoom.remove(roomId);
        roomByAnchor.remove(anchorOpenId);
        if (state == null) return null;

        JSONObject control = new JSONObject();
        control.put("type", "finish");
        control.put("stats", state.snapshot());
        push(anchorOpenId, "live_control", "finish-" + roomId, control);
        log.info("收局 room={} stats={}", roomId, JSON.toJSONString(state.snapshot()));
        return state;
    }

    public RoomState roomOf(String anchorOpenId) {
        String roomId = roomByAnchor.get(anchorOpenId);
        return roomId == null ? null : roomsByRoom.get(roomId);
    }

    // ---------------------------------------------------------------- 指令入口

    /**
     * 处理平台内网推送的一批数据。
     * 注意：平台可能重复推送，必须按 msg_id 去重；礼物数据必须过滤 test=true 的测试单。
     *
     * @return 实际处理条数
     */
    public int onLiveData(String anchorOpenId, String msgType, String body) {
        RoomState state = roomOf(anchorOpenId);
        if (state == null) {
            // 客户端还没开局，先丢弃：没有对局就没有收款目标
            log.warn("收到指令但无对局，丢弃 anchor={} type={}", anchorOpenId, msgType);
            return 0;
        }
        JSONArray list;
        try {
            list = JSON.parseArray(body);
        } catch (Exception e) {
            log.error("payload 解析失败 anchor={} type={} err={}", anchorOpenId, msgType, e.getMessage());
            return 0;
        }
        if (list == null || list.isEmpty()) return 0;

        int handled = 0;
        int limit = Math.min(list.size(), GameRules.MAX_BATCH);
        for (int i = 0; i < limit; i++) {
            JSONObject item = list.getJSONObject(i);
            if (item == null) continue;
            String msgId = item.getString("msg_id");
            if (!state.markOnce(msgId)) continue;
            try {
                if ("live_like".equals(msgType)) {
                    handleLike(state, anchorOpenId, msgId, item);
                } else if ("live_comment".equals(msgType)) {
                    handleComment(state, anchorOpenId, msgId, item);
                } else if ("live_gift".equals(msgType)) {
                    handleGift(state, anchorOpenId, msgId, item);
                } else if ("live_fansclub".equals(msgType)) {
                    handleFansClub(state, item);
                }
                handled++;
            } catch (Exception e) {
                log.error("单条处理异常 msg_id={} err={}", msgId, e.getMessage());
            }
        }
        return handled;
    }

    private void handleLike(RoomState state, String anchor, String msgId, JSONObject item) {
        int likeNum = item.getIntValue("like_num");
        if (likeNum <= 0) likeNum = 1;
        String nickname = safe(item.getString("nickname"), "神秘观众");
        String openId = item.getString("sec_openid");

        long before = state.likes.getAndAdd(likeNum);
        long after = before + likeNum;
        int newBricks = (int) (after / GameRules.LIKE_PER_BRICK - before / GameRules.LIKE_PER_BRICK);
        if (newBricks > 0) {
            state.likeBricks.addAndGet(newBricks);
            state.blessing.addAndGet((long) newBricks * GameRules.BLESSING_PER_BRICK);
        }
        state.addContribution(openId, nickname, (long) likeNum * RoomState.WEIGHT_LIKE);

        JSONObject data = event("like", nickname, "点赞", 0, likeNum, 0);
        data.put("total_likes", after);
        data.put("brick_gain", newBricks);
        data.put("blessing", state.blessing.get());
        push(anchor, "live_like", msgId, data);
    }

    private void handleComment(RoomState state, String anchor, String msgId, JSONObject item) {
        String nickname = safe(item.getString("nickname"), "神秘观众");
        String content = safe(item.getString("content"), "");
        String cmd = GameRules.commandOf(content);
        state.comments.incrementAndGet();
        if (!"chat".equals(cmd)) {
            state.commands.incrementAndGet();
            state.addContribution(item.getString("sec_openid"), nickname, RoomState.WEIGHT_COMMAND);
        }

        JSONObject data = event("danmaku", nickname, content, 0, 1, 0);
        data.put("command", cmd);
        push(anchor, "live_comment", msgId, data);
    }

    private void handleGift(RoomState state, String anchor, String msgId, JSONObject item) {
        // 平台审核/自查工具下发的测试礼物必须过滤，否则污染榜单
        if (item.getBooleanValue("test")) {
            log.info("丢弃测试礼物 msg_id={}", msgId);
            return;
        }
        String nickname = safe(item.getString("nickname"), "神秘大哥");
        String secGiftId = item.getString("sec_gift_id");
        int num = Math.max(1, item.getIntValue("gift_num"));
        int totalValueFen = item.getIntValue("gift_value");
        int totalCoin = Math.max(1, totalValueFen / 100);

        GameRules.Gift gift = GameRules.findGiftById(secGiftId);
        if (gift == null) {
            gift = GameRules.nearestByCoin(totalCoin / num);
            log.info("礼物ID未登记，按价格落档 id={} coin={} -> {}", secGiftId, totalCoin / num, gift.name);
        }
        int level = GameRules.giftLevelOf(gift.coin);
        state.giftCount.addAndGet(num);
        state.giftCoin.addAndGet(totalCoin);
        state.addContribution(item.getString("sec_openid"), nickname, totalCoin);

        JSONObject data = event("gift", nickname, gift.name, level, num, gift.coin);
        data.put("gift_id", secGiftId);
        data.put("gift_coin_total", totalCoin);
        push(anchor, "live_gift", msgId, data);
    }

    private void handleFansClub(RoomState state, JSONObject item) {
        // 加团消息只做互动提示，不计入贡献
        int reason = item.getIntValue("fansclub_reason_type");
        if (reason == 2) {
            state.comments.incrementAndGet();
        }
    }

    // ---------------------------------------------------------------- 下行推送

    private JSONObject event(String kind, String user, String text, int giftLevel, int giftCount, int price) {
        JSONObject o = new JSONObject();
        o.put("type", "event");
        o.put("kind", kind);
        o.put("user", user);
        o.put("text", text);
        o.put("giftLevel", giftLevel);
        o.put("giftCount", giftCount);
        o.put("price", price);
        o.put("ts", System.currentTimeMillis());
        return o;
    }

    private void push(final String anchorOpenId, final String msgType, final String msgId, final JSONObject data) {
        final String dataStr = data.toJSONString();
        pushPool.execute(() -> {
            Map<String, Object> envelope = new LinkedHashMap<>();
            envelope.put("msg_id", msgId);
            envelope.put("msg_type", msgType);
            envelope.put("data", dataStr);
            RequestBody rb = RequestBody.create(JSON.toJSONString(envelope), JSON_TYPE);
            Request request = new Request.Builder()
                    .url(WS_PUSH_URL)
                    .addHeader("Content-Type", "application/json")
                    .addHeader("X-TT-WS-OPENIDS", JSON.toJSONString(Arrays.asList(anchorOpenId)))
                    .post(rb)
                    .build();
            try (Response resp = http.newCall(request).execute()) {
                if (!resp.isSuccessful()) {
                    log.warn("下行推送非200 code={} anchor={}", resp.code(), anchorOpenId);
                }
            } catch (IOException e) {
                log.error("下行推送异常 anchor={} err={}", anchorOpenId, e.getMessage());
            }
        });
    }

    private static String safe(String s, String fallback) {
        return (s == null || s.isEmpty()) ? fallback : s;
    }

    /** 按主播查本场统计，榜单接口要用 */
    public List<Map<String, Object>> topOf(String anchorOpenId, int n) {
        RoomState state = roomOf(anchorOpenId);
        return state == null ? new ArrayList<>() : state.topContributors(n);
    }
}
