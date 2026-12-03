package com.aoo.bcg.common.net;

import java.net.InetAddress;
import java.net.UnknownHostException;

/** Strict client-IP boundary shared by gateway and authenticated HTTP services. */
public final class TrustedClientIp {
    private TrustedClientIp() {}

    public static String fromInternalHeader(InetAddress remote, String internalClientIp) {
        if (remote == null) throw new IllegalArgumentException("remote address required");
        if (internalClientIp == null || internalClientIp.isBlank()) return normalizeAddress(remote);
        if (!isLoopbackLike(remote)) throw new IllegalArgumentException("internal client IP header requires loopback proxy");
        return normalize(internalClientIp);
    }

    public static String fromTrustedEdge(InetAddress peer, String forwardedFor) {
        if (peer == null) throw new IllegalArgumentException("remote address required");
        String direct = normalizeAddress(peer);
        if (!isLoopbackLike(peer) || forwardedFor == null || forwardedFor.isBlank()) return direct;
        String[] chain = forwardedFor.split(",", -1);
        for (int index = chain.length - 1; index >= 0; index--) {
            String candidate = chain[index].strip();
            if (!candidate.isEmpty()) return normalize(candidate);
        }
        throw new IllegalArgumentException("forwarded client IP is empty");
    }

    public static String normalize(String value) {
        String literal = value == null ? "" : value.strip();
        if (literal.startsWith("[") && literal.endsWith("]")) literal = literal.substring(1, literal.length() - 1);
        if (literal.isEmpty() || literal.length() > 64 || !literal.matches("[0-9A-Fa-f:.]+")
                || (!literal.contains(":") && !literal.matches("(?:\\d{1,3}\\.){3}\\d{1,3}"))) {
            throw new IllegalArgumentException("client IP must be an IPv4 or IPv6 literal");
        }
        if (!literal.contains(":")) {
            for (String octet : literal.split("\\.", -1)) {
                if (Integer.parseInt(octet) > 255) throw new IllegalArgumentException("invalid IPv4 literal");
            }
        }
        try {
            InetAddress parsed = InetAddress.getByName(literal);
            if (!literal.contains(":") && parsed.getAddress().length != 4) throw new IllegalArgumentException("invalid IPv4 literal");
            if (literal.contains(":") && parsed.getAddress().length != 16) throw new IllegalArgumentException("invalid IPv6 literal");
            return parsed.getHostAddress();
        } catch (UnknownHostException invalid) {
            throw new IllegalArgumentException("invalid client IP literal", invalid);
        }
    }

    private static String normalizeAddress(InetAddress address) {
        // Preserve a real 16-byte IPv6 peer as IPv6. InetAddress.getByName folds
        // IPv4-mapped text back into four bytes, which would incorrectly reject
        // the canonical hostAddress of an actual Inet6Address.
        if (address.getAddress().length == 16) return address.getHostAddress();
        return normalize(address.getHostAddress());
    }

    /** Trusts true 16-byte IPv4-mapped addresses only for embedded 127/8. */
    public static boolean isLoopbackLike(InetAddress address) {
        if (address == null) return false;
        if (address.isLoopbackAddress()) return true;
        byte[] raw = address.getAddress();
        if (raw.length != 16) return false;
        for (int index = 0; index < 10; index++) if (raw[index] != 0) return false;
        return raw[10] == (byte) 0xff && raw[11] == (byte) 0xff && (raw[12] & 0xff) == 127;
    }
}
