package business.global.pk.zjh;

import com.aoo.bcg.gamespi.GameDescriptor;
import com.aoo.bcg.gamespi.GameProvider;
import com.aoo.bcg.poker.PokerFamilyProviderFactory;
import java.util.Optional;

/** Binds the independently packaged ZJH game to its compare-hand Poker family. */
public final class ZjhPokerFamilyProviderFactory implements PokerFamilyProviderFactory {
    @Override
    public Optional<GameProvider> create(GameDescriptor descriptor) {
        ZjhGameProvider provider = new ZjhGameProvider();
        return provider.descriptor().equals(descriptor) ? Optional.of(provider) : Optional.empty();
    }
}
