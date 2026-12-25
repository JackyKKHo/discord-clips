package com.discordclips;

import java.util.Arrays;

/**
 * A small H.264 (Constrained Baseline) video encoder in plain Java: one key frame, then frames predicted from
 * the previous one. Supports 4x4 and 16x16 intra prediction, whole-pixel motion compensation, skipped blocks and
 * CAVLC. No deblocking filter, B-frames or sub-pixel motion: clips are short and mostly sharp, static game art.
 */
final class H264Encoder {

    private static final int[] ZIGZAG = {0, 1, 4, 8, 5, 2, 3, 6, 9, 12, 13, 10, 7, 11, 14, 15};
    /** 4x4 block index -> x, y inside the macroblock, in blocks */
    private static final int[] BX = {0, 1, 0, 1, 2, 3, 2, 3, 0, 1, 0, 1, 2, 3, 2, 3};
    private static final int[] BY = {0, 0, 1, 1, 0, 0, 1, 1, 2, 2, 3, 3, 2, 2, 3, 3};
    private static final int[][] MF = {{13107, 5243, 8066}, {11916, 4660, 7490}, {10082, 4194, 6554}, {9362, 3647, 5825}, {8192, 3355, 5243}, {7282, 2893, 4559}};
    private static final int[][] V = {{10, 16, 13}, {11, 18, 14}, {13, 20, 16}, {14, 23, 18}, {16, 25, 20}, {18, 29, 23}};
    /** position in a 4x4 block -> column of MF / V */
    private static final int[] CLS = {0, 2, 0, 2, 2, 1, 2, 1, 0, 2, 0, 2, 2, 1, 2, 1};
    private static final int[] CHROMA_QP = {29, 30, 31, 32, 32, 33, 34, 34, 35, 35, 36, 36, 37, 37, 37, 38, 38, 38, 39, 39, 39, 39};
    /** small coloured text suffers most from chroma loss, so spend a little more there */
    private static final int CHROMA_QP_OFFSET = -3;
    private static final int[] CBP_INTRA = invert(47, 31, 15, 0, 23, 27, 29, 30, 7, 11, 13, 14, 39, 43, 45, 46, 16, 3, 5, 10, 12, 19, 21, 26, 28, 35, 37, 42, 44, 1, 2, 4, 8, 17, 18, 20, 24, 6, 9, 22, 25, 32, 33, 34, 36, 40, 38, 41);
    private static final int[] CBP_INTER = invert(0, 16, 1, 2, 4, 8, 32, 3, 5, 10, 12, 15, 47, 7, 11, 13, 14, 6, 9, 31, 35, 37, 42, 44, 33, 34, 36, 40, 39, 43, 45, 46, 17, 18, 20, 24, 19, 21, 26, 28, 23, 27, 29, 30, 22, 25, 38, 41);

    static final int MAX_MB_BITS = 3200;

    private final int width, height, mbW, mbH, stride, cStride;
    private final int baseQp;
    /** planes: Y, Cb, Cr */
    private final byte[][] src = new byte[3][];
    private byte[][] rec = new byte[3][];
    private byte[][] ref = new byte[3][];
    /** non-zero coefficient counts per 4x4 block (chroma: 2x2 blocks per macroblock) */
    private final byte[][] nnz = new byte[3][];
    /** intra 4x4 mode per block; 2 (DC) for anything that isn't intra 4x4 */
    private final byte[] modes;
    private final int[] mvX, mvY;
    private final boolean[] inter;
    private int frameNum;
    private int qp, qpC;

    private final Cavlc out = new Cavlc();
    private final int[][] luma = new int[16][16];
    private final int[] lumaDc = new int[16];
    private final int[][] chromaDc = new int[2][4];
    private final int[][][] chromaAc = new int[2][4][16];
    private final int[] predY = new int[256];
    private final int[] bestPredY = new int[256];
    private final int[][] predC = new int[2][64];
    private final int[] block = new int[16];
    private final int[] pred4 = new int[16];
    private final int[] bestPred4 = new int[16];
    private final int[] edge = new int[13];
    private final int[] blockModes = new int[16];
    private int skipRun;
    private int largestMb;
    private int predX, predYy;

    /** @param width and height must be even */
    H264Encoder(int width, int height, int qp) {
        this.width = width;
        this.height = height;
        this.baseQp = Math.max(12, Math.min(48, qp));
        mbW = this.width + 15 >> 4;
        mbH = this.height + 15 >> 4;
        stride = mbW * 16;
        cStride = mbW * 8;
        for (int p = 0; p < 3; p++) {
            int n = p == 0 ? stride * mbH * 16 : cStride * mbH * 8;
            src[p] = new byte[n];
            rec[p] = new byte[n];
            ref[p] = new byte[n];
            nnz[p] = new byte[mbW * mbH * (p == 0 ? 16 : 4)];
        }
        modes = new byte[mbW * mbH * 16];
        mvX = new int[mbW * mbH];
        mvY = new int[mbW * mbH];
        inter = new boolean[mbW * mbH];
    }

