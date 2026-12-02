package com.bytedance.douyinclouddemo.controller;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.bytedance.douyinclouddemo.game.LiveEventService;
import com.bytedance.douyinclouddemo.game.RoomState;
import com.bytedance.douyinclouddemo.model.JsonResponse;
import com.bytedance.douyinclouddemo.model.LivePlayAPIResponse;
import lombok.extern.slf4j.Slf4j;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

import javax.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 《守护羊村》抖音云服务端。
 * 四个入口：开局、收局、平台指令回调、websocket 网关回调。
 */
@RestController
@Slf4j
public class LivePlayController {

    /** 抖音云内网访问弹幕玩法 OpenAPI，免 access_token、免 https */
    private static final String OPEN_API_START =
            "http://webcast-bytedance-com.openapi.dyc.ivolces.com/api/live_data/task/start";

    private static final MediaType JSON_TYPE = MediaType.parse("application/json; charset=utf-8");

    private final OkHttpClient http = new OkHttpClient();

    @Autowired
    private LiveEventService events;

    // ---------------------------------------------------------------- 开局

    @PostMapping(path = "/start_game")
    public JsonResponse startGame(HttpServletRequest request) {
        String appId = request.getHeader("X-TT-AppID");
        String roomId = request.getHeader("X-Room-ID");
        String anchorOpenId = request.getHeader("X-Anchor-OpenID");
        String avatarUrl = request.getHeader("X-Avatar-Url");
        String nickName = request.getHeader("X-Nick-Name");
        log.info("start_game appId={} roomId={} anchor={} nick={} avatar={}",
                appId, roomId, anchorOpenId, nickName, avatarUrl);

        if (roomId == null || anchorOpenId == null) {
            JsonResponse bad = new JsonResponse();
            bad.failure("缺少直播间信息，请通过抖音云 SDK 调用");
            return bad;
        }

        // 四类指令必须分别开任务，否则收不到对应数据
        List<String> msgTypes = new ArrayList<>();
        msgTypes.add("live_like");
        msgTypes.add("live_comment");
        msgTypes.add("live_gift");
        msgTypes.add("live_fansclub");
        for (String msgType : msgTypes) {
            if (startLiveDataTask(appId, roomId, msgType)) {
                log.info("{} 推送开启成功 room={}", msgType, roomId);
            } else {
                log.error("{} 推送开启失败 room={}", msgType, roomId);
            }
        }

        RoomState state = events.startGame(roomId, anchorOpenId, nickName == null ? "" : nickName);
        JsonResponse ok = new JsonResponse();
        JSONObject payload = new JSONObject();
        payload.put("room_id", state.roomId);
        ok.success(payload.toJSONString());
        return ok;
    }

    private boolean startLiveDataTask(String appId, String roomId, String msgType) {
        JSONObject body = new JSONObject();
        body.put("roomid", roomId);
        body.put("appid", appId);
        body.put("msg_type", msgType);

        Request request = new Request.Builder()
                .url(OPEN_API_START)
                .addHeader("Content-Type", "application/json")
                .post(okhttp3.RequestBody.create(body.toJSONString(), JSON_TYPE))
                .build();
        try (Response resp = http.newCall(request).execute()) {
            if (!resp.isSuccessful() || resp.body() == null) {
                log.error("开启任务 HTTP 非 200 type={} code={}", msgType, resp.code());
                return false;
            }
            LivePlayAPIResponse r = JSON.parseObject(resp.body().string(), LivePlayAPIResponse.class);
            if (r == null || r.getErrNo() != 0) {
                log.error("开启任务失败 type={} err={}", msgType, r == null ? "null" : r.getErrorMsg());
                return false;
            }
            return true;
        } catch (IOException e) {
            log.error("开启任务异常 type={} err={}", msgType, e.getMessage());
            return false;
        }
    }

    // ---------------------------------------------------------------- 收局

    @PostMapping(path = "/finish_game")
    public JsonResponse finishGame(HttpServletRequest request) {
        String anchorOpenId = request.getHeader("X-Anchor-OpenID");
        RoomState state = events.finishGame(anchorOpenId == null ? "" : anchorOpenId);
        JsonResponse ok = new JsonResponse();
        if (state == null) {
            ok.success("本局未开局，忽略收局");
            return ok;
        }
        ok.success("结束玩法成功");
        Map<String, Object> stats = state.snapshot();
        ok.success(JSON.toJSONString(stats));
        return ok;
    }

    // ---------------------------------------------------------------- 平台指令

    @PostMapping(path = "/live_data_callback")
    public JsonResponse liveDataCallback(
            @RequestHeader("X-Anchor-OpenID") String anchorOpenId,
            @RequestHeader("x-msg-type") String msgType,
            @RequestHeader(value = "x-tt-source", required = false) String source,
            @RequestBody String body) {
        // 内网专线只有平台可达；若配置了来源标识则强校验
        String expect = System.getenv("LIVE_SOURCE_TAG");
        if (expect != null && !expect.isEmpty() && !expect.equals(source)) {
            log.warn("来源校验失败 source={}", source);
            JsonResponse deny = new JsonResponse();
            deny.failure("invalid source");
            return deny;
        }
        int n = events.onLiveData(anchorOpenId, msgType, body);
        log.info("指令处理 anchor={} type={} count={}", anchorOpenId, msgType, n);
        JsonResponse ok = new JsonResponse();
        ok.success("success");
        return ok;
    }

    // ---------------------------------------------------------------- websocket 网关

    @RequestMapping(path = "/websocket_callback", method = {RequestMethod.POST, RequestMethod.GET})
    public JsonResponse websocketCallback(HttpServletRequest request) {
        String eventType = request.getHeader("x-tt-event-type");
        String openId = request.getHeader("X-Anchor-OpenID");
        if (eventType == null) eventType = "unknown";
        switch (eventType) {
            case "connect":
                log.info("客户端建连 anchor={}", openId);
                break;
            case "disconnect":
                log.info("客户端断连 anchor={}", openId);
                break;
            case "uplink":
                log.info("客户端上行 anchor={}", openId);
                break;
            default:
                log.info("未知事件 {} anchor={}", eventType, openId);
                break;
        }
        JsonResponse ok = new JsonResponse();
        ok.success("success");
        return ok;
    }

    @GetMapping(path = "/health")
    public JsonResponse health() {
        JsonResponse ok = new JsonResponse();
        ok.success("ok");
        return ok;
    }
}
