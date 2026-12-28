package port.launcher;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/** Unpacks one Zstandard frame (RFC 8878) whose size is known, as Steam packs some pieces of a depot. Without dictionaries,
 *  which Steam does not use here, and without the frame's own checksum: a piece has a SHA-1 that is compared afterwards. */
final class Zstandard {
    private static final int MAX_BLOCK = 128 << 10, PAD = 8, MAX_HUFFMAN_BITS = 11;
    private static final int[] LITERALS_BASE = {0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 18, 20, 22, 24, 28, 32, 40, 48, 64,
        128, 256, 512, 1024, 2048, 4096, 8192, 16384, 32768, 65536};
    private static final int[] LITERALS_BITS = {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 3, 3, 4, 6, 7, 8, 9, 10,
        11, 12, 13, 14, 15, 16};
    private static final int[] MATCH_BASE = {3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28,
        29, 30, 31, 32, 33, 34, 35, 37, 39, 41, 43, 47, 51, 59, 67, 83, 99, 131, 259, 515, 1027, 2051, 4099, 8195, 16387, 32771, 65539};
    private static final int[] MATCH_BITS = {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
        1, 1, 1, 1, 2, 2, 3, 3, 4, 4, 5, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16};
    /* The tables that a block may use without describing them. */
    private static final Table LITERALS = new Table(6, new int[] {4, 3, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 1, 1, 1, 2, 2, 2, 2, 2, 2, 2, 2, 2,
        3, 2, 1, 1, 1, 1, 1, -1, -1, -1, -1});
    private static final Table OFFSETS = new Table(5, new int[] {1, 1, 1, 1, 1, 1, 2, 2, 2, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, -1,
        -1, -1, -1, -1});
    private static final Table MATCHES = new Table(6, new int[] {1, 4, 3, 2, 2, 2, 2, 2, 2, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
        1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, -1, -1, -1, -1, -1, -1, -1});

    /** The states of an FSE decoder: what each stands for, and how the next one follows from it. */
    private static final class Table {
        final int log;
        final byte[] symbol, bits;
        final int[] base;

        /** One symbol for every state. */
        Table(int only) {
            log = 0;
            symbol = new byte[] {(byte) only};
            bits = new byte[1];
            base = new int[1];
        }

        /** shares: of each symbol among the states; -1 is the rarest, with a state at the end. */
        Table(int log, int[] shares) {
            this.log = log;
            int size = 1 << log, end = size, at = 0, step = (size >> 1) + (size >> 3) + 3;
            symbol = new byte[size];
            bits = new byte[size];
            base = new int[size];
            int[] next = new int[shares.length];
            for (int s = 0; s < shares.length; ++s) if (shares[s] < 0) { symbol[--end] = (byte) s; next[s] = 1; }
            for (int s = 0; s < shares.length; ++s) {
                if (shares[s] <= 0) continue;
                next[s] = shares[s];
                for (int i = 0; i < shares[s]; ++i) {
                    symbol[at] = (byte) s;
                    do at = at + step & size - 1; while (at >= end);
                }
            }
            for (int i = 0; i < size; ++i) {
                int n = next[symbol[i]]++;
                bits[i] = (byte) (log - high(n));
                base[i] = (n << bits[i]) - size;
            }
        }
    }

    /** Bits that are read from the end of a stretch to its beginning; before it there are zeros. */
    private final class Backwards {
        private final int from;
        private long left;   /* bits before the next one */

        Backwards(int from, int to) throws IOException {
            if (from >= to || to > end || in[to - 1] == 0) throw broken();
            this.from = from;
            left = 8L * (to - from) - 8 + high(in[to - 1] & 255);   /* the highest bit only marks the end */
        }

        int peek(int n) {
            long at = left - n;
            return (int) (words.getLong(from + (int) (at >> 3)) >>> (at & 7)) & (1 << n) - 1;
        }

        int read(int n) throws IOException {
            if (n == 0) return 0;
            if (left < -PAD) throw broken();
            int value = peek(n);
            left -= n;
            return value;
        }
    }

    private final byte[] in, out;   /* in: with zeros around it, so that whole words can be read at both ends */
    private final ByteBuffer words;
    private final int end;
    private final byte[] literals = new byte[MAX_BLOCK + PAD];
    private int at, done, used;

    /* What a block takes over from the one before. */
    private byte[] symbols, lengths;   /* of the Huffman code, by its next huffmanBits bits */
    private int huffmanBits;
    private Table literalsTable, offsetsTable, matchesTable;
    private int offset1 = 1, offset2 = 4, offset3 = 8;

    private Zstandard(byte[] packed, int from, int to, byte[] out) {
        in = new byte[to - from + 2 * PAD + PAD];
        System.arraycopy(packed, from, in, 2 * PAD, to - from);
        words = ByteBuffer.wrap(in).order(ByteOrder.LITTLE_ENDIAN);
        at = 2 * PAD;
        end = 2 * PAD + to - from;
        this.out = out;
    }

    private static IOException broken() { return new IOException("not a Zstandard frame"); }

