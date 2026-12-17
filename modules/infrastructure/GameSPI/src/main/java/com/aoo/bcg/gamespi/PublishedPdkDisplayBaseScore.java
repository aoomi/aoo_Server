package com.aoo.bcg.gamespi;

/** Staged capability for signed, ordinary PDK releases; Chengdu XML has its own contract. */
public final class PublishedPdkDisplayBaseScore {
    public static final String PROPERTY = "aoo.pdk.displayBaseScore.signedManifest";
    private static final String FAMILY = "poker:pao-de-kuai";

    private PublishedPdkDisplayBaseScore() {}

    /** Set in Hall and Club only after the matching Gateway provider has been verified. */
    private static String configuredManifest() {
        return System.getProperty(PROPERTY, "");
    }

    public static boolean configured() {
        return configuredManifest().matches("[a-f0-9]{64}");
    }

    public static boolean ordinaryCurrent(GameIdentityPolicy.PublishedIdentity identity) {
        return identity.gameId() != 2001 && FAMILY.equals(identity.family());
    }

    public static boolean ordinaryCurrent(int gameId, String playVersion) {
        return GameIdentityPolicy.currentById(gameId)
                .filter(identity -> identity.playVersion().equals(playVersion))
                .filter(PublishedPdkDisplayBaseScore::ordinaryCurrent).isPresent();
    }

    /** Club only validates template syntax; Hall independently proves the signed identity on entry. */
    public static boolean ordinaryCurrent(String game) {
        if (game == null || game.isBlank()) return false;
        if (game.matches("[0-9]{1,9}")) {
            return GameIdentityPolicy.currentById(Integer.parseInt(game))
                    .filter(PublishedPdkDisplayBaseScore::ordinaryCurrent).isPresent();
        }
        return GameIdentityPolicy.currentByCode(game).filter(PublishedPdkDisplayBaseScore::ordinaryCurrent).isPresent();
    }

    /** The entry must be the very row bound and verified by the caller's signed projection. */
    public static boolean supports(RuntimeMetadataProjection projection, RuntimeMetadataProjection.Entry bound) {
        return projection.trust() == RuntimeMetadataProjection.Trust.SIGNED_CANONICAL
                && configuredManifest().equals(projection.manifestSha256())
                && FAMILY.equals(bound.family())
                && GameIdentityPolicy.currentById(bound.gameId())
                    .filter(PublishedPdkDisplayBaseScore::ordinaryCurrent)
                    .filter(current -> current.gameCode().equals(bound.gameCode()))
                    .filter(current -> current.playVersion().equals(bound.playVersion())).isPresent()
                && projection.rows().contains(bound);
    }
}
