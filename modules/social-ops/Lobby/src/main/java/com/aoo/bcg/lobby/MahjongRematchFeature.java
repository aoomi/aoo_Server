package com.aoo.bcg.lobby;

/** Migration is inert unless an operator explicitly enables and mounts the complete integration. */
final class MahjongRematchFeature {
    private static volatile boolean installed;
    private MahjongRematchFeature() {}
    static boolean configured(){return Boolean.getBoolean("aoo.hall.mahjong-rematch.enabled");}
    static boolean enabled(){return installed && configured();}
    static void installed(){installed=true;}
}