    /** the reconstructed planes of the last frame, exactly as a decoder shows them (for tests) */
    byte[][] reconstructed() {
        return ref;
    }

    int[] planeStrides() {
        return new int[] {stride, cStride};
    }

    byte[] sps(int level) {
        out.bits(66, 8);
        out.bits(0b11000000, 8);
        out.bits(level, 8);
        out.ue(0);
        out.ue(4); // log2_max_frame_num - 4
        out.ue(2); // picture order = decoding order
        out.ue(1); // one reference frame
        out.bits(0, 1);
        out.ue(mbW - 1);
        out.ue(mbH - 1);
        out.bits(0b11, 2); // frames only, direct_8x8_inference
        int cropX = (mbW * 16 - width) / 2, cropY = (mbH * 16 - height) / 2;
        out.bits(cropX + cropY > 0 ? 1 : 0, 1);
        if (cropX + cropY > 0) {
            out.ue(0);
            out.ue(cropX);
            out.ue(0);
            out.ue(cropY);
        }
        out.bits(1, 1); // VUI: say that the colours are BT.709, limited range
        out.bits(0b00, 2);
        out.bits(1, 1);
        out.bits(5, 3);
        out.bits(0, 1);
        out.bits(1, 1);
        out.bits(1, 8);
        out.bits(1, 8);
        out.bits(1, 8);
        out.bits(0, 5); // no chroma location, timing, HRD (x2) or pic_struct
        out.bits(1, 1); // bitstream restriction: no frame reordering, so players show frames at once
        out.bits(1, 1);
        out.ue(0);
        out.ue(0);
        out.ue(11);
        out.ue(11);
        out.ue(0);
        out.ue(1);
        return out.finishNal(0x67);
    }

    byte[] pps() {
        out.ue(0);
        out.ue(0);
        out.bits(0, 2); // CAVLC
        out.ue(0);
        out.ue(0);
        out.ue(0);
        out.bits(0, 3); // no weighted prediction
        out.se(0);
        out.se(0);
        out.se(CHROMA_QP_OFFSET);
        out.bits(0b100, 3); // deblocking can be controlled per slice
        return out.finishNal(0x68);
    }

    /** size of the largest macroblock written so far; H.264 allows at most {@link #MAX_MB_BITS} */
    int largestMacroblock() {
        return largestMb;
    }

    /** @param frame pixels as described at {@link ClipFrame#rawSize}, of the size given to the constructor */
    byte[] encode(byte[] frame) {
        load(frame);
        boolean key = frameNum == 0;
        qp = key ? Math.max(12, baseQp - 3) : baseQp; // everything is predicted from the key frame
        int c = Math.max(0, Math.min(51, qp + CHROMA_QP_OFFSET));
        qpC = c < 30 ? c : CHROMA_QP[c - 30];

        out.ue(0);
        out.ue(key ? 7 : 5);
        out.ue(0);
        out.bits(frameNum, 8);
        if (key) {
            out.ue(0);
            out.bits(0, 2);
        } else {
            out.bits(0, 3);
        }
        out.se(qp - 26);
        out.ue(1); // no deblocking
        skipRun = 0;
        for (int y = 0; y < mbH; y++) {
            for (int x = 0; x < mbW; x++) {
                int before = out.bitCount();
                macroblock(x, y, key);
                largestMb = Math.max(largestMb, out.bitCount() - before);
            }
        }
        if (skipRun > 0) out.ue(skipRun);
        byte[] nal = out.finishNal(key ? 0x65 : 0x61);

        byte[][] t = ref;
        ref = rec;
        rec = t;
        frameNum = frameNum + 1 & 0xFF;
        if (frameNum == 0) frameNum = 256; // wrapped: still not a key frame
        return nal;
    }

    /** copies the frame into whole macroblocks, repeating the last row and column */
    private void load(byte[] frame) {
        for (int p = 0, plane = 0; p < 3; p++) {
            int w = p == 0 ? width : width / 2, h = p == 0 ? height : height / 2, to = p == 0 ? stride : cStride;
            for (int y = 0; y < src[p].length / to; y++) {
                int row = plane + Math.min(y, h - 1) * w;
                System.arraycopy(frame, row, src[p], y * to, w);
                Arrays.fill(src[p], y * to + w, (y + 1) * to, frame[row + w - 1]);
            }
            plane += w * h;
        }
    }

    // ------------------------------------------------------------------ macroblock decisions

