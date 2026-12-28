import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Records an RTSP camera to MP4, and replays MP4 files as an RTSP camera on a loop.
 * Java 17, standard library only.
 *
 * Run it either way:   java -jar rtsp-replayer.jar     or     java RtspReplayer.java
 *
 * Sections: Codec (H.264/H.265), Mp4Writer, Clip (MP4 reader), Camera (RTSP client),
 * Recorder, Server (RTSP server), Window (Swing), main.
 */
public class RtspReplayer {
    static final int CLOCK = 90000; // ticks per second, for RTP and for our MP4 files

    // ------------------------------------------------------------------ helpers

    static final BlockingQueue<String> LOGS = new LinkedBlockingQueue<>(1000);
    static volatile java.util.function.Consumer<String> logSink = System.out::println;

    /** Never blocks, so clicking in the Windows console cannot stall the video. */
    static void log(String f, Object... a) {
        LOGS.offer(LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss.SSS  ")) + String.format(Locale.ROOT, f, a));
    }

    static class Stop {
        private final CountDownLatch latch = new CountDownLatch(1);
        private final Set<Closeable> open = ConcurrentHashMap.newKeySet();

        void now() {
            latch.countDown();
            open.forEach(RtspReplayer::closeQuietly);
        }
        boolean stopped() { return latch.getCount() == 0; }
        boolean await(long ms) throws InterruptedException { return latch.await(ms, TimeUnit.MILLISECONDS); }
        void add(Closeable c) {
            open.add(c);
            if (stopped()) closeQuietly(c);
        }
        void remove(Closeable c) { open.remove(c); }
    }

    static void closeQuietly(Closeable c) {
        try { if (c != null) c.close(); } catch (IOException ignored) { }
    }

    /** A problem that retrying will not fix. */
    @SuppressWarnings("serial")
    static class Fatal extends IOException { Fatal(String m) { super(m); } }

    static byte[] ascii(String s) { return s.getBytes(StandardCharsets.ISO_8859_1); }
    static byte[] u16(int v) { return new byte[]{(byte) (v >> 8), (byte) v}; }
    static byte[] u32(long... v) {
        ByteBuffer b = ByteBuffer.allocate(4 * v.length);
        for (long x : v) b.putInt((int) x);
        return b.array();
    }
    static byte[] u64(long v) { return ByteBuffer.allocate(8).putLong(v).array(); }
    static byte[] bytes(int... v) {
        byte[] b = new byte[v.length];
        for (int i = 0; i < v.length; i++) b[i] = (byte) v[i];
        return b;
    }
    static byte[] join(byte[]... parts) {
        int n = 0;
        for (byte[] p : parts) n += p.length;
        ByteBuffer b = ByteBuffer.allocate(n);
        for (byte[] p : parts) b.put(p);
        return b.array();
    }
    static byte[] join(List<byte[]> parts) { return join(parts.toArray(new byte[0][])); }
    static byte[] box(String type, byte[]... parts) {
        byte[] body = join(parts);
        return join(u32(body.length + 8L), ascii(type), body);
    }
    static String span(long ticks) { return String.format(Locale.ROOT, "%.1fs", ticks / (double) CLOCK); }

    // ------------------------------------------------------------------ codec

    enum Codec {
        H264(7, 8), H265(32, 33, 34);
        final int[] paramTypes;
        Codec(int... t) { paramTypes = t; }

        int type(byte[] n) { return this == H265 ? (n[0] >> 1) & 0x3f : n[0] & 0x1f; }
        boolean key(byte[] n) { int t = type(n); return this == H265 ? t >= 16 && t <= 21 : t == 5; }
        boolean picture(byte[] n) { int t = type(n); return this == H265 ? t < 32 : t >= 1 && t <= 5; }
        boolean delimiter(byte[] n) { return type(n) == (this == H265 ? 35 : 9); }
        boolean param(byte[] n) { int t = type(n); return Arrays.stream(paramTypes).anyMatch(p -> p == t); }
    }

    static class Bits {
        final byte[] b;
        int pos;
        Bits(byte[] nal, int pos) { b = unescape(nal); this.pos = pos; }
        int u(int n) {
            int v = 0;
            for (; n > 0; n--, pos++) v = v << 1 | (pos >> 3 < b.length ? b[pos >> 3] >> (7 - (pos & 7)) & 1 : 0);
            return v;
        }
        int ue() {
            int z = 0;
            while (z < 31 && pos < b.length * 8 && u(1) == 0) z++;
            return (1 << z) - 1 + u(z);
        }
        int se() { int v = ue(); return (v & 1) == 1 ? (v + 1) / 2 : -v / 2; }
    }

    static byte[] unescape(byte[] n) {
        byte[] out = new byte[n.length];
        int k = 0, z = 0;
        for (byte b : n) {
            if (z >= 2 && b == 3) { z = 0; continue; }
            z = b == 0 ? z + 1 : 0;
            out[k++] = b;
        }
        return Arrays.copyOf(out, k);
    }

    static class Sps {
        int w, h, chroma = 1, luma8, chroma8, subLayers, nested;

        Sps(Codec c, byte[] n) { if (c == Codec.H265) h265(n); else h264(n); }

        private void size(Bits r, int w, int h, int cx, int cy) {
            int[] crop = new int[4];
            if (r.u(1) == 1) for (int i = 0; i < 4; i++) crop[i] = r.ue();
            this.w = w - (crop[0] + crop[1]) * cx;
            this.h = h - (crop[2] + crop[3]) * cy;
        }

        private void h265(byte[] n) {
            Bits r = new Bits(n, 20);
            subLayers = r.u(3);
            nested = r.u(1);
            r.pos += 96;
            int skip = 0;
            for (int i = 0; i < subLayers; i++) skip += 88 * r.u(1) + 8 * r.u(1);
            if (subLayers > 0) r.pos += 2 * (8 - subLayers);
            r.pos += skip;
            r.ue();
            if ((chroma = r.ue()) == 3) r.u(1);
            int w = r.ue(), h = r.ue();
            size(r, w, h, chroma == 1 || chroma == 2 ? 2 : 1, chroma == 1 ? 2 : 1);
            luma8 = r.ue();
            chroma8 = r.ue();
        }

        private void h264(byte[] n) {
            Bits r = new Bits(n, 8);
            int profile = r.u(8);
            r.pos = 32;
            r.ue();
            if (Set.of(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135).contains(profile)) {
                if ((chroma = r.ue()) == 3) r.u(1);
                luma8 = r.ue();
                chroma8 = r.ue();
                r.u(1);
                if (r.u(1) == 1)
                    for (int i = 0; i < (chroma == 3 ? 12 : 8); i++) {
                        if (r.u(1) == 0) continue;
                        for (int j = 0, last = 8, next = 8; j < (i < 6 ? 16 : 64); j++) {
                            if (next != 0) next = (last + r.se() + 256) % 256;
                            if (next != 0) last = next;
                        }
                    }
            }
            r.ue();
            int poc = r.ue();
            if (poc == 0) r.ue();
            if (poc == 1) {
                r.u(1);
                r.se();
                r.se();
                for (int i = r.ue(); i > 0 && r.pos < r.b.length * 8; i--) r.se();
            }
            r.ue();
            r.u(1);
            int mw = r.ue() + 1, mh = r.ue() + 1, frameOnly = r.u(1);
            if (frameOnly == 0) r.u(1);
            r.u(1);
            size(r, mw * 16, mh * 16 * (2 - frameOnly), chroma == 1 || chroma == 2 ? 2 : 1,
                    (2 - frameOnly) * (chroma == 1 ? 2 : 1));
        }
    }

    /** The parameter sets (SPS, PPS, VPS) a decoder needs before the first picture. */
    static class Params {
        final Codec c;
        final List<byte[]> nals = new ArrayList<>();
        Params(Codec c) { this.c = c; }

        Params copy() { Params p = new Params(c); p.nals.addAll(nals); return p; }

        private int id(byte[] n) {
            int t = c.type(n);
            if (c == Codec.H264) return new Bits(n, t == 7 ? 32 : 8).ue();
            return t == 34 ? new Bits(n, 16).ue() : 0;
        }
        /** Adds or replaces a parameter set; true if anything changed. */
        boolean put(byte[] n) {
            for (int i = 0; i < nals.size(); i++) {
                byte[] o = nals.get(i);
                if (c.type(o) == c.type(n) && id(o) == id(n)) {
                    if (Arrays.equals(o, n)) return false;
                    nals.set(i, n);
                    return true;
                }
            }
            nals.add(n);
            return true;
        }
        List<byte[]> of(int type) { return nals.stream().filter(n -> c.type(n) == type).collect(Collectors.toList()); }
        boolean ready() { return Arrays.stream(c.paramTypes).noneMatch(t -> of(t).isEmpty()); }
        boolean has(byte[] n) { return nals.stream().anyMatch(p -> Arrays.equals(p, n)); }
        Sps sps() { return new Sps(c, of(c == Codec.H265 ? 33 : 7).get(0)); }

        String fmtp() {
            java.util.function.IntFunction<String> b64 = t -> of(t).stream()
                    .map(Base64.getEncoder()::encodeToString).collect(Collectors.joining(","));
            if (c == Codec.H265)
                return "sprop-vps=" + b64.apply(32) + ";sprop-sps=" + b64.apply(33) + ";sprop-pps=" + b64.apply(34);
            byte[] s = of(7).get(0);
            return String.format("packetization-mode=1;profile-level-id=%02X%02X%02X;sprop-parameter-sets=%s,%s",
                    s[1], s[2], s[3], b64.apply(7), b64.apply(8));
        }
    }

    interface Payload { void accept(byte[] p, boolean last) throws IOException; }

    /** Splits one NAL unit into RTP payloads. */
    static void packetize(Codec c, byte[] n, int max, Payload emit) throws IOException {
        if (n.length <= max) { emit.accept(n, true); return; }
        boolean h265 = c == Codec.H265;
        int t = c.type(n), at = h265 ? 2 : 1, start = 0x80;
        byte[] hdr = h265 ? bytes(n[0] & 0x81 | 49 << 1, n[1], 0) : bytes(n[0] & 0xe0 | 28, 0);
        while (at < n.length) {
            int k = Math.min(max - hdr.length, n.length - at);
            boolean end = at + k == n.length;
            byte[] p = Arrays.copyOf(hdr, hdr.length + k);
            p[hdr.length - 1] = (byte) (start | (end ? 0x40 : 0) | t);
            System.arraycopy(n, at, p, hdr.length, k);
            emit.accept(p, end);
            at += k;
            start = 0;
        }
    }

    /** Rebuilds NAL units from RTP payloads. */
    static class Depacketizer {
        final Codec c;
        private ByteArrayOutputStream frag;
        Depacketizer(Codec c) { this.c = c; }
        void lost() { frag = null; }

        void push(byte[] p, int off, int end, List<byte[]> out) {
            boolean h265 = c == Codec.H265;
            int hl = h265 ? 2 : 1;
            if (end - off <= hl) return;
            int t = h265 ? (p[off] >> 1) & 0x3f : p[off] & 0x1f;
            if (t == (h265 ? 48 : 24)) { // several small units in one packet
                for (int i = off + hl; end - i > 2; ) {
                    int k = (p[i] & 255) << 8 | p[i + 1] & 255;
                    if (k <= hl || k > end - i - 2) return;
                    out.add(Arrays.copyOfRange(p, i + 2, i + 2 + k));
                    i += 2 + k;
                }
            } else if (t == (h265 ? 49 : 28)) { // one unit over several packets
                if (end - off <= hl + 1) return;
                int f = p[off + hl];
                if ((f & 0x80) != 0) {
                    frag = new ByteArrayOutputStream(1 << 16);
                    if (h265) { frag.write(p[off] & 0x81 | (f & 0x3f) << 1); frag.write(p[off + 1]); }
                    else frag.write(p[off] & 0xe0 | f & 0x1f);
                } else if (frag == null) return; // its start was lost
                frag.write(p, off + hl + 1, end - off - hl - 1);
                if ((f & 0x40) != 0) { out.add(frag.toByteArray()); frag = null; }
            } else {
                frag = null;
                out.add(Arrays.copyOfRange(p, off, end));
            }
        }
    }

    // ------------------------------------------------------------------ MP4 writing

    static class Sample {
        long off, dts, pts;
        int size;
        boolean key;
    }

    /**
     * While recording, the file is a fragmented MP4, so it stays playable if the PC loses power.
     * On a clean stop it becomes an ordinary MP4: a full index is appended, and the "free"
     * placeholder is rewritten as the header of one large media-data box covering the fragments.
     */
    static class Mp4Writer {
        final FileChannel f;
        final Params params;
        final List<Sample> all = new ArrayList<>(), frag = new ArrayList<>();
        ByteArrayOutputStream data = new ByteArrayOutputStream(1 << 20);
        final long placeholder;
        long seq, lastDts = -1;

        Mp4Writer(Path p, Params params) throws IOException {
            this.params = params.copy();
            f = FileChannel.open(p, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            append(box("ftyp", ascii("isom"), u32(512), ascii("isomiso5mp41")));
            placeholder = f.position();
            append(box("free", u64(0)), moov(List.of(), true));
        }

        private void append(byte[]... parts) throws IOException {
            for (byte[] p : parts) {
                ByteBuffer b = ByteBuffer.wrap(p);
                while (b.hasRemaining()) f.write(b);
            }
        }

        void write(byte[] frame, long pts, boolean key) throws IOException {
            if (!frag.isEmpty() && (key || frag.size() >= 600)) flush();
            Sample s = new Sample();
            s.size = frame.length;
            s.pts = pts;
            s.key = key;
            frag.add(s);
            data.write(frame);
        }

        private static long duration(List<Sample> ss, int i) {
            if (i + 1 < ss.size()) return ss.get(i + 1).dts - ss.get(i).dts;
            return i > 0 ? ss.get(i).dts - ss.get(i - 1).dts : 3000;
        }

        private byte[] moof(int dataOffset) {
            ByteBuffer tr = ByteBuffer.allocate(12 + 16 * frag.size()).putInt(0x01000f01).putInt(frag.size()).putInt(dataOffset);
            for (int i = 0; i < frag.size(); i++) {
                Sample s = frag.get(i);
                tr.putInt((int) duration(frag, i)).putInt(s.size).putInt(s.key ? 0x02000000 : 0x01010000).putInt((int) (s.pts - s.dts));
            }
            return box("moof", box("mfhd", u32(0, seq)), box("traf", box("tfhd", u32(0x020000, 1)),
                    box("tfdt", u32(0x01000000), u64(frag.get(0).dts)), box("trun", tr.array())));
        }

        private void flush() throws IOException {
            if (frag.isEmpty()) return;
            // Decode times are the display times in sorted order, which also covers B-frames.
            long[] ts = frag.stream().mapToLong(s -> s.pts).sorted().toArray();
            for (int i = 0; i < ts.length; i++) frag.get(i).dts = lastDts = Math.max(ts[i], lastDts + 1);
            seq++;
            byte[] moof = moof(moof(0).length + 8);
            long pos = f.position() + moof.length + 8;
            for (Sample s : frag) { s.off = pos; pos += s.size; }
            all.addAll(frag);
            append(moof, u32(data.size() + 8L), ascii("mdat"), data.toByteArray());
            frag.clear();
            data.reset();
        }

        void close() throws IOException {
            try (f) {
                flush();
                long end = f.position();
                append(moov(all, false));
                f.write(ByteBuffer.wrap(join(u32(1), ascii("mdat"), u64(end - placeholder))), placeholder);
            }
        }

        private static byte[] list(List<byte[]> ns) {
            return join(ns.stream().map(n -> join(u16(n.length), n)).collect(Collectors.toList()));
        }

        private byte[] config() {
            Sps s = params.sps();
            if (params.c == Codec.H265) {
                List<byte[]> b = new ArrayList<>(List.of(bytes(1), Arrays.copyOfRange(unescape(params.of(33).get(0)), 3, 15),
                        bytes(0xf0, 0, 0xfc, 0xfc | s.chroma, 0xf8 | s.luma8, 0xf8 | s.chroma8, 0, 0,
                                s.subLayers + 1 << 3 | s.nested << 2 | 3, 3)));
                for (int t : params.c.paramTypes)
                    b.addAll(List.of(bytes(0x80 | t), u16(params.of(t).size()), list(params.of(t))));
                return box("hvcC", join(b));
            }
            List<byte[]> sps = params.of(7), pps = params.of(8);
            byte[] first = sps.get(0);
            boolean high = Set.of(100, 110, 122, 144).contains(first[1] & 255);
            return box("avcC", bytes(1, first[1], first[2], first[3], 0xff, 0xe0 | sps.size()), list(sps), bytes(pps.size()), list(pps),
                    high ? bytes(0xfc | s.chroma, 0xf8 | s.luma8, 0xf8 | s.chroma8, 0) : new byte[0]);
        }

        private byte[] moov(List<Sample> ss, boolean fragmented) {
            Sps dim = params.sps();
            int n = ss.size();
            long dur = 0;
            ByteBuffer stts = ByteBuffer.allocate(8 * n), ctts = ByteBuffer.allocate(8 * n), stsz = ByteBuffer.allocate(4 * n),
                    co64 = ByteBuffer.allocate(8 * n), stss = ByteBuffer.allocate(4 * n);
            for (int i = 0; i < n; i++) {
                Sample s = ss.get(i);
                long d = duration(ss, i);
                dur += d;
                stts.putInt(1).putInt((int) d);
                ctts.putInt(1).putInt((int) (s.pts - s.dts));
                stsz.putInt(s.size);
                co64.putLong(s.off);
                if (s.key) stss.putInt(i + 1);
            }
            byte[] matrix = u32(0x10000, 0, 0, 0, 0x10000, 0, 0, 0, 0x40000000);
            byte[] stsd = box(params.c == Codec.H265 ? "hvc1" : "avc1", new byte[6], u16(1), new byte[16], u16(dim.w), u16(dim.h),
                    u32(0x480000, 0x480000, 0), u16(1), new byte[32], u16(24), u16(0xffff), config());
            List<byte[]> stbl = new ArrayList<>(List.of(box("stsd", u32(0, 1), stsd), box("stts", u32(0, n), stts.array()),
                    box("stsc", n > 0 ? u32(0, 1, 1, 1, 1) : u32(0, 0)), box("stsz", u32(0, 0, n), stsz.array()),
                    box("co64", u32(0, n), co64.array())));
            if (n > 0) {
                stbl.add(box("ctts", u32(0x01000000, n), ctts.array()));
                stbl.add(box("stss", u32(0, stss.position() / 4), Arrays.copyOf(stss.array(), stss.position())));
            }
            byte[] trak = box("trak",
                    box("tkhd", u32(0x01000003), u64(0), u64(0), u32(1, 0), u64(dur), new byte[16], matrix, u32((long) dim.w << 16, (long) dim.h << 16)),
                    box("mdia", box("mdhd", u32(0x01000000), u64(0), u64(0), u32(CLOCK), u64(dur), u16(0x55c4), u16(0)),
                            box("hdlr", u32(0, 0), ascii("vide"), new byte[12], ascii("video\0")),
                            box("minf", box("vmhd", u32(1, 0, 0)), box("dinf", box("dref", u32(0, 1), box("url ", u32(1)))),
                                    box("stbl", join(stbl)))));
            return box("moov", box("mvhd", u32(0x01000000), u64(0), u64(0), u32(CLOCK), u64(dur), u32(0x10000), u16(0x100),
                            new byte[10], matrix, new byte[24], u32(2)), trak,
                    fragmented ? box("mvex", box("trex", u32(0, 1, 1, 0, 0, 0))) : new byte[0]);
        }
    }

    // ------------------------------------------------------------------ MP4 reading

    /** A view of part of an array, used to walk MP4 boxes. */
    static class Slice {
        final ByteBuffer b;
        Slice(ByteBuffer b) { this.b = b; }
        int size() { return b.capacity(); }
        int u8(int i) { return b.get(i) & 255; }
        int u16(int i) { return b.getShort(i) & 0xffff; }
        int i32(int i) { return b.getInt(i); }
        long u32(int i) { return b.getInt(i) & 0xffffffffL; }
        long i64(int i) { return b.getLong(i); }
        byte[] get(int i, int n) { byte[] a = new byte[n]; b.duplicate().position(i).get(a); return a; }
        Slice from(int i) { return new Slice(b.slice(i, size() - i)); }

        interface Visitor { void box(String type, Slice body); }
        void each(Visitor v) {
            for (int i = 0; size() - i >= 8; ) {
                long n = u32(i);
                int h = 8;
                if (n == 1 && size() - i >= 16) { n = i64(i + 8); h = 16; }
                else if (n == 0) n = size() - i;
                if (n < h || n > size() - i) return;
                v.box(new String(get(i + 4, 4), StandardCharsets.ISO_8859_1), new Slice(b.slice(i + h, (int) n - h)));
                i += (int) n;
            }
        }
        Slice find(String... path) {
            Slice cur = this;
            for (String want : path) {
                Slice[] hit = new Slice[1];
                cur.each((t, body) -> { if (hit[0] == null && t.equals(want)) hit[0] = body; });
                if (hit[0] == null) return null;
                cur = hit[0];
            }
            return cur;
        }
    }

    static class Clip {
        final Path path;
        final String name;
        Params params;
        int lenSize, w, h;
        List<Sample> samples = new ArrayList<>(); // times start at 0, in 1/90000 s
        long dur;
        boolean rotated;
        private long id, scale;
        private Slice trex;

        static Clip open(Path p) throws IOException {
            try { return new Clip(p); }
            catch (RuntimeException e) { throw new IOException("damaged or unusual MP4 file"); }
        }

        private Clip(Path p) throws IOException {
            path = p;
            name = slug(p);
            try (FileChannel f = FileChannel.open(p)) {
                long size = f.size();
                boolean index = false;
                for (long pos = 0; pos + 8 <= size; ) {
                    Slice hd = new Slice(read(f, pos, (int) Math.min(16, size - pos)));
                    long n = hd.u32(0);
                    int h = 8;
                    if (n == 1 && hd.size() == 16) { n = hd.i64(8); h = 16; }
                    else if (n == 0) n = size - pos;
                    String t = new String(hd.get(4, 4), StandardCharsets.ISO_8859_1);
                    if (n < h || n > size - pos && !t.equals("mdat")) break; // the recording was cut off here
                    if (t.equals("moov") || t.equals("moof")) {
                        if (n > 1 << 29) throw new IOException("index too large");
                        Slice b = new Slice(read(f, pos + h, (int) n - h));
                        if (t.equals("moov")) { moov(b); index = true; }
                        else if (index) moof(b, pos);
                    }
                    pos += n;
                }
                if (!index) throw new IOException("no MP4 index found");
                List<Sample> ok = new ArrayList<>(); // complete frames, from the first keyframe
                for (Sample s : samples) {
                    if (s.off + s.size > size) break;
                    if (s.key || !ok.isEmpty()) ok.add(s);
                }
                samples = ok;
            }
            if (samples.isEmpty()) throw new IOException("no complete video frames");
            long t0 = samples.get(0).dts;
            for (Sample s : samples) {
                s.dts = (s.dts - t0) * CLOCK / scale;
                s.pts = (s.pts - t0) * CLOCK / scale;
            }
            int n = samples.size();
            long end = samples.get(n - 1).dts;
            dur = end + Math.max(90, n > 1 ? end / (n - 1) : 3600);
            Sps s = params.sps();
            w = s.w;
            h = s.h;
        }

        static ByteBuffer read(FileChannel f, long pos, int n) throws IOException {
            ByteBuffer b = ByteBuffer.allocate(n);
            while (b.hasRemaining()) if (f.read(b, pos + b.position()) < 0) throw new EOFException("file ended early");
            return b.flip();
        }

        private void moov(Slice moov) throws IOException {
            Slice[] tr = new Slice[1];
            moov.each((t, b) -> {
                if (!t.equals("trak") || tr[0] != null) return;
                Slice hd = b.find("mdia", "hdlr");
                if (hd != null && new String(hd.get(8, 4), StandardCharsets.ISO_8859_1).equals("vide")) tr[0] = b;
            });
            if (tr[0] == null) throw new IOException("no video track");
            Slice tk = tr[0].find("tkhd"), md = tr[0].find("mdia", "mdhd"), stbl = tr[0].find("mdia", "minf", "stbl");
            boolean v1 = tk.u8(0) == 1;
            id = tk.u32(v1 ? 20 : 12);
            rotated = tk.i32(v1 ? 52 : 40) != 0x10000;
            scale = md.u32(md.u8(0) == 1 ? 20 : 12);
            if (scale == 0) throw new IOException("invalid time scale");
            Slice mvex = moov.find("mvex");
            if (mvex != null) mvex.each((t, b) -> { if (t.equals("trex") && b.u32(4) == id) trex = b; });
            String[] kind = {null};
            stbl.find("stsd").from(8).each((t, b) -> {
                if (kind[0] != null) return;
                kind[0] = t;
                if (b.size() > 78) config(b.from(78));
            });
            if (params == null || !params.ready())
                throw new IOException("video format \"" + kind[0] + "\" is not supported (needs H.264 or H.265)");

            Slice sz = stbl.find("stsz");
            if (sz == null) throw new IOException("unsupported sample table");
            int n = sz.i32(8);
            for (int i = 0; i < n; i++) {
                Sample s = new Sample();
                s.size = sz.i32(4) != 0 ? sz.i32(4) : sz.i32(12 + 4 * i);
                samples.add(s);
            }
            long t = 0;
            int i = 0;
            Slice tb = stbl.find("stts");
            for (int e = 0; e < tb.i32(4); e++)
                for (long c = tb.u32(8 + 8 * e); c > 0 && i < n; c--, t += tb.u32(12 + 8 * e)) {
                    Sample s = samples.get(i++);
                    s.dts = s.pts = t;
                }
            i = 0;
            if ((tb = stbl.find("ctts")) != null)
                for (int e = 0; e < tb.i32(4); e++)
                    for (long c = tb.u32(8 + 8 * e); c > 0 && i < n; c--) samples.get(i++).pts += tb.i32(12 + 8 * e);
            if ((tb = stbl.find("stss")) != null) for (int e = 0; e < tb.i32(4); e++) samples.get(tb.i32(8 + 4 * e) - 1).key = true;
            else samples.forEach(s -> s.key = true);
            if (n == 0) return;
            Slice co = stbl.find("stco"), sc = stbl.find("stsc");
            boolean wide = co == null;
            if (wide) co = stbl.find("co64");
            i = 0;
            for (int c = 0, e = 0; c < co.i32(4) && i < n; c++) {
                while (e + 1 < sc.i32(4) && sc.i32(8 + 12 * (e + 1)) <= c + 1) e++;
                long pos = wide ? co.i64(8 + 8 * c) : co.u32(8 + 4 * c);
                for (int k = sc.i32(12 + 12 * e); k > 0 && i < n; k--) {
                    Sample s = samples.get(i++);
                    s.off = pos;
                    pos += s.size;
                }
            }
        }

        private int take(Slice b, int at, int count) {
            for (; count > 0; count--) {
                int k = b.u16(at);
                byte[] nal = b.get(at + 2, k);
                if (k > 2 && params.c.param(nal)) params.put(nal);
                at += 2 + k;
            }
            return at;
        }

        private void config(Slice b) {
            Slice a = b.find("avcC"), h = b.find("hvcC");
            if (a != null) {
                params = new Params(Codec.H264);
                lenSize = (a.u8(4) & 3) + 1;
                int at = take(a, 6, a.u8(5) & 31);
                take(a, at + 1, a.u8(at));
            } else if (h != null) {
                params = new Params(Codec.H265);
                lenSize = (h.u8(21) & 3) + 1;
                for (int i = h.u8(22), at = 23; i > 0; i--) at = take(h, at + 3, h.u16(at + 1));
            }
        }

        private void moof(Slice moof, long moofPos) {
            moof.each((type, traf) -> {
                if (!type.equals("traf")) return;
                Slice hd = traf.find("tfhd"), td = traf.find("tfdt");
                if (hd.u32(4) != id) return;
                int fl = hd.i32(0), i = 8;
                int[] def = new int[3]; // duration, size, flags
                if (trex != null) for (int k = 0; k < 3; k++) def[k] = trex.i32(12 + 4 * k);
                long base = moofPos;
                if ((fl & 1) != 0) { base = hd.i64(i); i += 8; }
                if ((fl & 2) != 0) i += 4;
                for (int k = 0; k < 3; k++) if ((fl & 8 << k) != 0) { def[k] = hd.i32(i); i += 4; }
                long[] at = {base, 0}; // file position, decode time
                if (td != null) at[1] = td.u8(0) == 1 ? td.i64(4) : td.u32(4);
                else if (!samples.isEmpty()) at[1] = samples.get(samples.size() - 1).dts + def[0];
                long origin = base;
                traf.each((t, b) -> {
                    if (!t.equals("trun")) return;
                    int f = b.i32(0), n = b.i32(4), p = 8;
                    if ((f & 1) != 0) { at[0] = origin + b.i32(p); p += 4; }
                    int firstFlags = def[2];
                    if ((f & 4) != 0) { firstFlags = b.i32(p); p += 4; }
                    for (int k = 0; k < n; k++) {
                        Sample s = new Sample();
                        int d = def[0], sf = k == 0 ? firstFlags : def[2];
                        s.size = def[1];
                        s.off = at[0];
                        s.dts = s.pts = at[1];
                        if ((f & 0x100) != 0) { d = b.i32(p); p += 4; }
                        if ((f & 0x200) != 0) { s.size = b.i32(p); p += 4; }
                        if ((f & 0x400) != 0) { sf = b.i32(p); p += 4; }
                        if ((f & 0x800) != 0) { s.pts += b.i32(p); p += 4; }
                        s.key = (sf & 0x10000) == 0;
                        samples.add(s);
                        at[0] += s.size;
                        at[1] += d & 0xffffffffL;
                    }
                });
            });
        }

        /** Splits a stored frame into NAL units. */
        List<byte[]> nals(ByteBuffer b) {
            List<byte[]> out = new ArrayList<>();
            while (b.remaining() > lenSize) {
                int n = 0;
                for (int i = 0; i < lenSize; i++) n = n << 8 | b.get() & 255;
                if (n < 0 || n > b.remaining()) break;
                byte[] nal = new byte[n];
                b.get(nal);
                if (n > 2) out.add(nal);
            }
            return out;
        }
    }

    static String slug(Path p) {
        return p.getFileName().toString().replaceFirst("\\.[^.]*$", "").replaceAll("[^A-Za-z0-9._-]", "_");
    }

    // ------------------------------------------------------------------ RTSP messages

    static class Message {
        String first;
        final Map<String, List<String>> headers = new HashMap<>();
        byte[] body = new byte[0];
        int channel = -1; // set for an interleaved RTP/RTCP packet, which is then in body

        String get(String k) { return headers.getOrDefault(k, List.of("")).get(0); }
        int code() {
            try { return Integer.parseInt(first.split(" ")[1]); } catch (RuntimeException e) { return 0; }
        }

        private static byte[] full(InputStream in, int n) throws IOException {
            byte[] b = in.readNBytes(n);
            if (b.length < n) throw new EOFException("connection closed");
            return b;
        }
        private static String line(InputStream in) throws IOException {
            StringBuilder s = new StringBuilder();
            for (int c; (c = in.read()) != '\n'; ) {
                if (c < 0) throw new EOFException("connection closed");
                if (s.length() > 16384) throw new IOException("line too long");
                s.append((char) c);
            }
            return s.toString().strip();
        }

        static Message read(InputStream in) throws IOException {
            Message m = new Message();
            int c;
            do c = in.read(); while (c == '\r' || c == '\n');
            if (c < 0) throw new EOFException("connection closed");
            if (c == '$') {
                byte[] h = full(in, 3);
                m.channel = h[0] & 255;
                m.body = full(in, (h[1] & 255) << 8 | h[2] & 255);
                return m;
            }
            m.first = (char) c + line(in);
            for (int i = 0; ; i++) {
                String l = line(in);
                if (l.isEmpty()) break;
                if (i > 200) throw new IOException("too many headers");
                int k = l.indexOf(':');
                if (k > 0) m.headers.computeIfAbsent(l.substring(0, k).strip().toLowerCase(Locale.ROOT), x -> new ArrayList<>())
                        .add(l.substring(k + 1).strip());
            }
            int n = number(m.get("content-length"), 0);
            if (n > 1 << 20) throw new IOException("message too large");
            if (n > 0) m.body = full(in, n);
            return m;
        }
    }

    static int number(String s, int def) {
        String d = s.strip().replaceFirst("^(\\d{0,9}).*$", "$1");
        return d.isEmpty() ? def : Integer.parseInt(d);
    }
    /** The text after "key=" in a header such as Transport or Session. */
    static String option(String s, String key) {
        int i = s.indexOf(key + "=");
        return i < 0 ? "" : s.substring(i + key.length() + 1);
    }
    static String unpercent(String s) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] a = s.getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i < a.length; i++) {
            if (a[i] == '%' && i + 2 < a.length) {
                int hi = Character.digit(a[i + 1], 16), lo = Character.digit(a[i + 2], 16);
                if (hi >= 0 && lo >= 0) { b.write(hi << 4 | lo); i += 2; continue; }
            }
            b.write(a[i]);
        }
        return b.toString(StandardCharsets.UTF_8);
    }

    // ------------------------------------------------------------------ RTSP client

    static class Camera implements Closeable {
        final String url, host, user, pass;
        final int port;
        final Socket conn = new Socket();
        InputStream in;
        String auth = "", session = "";
        int cseq, nc;

        /** Accepts passwords containing characters such as @ and #. */
        Camera(String s) throws IOException {
            s = s.strip();
            if (!s.toLowerCase(Locale.ROOT).startsWith("rtsp://")) throw new Fatal("the camera address must start with rtsp://");
            String rest = s.substring(7), u = "", p = "";
            int at = rest.lastIndexOf('@');
            if (at >= 0) {
                String[] up = rest.substring(0, at).split(":", 2);
                u = unpercent(up[0]);
                p = up.length > 1 ? unpercent(up[1]) : "";
                rest = rest.substring(at + 1);
            }
            user = u;
            pass = p;
            url = "rtsp://" + rest;
            String hp = rest.split("[/?]", 2)[0];
            int colon = hp.lastIndexOf(':');
            boolean hasPort = colon > hp.lastIndexOf(']') && hp.indexOf(':') == colon || hp.contains("]:");
            port = hasPort ? number(hp.substring(colon + 1), 554) : 554;
            host = (hasPort ? hp.substring(0, colon) : hp).replaceAll("[\\[\\]]", "");
            if (host.isEmpty()) throw new Fatal("the camera address has no host");
        }

        void connect() throws IOException {
            InetSocketAddress a = new InetSocketAddress(host, port);
            if (a.isUnresolved()) throw new IOException("cannot find " + host);
            conn.connect(a, 10000);
            conn.setSoTimeout(10000);
            in = new BufferedInputStream(conn.getInputStream(), 1 << 16);
        }
        public void close() throws IOException { conn.close(); }

        static String field(String challenge, String key) {
            var m = java.util.regex.Pattern.compile("(?i)(?:^|[ ,])" + key + "=(?:\"([^\"]*)\"|([^, ]*))").matcher(challenge);
            return !m.find() ? "" : m.group(1) != null ? m.group(1) : m.group(2);
        }

        /** Remembers the login method the camera asks for, preferring MD5 digest. */
        void challenge(Message m) {
            int best = -1;
            for (String a : m.headers.getOrDefault("www-authenticate", List.of())) {
                String algo = field(a, "algorithm");
                int score = !a.toLowerCase(Locale.ROOT).startsWith("digest") ? 0 : algo.isEmpty() || algo.equalsIgnoreCase("MD5") ? 2 : 1;
                if (score > best) { best = score; auth = a; nc = 0; }
            }
        }

        private String authorization(String method, String uri) {
            if (!auth.toLowerCase(Locale.ROOT).startsWith("digest"))
                return "Basic " + Base64.getEncoder().encodeToString((user + ":" + pass).getBytes(StandardCharsets.UTF_8));
            String algo = field(auth, "algorithm"), realm = field(auth, "realm"), nonce = field(auth, "nonce");
            java.util.function.UnaryOperator<String> h = s -> {
                try {
                    byte[] d = MessageDigest.getInstance(algo.equalsIgnoreCase("SHA-256") ? "SHA-256" : "MD5").digest(s.getBytes(StandardCharsets.UTF_8));
                    StringBuilder x = new StringBuilder();
                    for (byte b : d) x.append(String.format("%02x", b));
                    return x.toString();
                } catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
            };
            String a1 = h.apply(user + ":" + realm + ":" + pass), a2 = h.apply(method + ":" + uri);
            String out = String.format("Digest username=\"%s\", realm=\"%s\", nonce=\"%s\", uri=\"%s\"", user, realm, nonce, uri);
            if (field(auth, "qop").toLowerCase(Locale.ROOT).contains("auth")) {
                String n = String.format("%08x", ++nc), cn = String.format("%08x", (int) System.nanoTime());
                out += String.format(", qop=auth, nc=%s, cnonce=\"%s\", response=\"%s\"", n, cn,
                        h.apply(a1 + ":" + nonce + ":" + n + ":" + cn + ":auth:" + a2));
            } else out += ", response=\"" + h.apply(a1 + ":" + nonce + ":" + a2) + "\"";
            if (!algo.isEmpty()) out += ", algorithm=" + algo;
            String opaque = field(auth, "opaque");
            return opaque.isEmpty() ? out : out + ", opaque=\"" + opaque + "\"";
        }

        void send(String method, String uri, String extra) throws IOException {
            String s = method + " " + uri + " RTSP/1.0\r\nCSeq: " + ++cseq + "\r\nUser-Agent: rtsp-replayer\r\n";
            if (!auth.isEmpty()) s += "Authorization: " + authorization(method, uri) + "\r\n";
            if (!session.isEmpty()) s += "Session: " + session + "\r\n";
            conn.getOutputStream().write((s + extra + "\r\n").getBytes(StandardCharsets.UTF_8));
        }

        Message call(String method, String uri, String extra) throws IOException {
            for (int attempt = 0; ; attempt++) {
                send(method, uri, extra);
                Message m;
                do m = Message.read(in); while (m.channel >= 0 || !m.first.startsWith("RTSP/"));
                int code = m.code();
                if (code == 200) return m;
                if (code == 401 && attempt == 0 && !user.isEmpty()) { challenge(m); continue; }
                if (code == 401) throw new Fatal("the camera rejected the user name or password");
                if (code == 404) throw new Fatal("the camera has no stream at that address (404)");
                if (code == 461) throw new Fatal("the camera refuses RTSP over TCP, which this tool needs");
                throw new IOException("camera answered " + m.first.replaceFirst("RTSP/1.0 ", "") + " to " + method);
            }
        }
    }

    // ------------------------------------------------------------------ recorder

    static class Recorder {
        final String url;
        final Path dir;
        final long segment, limit; // ticks, 0 = none
        final long maxFile, keep; // bytes, 0 = none
        final Stop stop;
        Params params;
        int payloadType;
        String control;
        Mp4Writer w;
        Path path;
        int last; // previous RTP timestamp
        long now, start, total, report;
        boolean begun;
        int files, gaps;

        Recorder(String url, Path dir, long segment, long limit, long maxFile, long keep, Stop stop) throws Fatal {
            if (keep > 0 && maxFile > keep) throw new Fatal("the size of one file cannot be larger than the total to keep");
            this.maxFile = maxFile;
            this.keep = keep;
            this.url = url;
            this.dir = dir;
            this.segment = segment;
            this.limit = limit;
            this.stop = stop;
        }

        void record() throws IOException, InterruptedException {
            new Camera(url).close(); // check the address first
            Files.createDirectories(dir);
            long wait = 1000;
            while (true) {
                long before = elapsed();
                IOException problem = null;
                try { run(); }
                catch (IOException e) { problem = e; }
                finally { finish(); }
                if (stop.stopped()) problem = null;
                if (problem == null || problem instanceof Fatal) {
                    if (gaps > 0) log("Warning: %d gaps in the camera's stream", gaps);
                    if (problem != null) throw problem;
                    if (files == 0) throw new Fatal("nothing was recorded: no video arrived before the stop");
                    return;
                }
                if (elapsed() > before) wait = 1000;
                log("Connection problem: %s. Retrying in %d s", problem.getMessage(), wait / 1000);
                if (stop.await(wait)) {
                    if (files == 0) throw new Fatal("nothing was recorded");
                    return;
                }
                wait = Math.min(wait * 2, 30000);
            }
        }

        private long elapsed() { return w == null ? total : total + now - start; }

        private void finish() {
            if (w == null) return;
            total += now - start;
            try {
                w.close();
                log("Saved %s (%s, %d frames, %.1f MB)", path, span(now - start), w.all.size(), Files.size(path) / 1e6);
            } catch (IOException e) { log("Could not finish %s: %s", path, e.getMessage()); }
            w = null;
            files++;
        }

        /**
         * Deletes the oldest recordings until the folder is within the limit. Only files that still have
         * the recorder's own name pattern count, so renamed clips are safe. The current file is never deleted.
         */
        private void prune() throws IOException {
            List<Path> old;
            try (Stream<Path> s = Files.list(dir)) {
                old = s.filter(p -> p.getFileName().toString().matches("rec_\\d{4}-\\d\\d-\\d\\d_\\d\\d-\\d\\d-\\d\\d(_\\d+)?\\.mp4"))
                        .filter(p -> !p.getFileName().equals(path.getFileName()) && Files.isRegularFile(p))
                        .sorted(Comparator.comparing(p -> p.getFileName().toString())).collect(Collectors.toList());
            }
            long sum = w.f.position() + w.data.size();
            Map<Path, Long> sizes = new HashMap<>();
            for (Path p : old) {
                long n = Files.exists(p) ? Files.size(p) : 0;
                sizes.put(p, n);
                sum += n;
            }
            for (Path p : old) {
                if (sum <= keep) return;
                try {
                    Files.deleteIfExists(p);
                    sum -= sizes.get(p);
                    log("Deleted old recording %s (%.1f MB)", p.getFileName(), sizes.get(p) / 1e6);
                } catch (IOException e) { log("Could not delete %s; it may be in use", p.getFileName()); }
            }
        }

        private void describe(String sdp) throws Fatal {
            payloadType = -1;
            control = "";
            params = null;
            boolean video = false;
            List<String> formats = new ArrayList<>();
            for (String l : sdp.split("\\r?\\n")) {
                if (l.startsWith("m=")) {
                    if (params != null) break;
                    String[] f = l.split(" +");
                    if (video = l.startsWith("m=video") && f.length >= 4) payloadType = number(f[3], 96);
                } else if (video && l.startsWith("a=control:")) control = l.substring(10).strip();
                else if (video && l.startsWith("a=rtpmap:" + payloadType + " ")) {
                    String kind = l.substring(l.indexOf(' ') + 1).strip().toUpperCase(Locale.ROOT);
                    if (kind.startsWith("H264/")) params = new Params(Codec.H264);
                    else if (kind.startsWith("H265/") || kind.startsWith("HEVC/")) params = new Params(Codec.H265);
                    else throw new Fatal("the camera sends " + kind + " video; set it to H.264 or H.265");
                } else if (video && l.startsWith("a=fmtp:" + payloadType + " ")) formats.add(l.substring(l.indexOf(' ') + 1));
            }
            if (params == null) throw new Fatal("no H.264 or H.265 video in this stream");
            for (String f : formats)
                for (String kv : f.split(";")) {
                    String[] p = kv.strip().split("=", 2);
                    if (p.length < 2 || !p[0].toLowerCase(Locale.ROOT).startsWith("sprop-")) continue;
                    for (String s : p[1].split(","))
                        try {
                            byte[] n = Base64.getDecoder().decode(s.strip());
                            if (n.length > 3 && params.c.param(n)) params.put(n);
                        } catch (IllegalArgumentException ignored) { /* not a parameter set */ }
                }
        }

        private void run() throws IOException {
            Camera c = new Camera(url);
            stop.add(c);
            List<byte[]> au = new ArrayList<>(); // NAL units sharing one timestamp
            int auTs = 0;
            try (c) {
                c.connect();
                Message m = c.call("DESCRIBE", c.url, "Accept: application/sdp\r\n");
                describe(new String(m.body, StandardCharsets.UTF_8));
                begun = false;
                String base = c.url;
                for (String k : List.of("content-location", "content-base"))
                    if (m.get(k).toLowerCase(Locale.ROOT).startsWith("rtsp://")) base = m.get(k);
                String ctl = control.toLowerCase(Locale.ROOT).startsWith("rtsp://") ? control
                        : control.isEmpty() || control.equals("*") ? base
                        : base.replaceFirst("/$", "") + "/" + control.replaceFirst("^/", "");
                m = c.call("SETUP", ctl, "Transport: RTP/AVP/TCP;unicast;interleaved=0-1\r\n");
                int channel = number(option(m.get("transport"), "interleaved"), 0);
                c.session = m.get("session").split(";")[0].strip();
                int timeout = number(option(m.get("session"), "timeout"), 60);
                long alive = (timeout > 1 && timeout < 50 ? timeout * 500L : 25000) * 1_000_000;
                c.call("PLAY", base, "Range: npt=0.000-\r\n");
                log("Connected to %s, waiting for a keyframe", c.host);

                Depacketizer dp = new Depacketizer(params.c);
                boolean started = false;
                int seq = 0;
                long ping = System.nanoTime();
                while (true) {
                    if (System.nanoTime() - ping > alive) {
                        ping = System.nanoTime();
                        c.send("GET_PARAMETER", base, "");
                    }
                    m = Message.read(c.in);
                    if (m.channel < 0) {
                        if (m.code() == 401) c.challenge(m);
                        continue;
                    }
                    byte[] p = m.body;
                    if (m.channel != channel || p.length < 12 || (p[0] & 0xc0) != 0x80 || (p[1] & 0x7f) != payloadType) continue;
                    ByteBuffer b = ByteBuffer.wrap(p);
                    int s = b.getShort(2) & 0xffff, ts = b.getInt(4), h = 12 + 4 * (p[0] & 15), end = p.length;
                    if ((p[0] & 0x10) != 0 && end >= h + 4) h += 4 + 4 * (b.getShort(h + 2) & 0xffff);
                    if ((p[0] & 0x20) != 0) end -= p[p.length - 1] & 255;
                    if (h >= end) continue;
                    if (started && s != (seq + 1 & 0xffff)) { gaps++; dp.lost(); }
                    if (ts != auTs || !started) {
                        List<byte[]> done = au;
                        au = new ArrayList<>();
                        frame(auTs, done);
                        auTs = ts;
                    }
                    started = true;
                    seq = s;
                    dp.push(p, h, end, au);
                    if (limit > 0 && elapsed() >= limit) {
                        c.send("TEARDOWN", base, "");
                        return;
                    }
                }
            } finally {
                stop.remove(c);
                frame(auTs, au);
            }
        }

        private void frame(int ts, List<byte[]> nals) throws IOException {
            boolean key = false, picture = false, changed = false;
            List<byte[]> data = new ArrayList<>();
            for (byte[] n : nals) {
                if (params.c.param(n)) { changed |= params.put(n); continue; }
                if (params.c.delimiter(n)) continue;
                key |= params.c.key(n);
                picture |= params.c.picture(n);
                data.add(u32(n.length));
                data.add(n);
            }
            if (changed && w != null) {
                log("The camera's video settings changed; starting a new file");
                finish();
            }
            if (!picture) return;
            if (!begun) { begun = true; last = ts; }
            int d = ts - last;
            now += Math.abs((long) d) > 10L * CLOCK ? 3000 : d; // ignore jumps in the camera's clock
            last = ts;
            try {
                if (w != null && key && (segment > 0 && now - start >= segment
                        || maxFile > 0 && w.f.position() + w.data.size() >= maxFile)) finish();
                if (w == null) {
                    if (!key || !params.ready()) return;
                    String base = "rec_" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss"));
                    path = dir.resolve(base + ".mp4");
                    for (int i = 2; Files.exists(path); i++) path = dir.resolve(base + "_" + i + ".mp4");
                    w = new Mp4Writer(path, params);
                    start = now;
                    Sps s = params.sps();
                    log("Recording %s %dx%d to %s", params.c, s.w, s.h, path);
                    report = System.nanoTime();
                }
                w.write(join(data), now - start, key);
                if (key && keep > 0) prune();
            } catch (IOException e) { throw new Fatal("cannot write the recording: " + e.getMessage()); }
            if (System.nanoTime() - report > 10_000_000_000L) {
                report = System.nanoTime();
                log("  %s recorded, %.1f MB in this file", span(elapsed()), w.f.position() / 1e6);
            }
        }
    }

    // ------------------------------------------------------------------ RTSP server

    static class Server {
        final Path path;
        final boolean lan;
        final int port;
        final Stop stop;
        final String alias; // the custom address path, which plays everything; "all" if not set

        Server(Path path, boolean lan, int port, String alias, Stop stop) {
            this.alias = Session.streamName("/" + alias.strip());
            this.path = path;
            this.lan = lan;
            this.port = port;
            this.stop = stop;
        }

        /** Re-reads the folder each time, so new recordings appear without a restart. */
        List<Clip> clips(String want, boolean warn) throws IOException {
            List<Path> files = List.of(path);
            if (!Files.exists(path)) throw new Fatal("cannot find " + path);
            if (Files.isDirectory(path))
                try (Stream<Path> s = Files.list(path)) {
                    files = s.filter(p -> p.toString().toLowerCase(Locale.ROOT).matches(".*\\.(mp4|m4v|mov)"))
                            .filter(Files::isRegularFile).sorted(Comparator.comparing(p -> p.getFileName().toString())).collect(Collectors.toList());
                }
            List<Clip> out = new ArrayList<>();
            for (Path p : files) {
                if (!want.equals("all") && !want.equals(slug(p))) continue;
                try {
                    Clip c = Clip.open(p);
                    if (warn && !out.isEmpty() && c.params.c != out.get(0).params.c)
                        log("Note: %s is %s but the first file is %s, so it is left out of /all", p.getFileName(), c.params.c, out.get(0).params.c);
                    if (warn && c.rotated) log("Note: %s relies on a rotation flag, so it will replay unrotated", p.getFileName());
                    out.add(c);
                } catch (IOException e) { if (warn) log("Skipping %s: %s", p.getFileName(), e.getMessage()); }
            }
            if (out.isEmpty()) throw new Fatal("no playable .mp4, .m4v or .mov files (H.264 or H.265) in " + path);
            return out;
        }

        void serve() throws IOException {
            List<Clip> list = clips("all", true);
            try (ServerSocket l = new ServerSocket()) {
                l.setReuseAddress(!System.getProperty("os.name").startsWith("Windows"));
                InetAddress local = InetAddress.getByName("127.0.0.1");
                try { l.bind(lan ? new InetSocketAddress(port) : new InetSocketAddress(local, port)); }
                catch (IOException e) { throw new Fatal("cannot open port " + port + " (is another copy running?): " + e.getMessage()); }
                stop.add(l);
                List<String> hosts = new ArrayList<>(List.of("127.0.0.1"));
                if (lan)
                    for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces()))
                        if (n.isUp()) for (InetAddress a : Collections.list(n.getInetAddresses()))
                            if (a instanceof Inet4Address && !a.isLoopbackAddress() && !a.isLinkLocalAddress()) hosts.add(a.getHostAddress());
                log("Replaying on a loop. Use one of these as the camera address:");
                for (String h : hosts) log("  rtsp://%s:%d/%s   every file, in name order", h, port, alias);
                for (Clip c : list)
                    log("  rtsp://%s:%d/%s   %s %dx%d, %s", hosts.get(hosts.size() - 1), port, c.name, c.params.c, c.w, c.h, span(c.dur));
                while (!stop.stopped()) {
                    Socket s;
                    try { s = l.accept(); } catch (IOException e) { if (stop.stopped()) return; throw e; }
                    daemon("client", new Session(this, s)::run);
                }
            }
        }
    }

    static Thread daemon(String name, Runnable r) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        t.start();
        return t;
    }

    static class Session {
        final Server server;
        final Socket conn;
        final Random rnd = new Random();
        final String id = String.format("%08d", rnd.nextInt(100_000_000)), who;
        final int ssrc = rnd.nextInt();
        String name;
        List<Clip> clips;
        int channel;
        DatagramSocket[] udp;
        int[] ports;
        boolean setup;
        volatile boolean halted;
        Thread player;

        Session(Server s, Socket c) {
            server = s;
            conn = c;
            who = c.getInetAddress().getHostAddress() + ":" + c.getPort();
        }

        void run() {
            server.stop.add(conn);
            try {
                conn.setTcpNoDelay(true);
                InputStream in = new BufferedInputStream(conn.getInputStream());
                while (true) {
                    Message m = Message.read(in);
                    if (m.channel >= 0) continue; // RTCP from the client
                    String[] f = m.first.split(" ");
                    if (f.length != 3) return;
                    String[] r = handle(f[0], f[1], m); // status, headers, body
                    String out = "RTSP/1.0 " + r[0] + "\r\nCSeq: " + m.get("cseq") + "\r\nServer: rtsp-replayer\r\n" + r[1];
                    if (!r[2].isEmpty()) out += "Content-Length: " + r[2].length() + "\r\n";
                    synchronized (conn) { conn.getOutputStream().write(ascii(out + "\r\n" + r[2])); }
                    if (f[0].equals("TEARDOWN")) return;
                    if (f[0].equals("PLAY") && r[0].equals("200 OK") && player == null) player = daemon("player", this::play);
                }
            } catch (IOException ignored) { // the client went away
            } finally {
                halted = true;
                closeQuietly(conn);
                if (player != null) {
                    player.interrupt();
                    try { player.join(2000); } catch (InterruptedException ignored) { }
                }
                if (udp != null) for (DatagramSocket u : udp) u.close();
                server.stop.remove(conn);
            }
        }

        static String[] reply(String status, String headers, String body) { return new String[]{status, headers, body}; }

        /** Turns rtsp://host:port/name/trackID=0 into "name". */
        static String streamName(String u) {
            u = u.replaceFirst("^/*[a-zA-Z]+://[^/]*", "").replaceFirst("\\?.*$", "").replaceFirst("/?trackID=0/?$", "");
            u = unpercent(u.replaceAll("^/+|/+$", ""));
            return u.isEmpty() ? "all" : u;
        }

        private String[] handle(String method, String url, Message m) throws IOException {
            String ses = "Session: " + id + ";timeout=60\r\n";
            switch (method) {
                case "OPTIONS":
                    return reply("200 OK", "Public: OPTIONS, DESCRIBE, SETUP, PLAY, TEARDOWN, GET_PARAMETER, SET_PARAMETER\r\n", "");
                case "GET_PARAMETER": case "SET_PARAMETER": case "TEARDOWN":
                    return reply("200 OK", ses, "");
                case "PLAY":
                    return setup ? reply("200 OK", ses + "Range: npt=now-\r\n", "") : reply("455 Method Not Valid in This State", "", "");
                case "DESCRIBE": case "SETUP":
                    break;
                default:
                    return reply("501 Not Implemented", "", "");
            }
            if (player != null) return reply("455 Method Not Valid in This State", "", "");
            String n = streamName(url);
            if (n.equalsIgnoreCase(server.alias)) n = server.alias;
            if (!n.equals(name)) {
                try {
                    List<Clip> found = server.clips(n.equals(server.alias) ? "all" : n, false);
                    Codec c = found.get(0).params.c;
                    clips = found.stream().filter(x -> x.params.c == c).collect(Collectors.toList());
                    name = n;
                } catch (IOException e) {
                    log("%s asked for /%s, which is not available", who, n);
                    return reply("404 Not Found", "", "");
                }
            }
            if (method.equals("SETUP")) {
                String t = transport(m.get("transport"));
                if (t == null) return reply("461 Unsupported Transport", "", "");
                setup = true;
                return reply("200 OK", ses + "Transport: " + t + "\r\n", "");
            }
            Params p = clips.get(0).params;
            return reply("200 OK", "Content-Base: " + url.replaceFirst("/$", "") + "/\r\nContent-Type: application/sdp\r\n",
                    "v=0\r\no=- 1 1 IN IP4 " + conn.getLocalAddress().getHostAddress() + "\r\ns=rtsp-replayer\r\nc=IN IP4 0.0.0.0\r\nt=0 0\r\n"
                            + "a=control:*\r\na=range:npt=now-\r\nm=video 0 RTP/AVP 96\r\na=rtpmap:96 " + p.c + "/90000\r\na=fmtp:96 "
                            + p.fmtp() + "\r\na=control:trackID=0\r\n");
        }

        private String transport(String h) throws IOException {
            for (String o : h.split(",")) {
                o = o.strip();
                String up = o.toUpperCase(Locale.ROOT);
                if (up.startsWith("RTP/AVP/TCP")) {
                    channel = number(option(o, "interleaved"), 0);
                    return String.format("RTP/AVP/TCP;unicast;interleaved=%d-%d;ssrc=%08X", channel, channel + 1, ssrc);
                }
                int a = number(option(o, "client_port"), 0);
                if (a == 0 || o.contains("multicast") || !up.startsWith("RTP/AVP")) continue;
                for (int i = 0; i < 50 && udp == null; i++) {
                    DatagramSocket u = new DatagramSocket(0, conn.getLocalAddress());
                    if (u.getLocalPort() % 2 == 0)
                        try { udp = new DatagramSocket[]{u, new DatagramSocket(u.getLocalPort() + 1, conn.getLocalAddress())}; continue; }
                        catch (SocketException ignored) { /* the next port is taken; try again */ }
                    u.close();
                }
                if (udp == null) return null;
                ports = new int[]{a, a + 1};
                int sp = udp[0].getLocalPort();
                return String.format("RTP/AVP;unicast;client_port=%d-%d;server_port=%d-%d;ssrc=%08X", a, a + 1, sp, sp + 1, ssrc);
            }
            return null;
        }

        private void send(int kind, byte[] p) throws IOException {
            if (udp != null) {
                try { udp[kind].send(new DatagramPacket(p, p.length, conn.getInetAddress(), ports[kind])); }
                catch (PortUnreachableException ignored) { }
                return;
            }
            synchronized (conn) {
                conn.getOutputStream().write(join(bytes('$', channel + kind), u16(p.length), p));
            }
        }

        private void play() {
            log("%s connected to /%s over %s", who, name, udp == null ? "TCP" : "UDP");
            try { stream(); }
            catch (IOException e) { if (!halted && e instanceof Fatal) log("%s: %s", who, e.getMessage()); closeQuietly(conn); }
            catch (InterruptedException ignored) { }
            log("%s disconnected", who);
        }

        private int seq = rnd.nextInt(65536), packets, octets;

        private void stream() throws IOException, InterruptedException {
            int tsBase = rnd.nextInt();
            long begin = System.nanoTime(), base = 0, lastReport = 0;
            boolean reported = false;
            for (int loop = 1; ; loop++) {
                boolean played = false;
                for (Clip cl : clips) {
                    try (FileChannel f = FileChannel.open(cl.path)) {
                        log("%s loop %d: %s", who, loop, cl.path.getFileName());
                        for (Sample s : cl.samples) {
                            long t = base + s.dts;
                            long due = begin + t / CLOCK * 1_000_000_000L + t % CLOCK * 1_000_000_000L / CLOCK;
                            long wait = due - System.nanoTime();
                            if (wait > 0) TimeUnit.NANOSECONDS.sleep(wait);
                            else if (wait < -3_000_000_000L) begin -= wait; // the PC slept or the client stalled
                            if (halted) return;
                            ByteBuffer raw;
                            try { raw = Clip.read(f, s.off, s.size); }
                            catch (IOException e) { log("Read error in %s: %s", cl.name, e.getMessage()); break; }
                            List<byte[]> nals = cl.nals(raw);
                            if (s.key) { // repeat the decoder setup, as cameras do
                                nals.removeIf(cl.params::has);
                                nals.addAll(0, cl.params.nals);
                            }
                            int ts = tsBase + (int) (base + s.pts);
                            if (!reported || System.nanoTime() - lastReport > 5_000_000_000L) {
                                reported = true;
                                lastReport = System.nanoTime();
                                send(1, senderReport(ts));
                            }
                            for (int i = 0; i < nals.size(); i++) {
                                boolean lastNal = i == nals.size() - 1;
                                packetize(cl.params.c, nals.get(i), 1400, (p, end) -> {
                                    send(0, ByteBuffer.allocate(12 + p.length).putShort((short) (0x8060 | (end && lastNal ? 0x80 : 0)))
                                            .putShort((short) seq++).putInt(ts).putInt(ssrc).put(p).array());
                                    octets += p.length;
                                    if (++packets % 8 == 0 && udp != null) pause(); // avoid overflowing UDP buffers
                                });
                            }
                        }
                        base += cl.dur;
                        played = true;
                    } catch (NoSuchFileException e) { log("Skipping %s: the file is gone", cl.name); }
                }
                if (!played) throw new Fatal("no files left to play");
            }
        }

        private void pause() throws IOException {
            try { Thread.sleep(1); } catch (InterruptedException e) { throw new InterruptedIOException(); }
        }

        private byte[] senderReport(int ts) {
            long ms = System.currentTimeMillis();
            return join(u32(0x80c80006L, ssrc, ms / 1000 + 2208988800L, (ms % 1000 << 32) / 1000, ts, packets, octets),
                    u32(0x81ca0003L, ssrc), bytes(1, 4), ascii("rtsp"), new byte[2]);
        }
    }

    // ------------------------------------------------------------------ window (opened by double-clicking the .jar)

    static class Window {
        interface Job { void run(Stop s) throws Exception; }
        final javax.swing.JFrame frame = new javax.swing.JFrame("RTSP replayer");
        final javax.swing.JTextArea out = new javax.swing.JTextArea(14, 76);
        final Map<javax.swing.JButton, Stop> running = new HashMap<>();
        final Set<Thread> jobs = ConcurrentHashMap.newKeySet();

        void toggle(javax.swing.JButton b, String label, Job job) {
            Stop active = running.get(b);
            if (active != null) { b.setEnabled(false); new Thread(active::now).start(); return; }
            Stop s = new Stop();
            running.put(b, s);
            b.setText("Stop");
            Thread t = new Thread(() -> {
                try { job.run(s); }
                catch (Exception e) { log("Error: %s", e.getMessage() == null ? e.toString() : e.getMessage()); }
                jobs.remove(Thread.currentThread());
                javax.swing.SwingUtilities.invokeLater(() -> { running.remove(b); b.setText(label); b.setEnabled(true); });
            });
            jobs.add(t);
            t.start();
        }

        static double amount(javax.swing.JTextField f, String what) throws Fatal {
            String s = f.getText().strip();
            if (s.isEmpty()) return 0;
            if (!s.matches("[0-9]+([.][0-9]+)?")) throw new Fatal(what + " must be a number, or blank");
            return Double.parseDouble(s);
        }

        void show() {
            try { javax.swing.UIManager.setLookAndFeel(javax.swing.UIManager.getSystemLookAndFeelClassName()); } catch (Exception ignored) { }
            Path recordings = Path.of("recordings").toAbsolutePath();
            var url = new javax.swing.JTextField("rtsp://user:password@192.168.1.64/path", 40);
            var minutes = new javax.swing.JTextField(5);
            var maxFile = new javax.swing.JTextField(5);
            var keep = new javax.swing.JTextField(5);
            var folder = new javax.swing.JTextField(recordings.toString(), 40);
            var address = new javax.swing.JTextField("/all", 40);
            var lan = new javax.swing.JCheckBox("Let other computers connect");
            var rec = new javax.swing.JButton("Record");
            var play = new javax.swing.JButton("Replay");
            var browse = new javax.swing.JButton("Browse...");
            rec.addActionListener(e -> toggle(rec, "Record", s -> {
                double min = amount(minutes, "minutes"), mb = amount(maxFile, "file size"), gb = amount(keep, "total to keep");
                new Recorder(url.getText(), recordings, 600L * CLOCK, (long) (min * 60 * CLOCK), (long) (mb * 1e6), (long) (gb * 1e9), s).record();
            }));
            play.addActionListener(e -> {
                String p = folder.getText().strip();
                boolean open = lan.isSelected();
                String at = address.getText();
                toggle(play, "Replay", s -> new Server(Path.of(p), open, 8554, at, s).serve());
            });
            browse.addActionListener(e -> {
                var fc = new javax.swing.JFileChooser(folder.getText());
                fc.setFileSelectionMode(javax.swing.JFileChooser.FILES_AND_DIRECTORIES);
                if (fc.showOpenDialog(frame) == javax.swing.JFileChooser.APPROVE_OPTION) folder.setText(fc.getSelectedFile().getPath());
            });
            var top = new javax.swing.JPanel(new java.awt.GridBagLayout());
            var g = new java.awt.GridBagConstraints();
            g.insets = new java.awt.Insets(4, 4, 4, 4);
            g.fill = java.awt.GridBagConstraints.HORIZONTAL;
            Object[][] rows = {{"Camera address", url, null, rec}, {"Minutes (blank = until stopped)", minutes, null, null},
                    {"New file at this many MB (blank = no limit)", maxFile, null, null},
                    {"Delete oldest beyond this many GB (blank = keep all)", keep, null, null},
                    {"Folder or file to replay", folder, browse, play},
                    {"Address path to serve on", address, null, null}, {"", lan, null, null}};
            for (g.gridy = 0; g.gridy < rows.length; g.gridy++)
                for (g.gridx = 0; g.gridx < 4; g.gridx++) {
                    Object o = rows[g.gridy][g.gridx];
                    g.weightx = g.gridx == 1 ? 1 : 0;
                    if (o != null) top.add(o instanceof String s ? new javax.swing.JLabel(s) : (java.awt.Component) o, g);
                }
            out.setEditable(false);
            out.setFont(new java.awt.Font(java.awt.Font.MONOSPACED, java.awt.Font.PLAIN, 12));
            logSink = l -> javax.swing.SwingUtilities.invokeLater(() -> {
                if (out.getLineCount() > 2000) out.setText("");
                out.append(l + "\n");
                out.setCaretPosition(out.getDocument().getLength());
            });
            var root = new javax.swing.JPanel(new java.awt.BorderLayout(8, 8));
            root.setBorder(javax.swing.BorderFactory.createEmptyBorder(8, 8, 8, 8));
            root.add(top, java.awt.BorderLayout.NORTH);
            root.add(new javax.swing.JScrollPane(out));
            frame.setContentPane(root);
            frame.setDefaultCloseOperation(javax.swing.JFrame.DO_NOTHING_ON_CLOSE);
            frame.addWindowListener(new java.awt.event.WindowAdapter() {
                @Override public void windowClosing(java.awt.event.WindowEvent e) {
                    frame.setVisible(false);
                    List<Stop> stops = new ArrayList<>(running.values());
                    new Thread(() -> { // finish the current recording before exiting
                        stops.forEach(Stop::now);
                        for (Thread t : jobs) try { t.join(8000); } catch (InterruptedException ignored) { }
                        System.exit(0);
                    }).start();
                }
            });
            frame.pack();
            frame.setLocationRelativeTo(null);
            frame.setVisible(true);
        }
    }

    // ------------------------------------------------------------------ main

    static final String USAGE = String.join(System.lineSeparator(),
            "rtsp-replayer: record an RTSP camera, then replay it as a looping RTSP camera", "",
            "  java -jar rtsp-replayer.jar                        open the window",
            "  java -jar rtsp-replayer.jar record [options] URL   save a camera stream to MP4",
            "      -out DIR        folder for recordings (default: recordings)",
            "      -segment 10m    start a new file this often (0 = one file)",
            "      -max-file 500MB also start a new file at this size (default: no limit)",
            "      -keep 20GB      delete the oldest recordings beyond this total (default: keep all)",
            "      -for 30m        stop after this long (default: until Ctrl+C)",
            "  java -jar rtsp-replayer.jar serve [options] PATH   replay a file or folder on a loop",
            "      -port 8554      RTSP port",
            "      -path /a/b      address path to serve on, e.g. /axis-media/media.amp (default: /all)",
            "      -lan            let other computers connect (default: this PC only)");

    /** Reads a size such as 500MB or 20GB. */
    static long size(String s) {
        String u = s.toUpperCase(Locale.ROOT);
        if (u.equals("0")) return 0;
        if (!u.matches("[0-9.]+[MG]B")) throw new IllegalArgumentException();
        double v = Double.parseDouble(u.substring(0, u.length() - 2)) * (u.endsWith("GB") ? 1e9 : 1e6);
        if (v < 1e6) throw new IllegalArgumentException();
        return (long) v;
    }

    static long ticks(String s) {
        double v = Double.parseDouble(s.replaceFirst("[smh]$", ""));
        return (long) (v * (s.endsWith("h") ? 3600 : s.endsWith("m") ? 60 : 1) * CLOCK);
    }

    static void command(String[] args, Stop stop) throws IOException, InterruptedException {
        Map<String, String> opt = new HashMap<>(Map.of("out", "recordings", "segment", "10m", "for", "0", "port", "8554", "path", "all", "max-file", "0", "keep", "0"));
        List<String> pos = new ArrayList<>();
        for (int i = 1; i < args.length; i++) {
            String k = args[i].replaceFirst("^--?", "");
            if (args[i].equals(k)) pos.add(k);
            else if (k.equals("lan")) opt.put(k, "");
            else if (opt.containsKey(k) && i + 1 < args.length) opt.put(k, args[++i]);
            else throw new IllegalArgumentException();
        }
        if (pos.size() != 1) throw new IllegalArgumentException();
        if (args[0].equals("record"))
            new Recorder(pos.get(0), Path.of(opt.get("out")), ticks(opt.get("segment")), ticks(opt.get("for")),
                    size(opt.get("max-file")), size(opt.get("keep")), stop).record();
        else if (args[0].equals("serve"))
            new Server(Path.of(pos.get(0)), opt.containsKey("lan"), Integer.parseInt(opt.get("port")), opt.get("path"), stop).serve();
        else throw new IllegalArgumentException();
    }

    public static void main(String[] args) throws Exception {
        daemon("log", () -> {
            try { while (true) { String l = LOGS.take(); logSink.accept(l); } } catch (InterruptedException ignored) { }
        });
        // A long sleep that is not a multiple of 10 ms keeps Windows timers at 1 ms, for smooth pacing.
        daemon("timer", () -> { try { Thread.sleep(Integer.MAX_VALUE); } catch (InterruptedException ignored) { } });
        if (args.length == 0 && !java.awt.GraphicsEnvironment.isHeadless()) {
            javax.swing.SwingUtilities.invokeLater(() -> new Window().show());
            return;
        }
        Stop stop = new Stop();
        CountDownLatch done = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> { // Ctrl+C: finish the file first
            stop.now();
            try { done.await(8, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
        }));
        int exit = 0;
        String error = null;
        try { command(args.length == 0 ? new String[]{""} : args, stop); }
        catch (IllegalArgumentException e) { error = USAGE; exit = 2; }
        catch (IOException e) { error = "Error: " + e.getMessage(); exit = 1; }
        for (int i = 0; i < 50 && !LOGS.isEmpty(); i++) Thread.sleep(10);
        Thread.sleep(30);
        if (error != null) System.err.println(error);
        done.countDown();
        System.exit(exit);
    }
}
