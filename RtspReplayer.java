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
 * Can also turn car pictures into simulated cars driving towards the camera.
 * Java 17, standard library only.
 *
 * Run it either way:   java -jar rtsp-replayer.jar     or     java RtspReplayer.java
 *
 * Sections: Codec (H.264/H.265), Mp4Writer, Clip (MP4 reader), Camera (RTSP client),
 * Recorder, Server (RTSP server), Encoder (H.264), Simulator (car pictures), Window (Swing), main.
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

    // ------------------------------------------------------------------ H.264 encoder

    static class BitWriter {
        byte[] b = new byte[1 << 16];
        int n, held;
        long acc;
        void u(int bits, long v) {
            acc = acc << bits | v & (1L << bits) - 1;
            for (held += bits; held >= 8; held -= 8) {
                if (n == b.length) b = Arrays.copyOf(b, 2 * n);
                b[n++] = (byte) (acc >> held - 8);
            }
        }
        void ue(int v) { int k = 32 - Integer.numberOfLeadingZeros(v + 1); u(k - 1, 0); u(k, v + 1); }
        void se(int v) { ue(v > 0 ? 2 * v - 1 : -2 * v); }
        static int seBits(int v) { return 2 * (32 - Integer.numberOfLeadingZeros((v > 0 ? 2 * v - 1 : -2 * v) + 1)) - 1; }

        /** Ends the unit and returns it with its header byte and escape bytes. */
        byte[] nal(int header) {
            u(1, 1);
            if (held > 0) u(8 - held, 0);
            byte[] out = new byte[n + n / 2 + 2];
            int k = 0, z = 0;
            out[k++] = (byte) header;
            for (int i = 0; i < n; i++) {
                if (z == 2 && (b[i] & 255) <= 3) { out[k++] = 3; z = 0; }
                z = b[i] == 0 ? z + 1 : 0;
                out[k++] = b[i];
            }
            return Arrays.copyOf(out, k);
        }
    }

    /**
     * A small H.264 encoder: Constrained Baseline profile, constant quality, one reference frame,
     * 16x16 blocks with quarter-pixel motion. It exists so that pictures can be streamed without FFmpeg.
     */
    static class Encoder {
        static final int PAD = 32, QP = 23;
        static final int[] ZIGZAG = {0, 1, 4, 8, 5, 2, 3, 6, 9, 12, 13, 10, 7, 11, 14, 15};
        static final int[][] MF = {{13107, 5243, 8066}, {11916, 4660, 7490}, {10082, 4194, 6554}, {9362, 3647, 5825}, {8192, 3355, 5243}, {7282, 2893, 4559}};
        static final int[][] SCALE = {{10, 16, 13}, {11, 18, 14}, {13, 20, 16}, {14, 23, 18}, {16, 25, 20}, {18, 29, 23}};
        static final int[] CBP = new int[48]; // coded block pattern to code number, for inter blocks
        // Variable-length codes from the H.264 standard, tables 9-5 and 9-7 to 9-10. Each entry is a length or a value.
        static final int[][] TOKEN_LEN = {
                {1, 0, 0, 0, 6, 2, 0, 0, 8, 6, 3, 0, 9, 8, 7, 5, 10, 9, 8, 6, 11, 10, 9, 7, 13, 11, 10, 8, 13, 13, 11, 9, 13, 13, 13, 10,
                        14, 14, 13, 11, 14, 14, 14, 13, 15, 15, 14, 14, 15, 15, 15, 14, 16, 15, 15, 15, 16, 16, 16, 15, 16, 16, 16, 16, 16, 16, 16, 16},
                {2, 0, 0, 0, 6, 2, 0, 0, 6, 5, 3, 0, 7, 6, 6, 4, 8, 6, 6, 4, 8, 7, 7, 5, 9, 8, 8, 6, 11, 9, 9, 6, 11, 11, 11, 7,
                        12, 11, 11, 9, 12, 12, 12, 11, 12, 12, 12, 11, 13, 13, 13, 12, 13, 13, 13, 13, 13, 14, 13, 13, 14, 14, 14, 13, 14, 14, 14, 14},
                {4, 0, 0, 0, 6, 4, 0, 0, 6, 5, 4, 0, 6, 5, 5, 4, 7, 5, 5, 4, 7, 5, 5, 4, 7, 6, 6, 4, 7, 6, 6, 4, 8, 7, 7, 5,
                        8, 8, 7, 6, 9, 8, 8, 7, 9, 9, 8, 8, 9, 9, 9, 8, 10, 9, 9, 9, 10, 10, 10, 10, 10, 10, 10, 10, 10, 10, 10, 10},
                {2, 0, 0, 0, 6, 1, 0, 0, 6, 6, 3, 0, 6, 7, 7, 6, 6, 8, 8, 7}};
        static final int[][] TOKEN = {
                {1, 0, 0, 0, 5, 1, 0, 0, 7, 4, 1, 0, 7, 6, 5, 3, 7, 6, 5, 3, 7, 6, 5, 4, 15, 6, 5, 4, 11, 14, 5, 4, 8, 10, 13, 4,
                        15, 14, 9, 4, 11, 10, 13, 12, 15, 14, 9, 12, 11, 10, 13, 8, 15, 1, 9, 12, 11, 14, 13, 8, 7, 10, 9, 12, 4, 6, 5, 8},
                {3, 0, 0, 0, 11, 2, 0, 0, 7, 7, 3, 0, 7, 10, 9, 5, 7, 6, 5, 4, 4, 6, 5, 6, 7, 6, 5, 8, 15, 6, 5, 4, 11, 14, 13, 4,
                        15, 10, 9, 4, 11, 14, 13, 12, 8, 10, 9, 8, 15, 14, 13, 12, 11, 10, 9, 12, 7, 11, 6, 8, 9, 8, 10, 1, 7, 6, 5, 4},
                {15, 0, 0, 0, 15, 14, 0, 0, 11, 15, 13, 0, 8, 12, 14, 12, 15, 10, 11, 11, 11, 8, 9, 10, 9, 14, 13, 9, 8, 10, 9, 8, 15, 14, 13, 13,
                        11, 14, 10, 12, 15, 10, 13, 12, 11, 14, 9, 12, 8, 10, 13, 8, 13, 7, 9, 12, 9, 12, 11, 10, 5, 8, 7, 6, 1, 4, 3, 2},
                {1, 0, 0, 0, 7, 1, 0, 0, 4, 6, 1, 0, 3, 3, 2, 5, 2, 3, 2, 0}};
        static final int[][] ZEROS_LEN = {{1, 3, 3, 4, 4, 5, 5, 6, 6, 7, 7, 8, 8, 9, 9, 9}, {3, 3, 3, 3, 3, 4, 4, 4, 4, 5, 5, 6, 6, 6, 6},
                {4, 3, 3, 3, 4, 4, 3, 3, 4, 5, 5, 6, 5, 6}, {5, 3, 4, 4, 3, 3, 3, 4, 3, 4, 5, 5, 5}, {4, 4, 4, 3, 3, 3, 3, 3, 4, 5, 4, 5},
                {6, 5, 3, 3, 3, 3, 3, 3, 4, 3, 6}, {6, 5, 3, 3, 3, 2, 3, 4, 3, 6}, {6, 4, 5, 3, 2, 2, 3, 3, 6}, {6, 6, 4, 2, 2, 3, 2, 5},
                {5, 5, 3, 2, 2, 2, 4}, {4, 4, 3, 3, 1, 3}, {4, 4, 2, 1, 3}, {3, 3, 1, 2}, {2, 2, 1}, {1, 1}};
        static final int[][] ZEROS = {{1, 3, 2, 3, 2, 3, 2, 3, 2, 3, 2, 3, 2, 3, 2, 1}, {7, 6, 5, 4, 3, 5, 4, 3, 2, 3, 2, 3, 2, 1, 0},
                {5, 7, 6, 5, 4, 3, 4, 3, 2, 3, 2, 1, 1, 0}, {3, 7, 5, 4, 6, 5, 4, 3, 3, 2, 2, 1, 0}, {5, 4, 3, 7, 6, 5, 4, 3, 2, 1, 1, 0},
                {1, 1, 7, 6, 5, 4, 3, 2, 1, 1, 0}, {1, 1, 5, 4, 3, 3, 2, 1, 1, 0}, {1, 1, 1, 3, 3, 2, 2, 1, 0}, {1, 0, 1, 3, 2, 1, 1, 1},
                {1, 0, 1, 3, 2, 1, 1}, {0, 1, 1, 2, 1, 3}, {0, 1, 1, 1, 1}, {0, 1, 1, 1}, {0, 1, 1}, {0, 1}};
        static final int[][] ZEROS_DC_LEN = {{1, 2, 3, 3}, {1, 2, 2}, {1, 1}}, ZEROS_DC = {{1, 1, 1, 0}, {1, 1, 0}, {1, 0}};
        static final int[][] RUN_LEN = {{1, 1}, {1, 2, 2}, {2, 2, 2, 2}, {2, 2, 2, 3, 3}, {2, 2, 3, 3, 3, 3}, {2, 3, 3, 3, 3, 3, 3},
                {3, 3, 3, 3, 3, 3, 3, 4, 5, 6, 7, 8, 9, 10, 11}};
        static final int[][] RUN = {{1, 0}, {1, 1, 0}, {3, 2, 1, 0}, {3, 2, 1, 1, 0}, {3, 2, 3, 2, 1, 0}, {3, 0, 1, 3, 2, 5, 4},
                {7, 6, 5, 4, 3, 2, 1, 1, 1, 1, 1, 1, 1, 1, 1}};
        static {
            int[] order = {0, 16, 1, 2, 4, 8, 32, 3, 5, 10, 12, 15, 47, 7, 11, 13, 14, 6, 9, 31, 35, 37, 42, 44, 33, 34, 36, 40, 39, 43, 45, 46,
                    17, 18, 20, 24, 19, 21, 26, 28, 23, 27, 29, 30, 22, 25, 38, 41};
            for (int i = 0; i < 48; i++) CBP[order[i]] = i;
        }

        final int w, h, mw, mh, fps;
        final int[] stride, origin; // of the Y, U and V planes, which have a border of repeated edge pixels
        final byte[][] cur;
        byte[][] rec, ref;
        final byte[] halfH, halfV, halfHV; // the reference picture between its pixels
        final int[] mx, my, oldX, oldY;
        final boolean[] inter;
        final int[][] nz = new int[3][]; // coefficients coded per 4x4 block, which select the next code table
        final byte[] sps, pps;
        BitWriter out;
        int frameNum, idr, skipRun;

        Encoder(int w, int h, int fps) {
            this.w = w;
            this.h = h;
            this.fps = fps;
            mw = (w + 15) / 16;
            mh = (h + 15) / 16;
            int s = mw * 16 + 2 * PAD, sc = s / 2;
            stride = new int[]{s, sc, sc};
            origin = new int[]{PAD * s + PAD, PAD / 2 * sc + PAD / 2, PAD / 2 * sc + PAD / 2};
            cur = planes();
            rec = planes();
            ref = planes();
            halfH = new byte[cur[0].length];
            halfV = new byte[cur[0].length];
            halfHV = new byte[cur[0].length];
            mx = new int[mw * mh];
            my = new int[mw * mh];
            oldX = new int[mw * mh];
            oldY = new int[mw * mh];
            inter = new boolean[mw * mh];
            nz[0] = new int[16 * mw * mh];
            nz[1] = new int[4 * mw * mh];
            nz[2] = new int[4 * mw * mh];
            sps = sps();
            pps = pps();
        }

        private byte[][] planes() {
            int rows = mh * 16 + 2 * PAD;
            return new byte[][]{new byte[stride[0] * rows], new byte[stride[1] * rows / 2], new byte[stride[2] * rows / 2]};
        }

        private int level() {
            int[][] t = {{30, 1620, 40500}, {31, 3600, 108000}, {32, 5120, 216000}, {40, 8192, 245760}, {42, 8704, 522240}, {50, 22080, 589824}, {51, 36864, 983040}, {52, 36864, 2073600}};
            for (int[] l : t)
                if (mw * mh <= l[1] && mw * mh * fps <= l[2] && Math.max(mw, mh) <= Math.sqrt(8.0 * l[1])) return l[0];
            return 52;
        }

        private byte[] sps() {
            BitWriter b = new BitWriter();
            b.u(24, 66 << 16 | 0xc0 << 8 | level());
            for (int v : new int[]{0, 0, 2, 1}) b.ue(v); // id, frame number size, picture order type, reference frames
            b.u(1, 0);
            b.ue(mw - 1);
            b.ue(mh - 1);
            b.u(2, 3);
            boolean crop = w != mw * 16 || h != mh * 16;
            b.u(1, crop ? 1 : 0);
            if (crop) for (int v : new int[]{0, (mw * 16 - w) / 2, 0, (mh * 16 - h) / 2}) b.ue(v);
            b.u(1, 1); // extra information: square pixels, BT.601 colour, frame rate, no reordering
            b.u(1, 1);
            b.u(8, 1);
            b.u(1, 0);
            b.u(1, 1);
            b.u(5, 5 << 2 | 1);
            b.u(24, 0x060606);
            b.u(1, 0);
            b.u(1, 1);
            b.u(32, 1);
            b.u(32, 2L * fps);
            b.u(1, 1);
            b.u(3, 0);
            b.u(2, 3);
            for (int v : new int[]{0, 0, 11, 11, 0, 1}) b.ue(v);
            return b.nal(0x67);
        }

        private byte[] pps() {
            BitWriter b = new BitWriter();
            b.ue(0);
            b.ue(0);
            b.u(2, 0);
            for (int i = 0; i < 3; i++) b.ue(0);
            b.u(3, 0);
            for (int i = 0; i < 3; i++) b.se(0);
            b.u(3, 4); // deblocking is switched off in each slice
            return b.nal(0x68);
        }

        /** Encodes one picture of w x h RGB pixels and returns it as a single NAL unit. */
        byte[] encode(int[] rgb, boolean key) {
            load(rgb);
            if (key) frameNum = 0;
            else halves();
            out = new BitWriter();
            out.ue(0);
            out.ue(key ? 7 : 5);
            out.ue(0);
            out.u(4, frameNum);
            if (key) { out.ue(idr); idr ^= 1; out.u(2, 0); }
            else out.u(3, 0);
            out.se(QP - 26);
            out.ue(1);
            System.arraycopy(mx, 0, oldX, 0, mx.length);
            System.arraycopy(my, 0, oldY, 0, my.length);
            skipRun = 0;
            for (int y = 0; y < mh; y++) for (int x = 0; x < mw; x++) block(x, y, key);
            if (skipRun > 0) out.ue(skipRun);
            for (int p = 0; p < 3; p++) border(rec[p], p);
            byte[][] t = ref;
            ref = rec;
            rec = t;
            frameNum = frameNum + 1 & 15;
            return out.nal(key ? 0x65 : 0x61);
        }

        private void load(int[] rgb) {
            for (int y = 0; y < mh * 16; y++)
                for (int x = 0, o = origin[0] + y * stride[0], in = Math.min(y, h - 1) * w; x < mw * 16; x++) {
                    int c = rgb[in + Math.min(x, w - 1)];
                    cur[0][o + x] = (byte) ((66 * (c >> 16 & 255) + 129 * (c >> 8 & 255) + 25 * (c & 255) + 4224) >> 8);
                }
            for (int y = 0; y < mh * 8; y++)
                for (int x = 0, o = origin[1] + y * stride[1]; x < mw * 8; x++) {
                    int r = 0, g = 0, b = 0;
                    for (int k = 0; k < 4; k++) {
                        int c = rgb[Math.min(2 * y + (k >> 1), h - 1) * w + Math.min(2 * x + (k & 1), w - 1)];
                        r += c >> 16 & 255;
                        g += c >> 8 & 255;
                        b += c & 255;
                    }
                    cur[1][o + x] = (byte) ((-38 * r - 74 * g + 112 * b + 131584) >> 10);
                    cur[2][o + x] = (byte) ((112 * r - 94 * g - 18 * b + 131584) >> 10);
                }
        }

        private void border(byte[] a, int p) {
            int s = stride[p], pad = p == 0 ? PAD : PAD / 2, pw = s - 2 * pad, rows = a.length / s;
            for (int y = pad; y < rows - pad; y++) {
                Arrays.fill(a, y * s, y * s + pad, a[y * s + pad]);
                Arrays.fill(a, y * s + pad + pw, (y + 1) * s, a[y * s + pad + pw - 1]);
            }
            for (int y = 0; y < pad; y++) {
                System.arraycopy(a, pad * s, a, y * s, s);
                System.arraycopy(a, (rows - pad - 1) * s, a, (rows - 1 - y) * s, s);
            }
        }

        private static byte clip(int v) { return (byte) (v < 0 ? 0 : Math.min(v, 255)); }
        private static int six(int a, int b, int c, int d, int e, int f) { return a - 5 * b + 20 * c + 20 * d - 5 * e + f; }

        private void halves() {
            byte[] a = ref[0];
            int s = stride[0], rows = a.length / s;
            int[] v = new int[s];
            for (int y = 2; y < rows - 3; y++) {
                for (int x = 0, o = y * s; x < s; x++, o++) {
                    v[x] = six(a[o - 2 * s] & 255, a[o - s] & 255, a[o] & 255, a[o + s] & 255, a[o + 2 * s] & 255, a[o + 3 * s] & 255);
                    halfV[o] = clip(v[x] + 16 >> 5);
                }
                for (int x = 2, o = y * s + 2; x < s - 3; x++, o++) {
                    halfH[o] = clip(six(a[o - 2] & 255, a[o - 1] & 255, a[o] & 255, a[o + 1] & 255, a[o + 2] & 255, a[o + 3] & 255) + 16 >> 5);
                    halfHV[o] = clip(six(v[x - 2], v[x - 1], v[x], v[x + 1], v[x + 2], v[x + 3]) + 512 >> 10);
                }
            }
        }

        // ---- prediction

        private final byte[][] pred = {new byte[256], new byte[64], new byte[64]}, best = {new byte[256], new byte[64], new byte[64]};

        private boolean inRange(int x, int y, int vx, int vy) {
            int px = x * 16 + (vx >> 2), py = y * 16 + (vy >> 2);
            return px >= -24 && py >= -24 && px <= mw * 16 + 7 && py <= mh * 16 + 7;
        }

        /** Luma from the reference picture, moved by a vector in quarter pixels. */
        private void moveLuma(int x, int y, int vx, int vy, byte[] d) {
            int s = stride[0], o = origin[0] + (y * 16 + (vy >> 2)) * s + x * 16 + (vx >> 2), fx = vx & 3, fy = vy & 3;
            byte[] g = ref[0], a, b;
            int ao = o, bo = o;
            if (fx == 0 && fy == 0) { a = b = g; }
            else if (fy == 0) { a = halfH; b = fx == 2 ? halfH : g; if (fx == 3) bo++; }
            else if (fx == 0) { a = halfV; b = fy == 2 ? halfV : g; if (fy == 3) bo += s; }
            else if (fx == 2) { a = halfHV; b = fy == 2 ? halfHV : halfH; if (fy == 3) bo += s; }
            else if (fy == 2) { a = halfHV; b = halfV; if (fx == 3) bo++; }
            else { a = halfH; b = halfV; if (fy == 3) ao += s; if (fx == 3) bo++; }
            for (int i = 0, k = 0; i < 16; i++, ao += s, bo += s)
                if (a == b) { System.arraycopy(a, ao, d, k, 16); k += 16; }
                else for (int j = 0; j < 16; j++) d[k++] = (byte) ((a[ao + j] & 255) + (b[bo + j] & 255) + 1 >> 1);
        }

        private void moveChroma(int x, int y, int vx, int vy) {
            int s = stride[1], o = origin[1] + (y * 8 + (vy >> 3)) * s + x * 8 + (vx >> 3), fx = vx & 7, fy = vy & 7;
            for (int p = 1; p < 3; p++) {
                byte[] a = ref[p];
                for (int i = 0, k = 0; i < 8; i++)
                    for (int j = 0, q = o + i * s; j < 8; j++, q++)
                        pred[p][k++] = (byte) ((8 - fx) * (8 - fy) * (a[q] & 255) + fx * (8 - fy) * (a[q + 1] & 255)
                                + (8 - fx) * fy * (a[q + s] & 255) + fx * fy * (a[q + s + 1] & 255) + 32 >> 6);
            }
        }

        private int sad(int x, int y, byte[] d, int limit) {
            int sum = 0, o = origin[0] + y * 16 * stride[0] + x * 16;
            byte[] c = cur[0];
            for (int i = 0; i < 256 && sum < limit; i += 16, o += stride[0])
                for (int j = 0; j < 16; j++) sum += Math.abs((c[o + j] & 255) - (d[i + j] & 255));
            return sum;
        }

        private int px, py, sx, sy; // predicted vector, and the vector a skipped block would use

        private void predictVector(int x, int y) {
            int i = y * mw + x;
            int a = x > 0 ? i - 1 : -1, b = y > 0 ? i - mw : -1, c = y == 0 ? -1 : x + 1 < mw ? i - mw + 1 : x > 0 ? i - mw - 1 : -1;
            boolean ra = a >= 0 && inter[a], rb = b >= 0 && inter[b], rc = c >= 0 && inter[c];
            int ax = ra ? mx[a] : 0, ay = ra ? my[a] : 0, bx = rb ? mx[b] : 0, by = rb ? my[b] : 0, cx = rc ? mx[c] : 0, cy = rc ? my[c] : 0;
            if (b < 0 && c < 0 && a >= 0 || ra && !rb && !rc) { px = ax; py = ay; }
            else if (rb && !ra && !rc) { px = bx; py = by; }
            else if (rc && !ra && !rb) { px = cx; py = cy; }
            else {
                px = Math.max(Math.min(ax, bx), Math.min(Math.max(ax, bx), cx));
                py = Math.max(Math.min(ay, by), Math.min(Math.max(ay, by), cy));
            }
            boolean still = a < 0 || b < 0 || ra && ax == 0 && ay == 0 || rb && bx == 0 && by == 0;
            sx = still ? 0 : px;
            sy = still ? 0 : py;
        }

        private int bestX, bestY, bestCost;
        private final byte[] trial = new byte[256];

        private void tryVector(int x, int y, int vx, int vy) {
            if (!inRange(x, y, vx, vy) || Math.abs(vx) > 400 || Math.abs(vy) > 400) return;
            int cost = 4 * (BitWriter.seBits(vx - px) + BitWriter.seBits(vy - py));
            if (cost >= bestCost) return;
            moveLuma(x, y, vx, vy, trial);
            cost += sad(x, y, trial, bestCost - cost);
            if (cost < bestCost) { bestCost = cost; bestX = vx; bestY = vy; }
        }

        private void search(int x, int y) {
            int i = y * mw + x;
            bestCost = Integer.MAX_VALUE;
            tryVector(x, y, 0, 0);
            tryVector(x, y, px & ~3, py & ~3);
            for (int k : new int[]{x > 0 ? i - 1 : -1, y > 0 ? i - mw : -1, y > 0 && x + 1 < mw ? i - mw + 1 : -1})
                if (k >= 0) tryVector(x, y, mx[k] & ~3, my[k] & ~3);
            for (int k : new int[]{i, x + 1 < mw ? i + 1 : i, y + 1 < mh ? i + mw : i}) tryVector(x, y, oldX[k] & ~3, oldY[k] & ~3);
            for (int step : new int[]{16, 4, 2, 1})
                for (int n = 0; n < (step > 2 ? 24 : 1); n++) {
                    int cx = bestX, cy = bestY;
                    for (int d = 0; d < 9; d++)
                        if (d != 4 && (step < 4 || step == 16 || d % 2 == 1)) tryVector(x, y, cx + (d % 3 - 1) * step, cy + (d / 3 - 1) * step);
                    if (bestX == cx && bestY == cy) break;
                }
        }

        /** Predicts from the pixels above and to the left; returns the best of vertical (0), horizontal (1) and average (2). */
        private int intra(int x, int y) {
            byte[] r = rec[0];
            int s = stride[0], o = origin[0] + y * 16 * s + x * 16, mode = 2, sum = 0, n = 0;
            bestCost = Integer.MAX_VALUE;
            if (y > 0) { n++; for (int j = 0; j < 16; j++) sum += r[o - s + j] & 255; }
            if (x > 0) { n++; for (int j = 0; j < 16; j++) sum += r[o - 1 + j * s] & 255; }
            for (int m = 2; m >= 0; m--) {
                if (m == 0 && y == 0 || m == 1 && x == 0) continue;
                for (int i = 0; i < 16; i++)
                    if (m == 0) System.arraycopy(r, o - s, trial, 16 * i, 16);
                    else Arrays.fill(trial, 16 * i, 16 * i + 16, m == 1 ? r[o - 1 + i * s] : (byte) (n == 0 ? 128 : n == 1 ? sum + 8 >> 4 : sum + 16 >> 5));
                int cost = sad(x, y, trial, bestCost);
                if (cost < bestCost) { bestCost = cost; mode = m; System.arraycopy(trial, 0, best[0], 0, 256); }
            }
            return mode;
        }

        private void intraChroma(int x, int y) {
            int s = stride[1], o = origin[1] + y * 8 * s + x * 8;
            for (int p = 1; p < 3; p++)
                for (int b = 0; b < 4; b++) {
                    int bx = b & 1, by = b >> 1, top = 0, left = 0;
                    for (int j = 0; j < 4; j++) {
                        if (y > 0) top += rec[p][o - s + bx * 4 + j] & 255;
                        if (x > 0) left += rec[p][o - 1 + (by * 4 + j) * s] & 255;
                    }
                    int v;
                    if (x == 0 && y == 0) v = 128;
                    else if (x > 0 && y > 0 && bx == by) v = top + left + 4 >> 3;
                    else if (y > 0 && (x == 0 || bx == 1)) v = top + 2 >> 2;
                    else v = left + 2 >> 2;
                    for (int j = 0; j < 4; j++) Arrays.fill(pred[p], (by * 4 + j) * 8 + bx * 4, (by * 4 + j) * 8 + bx * 4 + 4, (byte) v);
                }
        }

        // ---- transform

        private final int[][][] co = {new int[16][16], new int[4][16], new int[4][16]}; // levels per block, in raster order
        private final int[][] dc = {new int[16], new int[4], new int[4]};
        private final int[] t = new int[16];

        private static int kind(int i) { int odd = (i & 1) + (i >> 2 & 1); return odd == 0 ? 0 : odd == 2 ? 1 : 2; }

        /** Transforms and rounds the difference between the picture and its prediction; true if anything is left. */
        private boolean quantize(int x, int y, int p, boolean intra) {
            int n = p == 0 ? 4 : 2, s = stride[p], o = origin[p] + (y * s + x) * n * 4, shift = 15 + QP / 6, round = (1 << shift) / (intra ? 3 : 6);
            boolean split = p > 0 || intra, any = false;
            int[] mf = MF[QP % 6];
            for (int b = 0; b < n * n; b++) {
                int bo = o + (b / n * s + b % n) * 4, po = (b / n * n * 4 + b % n) * 4;
                for (int i = 0; i < 4; i++) {
                    int q = bo + i * s, k = po + i * n * 4;
                    int d0 = (cur[p][q] & 255) - (pred[p][k] & 255), d1 = (cur[p][q + 1] & 255) - (pred[p][k + 1] & 255),
                            d2 = (cur[p][q + 2] & 255) - (pred[p][k + 2] & 255), d3 = (cur[p][q + 3] & 255) - (pred[p][k + 3] & 255);
                    forward(i * 4, 1, d0, d1, d2, d3);
                }
                for (int i = 0; i < 4; i++) forward(i, 4, t[i], t[i + 4], t[i + 8], t[i + 12]);
                int[] c = co[p][b];
                if (split) dc[p][b] = t[0];
                for (int i = split ? 1 : 0; i < 16; i++) {
                    int v = Math.abs(t[i]) * mf[kind(i)] + round >> shift;
                    c[i] = t[i] < 0 ? -v : v;
                    any |= v != 0;
                }
                if (split) c[0] = 0;
            }
            if (split) {
                hadamard(dc[p]);
                for (int i = 0; i < n * n; i++) {
                    int a = Math.abs(dc[p][i]);
                    if (p == 0) a = a + 1 >> 1;
                    int v = (int) ((long) a * mf[0] + 2L * round >> shift + 1);
                    dc[p][i] = dc[p][i] < 0 ? -v : v;
                    any |= v != 0;
                }
            }
            return any;
        }

        private void forward(int o, int s, int a, int b, int c, int d) {
            int s03 = a + d, s12 = b + c, d03 = a - d, d12 = b - c;
            t[o] = s03 + s12;
            t[o + s] = 2 * d03 + d12;
            t[o + 2 * s] = s03 - s12;
            t[o + 3 * s] = d03 - 2 * d12;
        }

        private static void hadamard(int[] d) {
            if (d.length == 4) {
                int a = d[0] + d[1], b = d[0] - d[1], c = d[2] + d[3], e = d[2] - d[3];
                d[0] = a + c;
                d[1] = b + e;
                d[2] = a - c;
                d[3] = b - e;
                return;
            }
            for (int pass = 0; pass < 2; pass++)
                for (int i = 0; i < 4; i++) {
                    int o = pass == 0 ? 4 * i : i, s = pass == 0 ? 1 : 4;
                    int a = d[o] + d[o + 3 * s], b = d[o + s] + d[o + 2 * s], c = d[o] - d[o + 3 * s], e = d[o + s] - d[o + 2 * s];
                    d[o] = a + b;
                    d[o + s] = c + e;
                    d[o + 2 * s] = a - b;
                    d[o + 3 * s] = c - e;
                }
        }

        /** Rebuilds the pixels exactly as a decoder will. */
        private void rebuild(int x, int y, int p, boolean intra, boolean coded, boolean codedAc) {
            int n = p == 0 ? 4 : 2, s = stride[p], o = origin[p] + (y * s + x) * n * 4;
            boolean split = p > 0 || intra;
            int[] sc = SCALE[QP % 6], d = split ? dc[p].clone() : null;
            if (split && coded) hadamard(d);
            for (int b = 0; b < n * n; b++) {
                int bo = o + (b / n * s + b % n) * 4, po = (b / n * n * 4 + b % n) * 4;
                boolean any = false;
                Arrays.fill(t, 0);
                if (coded) {
                    if (codedAc) for (int i = 0; i < 16; i++) { t[i] = co[p][b][i] * sc[kind(i)] << QP / 6; any |= t[i] != 0; }
                    if (split) {
                        t[0] = p == 0 ? d[b] * sc[0] * 16 + (1 << 5 - QP / 6) >> 6 - QP / 6 : (d[b] * sc[0] * 16 << QP / 6) >> 5;
                        any |= t[0] != 0;
                    }
                }
                if (any) {
                    for (int i = 0; i < 4; i++) inverse(4 * i, 1);
                    for (int i = 0; i < 4; i++) inverse(i, 4);
                }
                for (int i = 0; i < 16; i++) {
                    int v = pred[p][po + (i >> 2) * n * 4 + (i & 3)] & 255;
                    rec[p][bo + (i >> 2) * s + (i & 3)] = any ? clip(v + (t[i] + 32 >> 6)) : (byte) v;
                }
            }
        }

        private void inverse(int o, int s) {
            int a = t[o] + t[o + 2 * s], b = t[o] - t[o + 2 * s], c = (t[o + s] >> 1) - t[o + 3 * s], d = t[o + s] + (t[o + 3 * s] >> 1);
            t[o] = a + d;
            t[o + s] = b + c;
            t[o + 2 * s] = b - c;
            t[o + 3 * s] = a - d;
        }

        // ---- one 16x16 block

        private void block(int x, int y, boolean key) {
            int i = y * mw + x, mode = 2;
            boolean intra = key, luma, chroma;
            if (!key) {
                predictVector(x, y);
                if (inRange(x, y, sx, sy)) { // cheapest first: is copying good enough?
                    moveLuma(x, y, sx, sy, pred[0]);
                    if (sad(x, y, pred[0], 1024) < 1024) {
                        moveChroma(x, y, sx, sy);
                        if (!quantize(x, y, 0, false) && !(quantize(x, y, 1, false) | quantize(x, y, 2, false))) { skip(x, y); return; }
                    }
                }
                search(x, y);
                int cost = bestCost;
                if (cost > 1500) {
                    mode = intra(x, y);
                    intra = bestCost + 300 < cost;
                }
            } else mode = intra(x, y);
            if (intra) {
                System.arraycopy(best[0], 0, pred[0], 0, 256);
                intraChroma(x, y);
                bestX = bestY = 0;
            } else {
                moveLuma(x, y, bestX, bestY, pred[0]);
                moveChroma(x, y, bestX, bestY);
            }
            luma = quantize(x, y, 0, intra);
            chroma = quantize(x, y, 1, intra) | quantize(x, y, 2, intra);
            if (!intra && !luma && !chroma && bestX == sx && bestY == sy) { skip(x, y); return; }

            int cbp = 0;
            for (int b = 0; b < 16; b++) if (some(co[0][b])) cbp |= intra ? 15 : 1 << (b >> 3) * 2 + (b >> 1 & 1);
            boolean ac = false;
            for (int b = 0; b < 8; b++) ac |= some(co[1 + (b >> 2)][b & 3]);
            cbp |= ac ? 32 : chroma ? 16 : 0;
            if (!key) { out.ue(skipRun); skipRun = 0; }
            if (intra) {
                out.ue((key ? 0 : 5) + 1 + mode + 4 * (cbp >> 4) + ((cbp & 15) != 0 ? 12 : 0));
                out.ue(0);
                out.se(0);
            } else {
                out.ue(0);
                out.se(bestX - px);
                out.se(bestY - py);
                out.ue(CBP[cbp]);
                if (cbp != 0) out.se(0);
            }
            mx[i] = bestX;
            my[i] = bestY;
            inter[i] = !intra;
            clearCounts(x, y);
            if (intra) residual(dc[0], 0, 16, near(0, x * 4, y * 4));
            for (int k = 0; k < 16; k++) {
                int bx = (k & 1) + (k >> 2 & 1) * 2, by = (k >> 1 & 1) + (k >> 3) * 2;
                if ((cbp >> (k >> 2) & 1) != 0)
                    nz[0][(y * 4 + by) * mw * 4 + x * 4 + bx] = residual(co[0][by * 4 + bx], intra ? 1 : 0, 16, near(0, x * 4 + bx, y * 4 + by));
            }
            if (cbp >> 4 != 0) for (int p = 1; p < 3; p++) residual(dc[p], 0, 4, -1);
            if (cbp >> 4 == 2)
                for (int p = 1; p < 3; p++)
                    for (int b = 0; b < 4; b++) {
                        int bx = x * 2 + (b & 1), by = y * 2 + (b >> 1);
                        nz[p][by * mw * 2 + bx] = residual(co[p][b], 1, 16, near(p, bx, by));
                    }
            rebuild(x, y, 0, intra, true, true);
            for (int p = 1; p < 3; p++) rebuild(x, y, p, intra, chroma, ac);
        }

        private void skip(int x, int y) {
            int i = y * mw + x;
            skipRun++;
            mx[i] = sx;
            my[i] = sy;
            inter[i] = true;
            clearCounts(x, y);
            moveLuma(x, y, sx, sy, pred[0]);
            moveChroma(x, y, sx, sy);
            for (int p = 0; p < 3; p++) rebuild(x, y, p, false, false, false);
        }

        private static boolean some(int[] c) { for (int v : c) if (v != 0) return true; return false; }

        private void clearCounts(int x, int y) {
            for (int p = 0; p < 3; p++) {
                int n = p == 0 ? 4 : 2;
                for (int r = 0; r < n; r++) Arrays.fill(nz[p], (y * n + r) * mw * n + x * n, (y * n + r) * mw * n + x * n + n, 0);
            }
        }

        private int near(int p, int bx, int by) {
            int s = mw * (p == 0 ? 4 : 2), a = bx > 0 ? nz[p][by * s + bx - 1] : -1, b = by > 0 ? nz[p][(by - 1) * s + bx] : -1;
            return a >= 0 && b >= 0 ? a + b + 1 >> 1 : Math.max(0, Math.max(a, b));
        }

        private final int[] level = new int[16], run = new int[16];

        /** Writes one block of levels (CAVLC) and returns how many were not zero. near is -1 for chroma averages. */
        private int residual(int[] c, int from, int to, int near) {
            int total = 0, ones = 0, zeros = 0, gap = 0;
            boolean dc4 = near < 0;
            for (int i = to - 1; i >= from; i--) { // last to first
                int v = c[dc4 ? i : ZIGZAG[i]];
                if (v == 0) { if (total > 0) { gap++; zeros++; } continue; }
                if (total > 0) run[total - 1] = gap;
                gap = 0;
                level[total++] = v;
            }
            if (total > 0) run[total - 1] = gap;
            while (ones < 3 && ones < total && Math.abs(level[ones]) == 1) ones++;
            int k = 4 * total + ones, table = dc4 ? 3 : near < 2 ? 0 : near < 4 ? 1 : 2;
            if (near >= 8) out.u(6, total == 0 ? 3 : 4 * (total - 1) + ones);
            else out.u(TOKEN_LEN[table][k], TOKEN[table][k]);
            if (total == 0) return 0;
            for (int i = 0; i < ones; i++) out.u(1, level[i] < 0 ? 1 : 0);
            for (int i = ones, sl = total > 10 && ones < 3 ? 1 : 0; i < total; i++) {
                int a = Math.abs(level[i]), code = level[i] > 0 ? 2 * a - 2 : 2 * a - 1;
                if (i == ones && ones < 3) code -= 2;
                if (sl == 0 && code >= 14 && code < 30) { out.u(15, 1); out.u(4, code - 14); }
                else if (code < (sl == 0 ? 14 : 15 << sl)) { out.u((code >> sl) + 1, 1); out.u(sl, code); }
                else { out.u(16, 1); out.u(12, code - (sl == 0 ? 30 : 15 << sl)); }
                if (sl == 0) sl = 1;
                if (a > 3 << sl - 1 && sl < 6) sl++;
            }
            if (total < to - from) {
                if (dc4) out.u(ZEROS_DC_LEN[total - 1][zeros], ZEROS_DC[total - 1][zeros]);
                else out.u(ZEROS_LEN[total - 1][zeros], ZEROS[total - 1][zeros]);
            }
            for (int i = 0; i < total - 1 && zeros > 0; i++) {
                int t = Math.min(zeros, 7) - 1;
                out.u(RUN_LEN[t][run[i]], RUN[t][run[i]]);
                zeros -= run[i];
            }
            return total;
        }
    }

    // ------------------------------------------------------------------ simulated cars

    /**
     * Turns each car picture into a clip of that car driving towards the camera, with text drawn on it as a
     * number plate. The clips are ordinary MP4 files, so the server replays them like recordings.
     */
    static class Simulator {
        static final String DEFAULT_TEXT = "ABC1234";

        Path pictures, out;                 // out is null for a temporary folder, deleted at the end
        int width = 1920, height = 1080, fps = 25;
        boolean move = true, grow = true;   // drive from top to bottom; get bigger on the way
        double seconds = 6;                 // time each car is in view
        double startSize = 16, endSize = 65; // car picture width, in % of the video width
        String textFrom = "default", text = "", style = "white";
        int plateUp = -1;                   // pixels of the original picture below the plate; -1 = 6% of its height
        double plateWidth = 28;             // in % of the picture width

        void check() {
            if (width < 320 || height < 240 || width > 3840 || height > 2160 || width % 2 + height % 2 > 0)
                throw new IllegalArgumentException("-resolution must be even numbers from 320x240 to 3840x2160");
            if (fps < 1 || fps > 60) throw new IllegalArgumentException("-fps must be from 1 to 60");
            if (!(seconds >= 0.5 && seconds <= 600)) throw new IllegalArgumentException("-seconds must be from 0.5 to 600");
            if (!(startSize >= 2 && startSize <= endSize && endSize <= 100))
                throw new IllegalArgumentException("sizes must be from 2 to 100, with -start-size no bigger than -end-size");
            if (!(plateWidth >= 5 && plateWidth <= 100)) throw new IllegalArgumentException("-plate-width must be from 5 to 100");
            if (!List.of("default", "input", "filename", "none").contains(textFrom))
                throw new IllegalArgumentException("-text-from must be default, input, filename or none");
            if (textFrom.equals("input") && text.isBlank()) throw new IllegalArgumentException("type the plate text to use (-text \"...\")");
            if (!List.of("white", "black", "yellow").contains(style)) throw new IllegalArgumentException("-plate-style must be white, black or yellow");
        }

        String textFor(Path p) {
            switch (textFrom) {
                case "input": return text.strip();
                case "filename": return p.getFileName().toString().replaceFirst("\\.[^.]*$", "").strip();
                case "none": return "";
                default: return DEFAULT_TEXT;
            }
        }

        /** Makes the clips and returns their folder. */
        private Path render(Stop stop) throws IOException, InterruptedException {
            check();
            if (!Files.exists(pictures)) throw new Fatal("cannot find " + pictures);
            List<Path> files = List.of(pictures);
            if (Files.isDirectory(pictures))
                try (Stream<Path> s = Files.list(pictures)) {
                    files = s.filter(p -> p.toString().toLowerCase(Locale.ROOT).matches(".*\\.(jpe?g|png|bmp|gif)")).filter(Files::isRegularFile)
                            .sorted(Comparator.comparing(p -> p.getFileName().toString())).collect(Collectors.toList());
                }
            if (files.isEmpty()) throw new Fatal("no .jpg, .png, .bmp or .gif pictures in " + pictures);
            Path dir;
            if (out == null) dir = temp = Files.createTempDirectory("rtsp-replayer-");
            else {
                dir = Files.createDirectories(out);
                try (Stream<Path> s = Files.list(dir)) {
                    if (s.findAny().isPresent()) throw new Fatal("the -out folder must be new or empty: " + dir);
                }
            }
            log("Making %d simulated car clip%s, %dx%d at %d frames a second...", files.size(), files.size() == 1 ? "" : "s", width, height, fps);
            ExecutorService pool = Executors.newFixedThreadPool(Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors() - 1)));
            try {
                Set<String> used = new HashSet<>();
                List<Future<Boolean>> jobs = new ArrayList<>();
                int[] done = {0};
                int count = files.size();
                for (Path p : files) {
                    String base = slug(p), name = base;
                    for (int i = 2; !used.add(name.toLowerCase(Locale.ROOT)); i++) name = base + "_" + i;
                    Path target = dir.resolve(name + ".mp4");
                    jobs.add(pool.submit(() -> {
                        if (stop.stopped()) return false;
                        String plate = textFor(p);
                        try { clip(p, plate, target, stop); }
                        catch (Fatal e) { log("Skipping %s: %s", p.getFileName(), e.getMessage()); return false; }
                        synchronized (done) {
                            if (!stop.stopped()) log("  %d of %d ready: %s, %s", ++done[0], count, p.getFileName(), plate.isEmpty() ? "no plate text" : "plate \"" + plate + "\"");
                        }
                        return true;
                    }));
                }
                boolean any = false;
                for (Future<Boolean> j : jobs)
                    try { any |= j.get(); }
                    catch (ExecutionException e) {
                        if (e.getCause() instanceof OutOfMemoryError) throw new Fatal("not enough memory; try a smaller -resolution");
                        throw new Fatal("cannot make the clips: " + e.getCause());
                    }
                if (!any && !stop.stopped()) throw new Fatal("none of the pictures could be used");
            } finally { pool.shutdownNow(); }
            return dir;
        }

        private Path temp;

        void serve(boolean lan, int port, String alias, Stop stop) throws IOException, InterruptedException {
            try {
                Path dir = render(stop);
                if (!stop.stopped()) new Server(dir, lan, port, alias, stop).serve();
            } finally {
                if (temp != null)
                    for (int i = 0; i < 20 && !delete(temp); i++) Thread.sleep(100); // viewers may still be closing the files
            }
        }

        private static boolean delete(Path dir) {
            try (Stream<Path> s = Files.list(dir)) {
                for (Path p : s.collect(Collectors.toList())) Files.deleteIfExists(p);
                Files.deleteIfExists(dir);
                return true;
            } catch (IOException e) { return false; }
        }

        private void clip(Path p, String plate, Path target, Stop stop) throws IOException {
            java.awt.image.BufferedImage car = picture(p);
            double tall = car.getHeight() / (double) car.getWidth();
            double w1 = Math.min(width * endSize / 100, 0.95 * height / tall), w0 = grow ? w1 * startSize / endSize : w1;
            List<java.awt.image.BufferedImage> sizes = sizes(car, plate, (int) Math.ceil(w1));
            var frame = new java.awt.image.BufferedImage(width, height, java.awt.image.BufferedImage.TYPE_INT_RGB);
            int[] pixels = ((java.awt.image.DataBufferInt) frame.getRaster().getDataBuffer()).getData();
            int[] road = road();
            Encoder enc = new Encoder(width, height, fps);
            Params params = new Params(Codec.H264);
            params.put(enc.sps);
            params.put(enc.pps);
            int gap = Math.max(1, (int) Math.round(0.5 * fps)), n = Math.max(2, (int) Math.round(seconds * fps)); // empty road between cars
            Mp4Writer mp4 = new Mp4Writer(target, params);
            try {
                for (int i = 0; i < n + 2 * gap && !stop.stopped(); i++) {
                    System.arraycopy(road, 0, pixels, 0, pixels.length);
                    if (i >= gap && i < gap + n) {
                        // At a steady speed, apparent size is 1/distance, so the car seems to speed up as it gets closer.
                        double t = (i - gap) / (n - 1.0), r = w1 / w0, u = t / (r - (r - 1) * t);
                        double w = w0 + (w1 - w0) * u, h = w * tall;
                        double top = move ? -w0 * tall + (height + w0 * tall) * u : (height - h) / 2;
                        draw(frame, sizes, w, (width - w) / 2, top);
                    }
                    boolean key = i % (2 * fps) == 0;
                    byte[] nal = enc.encode(pixels, key);
                    mp4.write(join(u32(nal.length), nal), (long) i * CLOCK / fps, key);
                }
            } finally { mp4.close(); }
        }

        /** A plain grey road that is lighter towards the bottom, with a line on each side. */
        private int[] road() {
            var im = new java.awt.image.BufferedImage(width, height, java.awt.image.BufferedImage.TYPE_INT_RGB);
            var g = im.createGraphics();
            g.setPaint(new java.awt.GradientPaint(0, 0, new java.awt.Color(74, 76, 78), 0, height, new java.awt.Color(104, 105, 106)));
            g.fillRect(0, 0, width, height);
            g.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON);
            g.setColor(new java.awt.Color(170, 170, 165));
            for (int side = -1; side <= 1; side += 2) {
                double c = width / 2.0, a = c + side * width * 0.16, b = c + side * width * 0.46, l = width * 0.004;
                var line = new java.awt.geom.Path2D.Double();
                line.moveTo(a - l / 2, 0);
                line.lineTo(a + l / 2, 0);
                line.lineTo(b + l, height);
                line.lineTo(b - l, height);
                g.fill(line);
            }
            g.dispose();
            return ((java.awt.image.DataBufferInt) im.getRaster().getDataBuffer()).getData();
        }

        private static java.awt.Graphics2D smooth(java.awt.image.BufferedImage im) {
            var g = im.createGraphics();
            g.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.setRenderingHint(java.awt.RenderingHints.KEY_RENDERING, java.awt.RenderingHints.VALUE_RENDER_QUALITY);
            g.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(java.awt.RenderingHints.KEY_FRACTIONALMETRICS, java.awt.RenderingHints.VALUE_FRACTIONALMETRICS_ON);
            return g;
        }

        private static java.awt.image.BufferedImage scale(java.awt.image.BufferedImage im, int w, int h) {
            var out = new java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_ARGB_PRE);
            var g = smooth(out);
            g.drawImage(im, 0, 0, w, h, null);
            g.dispose();
            return out;
        }

        /** The car with its plate at the largest size needed, then at half that size, and so on, for clean shrinking. */
        private List<java.awt.image.BufferedImage> sizes(java.awt.image.BufferedImage car, String plate, int w) {
            int ow = car.getWidth(), oh = car.getHeight();
            while (car.getWidth() >= 2 * w && car.getHeight() > 1) car = scale(car, car.getWidth() / 2, Math.max(1, car.getHeight() / 2));
            car = scale(car, w, Math.max(1, (int) Math.round(w * (double) oh / ow)));
            if (!plate.isEmpty()) plate(car, plate, w / (double) ow, oh);
            List<java.awt.image.BufferedImage> out = new ArrayList<>(List.of(car));
            while (car.getWidth() > 16 && car.getHeight() > 16) out.add(car = scale(car, car.getWidth() / 2, car.getHeight() / 2));
            return out;
        }

        private void draw(java.awt.image.BufferedImage frame, List<java.awt.image.BufferedImage> sizes, double w, double x, double y) {
            int i = 0;
            while (i + 1 < sizes.size() && sizes.get(i + 1).getWidth() >= w) i++;
            var im = sizes.get(i);
            var at = java.awt.geom.AffineTransform.getTranslateInstance(x, y);
            double k = w / im.getWidth();
            at.scale(k, k);
            var g = smooth(frame);
            g.drawImage(im, at, null);
            g.dispose();
        }

        /** Draws the text as a number plate at the bottom middle. k is the size of im compared with the original picture. */
        private void plate(java.awt.image.BufferedImage im, String s, double k, int originalHeight) {
            int w = im.getWidth(), h = im.getHeight();
            double pw = w * plateWidth / 100, ph = pw * 110 / 520;
            var g = smooth(im);
            var font = new java.awt.Font(java.awt.Font.SANS_SERIF, java.awt.Font.BOLD, 100);
            var frc = new java.awt.font.FontRenderContext(null, true, true);
            double cap = font.createGlyphVector(frc, "H").getVisualBounds().getHeight();
            var text = new java.awt.font.TextLayout(s, font, frc);
            var box = text.getBounds();
            double size = ph * 0.68 / cap, tw = box.getWidth() * size;
            pw = Math.min(Math.max(pw, tw + ph * 0.5), w * 0.96); // long text makes the plate wider, then narrows the letters
            double squeeze = Math.min(1, (pw - ph * 0.4) / tw);
            double up = plateUp >= 0 ? plateUp * k : originalHeight * 0.06 * k;
            double x = (w - pw) / 2, y = Math.max(0, h - up - ph);
            boolean dark = style.equals("black");
            var ink = dark ? new java.awt.Color(245, 245, 245) : new java.awt.Color(15, 15, 15);
            g.setColor(dark ? new java.awt.Color(18, 18, 18) : style.equals("yellow") ? new java.awt.Color(250, 200, 20) : new java.awt.Color(245, 245, 245));
            g.fill(new java.awt.geom.RoundRectangle2D.Double(x, y, pw, ph, ph * 0.16, ph * 0.16));
            g.setColor(ink);
            g.setStroke(new java.awt.BasicStroke((float) (ph * 0.03)));
            double in = ph * 0.05;
            g.draw(new java.awt.geom.RoundRectangle2D.Double(x + in, y + in, pw - 2 * in, ph - 2 * in, ph * 0.12, ph * 0.12));
            g.translate(x + pw / 2 - (box.getX() + box.getWidth() / 2) * size * squeeze, y + ph / 2 + cap * size / 2);
            g.scale(size * squeeze, size);
            text.draw(g, 0, 0);
            g.dispose();
        }

        /** Reads a picture and turns it upright: phones often store photos sideways with a rotation note. */
        private static java.awt.image.BufferedImage picture(Path p) throws IOException {
            byte[] data;
            java.awt.image.BufferedImage im;
            try {
                data = Files.readAllBytes(p);
                im = javax.imageio.ImageIO.read(new ByteArrayInputStream(data));
            } catch (IOException | RuntimeException e) { throw new Fatal("cannot read this picture (" + e.getMessage() + ")"); }
            if (im == null) throw new Fatal("not a picture this program can read");
            int o = orientation(data), w = im.getWidth(), h = im.getHeight();
            if (o < 2 || o > 8) return im;
            var at = new java.awt.geom.AffineTransform[]{null, null,
                    new java.awt.geom.AffineTransform(-1, 0, 0, 1, w, 0), new java.awt.geom.AffineTransform(-1, 0, 0, -1, w, h),
                    new java.awt.geom.AffineTransform(1, 0, 0, -1, 0, h), new java.awt.geom.AffineTransform(0, 1, 1, 0, 0, 0),
                    new java.awt.geom.AffineTransform(0, 1, -1, 0, h, 0), new java.awt.geom.AffineTransform(0, -1, -1, 0, h, w),
                    new java.awt.geom.AffineTransform(0, -1, 1, 0, 0, w)}[o];
            var out = new java.awt.image.BufferedImage(o > 4 ? h : w, o > 4 ? w : h, java.awt.image.BufferedImage.TYPE_INT_ARGB);
            var g = out.createGraphics();
            g.drawImage(im, at, null);
            g.dispose();
            return out;
        }

        private static int orientation(byte[] d) {
            try {
                ByteBuffer b = ByteBuffer.wrap(d);
                if (b.getShort(0) != (short) 0xffd8) return 1;
                for (int i = 2; (b.get(i) & 255) == 0xff && (b.get(i + 1) & 255) != 0xda; i += 2 + (b.getShort(i + 2) & 0xffff)) {
                    if ((b.get(i + 1) & 255) != 0xe1 || b.getInt(i + 4) != 0x45786966) continue; // "Exif"
                    int tiff = i + 10;
                    b.order(b.get(tiff) == 'I' ? java.nio.ByteOrder.LITTLE_ENDIAN : java.nio.ByteOrder.BIG_ENDIAN);
                    int dir = tiff + b.getInt(tiff + 4);
                    for (int k = b.getShort(dir) & 0xffff, e = dir + 2; k > 0; k--, e += 12)
                        if (b.getShort(e) == 0x112) return b.getShort(e + 8);
                    return 1;
                }
            } catch (IndexOutOfBoundsException ignored) { /* no usable note */ }
            return 1;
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
            var pictures = new javax.swing.JTextField(Path.of("cars").toAbsolutePath().toString(), 40);
            var pick = new javax.swing.JButton("Browse...");
            pick.addActionListener(e -> {
                var fc = new javax.swing.JFileChooser(pictures.getText());
                fc.setFileSelectionMode(javax.swing.JFileChooser.FILES_AND_DIRECTORIES);
                if (fc.showOpenDialog(frame) == javax.swing.JFileChooser.APPROVE_OPTION) pictures.setText(fc.getSelectedFile().getPath());
            });
            var move = new javax.swing.JCheckBox("Move from top to bottom", true);
            var grow = new javax.swing.JCheckBox("Grow from small to big", true);
            var motion = new javax.swing.JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 0, 0));
            motion.add(move);
            motion.add(grow);
            var from = new javax.swing.JComboBox<>(new String[]{"Default (" + Simulator.DEFAULT_TEXT + ")", "The text below, on every picture", "Each picture's file name", "No plate"});
            var text = new javax.swing.JTextField(40);
            text.setEnabled(false);
            from.addActionListener(e -> text.setEnabled(from.getSelectedIndex() == 1));
            var up = new javax.swing.JTextField(5);
            var secs = new javax.swing.JTextField("6", 5);
            var sim = new javax.swing.JButton("Simulate");
            sim.addActionListener(e -> {
                Simulator m = new Simulator();
                m.pictures = Path.of(pictures.getText().strip());
                m.move = move.isSelected();
                m.grow = grow.isSelected();
                m.textFrom = List.of("default", "input", "filename", "none").get(from.getSelectedIndex());
                m.text = text.getText();
                boolean open = lan.isSelected();
                String at = address.getText(), offset = up.getText().strip();
                toggle(sim, "Simulate", s -> {
                    m.seconds = amount(secs, "seconds");
                    if (!offset.isEmpty() && !offset.matches("[0-9]{1,6}")) throw new Fatal("the plate offset must be a whole number of pixels, or blank");
                    if (!offset.isEmpty()) m.plateUp = Integer.parseInt(offset);
                    m.serve(open, 8554, at, s);
                });
            });
            var top = new javax.swing.JPanel(new java.awt.GridBagLayout());
            var g = new java.awt.GridBagConstraints();
            g.insets = new java.awt.Insets(4, 4, 4, 4);
            g.fill = java.awt.GridBagConstraints.HORIZONTAL;
            Object[][] rows = {{"Camera address", url, null, rec}, {"Minutes (blank = until stopped)", minutes, null, null},
                    {"New file at this many MB (blank = no limit)", maxFile, null, null},
                    {"Delete oldest beyond this many GB (blank = keep all)", keep, null, null},
                    {"Folder or file to replay", folder, browse, play},
                    {"Folder of car pictures to simulate", pictures, pick, sim}, {"Car motion", motion, null, null},
                    {"Seconds per car", secs, null, null}, {"Plate text", from, null, null}, {"", text, null, null},
                    {"Plate offset from picture bottom, in pixels (blank = auto)", up, null, null},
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
            "      -lan            let other computers connect (default: this PC only)",
            "  java -jar rtsp-replayer.jar simulate [options] PICTURES",
            "                      stream a folder of car pictures as cars driving towards the camera",
            "      -move on|off    drive from the top to the bottom of the view (default: on)",
            "      -grow on|off    get bigger on the way (default: on)",
            "      -start-size 16  width of the picture at the start, in % of the view",
            "      -end-size 65    width at the end, and throughout with -grow off",
            "      -seconds 6      time each car takes",
            "      -text-from W    plate text: default (" + Simulator.DEFAULT_TEXT + "), input, filename or none",
            "      -text \"SGX 12\"  use this text on every picture (same as -text-from input)",
            "      -plate-up 40    pixels from the bottom of the picture up to the plate (default: 6% of its height)",
            "      -plate-width 28 plate width, in % of the picture width",
            "      -plate-style S  white, black or yellow (default: white)",
            "      -resolution 1920x1080   -fps 25",
            "      -out DIR        keep the clips as MP4 files in this new folder",
            "      -port, -path and -lan work as for serve");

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

    static boolean onOff(Map<String, String> opt, String k) {
        String v = opt.get(k).toLowerCase(Locale.ROOT);
        if (!v.equals("on") && !v.equals("off")) throw new IllegalArgumentException("-" + k + " must be on or off");
        return v.equals("on");
    }
    static double amount(Map<String, String> opt, String k) {
        if (!opt.get(k).matches("[0-9]{1,6}([.][0-9]+)?")) throw new IllegalArgumentException("-" + k + " must be a number");
        return Double.parseDouble(opt.get(k));
    }
    static int whole(Map<String, String> opt, String k) {
        if (!opt.get(k).matches("[0-9]{1,6}")) throw new IllegalArgumentException("-" + k + " must be a whole number");
        return Integer.parseInt(opt.get(k));
    }

    static void command(String[] args, Stop stop) throws IOException, InterruptedException {
        Map<String, String> opt = new HashMap<>(Map.of("out", "recordings", "segment", "10m", "for", "0", "port", "8554", "path", "all", "max-file", "0", "keep", "0"));
        boolean simulate = args[0].equals("simulate");
        if (simulate)
            opt = new HashMap<>(Map.ofEntries(Map.entry("port", "8554"), Map.entry("path", "all"), Map.entry("out", ""), Map.entry("move", "on"),
                    Map.entry("grow", "on"), Map.entry("start-size", "16"), Map.entry("end-size", "65"), Map.entry("seconds", "6"),
                    Map.entry("text-from", ""), Map.entry("text", ""), Map.entry("plate-up", ""), Map.entry("plate-width", "28"),
                    Map.entry("plate-style", "white"), Map.entry("resolution", "1920x1080"), Map.entry("fps", "25")));
        Set<String> given = new HashSet<>();
        List<String> pos = new ArrayList<>();
        for (int i = 1; i < args.length; i++) {
            String k = args[i].replaceFirst("^--?", "");
            if (args[i].equals(k)) pos.add(k);
            else if (k.equals("lan")) opt.put(k, "");
            else if (opt.containsKey(k) && i + 1 < args.length) { opt.put(k, args[++i]); given.add(k); }
            else throw new IllegalArgumentException();
        }
        if (pos.size() != 1) throw new IllegalArgumentException();
        if (simulate) {
            Simulator m = new Simulator();
            m.pictures = Path.of(pos.get(0));
            if (!opt.get("out").isEmpty()) m.out = Path.of(opt.get("out"));
            m.move = onOff(opt, "move");
            m.grow = onOff(opt, "grow");
            m.startSize = amount(opt, "start-size");
            m.endSize = amount(opt, "end-size");
            m.seconds = amount(opt, "seconds");
            m.plateWidth = amount(opt, "plate-width");
            if (!opt.get("plate-up").isEmpty()) m.plateUp = whole(opt, "plate-up");
            m.fps = whole(opt, "fps");
            m.style = opt.get("plate-style").toLowerCase(Locale.ROOT);
            m.text = opt.get("text");
            m.textFrom = !opt.get("text-from").isEmpty() ? opt.get("text-from").toLowerCase(Locale.ROOT) : given.contains("text") ? "input" : "default";
            if (given.contains("text") && !m.textFrom.equals("input")) throw new IllegalArgumentException("-text only works with -text-from input");
            String[] r = opt.get("resolution").toLowerCase(Locale.ROOT).split("x");
            if (r.length != 2 || !r[0].matches("\\d{1,5}") || !r[1].matches("\\d{1,5}")) throw new IllegalArgumentException("-resolution must look like 1920x1080");
            m.width = Integer.parseInt(r[0]);
            m.height = Integer.parseInt(r[1]);
            m.check();
            m.serve(opt.containsKey("lan"), whole(opt, "port"), opt.get("path"), stop);
            return;
        }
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
        catch (IllegalArgumentException e) {
            boolean plain = args.length > 0 && args[0].equals("simulate") && e.getMessage() != null;
            error = plain ? "Error: " + e.getMessage() : USAGE;
            exit = 2;
        }
        catch (IOException e) { error = "Error: " + e.getMessage(); exit = 1; }
        for (int i = 0; i < 50 && !LOGS.isEmpty(); i++) Thread.sleep(10);
        Thread.sleep(30);
        if (error != null) System.err.println(error);
        done.countDown();
        System.exit(exit);
    }
}