    private void macroblock(int mx, int my, boolean key) {
        int mb = my * mbW + mx;
        int lambda = Math.max(1, (int) Math.round(Math.pow(2, (qp - 12) / 6.0)));
        int interCost = Integer.MAX_VALUE;
        if (!key) {
            interCost = searchMotion(mx, my, lambda);
            int skip = skipVector(mx, my);
            boolean isSkip = mvX[mb] == (skip >> 16) && mvY[mb] == (short) skip;
            // intra is only worth trying when motion compensation did badly
            if (interCost < 256 * 2 || !intraIsBetter(mx, my, lambda, interCost)) {
                inter[mb] = true;
                fillModes(mx, my);
                compensate(mx, my, mvX[mb], mvY[mb]);
                int cbp = codeInterLuma(mx, my) | codeChroma(mx, my, false) << 4;
                if (cbp == 0 && isSkip) {
                    skipRun++;
                    clearNnz(mx, my);
                    return;
                }
                out.ue(skipRun);
                skipRun = 0;
                out.ue(0); // P_L0_16x16
                out.se(4 * (mvX[mb] - predX));
                out.se(4 * (mvY[mb] - predYy));
                out.ue(CBP_INTER[cbp]);
                if (cbp > 0) out.se(0);
                writeLuma(mx, my, cbp & 15, 0);
                writeChroma(mx, my, cbp >> 4);
                return;
            }
            out.ue(skipRun);
            skipRun = 0;
        }

        inter[mb] = false;
        mvX[mb] = mvY[mb] = 0;
        int cost16 = predict16(mx, my) + 4 * lambda;
        int mode16 = predX; // chosen by predict16
        int cost4 = codeIntra4(mx, my, lambda, cost16);
        int typeOffset = key ? 0 : 5;
        if (cost4 < cost16) {
            int cbpLuma = 0;
            for (int i = 0; i < 16; i++) if (any(luma[i], 0)) cbpLuma |= 1 << (i >> 2);
            int chromaMode = predictChroma(mx, my);
            int cbp = cbpLuma | codeChroma(mx, my, true) << 4;
            out.ue(typeOffset);
            for (int i = 0; i < 16; i++) {
                int p = predictedMode(mx, my, i), m = blockModes[i];
                if (m == p) out.bits(1, 1);
                else out.bits(m < p ? m : m - 1, 4);
            }
            out.ue(chromaMode);
            out.ue(CBP_INTRA[cbp]);
            if (cbp > 0) out.se(0);
            writeLuma(mx, my, cbpLuma, 0);
            writeChroma(mx, my, cbp >> 4);
        } else {
            fillModes(mx, my);
            boolean ac = codeIntra16(mx, my);
            int chromaMode = predictChroma(mx, my);
            int cbpChroma = codeChroma(mx, my, true);
            out.ue(typeOffset + 1 + mode16 + 4 * cbpChroma + (ac ? 12 : 0));
            out.ue(chromaMode);
            out.se(0);
            out.residual(lumaDc, 0, 16, context(0, mx * 4, my * 4));
            writeLuma(mx, my, ac ? 15 : 0, 1);
            writeChroma(mx, my, cbpChroma);
        }
    }

    private static boolean any(int[] c, int from) {
        for (int i = from; i < c.length; i++) if (c[i] != 0) return true;
        return false;
    }

    // ------------------------------------------------------------------ motion

    /** Finds a whole-pixel motion vector; stores it and its prediction, and returns its cost. */
    private int searchMotion(int mx, int my, int lambda) {
        int mb = my * mbW + mx;
        predictVector(mx, my);
        int bx = 0, by = 0;
        int best = motionCost(mx, my, 0, 0, lambda, Integer.MAX_VALUE);
        if (best > 128) {
            int[] cx = {predX, mx > 0 ? mvX[mb - 1] : 0, my > 0 ? mvX[mb - mbW] : 0, mvX[mb]};
            int[] cy = {predYy, mx > 0 ? mvY[mb - 1] : 0, my > 0 ? mvY[mb - mbW] : 0, mvY[mb]};
            for (int i = 0; i < 4; i++) {
                int c = motionCost(mx, my, cx[i], cy[i], lambda, best);
                if (c < best) {
                    best = c;
                    bx = cx[i];
                    by = cy[i];
                }
            }
            for (int step = best > 1024 ? 8 : 2; step > 0; step >>= 1) {
                for (int iter = 0; iter < 16; iter++) {
                    int ox = bx, oy = by;
                    for (int d = 0; d < 8; d++) {
                        int x = ox + step * (d < 3 ? -1 : d < 5 ? 0 : 1);
                        int y = oy + step * (d == 0 || d == 3 || d == 5 ? -1 : d == 1 || d == 6 ? 0 : 1);
                        int c = motionCost(mx, my, x, y, lambda, best);
                        if (c < best) {
                            best = c;
                            bx = x;
                            by = y;
                        }
                    }
                    if (bx == ox && by == oy) break;
                }
            }
        }
        mvX[mb] = bx;
        mvY[mb] = by;
        return best;
    }

