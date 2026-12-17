package com.aoo.bcg.gamespi;

/** Internal proof that the native provider froze a real round result, independent of its snapshot representation. */
public interface ScoredRoundAuthority {
    /** Returns the positive one-based scored round, or zero while waiting, playing, or unscored. */
    int scoredRoundForPersistence();
}
