// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.util.Base64;
import android.util.Log;
import android.util.Xml;

import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserException;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;

/**
 * XML property lists as binary ones (bplist00). iOS here refuses an app whose Info.plist is
 * XML (tiann/iDroid#208: the installer reads no bundle identifier from it); the same file as
 * a binary plist installs and launches. Installer converts every Info.plist of an IPA while
 * it unpacks it. A file that is not an XML plist, or that this cannot read, stays as it was.
 */
final class Plists {
    private static final String TAG = "iDroid";

    private Plists() { }

    /** Rewrites `f` as a binary plist if it is an XML one. True when it did. */
    static boolean xmlToBinary(File f) {
        byte[] data;
        try (InputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            for (int n; (n = in.read(buf)) > 0; ) b.write(buf, 0, n);
            data = b.toByteArray();
        } catch (IOException e) {
            return false;
        }
        if (!looksXml(data)) return false;
        try {
            Object root = parse(data);
            byte[] out = new Writer().write(root);
            File tmp = new File(f.getPath() + ".bin");
            try (OutputStream o = new FileOutputStream(tmp)) {
                o.write(out);
            }
            if (!tmp.renameTo(f)) {
                tmp.delete();
                return false;
            }
            Log.i(TAG, "binary plist from XML: " + f);
            return true;
        } catch (IOException | XmlPullParserException | RuntimeException e) {
            Log.w(TAG, "left as XML: " + f + ": " + e);
            return false;
        }
    }

    private static boolean looksXml(byte[] d) {
        int i = 0;
        if (d.length >= 3 && (d[0] & 0xFF) == 0xEF && (d[1] & 0xFF) == 0xBB && (d[2] & 0xFF) == 0xBF) i = 3;
        while (i < d.length && (d[i] == ' ' || d[i] == '\t' || d[i] == '\r' || d[i] == '\n')) i++;
        return i < d.length && d[i] == '<';
    }

    // --- XML ---

    private static Object parse(byte[] data) throws IOException, XmlPullParserException {
        XmlPullParser p = Xml.newPullParser();
        p.setInput(new java.io.ByteArrayInputStream(data), null);
        int t;
        while ((t = p.next()) != XmlPullParser.START_TAG)
            if (t == XmlPullParser.END_DOCUMENT) throw new IOException("empty plist");
        if (!"plist".equals(p.getName())) throw new IOException("root is " + p.getName());
        while ((t = p.next()) != XmlPullParser.START_TAG)
            if (t == XmlPullParser.END_TAG || t == XmlPullParser.END_DOCUMENT) throw new IOException("empty plist");
        return value(p);
    }

