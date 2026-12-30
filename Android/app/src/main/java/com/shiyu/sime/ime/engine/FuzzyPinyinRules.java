package com.shiyu.sime.ime.engine;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** Versioned, immutable fuzzy-pinyin spelling rules. */
public final class FuzzyPinyinRules {
    public static final int VERSION = 13;

    public static final int CATEGORY_EN_ENG = 0;
    public static final int CATEGORY_IN_ING = 1;
    public static final int CATEGORY_ONG_IONG = 2;
    public static final int CATEGORY_ONG_UN = 3;
    public static final int CATEGORY_ALWAYS_ON = -1;
    public static final int CATEGORY_COUNT = 4;
    public static final int ALL_CATEGORIES_MASK = (1 << CATEGORY_COUNT) - 1;

    public static final class Rule {
        public final String id;
        public final String from;
        public final String to;
        public final int category;

        private Rule(String id, String from, String to, int category) {
            this.id = id;
            this.from = from;
            this.to = to;
            this.category = category;
        }
    }

    private static final List<Rule> RULES = Collections.unmodifiableList(Arrays.asList(
            new Rule("eng_to_en", "eng", "en", CATEGORY_EN_ENG),
            new Rule("beng_to_ben", "beng", "ben", CATEGORY_EN_ENG),
            new Rule("ben_to_beng", "ben", "beng", CATEGORY_EN_ENG),
            new Rule("feng_to_fen", "feng", "fen", CATEGORY_EN_ENG),
            new Rule("fen_to_feng", "fen", "feng", CATEGORY_EN_ENG),
            new Rule("geng_to_gen", "geng", "gen", CATEGORY_EN_ENG),
            new Rule("gen_to_geng", "gen", "geng", CATEGORY_EN_ENG),
            new Rule("heng_to_hen", "heng", "hen", CATEGORY_EN_ENG),
            new Rule("hen_to_heng", "hen", "heng", CATEGORY_EN_ENG),
            new Rule("keng_to_ken", "keng", "ken", CATEGORY_EN_ENG),
            new Rule("ken_to_keng", "ken", "keng", CATEGORY_EN_ENG),
            new Rule("meng_to_men", "meng", "men", CATEGORY_EN_ENG),
            new Rule("men_to_meng", "men", "meng", CATEGORY_EN_ENG),
            new Rule("peng_to_pen", "peng", "pen", CATEGORY_EN_ENG),
            new Rule("pen_to_peng", "pen", "peng", CATEGORY_EN_ENG),
            new Rule("reng_to_ren", "reng", "ren", CATEGORY_EN_ENG),
            new Rule("ren_to_reng", "ren", "reng", CATEGORY_EN_ENG),
            new Rule("seng_to_sen", "seng", "sen", CATEGORY_EN_ENG),
            new Rule("sen_to_seng", "sen", "seng", CATEGORY_EN_ENG),
            new Rule("weng_to_wen", "weng", "wen", CATEGORY_EN_ENG),
            new Rule("wen_to_weng", "wen", "weng", CATEGORY_EN_ENG),
            new Rule("zeng_to_zen", "zeng", "zen", CATEGORY_EN_ENG),
            new Rule("zen_to_zeng", "zen", "zeng", CATEGORY_EN_ENG),
            new Rule("zheng_to_zhen", "zheng", "zhen", CATEGORY_EN_ENG),
            new Rule("cheng_to_chen", "cheng", "chen", CATEGORY_EN_ENG),
            new Rule("sheng_to_shen", "sheng", "shen", CATEGORY_EN_ENG),
            new Rule("bing_to_bin", "bing", "bin", CATEGORY_IN_ING),
            new Rule("bin_to_bing", "bin", "bing", CATEGORY_IN_ING),
            new Rule("jing_to_jin", "jing", "jin", CATEGORY_IN_ING),
            new Rule("jin_to_jing", "jin", "jing", CATEGORY_IN_ING),
            new Rule("ling_to_lin", "ling", "lin", CATEGORY_IN_ING),
            new Rule("lin_to_ling", "lin", "ling", CATEGORY_IN_ING),
            new Rule("ming_to_min", "ming", "min", CATEGORY_IN_ING),
            new Rule("min_to_ming", "min", "ming", CATEGORY_IN_ING),
            new Rule("ping_to_pin", "ping", "pin", CATEGORY_IN_ING),
            new Rule("pin_to_ping", "pin", "ping", CATEGORY_IN_ING),
            new Rule("qing_to_qin", "qing", "qin", CATEGORY_IN_ING),
            new Rule("qin_to_qing", "qin", "qing", CATEGORY_IN_ING),
            new Rule("xing_to_xin", "xing", "xin", CATEGORY_IN_ING),
            new Rule("xin_to_xing", "xin", "xing", CATEGORY_IN_ING),
            new Rule("ying_to_yin", "ying", "yin", CATEGORY_IN_ING),
            new Rule("yin_to_ying", "yin", "ying", CATEGORY_IN_ING),
            new Rule("xong_to_xiong", "xong", "xiong", CATEGORY_ONG_IONG),
            new Rule("jong_to_jiong", "jong", "jiong", CATEGORY_ONG_IONG),
            new Rule("qong_to_qiong", "qong", "qiong", CATEGORY_ONG_IONG),
            new Rule("cong_to_cun", "cong", "cun", CATEGORY_ONG_UN),
            new Rule("dong_to_dun", "dong", "dun", CATEGORY_ONG_UN),
            new Rule("gong_to_gun", "gong", "gun", CATEGORY_ONG_UN),
            new Rule("hong_to_hun", "hong", "hun", CATEGORY_ONG_UN),
            new Rule("jong_to_jun", "jong", "jun", CATEGORY_ONG_UN),
            new Rule("kong_to_kun", "kong", "kun", CATEGORY_ONG_UN),
            new Rule("long_to_lun", "long", "lun", CATEGORY_ONG_UN),
            new Rule("qong_to_qun", "qong", "qun", CATEGORY_ONG_UN),
            new Rule("rong_to_run", "rong", "run", CATEGORY_ONG_UN),
            new Rule("song_to_sun", "song", "sun", CATEGORY_ONG_UN),
            new Rule("tong_to_tun", "tong", "tun", CATEGORY_ONG_UN),
            new Rule("xiong_to_xun", "xiong", "xun", CATEGORY_ONG_UN),
            new Rule("yong_to_yun", "yong", "yun", CATEGORY_ONG_UN),
            new Rule("zong_to_zun", "zong", "zun", CATEGORY_ONG_UN),
            new Rule("xong_to_xun", "xong", "xun", CATEGORY_ONG_UN),
            new Rule("jiong_to_jun", "jiong", "jun", CATEGORY_ONG_UN),
            new Rule("zhong_to_zhun", "zhong", "zhun", CATEGORY_ONG_UN),
            new Rule("chong_to_chun", "chong", "chun", CATEGORY_ONG_UN),
            new Rule("shong_to_shun", "shong", "shun", CATEGORY_ONG_UN),
            new Rule("xuan_to_xian", "xuan", "xian", CATEGORY_ALWAYS_ON),
            new Rule("teng_to_tun", "teng", "tun", CATEGORY_ALWAYS_ON),
            new Rule("xie_to_xue", "xie", "xue", CATEGORY_ALWAYS_ON),
            new Rule("che_to_ce", "che", "ce", CATEGORY_ALWAYS_ON)
    ));

    private FuzzyPinyinRules() {}

    public static List<Rule> all() { return RULES; }
}
