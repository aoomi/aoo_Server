package com.aoo.bcg.longcard.kaokao;

import com.aoo.bcg.gamespi.*;
import java.util.*;

public final class JintangGameProvider implements GameProvider {
    static final String CODE = "jintang3000";
    static final String VERSION = "jintang3000-v1.0.0";

    public static boolean owns(GameRoomHandle room) {
        return room.gameId() == 3000 && VERSION.equals(room.playVersion()) && room.legacyRoom() instanceof KaoKaoSession;
    }

    public GameDescriptor descriptor() {
        return new GameDescriptor(3000,CODE,"金堂考考",GameCategory.LONG_CARD,"long-card-sichuan",
            RegionScope.CITY,"sichuan","chengdu",VERSION);
    }

    public GameRoomFactory roomFactory() {
        return context -> new GameRoomHandle(context.roomId(),3000,VERSION,new KaoKaoSession(context),
                context.compatibilityOrigin(),context.snapshotMetadataSource());
    }

    public Optional<GameCommandHandler> commandHandler() { return Optional.of(new AuthoritativeSessionCommandHandler()); }
    public Optional<ReconnectViewProvider<?>> reconnectViewProvider() {
        return Optional.of((player,room) -> room.requireAuthoritativeSession().viewFor(player));
    }
    public Optional<SettlementProvider> settlementProvider() {
        return Optional.of((room,n) -> room.requireAuthoritativeSession().settlement(n,VERSION));
    }
    public Optional<AuthoritativeGameSession> restoreAuthoritativeSession(Map<String,Object> state) {
        return Optional.of(KaoKaoSession.restore(state));
    }
    public Optional<EventReplayProvider> eventReplayProvider() {
        return Optional.of(KaoKaoSession::replay);
    }
    public Map<String,Object> defaultConfiguration() {
        return Map.of("enabled",true,"provider","native-kaokao-family","playVersion",VERSION);
    }
}
