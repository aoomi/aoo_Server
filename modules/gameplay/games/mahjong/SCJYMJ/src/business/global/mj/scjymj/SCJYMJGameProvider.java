package business.global.mj.scjymj;

import com.aoo.bcg.mahjong.MahjongSessionProvider;
import com.aoo.bcg.gamespi.GameRoomFactory;
import com.aoo.bcg.gamespi.GameRoomHandle;
import com.aoo.bcg.gamespi.RoomCreationContext;
import com.aoo.bcg.gamespi.GameServiceLauncher;
import core.server.scjymj.SCJYMJAPP;
import jsproto.c2s.cclass.room.BaseRoomConfigure;
import com.aoo.bcg.gamespi.BridgedGameRoom;
import java.util.Optional;
import java.util.Map;
import com.aoo.bcg.gamespi.GameCapability;
import com.aoo.bcg.gamespi.GameCapabilityManifest;

public final class SCJYMJGameProvider extends MahjongSessionProvider {
    public SCJYMJGameProvider() {
        super(SCJYMJAPP.gameTypeId, "scjymj", "简阳麻将", "legacy-equivalent-1");
    }

    @Override public GameRoomFactory roomFactory() { return this::createLegacyRoom; }
    @Override public Optional<GameServiceLauncher> serviceLauncher() { return Optional.of(SCJYMJAPP::launch); }
    @Override public GameCapabilityManifest capabilityManifest() { return new GameCapabilityManifest(Map.of(
            GameCapability.ROOM_SHUFFLE, "legacy room opXiPai; only while RoomState.Init")); }

    @SuppressWarnings("unchecked")
    private GameRoomHandle createLegacyRoom(RoomCreationContext context) {
        Object value = context.immutableRules().get("baseRoomConfigure");
        if (!(value instanceof BaseRoomConfigure<?> configuration)) {
            throw new IllegalArgumentException("baseRoomConfigure is required");
        }
        if (configuration.getGameType() == null || configuration.getGameType().getId() != descriptor().gameId()) {
            throw new IllegalArgumentException("baseRoomConfigure gameId must be " + descriptor().gameId());
        }
        String roomKey = String.valueOf(context.immutableRules().getOrDefault("roomKey", context.roomId()));
        SCJYMJRoom<?> room = new SCJYMJRoom<>((BaseRoomConfigure) configuration, roomKey, context.ownerId());
        var authority = createAuthority(context);
        return new GameRoomHandle(context.roomId(), descriptor().gameId(), descriptor().version(),
                new BridgedGameRoom(room, authority, null, context.snapshotMetadataSource()),
                null, context.snapshotMetadataSource());
    }
}
