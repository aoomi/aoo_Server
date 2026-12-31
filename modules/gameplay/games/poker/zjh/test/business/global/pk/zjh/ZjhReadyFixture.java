package business.global.pk.zjh;

/** Establish the simulated Hall role and explicit readiness of the actual random seats. */
final class ZjhReadyFixture {
    private ZjhReadyFixture() {}

    static void readyAll(ZjhTable table) {
        if (!table.scopeBinding.club() && !table.scopeBinding.personal()) {
            table.scopeBinding.bind(table.creatorAccount(), table.creatorAccount(),
                    table.seatOf(table.creatorAccount()) >= 0);
        }
        var players = (java.util.Map<?, ?>) table.authoritativeSnapshot().get("players");
        for (var seat : players.keySet()) table.ready((Integer) seat, true);
    }

    static void start(ZjhTable table) {
        readyAll(table);
        table.start();
    }
}