    private int motionCost(int mx, int my, int vx, int vy, int lambda, int limit) {
        if (Math.abs(vx) > 120 || Math.abs(vy) > 60) return Integer.MAX_VALUE;
        int sum = lambda * (seBits(4 * (vx - predX)) + seBits(4 * (vy - predYy)));
        int x0 = mx * 16, y0 = my * 16, rx = x0 + vx, ry = y0 + vy;
        byte[] s = src[0], r = ref[0];
        boolean inside = rx >= 0 && ry >= 0 && rx + 16 <= stride && ry + 16 <= mbH * 16;
        for (int y = 0; y < 16 && sum < limit; y++) {
            int so = (y0 + y) * stride + x0;
            if (inside) {
                int ro = (ry + y) * stride + rx;
                for (int x = 0; x < 16; x++) sum += Math.abs((s[so + x] & 0xFF) - (r[ro + x] & 0xFF));
            } else {
                int ro = clamp(ry + y, mbH * 16) * stride;
                for (int x = 0; x < 16; x++) sum += Math.abs((s[so + x] & 0xFF) - (r[ro + clamp(rx + x, stride)] & 0xFF));
            }
        }
        return sum;
    }

    private static int seBits(int v) {
        return 2 * (32 - Integer.numberOfLeadingZeros((v > 0 ? 2 * v - 1 : -2 * v) + 1)) - 1;
    }

    private static int clamp(int v, int size) {
        return v < 0 ? 0 : v >= size ? size - 1 : v;
    }

    /** median motion vector prediction (8.4.1.3) into predX, predYy */
    private void predictVector(int mx, int my) {
        int mb = my * mbW + mx;
        boolean a = mx > 0, b = my > 0;
        int c = b && mx < mbW - 1 ? mb - mbW + 1 : b && a ? mb - mbW - 1 : -1;
        if (!b && a) { // only the left neighbour exists
            predX = mvX[mb - 1];
            predYy = mvY[mb - 1];
            return;
        }
        int ax = 0, ay = 0, bx = 0, by = 0, cx = 0, cy = 0, n = 0, only = -1;
        if (a && inter[mb - 1]) {
            ax = mvX[mb - 1];
            ay = mvY[mb - 1];
            n++;
            only = mb - 1;
        }
        if (b && inter[mb - mbW]) {
            bx = mvX[mb - mbW];
            by = mvY[mb - mbW];
            n++;
            only = mb - mbW;
        }
        if (c >= 0 && inter[c]) {
            cx = mvX[c];
            cy = mvY[c];
            n++;
            only = c;
        }
        predX = n == 1 ? mvX[only] : median(ax, bx, cx);
        predYy = n == 1 ? mvY[only] : median(ay, by, cy);
    }

    private static int median(int a, int b, int c) {
        return Math.max(Math.min(a, b), Math.min(Math.max(a, b), c));
    }

    /** the vector a skipped macroblock would use, packed as x << 16 | y; call after predictVector */
    private int skipVector(int mx, int my) {
        int mb = my * mbW + mx;
        if (mx == 0 || my == 0 || still(mb - 1) || still(mb - mbW)) return 0;
        return predX << 16 | predYy & 0xFFFF;
    }

    private boolean still(int mb) {
        return inter[mb] && mvX[mb] == 0 && mvY[mb] == 0;
    }

    private void compensate(int mx, int my, int vx, int vy) {
        for (int y = 0; y < 16; y++) {
            int ro = clamp(my * 16 + y + vy, mbH * 16) * stride;
            for (int x = 0; x < 16; x++) predY[y * 16 + x] = ref[0][ro + clamp(mx * 16 + x + vx, stride)] & 0xFF;
        }
        int ix = vx >> 1, iy = vy >> 1, fx = (vx & 1) * 4, fy = (vy & 1) * 4; // odd vectors fall between chroma pixels
        int ch = mbH * 8;
        for (int p = 0; p < 2; p++) {
            byte[] r = ref[p + 1];
            for (int y = 0; y < 8; y++) {
                int r0 = clamp(my * 8 + y + iy, ch) * cStride, r1 = clamp(my * 8 + y + iy + 1, ch) * cStride;
                for (int x = 0; x < 8; x++) {
                    int x0 = clamp(mx * 8 + x + ix, cStride), x1 = clamp(mx * 8 + x + ix + 1, cStride);
                    predC[p][y * 8 + x] = ((8 - fx) * (8 - fy) * (r[r0 + x0] & 0xFF) + fx * (8 - fy) * (r[r0 + x1] & 0xFF)
                        + (8 - fx) * fy * (r[r1 + x0] & 0xFF) + fx * fy * (r[r1 + x1] & 0xFF) + 32) >> 6;
                }
            }
        }
    }

    // ------------------------------------------------------------------ intra prediction

