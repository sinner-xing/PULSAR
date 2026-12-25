package dev.pulsar.home;

import android.graphics.Bitmap;

import java.nio.charset.StandardCharsets;

/**
 * Pure-Java zero-dependency QR Code generator (ISO/IEC 18004, Byte mode, ECC Level L, Versions 1..10).
 * Supports UTF-8 payloads up to 271 bytes — sufficient for all cloud drive QR login URLs
 * (115, Aliyun Drive, OneDrive Device Code, etc.) without bundling ZXing.
 */
public final class QrCodeBitmap {
    private QrCodeBitmap() {}

    // Total codewords, EC codewords per block, and block counts for Versions 1..10, ECC Level L
    private static final int[] TOTAL_CODEWORDS = { 0, 26, 44, 70, 100, 134, 172, 196, 242, 292, 346 };
    private static final int[] EC_PER_BLOCK    = { 0,  7, 10, 15,  20,  26,  18,  20,  24,  30,  18 };
    private static final int[] NUM_BLOCKS      = { 0,  1,  1,  1,   1,   1,   2,   2,   2,   2,   4 };
    private static final int[] DATA_CAPACITY   = { 0, 17, 32, 53,  78, 106, 134, 154, 192, 230, 271 };

    // Alignment pattern center coordinates for Versions 1..10
    private static final int[][] ALIGN_POS = {
        {},
        {},
        {6, 18},
        {6, 22},
        {6, 26},
        {6, 30},
        {6, 34},
        {6, 22, 38},
        {6, 24, 42},
        {6, 26, 46},
        {6, 28, 50}
    };

    // Version info bits (Versions 7..10, 18-bit BCH)
    private static final int[] VERSION_BITS = {
        0, 0, 0, 0, 0, 0, 0,
        0x07C94, 0x085BC, 0x09A99, 0x0A4D3
    };

    // Precomputed format info bits for ECC Level L (01) with mask 0..7 (15-bit BCH XOR 0x5412)
    private static final int[] FORMAT_BITS_L = {
        0x77C4, 0x72F3, 0x7DAA, 0x789D, 0x662F, 0x6318, 0x6C41, 0x6976
    };

