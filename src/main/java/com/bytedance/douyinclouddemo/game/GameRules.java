package com.bytedance.douyinclouddemo.game;

/**
 * 《守护羊村》规则常量。
 * 与客户端 Assets/Scripts/Core/GameConfig.cs 保持一致，改任一处必须同步另一处。
 */
public final class GameRules {

    private GameRules() {}

    /** 点赞折砖：每 40 赞 = 1 块建材 */
    public static final int LIKE_PER_BRICK = 40;
    /** 每折 1 块砖，同时给 10 点福气 */
    public static final int BLESSING_PER_BRICK = 10;

    /** 单条回调最多处理的消息条数，防异常大包拖垮响应（平台要求 2s 内 ack） */
    public static final int MAX_BATCH = 200;

    /** 每位主播保留的 msg_id 去重窗口 */
    public static final int DEDUP_CAPACITY = 4096;

    /** 指令词：添砖/盖楼 */
    public static final String[] CMD_BUILD = {"添砖", "盖楼"};
    /** 指令词：净化/退散/驱散 */
    public static final String[] CMD_PURIFY = {"净化", "退散", "驱散"};
    /** 指令词：合成/合体 */
    public static final String[] CMD_MERGE = {"合成", "合体"};

    /** 礼物档位：按礼物总价值（抖币）分档，客户端 giftLevel 1=中级 2=高级 */
    public static final int MID_GIFT_MIN_COIN = 20;
    public static final int HIGH_GIFT_MIN_COIN = 200;

    /** 8 款已报备礼物，描述不超过 5 字；价格单位抖币 */
    public static final class Gift {
        public final String id;      // sec_gift_id 对应值（联调时按实际回填）
        public final String name;
        public final int coin;

        Gift(String id, String name, int coin) {
            this.id = id;
            this.name = name;
            this.coin = coin;
        }
    }

    /**
     * 礼物表。sec_gift_id 由平台加密下发，联调时用真实 ID 覆盖；
     * 未命中时按 gift_value 折抖币落档，保证不会因为 ID 变化丢效果。
     */
    public static final Gift[] GIFTS = {
            new Gift("", "福气灯笼", 1),
            new Gift("", "糖葫芦", 5),
            new Gift("", "醒狮头", 9),
            new Gift("", "花市灯牌", 19),
            new Gift("", "电子木棉", 52),
            new Gift("", "龙舟", 199),
            new Gift("", "财神羊", 520),
            new Gift("", "羊年福袋", 1314),
    };

    public static Gift findGiftById(String secGiftId) {
        if (secGiftId == null || secGiftId.isEmpty()) return null;
        for (Gift g : GIFTS) {
            if (secGiftId.equals(g.id)) return g;
        }
        return null;
    }

    /** 按价格找最接近的一档，用于 ID 未配置时的兜底 */
    public static Gift nearestByCoin(int coin) {
        Gift best = GIFTS[0];
        for (Gift g : GIFTS) {
            if (g.coin <= coin) best = g;
        }
        return best;
    }

    /** 抖币 → 客户端档位 */
    public static int giftLevelOf(int coin) {
        if (coin >= HIGH_GIFT_MIN_COIN) return 2;
        if (coin >= MID_GIFT_MIN_COIN) return 1;
        return 0;
    }

    /** 弹幕指令归并 */
    public static String commandOf(String text) {
        if (text == null || text.isEmpty()) return "chat";
        if (containsAny(text, CMD_BUILD)) return "build";
        if (containsAny(text, CMD_PURIFY)) return "purify";
        if (containsAny(text, CMD_MERGE)) return "merge";
        return "chat";
    }

    private static boolean containsAny(String text, String[] words) {
        for (String w : words) {
            if (text.contains(w)) return true;
        }
        return false;
    }
}
