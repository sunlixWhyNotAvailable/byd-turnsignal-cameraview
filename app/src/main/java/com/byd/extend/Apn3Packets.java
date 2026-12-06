package com.byd.extend;

import java.io.*;
import java.net.*;
import java.nio.*;
import java.util.*;

/** Packet parsing only: no simulated DNS or network responses. */
final class Apn3Packets {
    // Exact Cloudlink/NMS route identity. Ambiguous same-prefix entries are never deleted.
    static String routeOwnership(String table,String host,String iface)throws IOException {
        if(table==null)throw new IOException("Missing route inventory");
        String prefix=java.util.regex.Pattern.quote(host)+"(?:/32)?";
        String selected=null;
        for(String raw:table.split("\\R")){
            String line=raw.trim();
            if(!line.matches(prefix+"(?:\\s.*)?"))continue;
            if(selected!=null)throw new IOException("Ambiguous same-prefix routes: "+host);
            selected=line;
        }
        if(selected==null)return "absent";
        if(selected.matches(prefix+" dev "+java.util.regex.Pattern.quote(iface)+" proto static(?: scope link)?"))return "owned";
        if(!selected.matches(prefix+"(?: via [0-9.]+)? dev [A-Za-z0-9_.:-]+(?: proto [A-Za-z0-9]+)?"
                +"(?: scope [A-Za-z0-9]+)?(?: src [0-9.]+)?(?: metric [0-9]+)?(?: onlink)?(?: linkdown)?"))
            throw new IOException("Unrecognized same-prefix route: "+selected);
        return "superseded";
    }
    static String routeDevice(String route)throws IOException {
        String[] words=route.trim().split("\\s+");
        for(int i=0;i+1<words.length;i++)if(words[i].equals("dev"))return words[i+1];
        throw new IOException("Route response has no device: "+route);
    }
    static byte[] dnsQuery(String host, int id) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        out.writeShort(id); out.writeShort(0x100); out.writeShort(1);
        out.writeShort(0); out.writeShort(0); out.writeShort(0);
        for (String label : host.split("\\.")) {
            byte[] text = label.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
            if (text.length == 0 || text.length > 63) throw new IOException("Invalid DNS label");
            out.writeByte(text.length); out.write(text);
        }
        out.writeByte(0); out.writeShort(1); out.writeShort(1);
        return bytes.toByteArray();
    }
    static int nameEnd(byte[] b, int p) throws IOException {
        while (p < b.length) {
            int size = b[p++] & 255;
            if (size == 0) return p;
            if ((size & 0xc0) == 0xc0) {
                if (p >= b.length || (((size & 63) << 8) | (b[p] & 255)) >= b.length)
                    throw new IOException("Invalid DNS compression pointer");
                return p + 1;
            }
            if (size > 63 || p + size > b.length) throw new IOException("Invalid DNS name");
            p += size;
        }
        throw new EOFException("Truncated DNS name");
    }
    static int u16(byte[] b, int p) throws IOException {
        if (p < 0 || p + 2 > b.length) throw new EOFException("Truncated DNS field");
        return ((b[p] & 255) << 8) | (b[p+1] & 255);
    }
    static List<InetAddress> dnsAnswers(byte[] b, int id) throws IOException {
        if (b.length < 12 || u16(b, 0) != id || (u16(b,2) & 0x8000) == 0)
            throw new IOException("DNS response ID/header mismatch");
        int flags = u16(b,2);
        if ((flags & 15) != 0) throw new IOException("DNS rcode=" + (flags & 15));
        if ((flags & 0x200) != 0) throw new IOException("DNS response truncated (TC)");
        int p = 12;
        for (int i=0;i<u16(b,4);i++) { p=nameEnd(b,p); u16(b,p+2); p+=4; }
        List<InetAddress> found = new ArrayList<>();
        for (int i=0;i<u16(b,6);i++) {
            p=nameEnd(b,p);
            int type=u16(b,p), cls=u16(b,p+2), length=u16(b,p+8); p+=10;
            if (p+length > b.length) throw new EOFException("Truncated DNS answer");
            if (type==1 && cls==1 && length==4) found.add(InetAddress.getByAddress(Arrays.copyOfRange(b,p,p+4)));
            p+=length;
        }
        if (found.isEmpty()) throw new UnknownHostException("DNS answer has no IPv4 address");
        return found;
    }
}