    /** Fills out from the frame in packed[from, to); returns how many bytes came. */
    static int unpack(byte[] packed, int from, int to, byte[] out) throws IOException {
        if (from < 0 || to > packed.length || from > to) throw broken();
        Zstandard frame = new Zstandard(packed, from, to, out);
        try { frame.frame(); }
        catch (IndexOutOfBoundsException | NegativeArraySizeException damaged) { throw broken(); }
        return frame.done;
    }

    private static int high(int value) { return 31 - Integer.numberOfLeadingZeros(value); }

    private int next() throws IOException {
        if (at >= end) throw broken();
        return in[at++] & 255;
    }

    private int next(int bytes) throws IOException {
        int value = 0;
        for (int i = 0; i < bytes; ++i) value |= next() << 8 * i;
        return value;
    }

    private void frame() throws IOException {
        if (next(4) != 0xFD2FB528) throw broken();
        int how = next();
        boolean single = (how & 32) != 0;
        if ((how & 8) != 0 || (how & 3) != 0) throw broken();   /* reserved; a dictionary */
        int sizes = how >> 6;
        at += (single ? 0 : 1) + (sizes == 0 ? single ? 1 : 0 : 1 << sizes);   /* the window and the size: the caller knows it */
        for (boolean last = false; !last; ) {
            int header = next(3), size = header >>> 3;
            last = (header & 1) != 0;
            switch (header >> 1 & 3) {
            case 0:
                if (size > end - at) throw broken();
                System.arraycopy(in, at, out, done, size);
                at += size;
                done += size;
                break;
            case 1:
                Arrays.fill(out, done, done + size, (byte) next());
                done += size;
                break;
            case 2:
                if (size > end - at || size > MAX_BLOCK) throw broken();
                block(at + size);
                at += size;
                break;
            default: throw broken();
            }
        }
    }

    private void block(int to) throws IOException {
        int start = at;
        int count = literals(to), sequences = next();
        if (sequences >= 255) sequences = next(2) + 0x7F00;
        else if (sequences >= 128) sequences = (sequences - 128 << 8) + next();
        used = 0;
        if (sequences > 0) {
            int modes = next();
            literalsTable = table(modes >> 6, LITERALS, literalsTable, 9, LITERALS_BASE.length, to);
            offsetsTable = table(modes >> 4 & 3, OFFSETS, offsetsTable, 8, 32, to);
            matchesTable = table(modes >> 2 & 3, MATCHES, matchesTable, 9, MATCH_BASE.length, to);
            sequences(sequences, count, new Backwards(at, to));
        }
        System.arraycopy(literals, used, out, done, count - used);
        done += count - used;
        at = start;
    }

    /** The bytes that a block brings along, in literals; returns how many. */
    private int literals(int to) throws IOException {
        int first = next(), kind = first & 3, form = first >> 2 & 3;
        --at;
        if (kind < 2) {
            int bytes = form == 1 ? 2 : form == 3 ? 3 : 1, size = next(bytes) >>> (bytes == 1 ? 3 : 4);
            if (size > MAX_BLOCK) throw broken();
            if (kind == 1) Arrays.fill(literals, 0, size, (byte) next());
            else {
                if (size > to - at) throw broken();
                System.arraycopy(in, at, literals, 0, size);
                at += size;
            }
            return size;
        }
        int bytes = form < 2 ? 3 : form + 2, bits = form < 2 ? 10 : form == 2 ? 14 : 18;
        long header = 0;
        for (int i = 0; i < bytes; ++i) header |= (long) next() << 8 * i;
        int size = (int) (header >> 4) & (1 << bits) - 1, packed = (int) (header >> 4 + bits) & (1 << bits) - 1, stop = at + packed;
        if (size > MAX_BLOCK || stop > to) throw broken();
        if (kind == 2) huffman(stop);
        else if (symbols == null) throw broken();
        if (form == 0) stream(at, stop, 0, size);
        else {
            int one = next(2), two = next(2), three = next(2), part = (size + 3) / 4;
            stream(at, at + one, 0, part);
            stream(at + one, at + one + two, part, 2 * part);
            stream(at + one + two, at + one + two + three, 2 * part, 3 * part);
            stream(at + one + two + three, stop, 3 * part, size);
        }
        at = stop;
        return size;
    }

    private void stream(int from, int to, int first, int last) throws IOException {
        Backwards bits = new Backwards(from, to);
        byte[] symbols = this.symbols, lengths = this.lengths;
        int n = huffmanBits;
        for (int i = first; i < last; ++i) {
            int code = bits.peek(n);
            literals[i] = symbols[code];
            bits.left -= lengths[code];
        }
        if (bits.left != 0) throw broken();
    }