    /** Encode UTF-8 text into a boolean QR matrix (true = dark module). */
    public static boolean[][] encode(String text) {
        if (text == null) text = "";
        byte[] payload = text.getBytes(StandardCharsets.UTF_8);
        int ver = chooseVersion(payload.length);
        int size = 17 + 4 * ver;

        int totalCw = TOTAL_CODEWORDS[ver];
        int ecPerBlock = EC_PER_BLOCK[ver];
        int blocks = NUM_BLOCKS[ver];
        int totalDataCw = totalCw - ecPerBlock * blocks;

        // 1. Build data bit stream: Mode (0100 = Byte), Char count (8 bits for V1-9, 16 bits for V10)
        BitBuf bb = new BitBuf(totalDataCw * 8);
        bb.append(0x4, 4);
        bb.append(payload.length, ver <= 9 ? 8 : 16);
        for (byte b : payload) bb.append(b & 0xFF, 8);
        int remBits = totalDataCw * 8 - bb.bitLen;
        if (remBits > 0) bb.append(0, Math.min(4, remBits));
        while ((bb.bitLen & 7) != 0) bb.append(0, 1);
        int padIdx = 0;
        while (bb.bitLen < totalDataCw * 8) {
            bb.append((padIdx++ & 1) == 0 ? 0xEC : 0x11, 8);
        }
        byte[] dataBytes = bb.toBytes();

        // 2. Split into RS blocks, compute EC bytes, and interleave
        int shortBlockLen = totalDataCw / blocks;
        int numLongBlocks = totalDataCw % blocks;
        int numShortBlocks = blocks - numLongBlocks;
        byte[][] dataBlocks = new byte[blocks][];
        byte[][] ecBlocks = new byte[blocks][];
        int offset = 0;
        for (int b = 0; b < blocks; b++) {
            int len = shortBlockLen + (b >= numShortBlocks ? 1 : 0);
            dataBlocks[b] = new byte[len];
            System.arraycopy(dataBytes, offset, dataBlocks[b], 0, len);
            offset += len;
            ecBlocks[b] = rsComputeRemainder(dataBlocks[b], ecPerBlock);
        }

        byte[] interleaved = new byte[totalCw];
        int outIdx = 0;
        int maxDataLen = shortBlockLen + (numLongBlocks > 0 ? 1 : 0);
        for (int i = 0; i < maxDataLen; i++) {
            for (int b = 0; b < blocks; b++) {
                if (i < dataBlocks[b].length) interleaved[outIdx++] = dataBlocks[b][i];
            }
        }
        for (int i = 0; i < ecPerBlock; i++) {
            for (int b = 0; b < blocks; b++) {
                interleaved[outIdx++] = ecBlocks[b][i];
            }
        }

        // 3. Place function patterns
        boolean[][] isFunc = new boolean[size][size];
        boolean[][] base = new boolean[size][size];
        drawFinder(base, isFunc, 0, 0);
        drawFinder(base, isFunc, size - 7, 0);
        drawFinder(base, isFunc, 0, size - 7);
        drawTiming(base, isFunc, size);
        int[] ap = ALIGN_POS[ver];
        for (int cy : ap) {
            for (int cx : ap) {
                if ((cx == 6 && cy == 6) || (cx == 6 && cy == size - 7) || (cx == size - 7 && cy == 6)) continue;
                drawAlignment(base, isFunc, cx, cy);
            }
        }
        // Dark module
        setFunc(base, isFunc, 8, 4 * ver + 9, true);
        // Reserve format info modules
        reserveFormat(isFunc, size);
        // Draw version info for V7..10
        if (ver >= 7) drawVersionInfo(base, isFunc, size, VERSION_BITS[ver]);

        // 4. Place data bits in zigzag columns
        int bitIdx = 0;
        int totalBits = interleaved.length * 8;
        boolean upward = true;
        for (int right = size - 1; right >= 1; right -= 2) {
            if (right == 6) right = 5; // skip vertical timing column
            for (int step = 0; step < size; step++) {
                int y = upward ? (size - 1 - step) : step;
                for (int dx = 0; dx < 2; dx++) {
                    int x = right - dx;
                    if (!isFunc[y][x]) {
                        boolean dark = false;
                        if (bitIdx < totalBits) {
                            dark = ((interleaved[bitIdx >>> 3] >>> (7 - (bitIdx & 7))) & 1) != 0;
                            bitIdx++;
                        }
                        base[y][x] = dark;
                    }
                }
            }
            upward = !upward;
        }

        // 5. Evaluate all 8 masks and select lowest penalty
        int bestMask = 0;
        int bestPenalty = Integer.MAX_VALUE;
        boolean[][] bestMatrix = null;
        for (int mask = 0; mask < 8; mask++) {
            boolean[][] m = applyMask(base, isFunc, size, mask);
            drawFormatBits(m, size, FORMAT_BITS_L[mask]);
            int pen = penaltyScore(m, size);
            if (pen < bestPenalty) {
                bestPenalty = pen;
                bestMask = mask;
                bestMatrix = m;
            }
        }
        return bestMatrix != null ? bestMatrix : base;
    }

    /** Render UTF-8 text into a crisp Android Bitmap (with standard 4-module white quiet zone). */
    public static Bitmap renderBitmap(String text, int targetPx) {
        boolean[][] matrix = encode(text);
        int n = matrix.length;
        int quiet = 4;
        int totalModules = n + quiet * 2;
        int scale = Math.max(2, targetPx / totalModules);
        int dim = totalModules * scale;
        int[] pixels = new int[dim * dim];
        for (int i = 0; i < pixels.length; i++) pixels[i] = 0xFFFFFFFF;
        for (int y = 0; y < n; y++) {
            for (int x = 0; x < n; x++) {
                if (!matrix[y][x]) continue;
                int px0 = (x + quiet) * scale;
                int py0 = (y + quiet) * scale;
                for (int dy = 0; dy < scale; dy++) {
                    int rowOff = (py0 + dy) * dim + px0;
                    for (int dx = 0; dx < scale; dx++) {
                        pixels[rowOff + dx] = 0xFF000000;
                    }
                }
            }
        }
        Bitmap bmp = Bitmap.createBitmap(dim, dim, Bitmap.Config.ARGB_8888);
        bmp.setPixels(pixels, 0, dim, 0, 0, dim, dim);
        return bmp;
    }

