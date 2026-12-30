package com.shiyu.sime.ime.engine;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** Versioned, immutable fuzzy-pinyin spelling rules. */
public final class FuzzyPinyinRules {
    public static final int VERSION = 5;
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
            new Rule("en_to_eng", "en", "eng", DEFAULT_PENALTY),
            new Rule("eng_to_en", "eng", "en", DEFAULT_PENALTY),
            new Rule("in_to_ing", "in", "ing", DEFAULT_PENALTY),
            new Rule("ing_to_in", "ing", "in", DEFAULT_PENALTY),
            new Rule("xong_to_xiong", "xong", "xiong", DEFAULT_PENALTY),
            new Rule("jong_to_jiong", "jong", "jiong", DEFAULT_PENALTY),
            new Rule("qong_to_qiong", "qong", "qiong", DEFAULT_PENALTY),
            new Rule("cong_to_un", "cong", "un", DEFAULT_PENALTY),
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
            new Rule("xong_to_xun", "xong", "xun", DEFAULT_PENALTY),
            new Rule("yong_to_yun", "yong", "yun", DEFAULT_PENALTY),
            new Rule("zong_to_zun", "zong", "zun", DEFAULT_PENALTY),
            new Rule("xie_to_xue", "xie", "xue", DEFAULT_PENALTY)
    ));

    private FuzzyPinyinRules() {}

    public static List<Rule> all() { return RULES; }
}
