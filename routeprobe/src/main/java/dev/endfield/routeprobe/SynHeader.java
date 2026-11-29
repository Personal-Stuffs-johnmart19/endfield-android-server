package dev.endfield.routeprobe;

/** Accepts direct TCP headers with an initial SYN and no TCP payload. */
final class SynHeader {
    static final int PREFIX_BYTES = 54;
    private static final int TCP = 6;

    static Match match(byte[] packet, int length) {
        if (length < 20 || length > packet.length) return null;
        int version = (packet[0] & 0xff) >>> 4;
        int tcpOffset;
        int tcpLength;
        if (version == 4) {
            tcpOffset = (packet[0] & 15) * 4;
            if (tcpOffset < 20 || (packet[9] & 0xff) != TCP || (u16(packet, 6) & 0x3fff) != 0) return null;
            tcpLength = u16(packet, 2) - tcpOffset;
        } else if (version == 6) {
            if (length < 40 || (packet[6] & 0xff) != TCP) return null;
            tcpOffset = 40;
            tcpLength = u16(packet, 4);
        } else {
            return null;
        }
        if (length < tcpOffset + 14 || tcpLength < 20) return null;
        int flags = packet[tcpOffset + 13] & 0x3f;
        int tcpHeaderLength = ((packet[tcpOffset + 12] & 0xff) >>> 4) * 4;
        if (flags != 2 || tcpHeaderLength != tcpLength) return null;
        int destinationPort = u16(packet, tcpOffset + 2);
        return destinationPort == 80 || destinationPort == 443 ? new Match(version, destinationPort) : null;
    }

    private static int u16(byte[] packet, int offset) {
        return ((packet[offset] & 0xff) << 8) | (packet[offset + 1] & 0xff);
    }

    record Match(int version, int destinationPort) {}
}
