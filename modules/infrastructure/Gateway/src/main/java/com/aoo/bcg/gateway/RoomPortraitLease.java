package com.aoo.bcg.gateway;

import io.netty.channel.Channel;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** A transient registered room socket, not a generic avatar token. */
public final class RoomPortraitLease {
    static final String HEADER = "X-Aoo-Room-Portrait";
    static final String PATH = "/api/v2/media/room-portraits/";
    public record Bytes(String mime, byte[] body) {}
    public record Generation(String instanceId,long epoch,long fence,String role) {}
    public interface Authority {
        Optional<Generation> current(ConnectionIdentity user, ConnectionSession room);
        /** Must revalidate this exact generation before and after selecting bytes. */
        Optional<Bytes> read(ConnectionIdentity user, ConnectionSession room, Generation generation, int targetSeat);
    }
    record Grant(String token, long remainingMs) {}
    private record Lease(Channel channel, ConnectionIdentity user, ConnectionSession room,
                         Generation generation, Instant expires, String opaque) {}
    private static final ThreadPoolExecutor WORK = new ThreadPoolExecutor(4,4,15,TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(64),runnable->Thread.ofPlatform().daemon(true).name("room-portrait-read").unstarted(runnable));
    static { WORK.allowCoreThreadTimeOut(true); }
    static final class Busy extends RuntimeException {}
    private final Clock clock;
    private final Authority authority;
    private final SecureRandom random = new SecureRandom();
    private final Map<String,Lease> leases = new ConcurrentHashMap<>();
    private final Map<Channel,String> active = new ConcurrentHashMap<>();
    private final Map<Channel,Long> probeBudget = new ConcurrentHashMap<>();
    private final java.util.Set<Channel> probing=ConcurrentHashMap.newKeySet();

    static void execute(Runnable action) throws RejectedExecutionException { WORK.execute(action); }

    public RoomPortraitLease(Clock clock, Authority authority) {
        this.clock = Objects.requireNonNull(clock);
        this.authority = Objects.requireNonNull(authority);
    }

    Grant issue(Channel channel, ConnectionIdentity identity, ConnectionSession current) {
        if (!channel.isActive() || !identity.roomScoped() || current==null
            || identity.userId()!=Long.parseLong(current.userId())
            || identity.roomId()!=Long.parseLong(current.roomId())
            || !identity.playVersion().equals(current.playVersion())
            || identity.seatId().intValue()!=current.seatId()) throw denied();

        long now=clock.millis();
        synchronized (this) {
            var oldId=active.get(channel);
            var existing=oldId==null?null:leases.get(oldId);
            if(existing!=null && existing.user().equals(identity)
                    && existing.room().connectionId().equals(current.connectionId())
                    && existing.room().generation()==current.generation()
                    && existing.room().seatId()==current.seatId()
                    && now<existing.expires().toEpochMilli())
                return new Grant(existing.opaque(),existing.expires().toEpochMilli()-now);
            Long next=probeBudget.get(channel);
            if(next!=null && now<next || !probing.add(channel))throw new Busy();
            probeBudget.put(channel,now+1_000L);
            if(next==null)channel.closeFuture().addListener(ignored->revoke(channel));
        }

        try {
            // JDBC/current public projection never executes under the lease registry monitor.
            var generation=authority.current(identity,current).orElseThrow(RoomPortraitLease::denied);
            byte[] token=new byte[32];random.nextBytes(token);
            String raw=Base64.getUrlEncoder().withoutPadding().encodeToString(token),hash=hash(raw);
            synchronized (this) {
                if(!channel.isActive())throw denied();
                String prior=active.put(channel,hash);
                if(prior!=null)leases.remove(prior);
                leases.put(hash,new Lease(channel,identity,current,generation,clock.instant().plusSeconds(60),raw));
            }
            return new Grant(raw,60_000L);
        } finally {probing.remove(channel);}
    }

    /** Current verified account auth is still required, never merely possession of the opaque lease. */
    public Optional<Bytes> read(String raw, ConnectionIdentity actor, int onlyTargetSeat) {
        if (raw==null || !raw.matches("[A-Za-z0-9_-]{43}") || actor==null
                || onlyTargetSeat<0 || onlyTargetSeat>9) throw denied();
        String id=hash(raw);
        Lease entry=leases.get(id);
        if(!valid(id,entry,actor)) throw denied();
        Optional<Bytes> photo=authority.read(entry.user(),entry.room(),entry.generation(),onlyTargetSeat);
        // Connecting/disconnecting while Media is loading must not leak a late result.
        if(!valid(id,entry,actor)) throw denied();
        return photo;
    }

    private boolean valid(String id,Lease entry,ConnectionIdentity actor) {
        return entry!=null && entry.channel().isActive() && id.equals(active.get(entry.channel()))
                && clock.instant().isBefore(entry.expires())
                && !actor.roomScoped()
                && actor.userId()==entry.user().userId()
                && actor.authGeneration()==entry.user().authGeneration()
                && actor.sessionId().equals(entry.user().sessionId())
                && actor.origin().equals(entry.user().origin())
                && actor.deviceFingerprint().equals(entry.user().deviceFingerprint())
                && actor.pageInstanceId().equals(entry.user().pageInstanceId());
    }

    private synchronized void revoke(Channel channel) {
        var id=active.remove(channel);if(id!=null)leases.remove(id);
        probeBudget.remove(channel);
        probing.remove(channel);
    }

    private static String hash(String raw) {
        try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(raw.getBytes(java.nio.charset.StandardCharsets.US_ASCII)));}
        catch(java.security.NoSuchAlgorithmException impossible){throw new IllegalStateException(impossible);}
    }

    private static SecurityException denied(){return new SecurityException("room portrait unavailable");}
}