    private boolean intraIsBetter(int mx, int my, int lambda, int interCost) {
        int keepX = predX, keepY = predYy;
        int cost16 = predict16(mx, my) + 4 * lambda;
        boolean better = cost16 < interCost || codeIntra4(mx, my, lambda, interCost) < interCost;
        predX = keepX;
        predYy = keepY;
        return better;
    }

    /** Best of vertical, horizontal and DC 16x16 prediction into bestPredY; leaves the mode in predX and returns its SAD. */
    private int predict16(int mx, int my) {
        int o = my * 16 * stride + mx * 16;
        byte[] r = rec[0];
        int best = Integer.MAX_VALUE;
        for (int mode = 0; mode < 3; mode++) {
            if (mode == 0 && my == 0 || mode == 1 && mx == 0) continue;
            int dc = 128;
            if (mode == 2 && (mx > 0 || my > 0)) {
                int sum = 0;
                for (int i = 0; i < 16; i++) sum += (my > 0 ? r[o - stride + i] & 0xFF : 0) + (mx > 0 ? r[o + i * stride - 1] & 0xFF : 0);
                dc = mx > 0 && my > 0 ? sum + 16 >> 5 : sum + 8 >> 4;
            }
            int sad = 0;
            for (int y = 0; y < 16; y++) {
                for (int x = 0; x < 16; x++) {
                    int p = mode == 0 ? r[o - stride + x] & 0xFF : mode == 1 ? r[o + y * stride - 1] & 0xFF : dc;
                    predY[y * 16 + x] = p;
                    sad += Math.abs((src[0][o + y * stride + x] & 0xFF) - p);
                }
            }
            if (sad < best) {
                best = sad;
                predX = mode;
                System.arraycopy(predY, 0, bestPredY, 0, 256);
            }
        }
        return best;
    }

    /** Predicts, codes and reconstructs all sixteen 4x4 blocks; stops early once the cost passes {@code limit}. */
    private int codeIntra4(int mx, int my, int lambda, int limit) {
        int cost = 24 * lambda;
        for (int i = 0; i < 16; i++) {
            if (cost >= limit) return Integer.MAX_VALUE;
            int bx = mx * 4 + BX[i], by = my * 4 + BY[i], o = by * 4 * stride + bx * 4;
            boolean left = bx > 0, top = by > 0, corner = left && top;
            boolean topRight = top && (BY[i] == 0 ? BX[i] < 3 || mx < mbW - 1 : i != 3 && i != 11 && i != 7 && i != 13 && i != 15);
            loadEdge(o, left, top, corner, topRight);
            int expected = predictedMode(mx, my, i);
            int best = Integer.MAX_VALUE, bestMode = 2;
            for (int m = 0; m < 9; m++) {
                if ((m == 0 || m == 3 || m == 7) && !top || (m == 1 || m == 8) && !left || m >= 4 && m <= 6 && !corner) continue;
                predict4(m, left, top);
                int c = m == expected ? lambda : 4 * lambda;
                for (int k = 0; k < 16; k++) c += Math.abs((src[0][o + (k >> 2) * stride + (k & 3)] & 0xFF) - pred4[k]);
                if (c < best) {
                    best = c;
                    bestMode = m;
                    System.arraycopy(pred4, 0, bestPred4, 0, 16);
                }
            }
            cost += best;
            blockModes[i] = bestMode;
            modes[modeIndex(bx, by)] = (byte) bestMode;
            for (int k = 0; k < 16; k++) block[k] = (src[0][o + (k >> 2) * stride + (k & 3)] & 0xFF) - bestPred4[k];
            transform(block);
            quantise(block, luma[i], 0, qp, true);
            reconstruct(rec[0], o, stride, bestPred4, 0, 4, any(luma[i], 0));
        }
        return cost;
    }

    /** neighbours in one line: left column bottom to top (0-3), corner (4), top and top-right (5-12) */
    private void loadEdge(int o, boolean left, boolean top, boolean corner, boolean topRight) {
        byte[] r = rec[0];
        for (int k = 0; k < 4; k++) edge[k] = left ? r[o + (3 - k) * stride - 1] & 0xFF : 0;
        edge[4] = corner ? r[o - stride - 1] & 0xFF : 0;
        for (int k = 0; k < 8; k++) edge[5 + k] = top ? r[o - stride + (k < 4 || topRight ? k : 3)] & 0xFF : 0;
    }

    private int avg2(int i) {
        return edge[i] + edge[i + 1] + 1 >> 1;
    }

    private int avg3(int i) {
        return edge[i - 1] + 2 * edge[i] + edge[i + 1] + 2 >> 2;
    }

