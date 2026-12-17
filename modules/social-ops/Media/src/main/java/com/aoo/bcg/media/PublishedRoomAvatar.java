package com.aoo.bcg.media;

import java.io.IOException;
import java.sql.SQLException;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;

/** Internal media lookup only after room authority has selected an occupied target. */
final class PublishedRoomAvatar {
    private static final int MAX = 5 * 1024 * 1024;
    private final DataSource source;
    private final MediaUploadService media;

    record Content(String mime, byte[] bytes) {}

    PublishedRoomAvatar(DataSource source, MediaUploadService media) {
        this.source = Objects.requireNonNull(source);
        this.media = Objects.requireNonNull(media);
    }

    Optional<Content> open(long trustedOwner) {
        return open(trustedOwner,null);
    }

    Optional<Content> open(long trustedOwner, Long expectedAsset) {
        if (trustedOwner <= 0) throw new SecurityException("room portrait unavailable");
        Long assetId = selected(trustedOwner);
        if (assetId == null || expectedAsset != null && !expectedAsset.equals(assetId)) return Optional.empty();
        try {
            // Preserve uploaded asset access: the published profile must still own it. This
            // is a service-owned delegation after room authorization, not user impersonation.
            var asset = media.authorizeRead(trustedOwner, assetId);
            if (asset.kind() != MediaPolicy.Kind.AVATAR || asset.size() < 1 || asset.size() > MAX
                    || !java.util.Set.of("image/jpeg", "image/png", "image/webp").contains(asset.mime())) return Optional.empty();
            byte[] bytes;
            try (var stream = media.open(asset)) { bytes = stream.readNBytes(MAX + 1); }
            if (bytes.length != asset.size() || !stillSelected(trustedOwner, assetId)) return Optional.empty();
            return Optional.of(new Content(asset.mime(), bytes));
        } catch (SecurityException denied) {
            return Optional.empty();
        } catch (IOException failure) {
            throw new IllegalStateException("room portrait stream failed", failure);
        }
    }

    private boolean stillSelected(long actor, long assetId) {
        return Objects.equals(selected(actor), assetId);
    }

    private Long selected(long trustedOwner) {
        String sql = """
                SELECT a.id
                FROM player_profile p JOIN media_asset a ON a.id=p.avatar_asset_id
                JOIN media_asset_access x ON x.asset_id=a.id AND x.owner_id=p.player_id
                WHERE p.player_id=? AND a.kind='AVATAR' AND a.state='READY'
                """;
        try (var c = source.getConnection(); var q = c.prepareStatement(sql)) {
            q.setLong(1, trustedOwner);
            try (var rows = q.executeQuery()) { return rows.next() ? rows.getLong(1) : null; }
        } catch (SQLException failure) {
            throw new IllegalStateException("room portrait selection failed", failure);
        }
    }
}