    private static int chooseVersion(int byteLen) {
        for (int v = 1; v < DATA_CAPACITY.length; v++) {
            if (byteLen <= DATA_CAPACITY[v]) return v;
        }
        throw new IllegalArgumentException("QR payload too long: " + byteLen + " bytes (max 271)");
    }

    private static void setFunc(boolean[][] m, boolean[][] isFunc, int x, int y, boolean dark) {
        if (x < 0 || y < 0 || x >= m.length || y >= m.length) return;
        m[y][x] = dark;
        isFunc[y][x] = true;
    }

    private static void drawFinder(boolean[][] m, boolean[][] isFunc, int ox, int oy) {
        for (int dy = -1; dy <= 7; dy++) {
            for (int dx = -1; dx <= 7; dx++) {
                int x = ox + dx, y = oy + dy;
                if (x < 0 || y < 0 || x >= m.length || y >= m.length) continue;
                boolean dark = dx >= 0 && dx <= 6 && dy >= 0 && dy <= 6 &&
                    (dx == 0 || dx == 6 || dy == 0 || dy == 6 || (dx >= 2 && dx <= 4 && dy >= 2 && dy <= 4));
                setFunc(m, isFunc, x, y, dark);
            }
        }
    }

    private static void drawAlignment(boolean[][] m, boolean[][] isFunc, int cx, int cy) {
        for (int dy = -2; dy <= 2; dy++) {
            for (int dx = -2; dx <= 2; dx++) {
                int dist = Math.max(Math.abs(dx), Math.abs(dy));
                setFunc(m, isFunc, cx + dx, cy + dy, dist != 1);
            }
        }
    }

    private static void drawTiming(boolean[][] m, boolean[][] isFunc, int size) {
        for (int i = 8; i < size - 8; i++) {
            boolean dark = (i & 1) == 0;
            setFunc(m, isFunc, i, 6, dark);
            setFunc(m, isFunc, 6, i, dark);
        }
    }

    private static void reserveFormat(boolean[][] isFunc, int size) {
        for (int i = 0; i <= 8; i++) {
            isFunc[8][i] = true;
            isFunc[i][8] = true;
        }
        for (int i = size - 8; i < size; i++) {
            isFunc[8][i] = true;
            isFunc[i][8] = true;
        }
    }

    private static void drawVersionInfo(boolean[][] m, boolean[][] isFunc, int size, int bits) {
        for (int i = 0; i < 18; i++) {
            boolean dark = ((bits >>> i) & 1) != 0;
            int a = size - 11 + (i % 3);
            int b = i / 3;
            setFunc(m, isFunc, a, b, dark);
            setFunc(m, isFunc, b, a, dark);
        }
    }

    private static void drawFormatBits(boolean[][] m, int size, int bits) {
        // First copy around top-left finder
        for (int i = 0; i <= 5; i++) m[8][i] = ((bits >>> (14 - i)) & 1) != 0;
        m[8][7] = ((bits >>> 8) & 1) != 0;
        m[8][8] = ((bits >>> 7) & 1) != 0;
        m[7][8] = ((bits >>> 6) & 1) != 0;
        for (int i = 0; i <= 5; i++) m[5 - i][8] = ((bits >>> (5 - i)) & 1) != 0;

        // Second copy along bottom-left and top-right
        for (int i = 0; i <= 6; i++) m[size - 1 - i][8] = ((bits >>> (14 - i)) & 1) != 0;
        for (int i = 0; i <= 7; i++) m[8][size - 8 + i] = ((bits >>> (7 - i)) & 1) != 0;
    }