    private void predict4(int mode, boolean left, boolean top) {
        int[] e = edge, p = pred4;
        int dc = 128;
        if (mode == 2 && (left || top)) {
            int sum = 0;
            for (int k = 0; k < 4; k++) sum += e[k] + e[5 + k];
            dc = left && top ? sum + 4 >> 3 : sum + 2 >> 2;
        }
        for (int y = 0; y < 4; y++) {
            for (int x = 0; x < 4; x++) {
                int v, z;
                switch (mode) {
                    case 0:
                        v = e[5 + x];
                        break;
                    case 1:
                        v = e[3 - y];
                        break;
                    case 2:
                        v = dc;
                        break;
                    case 3: // down-left
                        v = x + y == 6 ? e[11] + 3 * e[12] + 2 >> 2 : avg3(6 + x + y);
                        break;
                    case 4: // down-right
                        v = avg3(4 + x - y);
                        break;
                    case 5: // vertical-right
                        z = 2 * x - y;
                        v = z >= 0 ? (z & 1) == 0 ? avg2(4 + x - (y >> 1)) : avg3(4 + x - (y >> 1)) : z == -1 ? avg3(4) : avg3(5 - y);
                        break;
                    case 6: // horizontal-down
                        z = 2 * y - x;
                        v = z >= 0 ? (z & 1) == 0 ? avg2(3 - y + (x >> 1)) : avg3(4 - y + (x >> 1)) : z == -1 ? avg3(4) : avg3(3 + x);
                        break;
                    case 7: // vertical-left
                        v = (y & 1) == 0 ? avg2(5 + x + (y >> 1)) : avg3(6 + x + (y >> 1));
                        break;
                    default: // horizontal-up
                        z = x + 2 * y;
                        int k = 3 - y - (x >> 1);
                        v = z > 5 ? e[0] : z == 5 ? e[1] + 3 * e[0] + 2 >> 2 : (z & 1) == 0 ? avg2(k - 1) : avg3(k - 1);
                }
                p[y * 4 + x] = v;
            }
        }
    }

    private int modeIndex(int bx, int by) {
        return by * mbW * 4 + bx;
    }

    private int predictedMode(int mx, int my, int i) {
        int bx = mx * 4 + BX[i], by = my * 4 + BY[i];
        if (bx == 0 || by == 0) return 2;
        return Math.min(modes[modeIndex(bx - 1, by)], modes[modeIndex(bx, by - 1)]);
    }

    private void fillModes(int mx, int my) {
        for (int y = 0; y < 4; y++) Arrays.fill(modes, modeIndex(mx * 4, my * 4 + y), modeIndex(mx * 4, my * 4 + y) + 4, (byte) 2);
    }

    /** Best of DC, horizontal and vertical chroma prediction into predC. */
    private int predictChroma(int mx, int my) {
        int o = my * 8 * cStride + mx * 8, best = Integer.MAX_VALUE, bestMode = 0;
        for (int pass = 0; pass < 4; pass++) {
            int mode = pass < 3 ? pass : bestMode; // the last pass restores the winner
            if (mode == 1 && mx == 0 || mode == 2 && my == 0) continue;
            int sad = 0;
            for (int p = 0; p < 2; p++) {
                byte[] r = rec[p + 1];
                for (int b = 0; b < 4; b++) {
                    int x0 = (b & 1) * 4, y0 = (b >> 1) * 4, dc = 0;
                    if (mode == 0) {
                        int t = 0, l = 0;
                        for (int k = 0; k < 4; k++) {
                            if (my > 0) t += r[o - cStride + x0 + k] & 0xFF;
                            if (mx > 0) l += r[o + (y0 + k) * cStride - 1] & 0xFF;
                        }
                        // the off-diagonal blocks prefer one side
                        boolean useTop = my > 0 && (b != 2 || mx == 0), useLeft = mx > 0 && (b != 1 || my == 0);
                        dc = useTop && useLeft ? t + l + 4 >> 3 : useTop ? t + 2 >> 2 : useLeft ? l + 2 >> 2 : 128;
                    }
                    for (int y = y0; y < y0 + 4; y++) {
                        for (int x = x0; x < x0 + 4; x++) {
                            int v = mode == 0 ? dc : mode == 1 ? r[o + y * cStride - 1] & 0xFF : r[o - cStride + x] & 0xFF;
                            predC[p][y * 8 + x] = v;
                            sad += Math.abs((src[p + 1][o + y * cStride + x] & 0xFF) - v);
                        }
                    }
                }
            }
            if (pass < 3 && sad < best) {
                best = sad;
                bestMode = mode;
            }
        }
        return bestMode;
    }

    // ------------------------------------------------------------------ transform and quantisation

    /** forward 4x4 integer transform, in place, raster order */
    private static void transform(int[] b) {
        for (int pass = 0; pass < 2; pass++) {
            int s = pass == 0 ? 1 : 4, line = pass == 0 ? 4 : 1;
            for (int i = 0; i < 4; i++) {
                int o = i * line;
                int a = b[o] + b[o + 3 * s], d = b[o] - b[o + 3 * s], m = b[o + s] + b[o + 2 * s], n = b[o + s] - b[o + 2 * s];
                b[o] = a + m;
                b[o + s] = 2 * d + n;
                b[o + 2 * s] = a - m;
                b[o + 3 * s] = d - 2 * n;
            }
        }
    }