    /** The value whose start tag the parser is on; leaves it on the matching end tag. */
    private static Object value(XmlPullParser p) throws IOException, XmlPullParserException {
        String tag = p.getName();
        switch (tag) {
            case "dict": {
                Map<String, Object> m = new LinkedHashMap<>();
                String key = null;
                for (int t; (t = p.next()) != XmlPullParser.END_TAG; ) {
                    if (t == XmlPullParser.END_DOCUMENT) throw new IOException("unterminated dict");
                    if (t != XmlPullParser.START_TAG) continue;
                    if ("key".equals(p.getName())) {
                        key = p.nextText();
                    } else {
                        if (key == null) throw new IOException("dict value without a key");
                        m.put(key, value(p));
                        key = null;
                    }
                }
                return m;
            }
            case "array": {
                List<Object> a = new ArrayList<>();
                for (int t; (t = p.next()) != XmlPullParser.END_TAG; ) {
                    if (t == XmlPullParser.END_DOCUMENT) throw new IOException("unterminated array");
                    if (t == XmlPullParser.START_TAG) a.add(value(p));
                }
                return a;
            }
            case "string": return p.nextText();
            case "integer": return new java.math.BigInteger(p.nextText().trim());
            case "real": return Double.parseDouble(p.nextText().trim());
            case "true": skipEnd(p); return Boolean.TRUE;
            case "false": skipEnd(p); return Boolean.FALSE;
            case "data": return Base64.decode(p.nextText().replaceAll("\\s", ""), Base64.DEFAULT);
            case "date": {
                SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT);
                f.setTimeZone(TimeZone.getTimeZone("UTC"));
                try {
                    return new PlistDate(f.parse(p.nextText().trim()).getTime());
                } catch (ParseException e) {
                    throw new IOException(e);
                }
            }
            default: throw new IOException("unknown plist element " + tag);
        }
    }

    private static void skipEnd(XmlPullParser p) throws IOException, XmlPullParserException {
        for (int t; (t = p.next()) != XmlPullParser.END_TAG; )
            if (t == XmlPullParser.END_DOCUMENT) throw new IOException("unterminated element");
    }

    private static final class PlistDate {
        final long millis;
        PlistDate(long millis) { this.millis = millis; }
    }

    // --- bplist00 ---

    private static final class Writer {
        /** An object and, for a container, the indices of its members (a dict: keys, then values). */
        private static final class Node {
            final Object value;
            int[] refs;
            Node(Object value) { this.value = value; }
        }

        private final List<Node> nodes = new ArrayList<>();
        private int refSize;

        byte[] write(Object root) throws IOException {
            add(root);
            int n = nodes.size();
            refSize = n < 0x100 ? 1 : n < 0x10000 ? 2 : 4;
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            out.write("bplist00".getBytes(StandardCharsets.US_ASCII));
            long[] offsets = new long[n];
            for (int i = 0; i < n; i++) {
                Node node = nodes.get(i);
                offsets[i] = out.size();
                if (node.value instanceof Map) {
                    marker(out, 0xD, node.refs.length / 2);
                    for (int r : node.refs) be(out, r, refSize);
                } else if (node.value instanceof List) {
                    marker(out, 0xA, node.refs.length);
                    for (int r : node.refs) be(out, r, refSize);
                } else {
                    writeScalar(out, node.value);
                }
            }
            long tableAt = out.size();
            int offSize = tableAt < 0x100 ? 1 : tableAt < 0x10000 ? 2 : tableAt < 0x100000000L ? 4 : 8;
            for (long o : offsets) be(out, o, offSize);
            out.write(new byte[6]);
            out.write(offSize);
            out.write(refSize);
            be(out, n, 8);
            be(out, 0, 8);  // the top object is the first
            be(out, tableAt, 8);
            return out.toByteArray();
        }

        private int add(Object o) {
            int at = nodes.size();
            Node node = new Node(o);
            nodes.add(node);
            if (o instanceof Map) {
                Map<?, ?> m = (Map<?, ?>) o;
                int[] refs = new int[2 * m.size()];
                int k = 0;
                for (Object key : m.keySet()) refs[k++] = add(key);
                for (Object v : m.values()) refs[k++] = add(v);
                node.refs = refs;
            } else if (o instanceof List) {
                List<?> l = (List<?>) o;
                int[] refs = new int[l.size()];
                for (int k = 0; k < refs.length; k++) refs[k] = add(l.get(k));
                node.refs = refs;
            }
            return at;
        }

        private void writeScalar(ByteArrayOutputStream out, Object o) throws IOException {
            if (o instanceof String) {
                String s = (String) o;
                boolean ascii = true;
                for (int k = 0; k < s.length(); k++) if (s.charAt(k) > 0x7F) { ascii = false; break; }
                if (ascii) {
                    marker(out, 0x5, s.length());
                    out.write(s.getBytes(StandardCharsets.US_ASCII));
                } else {
                    marker(out, 0x6, s.length());  // UTF-16 code units
                    out.write(s.getBytes(StandardCharsets.UTF_16BE));
                }
            } else if (o instanceof java.math.BigInteger) {
                java.math.BigInteger v = (java.math.BigInteger) o;
                if (v.bitLength() > 64 || (v.signum() < 0 && v.bitLength() > 63)) throw new IOException("integer out of range");
                long l = v.longValue();
                if (v.signum() < 0 || l < 0) {  // negative, or unsigned past 2^63: 8 bytes
                    out.write(0x13);
                    be(out, l, 8);
                } else if (l < 0x100) {
                    out.write(0x10);
                    be(out, l, 1);
                } else if (l < 0x10000) {
                    out.write(0x11);
                    be(out, l, 2);
                } else if (l < 0x100000000L) {
                    out.write(0x12);
                    be(out, l, 4);
                } else {
                    out.write(0x13);
                    be(out, l, 8);
                }
            } else if (o instanceof Double) {
                out.write(0x23);
                be(out, Double.doubleToRawLongBits((Double) o), 8);
            } else if (o instanceof Boolean) {
                out.write((Boolean) o ? 0x09 : 0x08);
            } else if (o instanceof byte[]) {
                byte[] b = (byte[]) o;
                marker(out, 0x4, b.length);
                out.write(b);
            } else if (o instanceof PlistDate) {
                out.write(0x33);  // seconds since 2001-01-01 00:00:00 UTC
                be(out, Double.doubleToRawLongBits((((PlistDate) o).millis - 978307200000L) / 1000.0), 8);
            } else {
                throw new IOException("cannot write " + o.getClass());
            }
        }

        private static void marker(ByteArrayOutputStream out, int type, int count) {
            if (count < 15) {
                out.write((type << 4) | count);
                return;
            }
            out.write((type << 4) | 0xF);
            if (count < 0x100) {
                out.write(0x10);
                be(out, count, 1);
            } else if (count < 0x10000) {
                out.write(0x11);
                be(out, count, 2);
            } else {
                out.write(0x12);
                be(out, count, 4);
            }
        }

        private static void be(ByteArrayOutputStream out, long v, int size) {
            for (int k = size - 1; k >= 0; k--) out.write((int) (v >>> (8 * k)) & 0xFF);
        }
    }
}