    /** Reads the Huffman code: a weight for every byte value but the last, whose weight follows from the others. */
    private void huffman(int to) throws IOException {
        int[] weights = new int[256];
        int count = 0, header = next();
        if (header >= 128) {
            for (int n = header - 127; count < n; count += 2) {
                int two = next();
                weights[count] = two >> 4;
                weights[count + 1] = two & 15;
            }
            count = header - 127;
        } else {
            int stop = at + header;
            if (stop > to) throw broken();
            Table table = described(6, 13, stop);
            Backwards bits = new Backwards(at, stop);
            int a = bits.read(table.log), b = bits.read(table.log);
            while (true) {   /* two decoders take turns until the bits are used up */
                weights[count++] = table.symbol[a];
                a = table.base[a] + bits.read(table.bits[a]);
                if (bits.left < 0) { weights[count++] = table.symbol[b]; break; }
                weights[count++] = table.symbol[b];
                b = table.base[b] + bits.read(table.bits[b]);
                if (bits.left < 0) { weights[count++] = table.symbol[a]; break; }
            }
            at = stop;
        }
        int sum = 0;
        for (int i = 0; i < count; ++i) if (weights[i] > 0) sum += 1 << weights[i] - 1;
        if (sum == 0) throw broken();
        int bits = high(sum) + 1, rest = (1 << bits) - sum;
        if (bits > MAX_HUFFMAN_BITS || (rest & rest - 1) != 0) throw broken();
        weights[count++] = high(rest) + 1;
        byte[] symbols = new byte[1 << bits], lengths = new byte[1 << bits];
        int place = 0;
        for (int weight = 1; weight <= bits; ++weight) for (int s = 0; s < count; ++s) {
            if (weights[s] != weight) continue;
            int size = 1 << weight - 1;
            Arrays.fill(symbols, place, place + size, (byte) s);
            Arrays.fill(lengths, place, place + size, (byte) (bits + 1 - weight));
            place += size;
        }
        this.symbols = symbols;
        this.lengths = lengths;
        huffmanBits = bits;
    }

    private Table table(int mode, Table known, Table before, int maxLog, int symbols, int to) throws IOException {
        if (mode == 0) return known;
        if (mode == 1) {
            int only = next();
            if (only >= symbols) throw broken();
            return new Table(only);
        }
        if (mode == 2) return described(maxLog, symbols, to);
        if (before == null) throw broken();
        return before;
    }

    /** Reads the description of an FSE table, from the low bits up. */
    private Table described(int maxLog, int symbols, int to) throws IOException {
        long bit = 8L * at;
        int log = (int) (words.getLong(at) & 15) + 5, left = 1 << log, count = 0;
        if (log > maxLog) throw broken();
        bit += 4;
        int[] shares = new int[symbols];
        while (left > 0) {
            int bits = high(left + 1) + 1;
            int value = (int) (words.getLong((int) (bit >> 3)) >>> (bit & 7)) & (1 << bits) - 1;
            int low = (1 << bits - 1) - 1, few = (1 << bits) - 1 - (left + 1);
            bit += bits;
            if ((value & low) < few) { --bit; value &= low; }   /* small values take a bit less */
            else if (value > low) value -= few;
            int share = value - 1;
            left -= Math.abs(share);
            shares[count++] = share;
            if (share != 0) continue;
            for (int zeros = 3; zeros == 3; count += zeros) {
                zeros = (int) (words.getLong((int) (bit >> 3)) >>> (bit & 7)) & 3;
                bit += 2;
            }
        }
        at = (int) (bit + 7 >> 3);
        if (left != 0 || at > to) throw broken();
        return new Table(log, shares);
    }

    private void sequences(int count, int available, Backwards bits) throws IOException {
        Table l = literalsTable, o = offsetsTable, m = matchesTable;
        int ls = bits.read(l.log), os = bits.read(o.log), ms = bits.read(m.log);
        for (int i = 0; i < count; ++i) {
            int code = o.symbol[os], lc = l.symbol[ls], mc = m.symbol[ms];
            if (code > 30) throw broken();   /* farther back than a piece is long */
            int distance = (1 << code) + bits.read(code);
            int length = MATCH_BASE[mc] + bits.read(MATCH_BITS[mc]), before = LITERALS_BASE[lc] + bits.read(LITERALS_BITS[lc]);
            if (distance > 3) {
                distance -= 3;
                offset3 = offset2;
                offset2 = offset1;
                offset1 = distance;
            } else {   /* one of the last three; without literals the first would make no sense and the meaning moves on */
                int which = distance - 1 + (before == 0 ? 1 : 0);
                if (which > 0) {
                    distance = which == 1 ? offset2 : which == 2 ? offset3 : offset1 - 1;
                    if (which > 1) offset3 = offset2;
                    offset2 = offset1;
                    offset1 = distance;
                } else distance = offset1;
            }
            if (before > available - used) throw broken();
            System.arraycopy(literals, used, out, done, before);
            used += before;
            done += before;
            int from = done - distance;
            if (distance <= 0 || from < 0 || length > out.length - done) throw broken();
            if (distance >= length) System.arraycopy(out, from, out, done, length);
            else for (int k = 0; k < length; ++k) out[done + k] = out[from + k];
            done += length;
            if (i == count - 1) break;
            ls = l.base[ls] + bits.read(l.bits[ls]);
            ms = m.base[ms] + bits.read(m.bits[ms]);
            os = o.base[os] + bits.read(o.bits[os]);
        }
        if (bits.left != 0) throw broken();
    }
}