    /** quantises raster {@code b} into scan-order {@code q} and leaves the dequantised values in {@code b} */
    private static void quantise(int[] b, int[] q, int from, int qp, boolean intra) {
        int[] mf = MF[qp % 6], v = V[qp % 6];
        int shift = 15 + qp / 6, round = (1 << shift) / (intra ? 3 : 6);
        if (from == 1) q[0] = 0;
        for (int i = from; i < 16; i++) {
            int pos = ZIGZAG[i], c = b[pos];
            int level = Math.min(2000, (int) ((long) Math.abs(c) * mf[CLS[pos]] + round >> shift));
            q[i] = c < 0 ? -level : level;
            b[pos] = q[i] * v[CLS[pos]] << qp / 6;
        }
    }

    /** adds the inverse transform of {@code block} to the prediction */
    private void reconstruct(byte[] plane, int o, int planeStride, int[] pred, int po, int predStride, boolean residual) {
        int[] b = block;
        if (residual) {
            for (int pass = 0; pass < 2; pass++) {
                int s = pass == 0 ? 1 : 4, line = pass == 0 ? 4 : 1;
                for (int i = 0; i < 4; i++) {
                    int k = i * line;
                    int e = b[k] + b[k + 2 * s], f = b[k] - b[k + 2 * s];
                    int g = (b[k + s] >> 1) - b[k + 3 * s], h = b[k + s] + (b[k + 3 * s] >> 1);
                    b[k] = e + h;
                    b[k + s] = f + g;
                    b[k + 2 * s] = f - g;
                    b[k + 3 * s] = e - h;
                }
            }
        }
        for (int y = 0; y < 4; y++) {
            for (int x = 0; x < 4; x++) {
                int v = pred[po + y * predStride + x] + (residual ? b[y * 4 + x] + 32 >> 6 : 0);
                plane[o + y * planeStride + x] = (byte) (v < 0 ? 0 : Math.min(v, 255));
            }
        }
    }

    private int codeInterLuma(int mx, int my) {
        int cbp = 0;
        for (int i = 0; i < 16; i++) {
            int o = (my * 4 + BY[i]) * 4 * stride + (mx * 4 + BX[i]) * 4, po = BY[i] * 64 + BX[i] * 4;
            for (int k = 0; k < 16; k++) block[k] = (src[0][o + (k >> 2) * stride + (k & 3)] & 0xFF) - predY[po + (k >> 2) * 16 + (k & 3)];
            transform(block);
            quantise(block, luma[i], 0, qp, false);
            boolean coded = any(luma[i], 0);
            if (coded) cbp |= 1 << (i >> 2);
            reconstruct(rec[0], o, stride, predY, po, 16, coded);
        }
        return cbp;
    }

    /** @return whether any AC coefficient is non-zero */
    private boolean codeIntra16(int mx, int my) {
        int[][] ac = new int[16][16];
        int[] dc = new int[16];
        boolean anyAc = false;
        for (int i = 0; i < 16; i++) {
            int o = (my * 4 + BY[i]) * 4 * stride + (mx * 4 + BX[i]) * 4, po = BY[i] * 64 + BX[i] * 4;
            for (int k = 0; k < 16; k++) ac[i][k] = (src[0][o + (k >> 2) * stride + (k & 3)] & 0xFF) - bestPredY[po + (k >> 2) * 16 + (k & 3)];
            transform(ac[i]);
            dc[BY[i] * 4 + BX[i]] = ac[i][0];
            quantise(ac[i], luma[i], 1, qp, true);
            anyAc |= any(luma[i], 1);
        }
        hadamard4(dc);
        int shift = 16 + qp / 6, round = (1 << shift) / 3;
        for (int i = 0; i < 16; i++) {
            int c = dc[ZIGZAG[i]] >> 1;
            int level = Math.min(2000, (int) ((long) Math.abs(c) * MF[qp % 6][0] + round >> shift));
            lumaDc[i] = c < 0 ? -level : level;
        }
        for (int i = 0; i < 16; i++) dc[ZIGZAG[i]] = lumaDc[i];
        hadamard4(dc);
        int scale = V[qp % 6][0];
        for (int i = 0; i < 16; i++) {
            int o = (my * 4 + BY[i]) * 4 * stride + (mx * 4 + BX[i]) * 4, po = BY[i] * 64 + BX[i] * 4;
            System.arraycopy(ac[i], 0, block, 0, 16);
            block[0] = dc[BY[i] * 4 + BX[i]] * scale << qp / 6 >> 2; // qp >= 12, so this is exact
            reconstruct(rec[0], o, stride, bestPredY, po, 16, true);
        }
        return anyAc;
    }

