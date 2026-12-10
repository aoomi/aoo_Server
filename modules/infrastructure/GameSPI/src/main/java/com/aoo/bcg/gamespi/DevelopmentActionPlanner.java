package com.aoo.bcg.gamespi;

import java.util.Map;

/** Optional read-only legal-intent planner. The caller must submit through normal room authority. */
public interface DevelopmentActionPlanner {
    Map<String,Object> developmentAction(long participantId);
}