    private static boolean[][] applyMask(boolean[][] base, boolean[][] isFunc, int size, int mask) {
        boolean[][] out = new boolean[size][size];
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                boolean v = base[y][x];
                if (!isFunc[y][x]) {
                    boolean inv;
                    switch (mask) {
                        case 0: inv = ((x + y) & 1) == 0; break;
                        case 1: inv = (y & 1) == 0; break;
                        case 2: inv = (x % 3) == 0; break;
                        case 3: inv = ((x + y) % 3) == 0; break;
                        case 4: inv = (((y / 2) + (x / 3)) & 1) == 0; break;
                        case 5: inv = ((x * y) % 2 + (x * y) % 3) == 0; break;
                        case 6: inv = ((((x * y) % 2) + ((x * y) % 3)) & 1) == 0; break;
                        default: inv = ((((x + y) & 1) + ((x * y) % 3)) & 1) == 0; break;
                    }
                    if (inv) v = !v;
                }
                out[y][x] = v;
            }
        }
        return out;
    }

    private static int penaltyScore(boolean[][] m, int size) {
        int score = 0;
        // Rule 1: adjacent runs >= 5
        for (int y = 0; y < size; y++) {
            int run = 1;
            for (int x = 1; x < size; x++) {
                if (m[y][x] == m[y][x - 1]) {
                    run++;
                    if (run == 5) score += 3;
                    else if (run > 5) score += 1;
                } else run = 1;
            }
        }
        for (int x = 0; x < size; x++) {
            int run = 1;
            for (int y = 1; y < size; y++) {
                if (m[y][x] == m[y - 1][x]) {
                    run++;
                    if (run == 5) score += 3;
                    else if (run > 5) score += 1;
                } else run = 1;
            }
        }
        // Rule 2: 2x2 blocks
        for (int y = 0; y < size - 1; y++) {
            for (int x = 0; x < size - 1; x++) {
                boolean c = m[y][x];
                if (c == m[y][x + 1] && c == m[y + 1][x] && c == m[y + 1][x + 1]) score += 3;
            }
        }
        return score;
    }

    // ---- Reed-Solomon over GF(2^8), primitive polynomial 0x11D ----
    private static byte[] rsComputeRemainder(byte[] data, int degree) {
        byte[] gen = rsGeneratorPoly(degree);
        byte[] rem = new byte[degree];
        for (byte b : data) {
            int factor = (b ^ rem[0]) & 0xFF;
            System.arraycopy(rem, 1, rem, 0, degree - 1);
            rem[degree - 1] = 0;
            for (int i = 0; i < degree; i++) {
                rem[i] ^= (byte) gfMul(gen[i] & 0xFF, factor);
            }
        }
        return rem;
    }

    private static byte[] rsGeneratorPoly(int degree) {
        byte[] poly = new byte[degree];
        poly[degree - 1] = 1;
        int root = 1;
        for (int i = 0; i < degree; i++) {
            for (int j = 0; j < degree; j++) {
                poly[j] = (byte) gfMul(poly[j] & 0xFF, root);
                if (j + 1 < degree) poly[j] ^= poly[j + 1];
            }
            root = gfMul(root, 0x02);
        }
        return poly;
    }

    private static int gfMul(int a, int b) {
        int res = 0;
        for (int i = 7; i >= 0; i--) {
            res = (res << 1) ^ ((res >>> 7) * 0x11D);
            res ^= ((b >>> i) & 1) * a;
        }
        return res & 0xFF;
    }

    private static final class BitBuf {
        private final byte[] bytes;
        int bitLen = 0;

        BitBuf(int maxBits) {
            this.bytes = new byte[(maxBits + 7) / 8];
        }

        void append(int val, int len) {
            for (int i = len - 1; i >= 0; i--) {
                if (((val >>> i) & 1) != 0) {
                    bytes[bitLen >>> 3] |= (byte) (1 << (7 - (bitLen & 7)));
                }
                bitLen++;
            }
        }

        byte[] toBytes() { return bytes; }
    }
}
