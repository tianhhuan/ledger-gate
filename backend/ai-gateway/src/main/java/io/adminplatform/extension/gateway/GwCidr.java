package io.adminplatform.extension.gateway;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;

/** Numeric IP parsing and bytewise matching, without hostname resolution. */
final class GwCidr {
    private final byte[] network;
    private final int prefix;

    private GwCidr(byte[] network, int prefix) {
        this.network = network;
        this.prefix = prefix;
        int wholeBytes = prefix / 8;
        if (prefix % 8 != 0) {
            network[wholeBytes] &= (byte) (0xff << (8 - prefix % 8));
            wholeBytes++;
        }
        Arrays.fill(network, wholeBytes, network.length, (byte) 0);
    }

    static GwCidr parse(String value) {
        int slash = value == null ? -1 : value.indexOf('/');
        if (slash < 1) throw invalid();
        byte[] address = rawAddress(value.substring(0, slash));
        int prefix = decimal(value, slash + 1, value.length(), 128);
        if (address == null || prefix < 0 || prefix > address.length * 8) throw invalid();
        if (mapped(address) && prefix >= 96) {
            return new GwCidr(Arrays.copyOfRange(address, 12, 16), prefix - 96);
        }
        return new GwCidr(address, prefix);
    }

    boolean matches(byte[] address) {
        if (address == null || address.length != network.length) return false;
        int wholeBytes = prefix / 8;
        for (int i = 0; i < wholeBytes; i++) {
            if (address[i] != network[i]) return false;
        }
        int remaining = prefix % 8;
        return remaining == 0 || ((address[wholeBytes] ^ network[wholeBytes]) & (0xff << (8 - remaining))) == 0;
    }

    static byte[] address(String value) {
        byte[] address = rawAddress(value);
        return mapped(address) ? Arrays.copyOfRange(address, 12, 16) : address;
    }

    static String format(byte[] address) {
        if (address == null) return "";
        try {
            return InetAddress.getByAddress(address).getHostAddress();
        } catch (UnknownHostException impossible) {
            throw new IllegalArgumentException("Invalid IP byte count", impossible);
        }
    }

    private static boolean mapped(byte[] address) {
        if (address == null || address.length != 16 || address[10] != (byte) 0xff || address[11] != (byte) 0xff)
            return false;
        for (int i = 0; i < 10; i++) if (address[i] != 0) return false;
        return true;
    }

    private static byte[] rawAddress(String value) {
        if (value == null || value.isEmpty() || value.length() > 45) return null;
        if (value.indexOf(':') < 0) {
            byte[] address = new byte[4];
            return ipv4(value, 0, address, 0) ? address : null;
        }

        byte[] address = new byte[16];
        int gap = value.indexOf("::");
        if (gap < 0) return groups(value, 0, value.length(), address, 0) == 16 ? address : null;
        int left = groups(value, 0, gap, address, 0);
        if (left < 0) return null;
        int right = groups(value, gap + 2, value.length(), address, left);
        if (right < 0 || right == 16) return null;
        System.arraycopy(address, left, address, 16 - (right - left), right - left);
        Arrays.fill(address, left, 16 - (right - left), (byte) 0);
        return address;
    }

    private static int groups(String value, int start, int end, byte[] address, int offset) {
        if (start == end) return offset;
        while (start < end) {
            int colon = value.indexOf(':', start);
            int stop = colon < 0 || colon >= end ? end : colon;
            int dot = value.indexOf('.', start);
            if (dot >= 0 && dot < stop) {
                return stop == value.length() && offset <= 12 && ipv4(value, start, address, offset)
                        ? offset + 4 : -1;
            }
            if (offset == 16 || stop == start || stop - start > 4) return -1;
            int group = 0;
            for (int i = start; i < stop; i++) {
                char ch = value.charAt(i);
                int digit = Character.digit(ch, 16);
                if (ch > 127 || digit < 0) return -1;
                group = (group << 4) | digit;
            }
            address[offset++] = (byte) (group >> 8);
            address[offset++] = (byte) group;
            if (stop == end) return offset;
            start = stop + 1;
        }
        return -1;
    }

    private static boolean ipv4(String value, int start, byte[] address, int offset) {
        for (int part = 0; part < 4; part++) {
            int dot = value.indexOf('.', start);
            if ((part == 3) != (dot < 0)) return false;
            int end = dot < 0 ? value.length() : dot;
            int octet = decimal(value, start, end, 255);
            if (octet < 0) return false;
            address[offset + part] = (byte) octet;
            start = end + 1;
        }
        return true;
    }

    private static int decimal(String value, int start, int end, int max) {
        if (start >= end || end - start > 3 || (end - start > 1 && value.charAt(start) == '0')) return -1;
        int number = 0;
        for (int i = start; i < end; i++) {
            int digit = value.charAt(i) - '0';
            if (digit < 0 || digit > 9) return -1;
            number = number * 10 + digit;
        }
        return number <= max ? number : -1;
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Expected a numeric IPv4 or IPv6 address with a valid CIDR prefix");
    }
}
