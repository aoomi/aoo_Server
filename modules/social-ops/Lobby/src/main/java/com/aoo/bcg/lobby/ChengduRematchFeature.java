package com.aoo.bcg.lobby;

/** Migration is inert unless an operator explicitly enables and mounts the complete integration. */
final class ChengduRematchFeature {
    private static volatile boolean installed;
    private ChengduRematchFeature() {}
    static boolean configured(){return Boolean.getBoolean("aoo.hall.chengdu-rematch.enabled");}
    static boolean enabled(){return installed && configured();}
    static void installed(){installed=true;}
}