    private static void hadamard4(int[] b) {
        for (int pass = 0; pass < 2; pass++) {
            int s = pass == 0 ? 1 : 4, line = pass == 0 ? 4 : 1;
            for (int i = 0; i < 4; i++) {
                int o = i * line;
                int a = b[o] + b[o + 3 * s], d = b[o] - b[o + 3 * s], m = b[o + s] + b[o + 2 * s], n = b[o + s] - b[o + 2 * s];
                b[o] = a + m;
                b[o + s] = d + n;
                b[o + 2 * s] = a - m;
                b[o + 3 * s] = d - n;
            }
        }
    }

    /** Codes both chroma planes from predC. @return 0 = nothing, 1 = DC only, 2 = DC and AC */
    private int codeChroma(int mx, int my, boolean intra) {
        int result = 0;
        int shift = 16 + qpC / 6, round = (1 << shift) / (intra ? 3 : 6);
        int[][] ac = new int[4][16];
        for (int p = 0; p < 2; p++) {
            int o = my * 8 * cStride + mx * 8;
            for (int i = 0; i < 4; i++) {
                int bo = (i >> 1) * 4 * cStride + (i & 1) * 4, po = (i >> 1) * 32 + (i & 1) * 4;
                for (int k = 0; k < 16; k++) ac[i][k] = (src[p + 1][o + bo + (k >> 2) * cStride + (k & 3)] & 0xFF) - predC[p][po + (k >> 2) * 8 + (k & 3)];
                transform(ac[i]);
                quantise(ac[i], chromaAc[p][i], 1, qpC, intra);
                if (any(chromaAc[p][i], 1)) result = 2;
            }
            int[] dc = {ac[0][0], ac[1][0], ac[2][0], ac[3][0]};
            hadamard2(dc);
            for (int i = 0; i < 4; i++) {
                int level = Math.min(2000, (int) ((long) Math.abs(dc[i]) * MF[qpC % 6][0] + round >> shift));
                chromaDc[p][i] = dc[i] < 0 ? -level : level;
                if (level != 0) result = Math.max(result, 1);
                dc[i] = chromaDc[p][i];
            }
            hadamard2(dc);
            for (int i = 0; i < 4; i++) {
                int bo = (i >> 1) * 4 * cStride + (i & 1) * 4, po = (i >> 1) * 32 + (i & 1) * 4;
                System.arraycopy(ac[i], 0, block, 0, 16);
                block[0] = dc[i] * V[qpC % 6][0] << qpC / 6 >> 1;
                reconstruct(rec[p + 1], o + bo, cStride, predC[p], po, 8, true);
            }
        }
        return result;
    }

    private static void hadamard2(int[] d) {
        int a = d[0] + d[1], b = d[0] - d[1], c = d[2] + d[3], e = d[2] - d[3];
        d[0] = a + c;
        d[1] = b + e;
        d[2] = a - c;
        d[3] = b - e;
    }

    // ------------------------------------------------------------------ residual syntax

    /** average count of the left and top neighbours, which selects the code table */
    private int context(int plane, int bx, int by) {
        int rowStride = mbW * (plane == 0 ? 4 : 2), i = by * rowStride + bx;
        if (bx > 0 && by > 0) return nnz[plane][i - 1] + nnz[plane][i - rowStride] + 1 >> 1;
        return bx > 0 ? nnz[plane][i - 1] : by > 0 ? nnz[plane][i - rowStride] : 0;
    }

    private void writeLuma(int mx, int my, int cbp, int from) {
        for (int i = 0; i < 16; i++) {
            int bx = mx * 4 + BX[i], by = my * 4 + BY[i];
            int n = (cbp >> (i >> 2) & 1) == 0 ? 0 : out.residual(luma[i], from, 16 - from, context(0, bx, by));
            nnz[0][by * mbW * 4 + bx] = (byte) n;
        }
    }

    private void writeChroma(int mx, int my, int cbp) {
        if (cbp > 0) for (int p = 0; p < 2; p++) out.residual(chromaDc[p], 0, 4, -1);
        for (int p = 0; p < 2; p++) {
            for (int i = 0; i < 4; i++) {
                int bx = mx * 2 + (i & 1), by = my * 2 + (i >> 1);
                int n = cbp < 2 ? 0 : out.residual(chromaAc[p][i], 1, 15, context(p + 1, bx, by));
                nnz[p + 1][by * mbW * 2 + bx] = (byte) n;
            }
        }
    }

    private void clearNnz(int mx, int my) {
        writeLuma(mx, my, 0, 0);
        writeChroma(mx, my, 0);
    }

    private static int[] invert(int... table) {
        int[] r = new int[table.length];
        for (int i = 0; i < table.length; i++) r[table[i]] = i;
        return r;
    }
}
