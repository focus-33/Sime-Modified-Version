package com.shiyu.sime.ime.engine;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** Versioned, immutable fuzzy-pinyin spelling rules. */
public final class FuzzyPinyinRules {
    public static final int VERSION = 8;

    public static final int CATEGORY_EN_ENG = 0;
    public static final int CATEGORY_IN_ING = 1;
    public static final int CATEGORY_ONG_IONG = 2;
    public static final int CATEGORY_XIONG_XUN = 3;
    public static final int CATEGORY_ONG_UN = 4;
    public static final int CATEGORY_XIE_XUE = 5;
    public static final int CATEGORY_COUNT = 6;
    public static final int ALL_CATEGORIES_MASK = (1 << CATEGORY_COUNT) - 1;
    public static final float DEFAULT_PENALTY = 1.25f;

    public static final class Rule {
        public final String id;
        public final String from;
        public final String to;
        public final float penalty;
        public final int category;

        private Rule(String id, String from, String to, float penalty, int category) {
            this.id = id;
            this.from = from;
            this.to = to;
            this.penalty = penalty;
            this.category = category;
        }
    }

    private static final List<Rule> RULES = Collections.unmodifiableList(Arrays.asList(
            new Rule("ben_to_beng", "ben", "beng", DEFAULT_PENALTY, CATEGORY_EN_ENG),
            new Rule("fen_to_feng", "fen", "feng", DEFAULT_PENALTY, CATEGORY_EN_ENG),
            new Rule("gen_to_geng", "gen", "geng", DEFAULT_PENALTY, CATEGORY_EN_ENG),
            new Rule("hen_to_heng", "hen", "heng", DEFAULT_PENALTY, CATEGORY_EN_ENG),
            new Rule("ken_to_keng", "ken", "keng", DEFAULT_PENALTY, CATEGORY_EN_ENG),
            new Rule("men_to_meng", "men", "meng", DEFAULT_PENALTY, CATEGORY_EN_ENG),
            new Rule("pen_to_peng", "pen", "peng", DEFAULT_PENALTY, CATEGORY_EN_ENG),
            new Rule("ren_to_reng", "ren", "reng", DEFAULT_PENALTY, CATEGORY_EN_ENG),
            new Rule("sen_to_seng", "sen", "seng", DEFAULT_PENALTY, CATEGORY_EN_ENG),
            new Rule("wen_to_weng", "wen", "weng", DEFAULT_PENALTY, CATEGORY_EN_ENG),
            new Rule("zen_to_zeng", "zen", "zeng", DEFAULT_PENALTY, CATEGORY_EN_ENG),
            new Rule("bin_to_bing", "bin", "bing", DEFAULT_PENALTY, CATEGORY_IN_ING),
            new Rule("jin_to_jing", "jin", "jing", DEFAULT_PENALTY, CATEGORY_IN_ING),
            new Rule("lin_to_ling", "lin", "ling", DEFAULT_PENALTY, CATEGORY_IN_ING),
            new Rule("min_to_ming", "min", "ming", DEFAULT_PENALTY, CATEGORY_IN_ING),
            new Rule("pin_to_ping", "pin", "ping", DEFAULT_PENALTY, CATEGORY_IN_ING),
            new Rule("qin_to_qing", "qin", "qing", DEFAULT_PENALTY, CATEGORY_IN_ING),
            new Rule("xin_to_xing", "xin", "xing", DEFAULT_PENALTY, CATEGORY_IN_ING),
            new Rule("yin_to_ying", "yin", "ying", DEFAULT_PENALTY, CATEGORY_IN_ING),
            new Rule("xong_to_xiong", "xong", "xiong", DEFAULT_PENALTY, CATEGORY_ONG_IONG),
            new Rule("jong_to_jiong", "jong", "jiong", DEFAULT_PENALTY, CATEGORY_ONG_IONG),
            new Rule("qong_to_qiong", "qong", "qiong", DEFAULT_PENALTY, CATEGORY_ONG_IONG),
            new Rule("cong_to_cun", "cong", "cun", DEFAULT_PENALTY, CATEGORY_ONG_UN),
            new Rule("dong_to_dun", "dong", "dun", DEFAULT_PENALTY, CATEGORY_ONG_UN),
            new Rule("gong_to_gun", "gong", "gun", DEFAULT_PENALTY, CATEGORY_ONG_UN),
            new Rule("hong_to_hun", "hong", "hun", DEFAULT_PENALTY, CATEGORY_ONG_UN),
            new Rule("jong_to_jun", "jong", "jun", DEFAULT_PENALTY, CATEGORY_ONG_UN),
            new Rule("kong_to_kun", "kong", "kun", DEFAULT_PENALTY, CATEGORY_ONG_UN),
            new Rule("long_to_lun", "long", "lun", DEFAULT_PENALTY, CATEGORY_ONG_UN),
            new Rule("qong_to_qun", "qong", "qun", DEFAULT_PENALTY, CATEGORY_ONG_UN),
            new Rule("rong_to_run", "rong", "run", DEFAULT_PENALTY, CATEGORY_ONG_UN),
            new Rule("song_to_sun", "song", "sun", DEFAULT_PENALTY, CATEGORY_ONG_UN),
            new Rule("tong_to_tun", "tong", "tun", DEFAULT_PENALTY, CATEGORY_ONG_UN),
            new Rule("xiong_to_xun", "xiong", "xun", DEFAULT_PENALTY, CATEGORY_XIONG_XUN),
            new Rule("yong_to_yun", "yong", "yun", DEFAULT_PENALTY, CATEGORY_ONG_UN),
            new Rule("zong_to_zun", "zong", "zun", DEFAULT_PENALTY, CATEGORY_ONG_UN),
            new Rule("xie_to_xue", "xie", "xue", DEFAULT_PENALTY, CATEGORY_XIE_XUE)
    ));

    private FuzzyPinyinRules() {}

    public static List<Rule> all() { return RULES; }
}
