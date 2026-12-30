package com.shiyu.sime.ime.engine;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** Versioned, immutable fuzzy-pinyin spelling rules. */
public final class FuzzyPinyinRules {
    public static final int VERSION = 7;
    public static final float DEFAULT_PENALTY = 1.25f;

    public static final class Rule {
        public final String id;
        public final String from;
        public final String to;
        public final float penalty;

        private Rule(String id, String from, String to, float penalty) {
            this.id = id;
            this.from = from;
            this.to = to;
            this.penalty = penalty;
        }
    }

    private static final List<Rule> RULES = Collections.unmodifiableList(Arrays.asList(
            new Rule("ben_to_beng", "ben", "beng", DEFAULT_PENALTY),
            new Rule("fen_to_feng", "fen", "feng", DEFAULT_PENALTY),
            new Rule("gen_to_geng", "gen", "geng", DEFAULT_PENALTY),
            new Rule("hen_to_heng", "hen", "heng", DEFAULT_PENALTY),
            new Rule("ken_to_keng", "ken", "keng", DEFAULT_PENALTY),
            new Rule("men_to_meng", "men", "meng", DEFAULT_PENALTY),
            new Rule("pen_to_peng", "pen", "peng", DEFAULT_PENALTY),
            new Rule("ren_to_reng", "ren", "reng", DEFAULT_PENALTY),
            new Rule("sen_to_seng", "sen", "seng", DEFAULT_PENALTY),
            new Rule("wen_to_weng", "wen", "weng", DEFAULT_PENALTY),
            new Rule("zen_to_zeng", "zen", "zeng", DEFAULT_PENALTY),
            new Rule("bin_to_bing", "bin", "bing", DEFAULT_PENALTY),
            new Rule("jin_to_jing", "jin", "jing", DEFAULT_PENALTY),
            new Rule("lin_to_ling", "lin", "ling", DEFAULT_PENALTY),
            new Rule("min_to_ming", "min", "ming", DEFAULT_PENALTY),
            new Rule("pin_to_ping", "pin", "ping", DEFAULT_PENALTY),
            new Rule("qin_to_qing", "qin", "qing", DEFAULT_PENALTY),
            new Rule("xin_to_xing", "xin", "xing", DEFAULT_PENALTY),
            new Rule("yin_to_ying", "yin", "ying", DEFAULT_PENALTY),
            new Rule("xong_to_xiong", "xong", "xiong", DEFAULT_PENALTY),
            new Rule("jong_to_jiong", "jong", "jiong", DEFAULT_PENALTY),
            new Rule("qong_to_qiong", "qong", "qiong", DEFAULT_PENALTY),
            new Rule("cong_to_cun", "cong", "cun", DEFAULT_PENALTY),
            new Rule("dong_to_dun", "dong", "dun", DEFAULT_PENALTY),
            new Rule("gong_to_gun", "gong", "gun", DEFAULT_PENALTY),
            new Rule("hong_to_hun", "hong", "hun", DEFAULT_PENALTY),
            new Rule("jong_to_jun", "jong", "jun", DEFAULT_PENALTY),
            new Rule("kong_to_kun", "kong", "kun", DEFAULT_PENALTY),
            new Rule("long_to_lun", "long", "lun", DEFAULT_PENALTY),
            new Rule("qong_to_qun", "qong", "qun", DEFAULT_PENALTY),
            new Rule("rong_to_run", "rong", "run", DEFAULT_PENALTY),
            new Rule("song_to_sun", "song", "sun", DEFAULT_PENALTY),
            new Rule("tong_to_tun", "tong", "tun", DEFAULT_PENALTY),
            new Rule("xiong_to_xun", "xiong", "xun", DEFAULT_PENALTY),
            new Rule("yong_to_yun", "yong", "yun", DEFAULT_PENALTY),
            new Rule("zong_to_zun", "zong", "zun", DEFAULT_PENALTY),
            new Rule("xie_to_xue", "xie", "xue", DEFAULT_PENALTY)
    ));

    private FuzzyPinyinRules() {}

    public static List<Rule> all() { return RULES; }
}
