package dev.pulsar.home;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.opengl.Matrix;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Zero-dependency glTF 2.0 binary (.glb) static 3D environment loader for PULSAR-Home.
 * Supports full node hierarchy transforms, interleaved vertex buffers, embedded PNG/JPEG/WebP
 * baseColor textures (via Android BitmapFactory), PBR baseColorFactor, and KHR_materials_unlit
 * baked-lightmap rooms (such as Quest/SideQuest/CC0 custom VR home environments).
 */
public final class GlbSceneLoader {
    private static final String TAG = "GlbSceneLoader";
    private static final int GLB_MAGIC = 0x46546C67; // "glTF"
    private static final int CHUNK_JSON = 0x4E4F534A; // "JSON"
    private static final int CHUNK_BIN  = 0x004E4942; // "BIN\0"
    private static final int MAX_TEX_DIM = 2048;
    private static final int MAX_TOTAL_VERTS = 600_000;

    public static final class LoadedPart {
        public final float[] verts8;
        public final int[] indices;
        public final int texIdx;
        public final float r, g, b, a;
        public final boolean unlit;

        public LoadedPart(float[] verts8, int[] indices, int texIdx,
                          float r, float g, float b, float a, boolean unlit) {
            this.verts8 = verts8;
            this.indices = indices;
            this.texIdx = texIdx;
            this.r = r; this.g = g; this.b = b; this.a = a;
            this.unlit = unlit;
        }
    }

    public static final class LoadedTexture {
        public final int width;
        public final int height;
        public final byte[] rgba;

        public LoadedTexture(int width, int height, byte[] rgba) {
            this.width = width;
            this.height = height;
            this.rgba = rgba;
        }
    }

    public static final class LoadedScene {
        public final List<LoadedTexture> textures = new ArrayList<>();
        public final List<LoadedPart> parts = new ArrayList<>();
        public float minY = Float.POSITIVE_INFINITY;
        public float maxY = Float.NEGATIVE_INFINITY;
        public int totalTriangles = 0;
        public String error = null;
    }

    public static LoadedScene parse(byte[] glbBytes) {
        LoadedScene out = new LoadedScene();
        if (glbBytes == null || glbBytes.length < 28) {
            out.error = "GLB 文件为空或已损坏";
            return out;
        }
        ByteBuffer bb = ByteBuffer.wrap(glbBytes).order(ByteOrder.LITTLE_ENDIAN);
        int magic = bb.getInt(0);
        int version = bb.getInt(4);
        int totalLen = bb.getInt(8);
        if (magic != GLB_MAGIC || version != 2 || totalLen > glbBytes.length) {
            out.error = "不是有效的 glTF 2.0 (.glb) 文件";
            return out;
        }

        String jsonStr = null;
        int binOff = -1, binLen = 0;
        int pos = 12;
        while (pos + 8 <= totalLen) {
            int cLen = bb.getInt(pos);
            int cType = bb.getInt(pos + 4);
            pos += 8;
            if (cLen < 0 || pos + cLen > totalLen) break;
            if (cType == CHUNK_JSON && jsonStr == null) {
                jsonStr = new String(glbBytes, pos, cLen, StandardCharsets.UTF_8);
            } else if (cType == CHUNK_BIN && binOff < 0) {
                binOff = pos;
                binLen = cLen;
            }
            pos += cLen;
        }
        if (jsonStr == null || binOff < 0) {
            out.error = "GLB 缺少 JSON 或二进制数据块";
            return out;
        }

        try {
            JSONObject root = new JSONObject(jsonStr);
            JSONArray extReq = root.optJSONArray("extensionsRequired");
            if (extReq != null) {
                for (int i = 0; i < extReq.length(); i++) {
                    String ext = extReq.optString(i, "");
                    if (ext.contains("draco")) {
                        out.error = "暂不支持 Draco 压缩 GLB，请用 Blender 导出未压缩 .glb";
                        return out;
                    }
                }
            }

            JSONArray bufferViews = root.optJSONArray("bufferViews");
            JSONArray accessors = root.optJSONArray("accessors");
            JSONArray meshes = root.optJSONArray("meshes");
            JSONArray nodes = root.optJSONArray("nodes");
            JSONArray materials = root.optJSONArray("materials");
            JSONArray textures = root.optJSONArray("textures");
            JSONArray images = root.optJSONArray("images");
            if (bufferViews == null || accessors == null || meshes == null) {
                out.error = "GLB 不包含有效网格数据";
                return out;
            }

            // 1. Decode embedded textures (PNG/JPEG/WebP via BitmapFactory)
            int imageCount = (images != null) ? images.length() : 0;
            int[] imageToTexIdx = new int[imageCount];
            for (int i = 0; i < imageCount; i++) {
                imageToTexIdx[i] = -1;
                JSONObject img = images.optJSONObject(i);
                if (img == null || !img.has("bufferView")) continue;
                int bvIdx = img.optInt("bufferView", -1);
                if (bvIdx < 0 || bvIdx >= bufferViews.length()) continue;
                JSONObject bv = bufferViews.optJSONObject(bvIdx);
                if (bv == null) continue;
                int off = binOff + bv.optInt("byteOffset", 0);
                int len = bv.optInt("byteLength", 0);
                if (off < binOff || len <= 0 || off + len > binOff + binLen) continue;
                LoadedTexture decoded = decodeEmbeddedTexture(glbBytes, off, len);
                if (decoded != null) {
                    imageToTexIdx[i] = out.textures.size();
                    out.textures.add(decoded);
                }
            }

            // 2. Traverse active scene graph (or all root nodes)
            int[] totalVertsCounter = {0};
            float[] identity = new float[16];
            Matrix.setIdentityM(identity, 0);

            JSONArray scenes = root.optJSONArray("scenes");
            int sceneIdx = root.optInt("scene", 0);
            if (scenes != null && sceneIdx >= 0 && sceneIdx < scenes.length() && nodes != null) {
                JSONObject sc = scenes.optJSONObject(sceneIdx);
                JSONArray rootNodes = sc != null ? sc.optJSONArray("nodes") : null;
                if (rootNodes != null) {
                    for (int i = 0; i < rootNodes.length(); i++) {
                        int nIdx = rootNodes.optInt(i, -1);
                        traverseNode(nIdx, identity, nodes, meshes, materials, textures, imageToTexIdx,
                            accessors, bufferViews, glbBytes, binOff, binLen, out, totalVertsCounter);
                    }
                }
            } else if (nodes != null) {
                for (int i = 0; i < nodes.length(); i++) {
                    traverseNode(i, identity, nodes, meshes, materials, textures, imageToTexIdx,
                        accessors, bufferViews, glbBytes, binOff, binLen, out, totalVertsCounter);
                }
            }

            if (out.parts.isEmpty()) {
                out.error = "GLB 中未解析出可渲染三角面";
            }
            Log.i(TAG, "Parsed GLB: parts=" + out.parts.size() + " tris=" + out.totalTriangles
                + " textures=" + out.textures.size() + " y=[" + out.minY + "," + out.maxY + "]");
        } catch (Throwable t) {
            Log.w(TAG, "GLB parse failed", t);
            out.error = "GLB 解析失败: " + t.getMessage();
        }
        return out;
    }

    private static LoadedTexture decodeEmbeddedTexture(byte[] data, int off, int len) {
        Bitmap bmp = null;
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(data, off, len, bounds);
            int w = bounds.outWidth;
            int h = bounds.outHeight;
            if (w <= 0 || h <= 0) return null;
            int sample = 1;
            while ((w / sample) > MAX_TEX_DIM || (h / sample) > MAX_TEX_DIM) {
                sample *= 2;
            }
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
            opts.inPremultiplied = false;
            bmp = BitmapFactory.decodeByteArray(data, off, len, opts);
            if (bmp == null) return null;
            if (bmp.getConfig() != Bitmap.Config.ARGB_8888) {
                Bitmap conv = bmp.copy(Bitmap.Config.ARGB_8888, false);
                bmp.recycle();
                bmp = conv;
            }
            int bw = bmp.getWidth();
            int bh = bmp.getHeight();
            ByteBuffer rgba = ByteBuffer.allocate(bw * bh * 4);
            bmp.copyPixelsToBuffer(rgba);
            return new LoadedTexture(bw, bh, rgba.array());
        } catch (Throwable t) {
            Log.w(TAG, "Embedded texture decode failed", t);
            return null;
        } finally {
            if (bmp != null) bmp.recycle();
        }
    }

    private static void traverseNode(
        int nodeIdx, float[] parentM, JSONArray nodes, JSONArray meshes,
        JSONArray materials, JSONArray textures, int[] imageToTexIdx,
        JSONArray accessors, JSONArray bufferViews,
        byte[] bin, int binOff, int binLen,
        LoadedScene out, int[] totalVertsCounter
    ) {
        if (nodeIdx < 0 || nodeIdx >= nodes.length()) return;
        JSONObject node = nodes.optJSONObject(nodeIdx);
        if (node == null) return;

        float[] localM = new float[16];
        Matrix.setIdentityM(localM, 0);
        JSONArray matArr = node.optJSONArray("matrix");
        if (matArr != null && matArr.length() == 16) {
            for (int i = 0; i < 16; i++) localM[i] = (float) matArr.optDouble(i, (i % 5 == 0) ? 1.0 : 0.0);
        } else {
            JSONArray tArr = node.optJSONArray("translation");
            JSONArray rArr = node.optJSONArray("rotation");
            JSONArray sArr = node.optJSONArray("scale");
            float tx = tArr != null ? (float) tArr.optDouble(0, 0.0) : 0f;
            float ty = tArr != null ? (float) tArr.optDouble(1, 0.0) : 0f;
            float tz = tArr != null ? (float) tArr.optDouble(2, 0.0) : 0f;
            float qx = rArr != null ? (float) rArr.optDouble(0, 0.0) : 0f;
            float qy = rArr != null ? (float) rArr.optDouble(1, 0.0) : 0f;
            float qz = rArr != null ? (float) rArr.optDouble(2, 0.0) : 0f;
            float qw = rArr != null ? (float) rArr.optDouble(3, 1.0) : 1f;
            float sx = sArr != null ? (float) sArr.optDouble(0, 1.0) : 1f;
            float sy = sArr != null ? (float) sArr.optDouble(1, 1.0) : 1f;
            float sz = sArr != null ? (float) sArr.optDouble(2, 1.0) : 1f;

            float qLen = (float) Math.sqrt(qx * qx + qy * qy + qz * qz + qw * qw);
            if (qLen > 1e-6f) { qx /= qLen; qy /= qLen; qz /= qLen; qw /= qLen; }
            float xx = qx * qx, yy = qy * qy, zz = qz * qz;
            float xy = qx * qy, xz = qx * qz, yz = qy * qz;
            float wx = qw * qx, wy = qw * qy, wz = qw * qz;

            // Column-major T * R * S
            localM[0]  = (1f - 2f * (yy + zz)) * sx;
            localM[1]  = (2f * (xy + wz)) * sx;
            localM[2]  = (2f * (xz - wy)) * sx;
            localM[3]  = 0f;
            localM[4]  = (2f * (xy - wz)) * sy;
            localM[5]  = (1f - 2f * (xx + zz)) * sy;
            localM[6]  = (2f * (yz + wx)) * sy;
            localM[7]  = 0f;
            localM[8]  = (2f * (xz + wy)) * sz;
            localM[9]  = (2f * (yz - wx)) * sz;
            localM[10] = (1f - 2f * (xx + yy)) * sz;
            localM[11] = 0f;
            localM[12] = tx;
            localM[13] = ty;
            localM[14] = tz;
            localM[15] = 1f;
        }

        float[] worldM = new float[16];
        Matrix.multiplyMM(worldM, 0, parentM, 0, localM, 0);

        if (node.has("mesh")) {
            int meshIdx = node.optInt("mesh", -1);
            if (meshIdx >= 0 && meshIdx < meshes.length()) {
                parseMesh(meshes.optJSONObject(meshIdx), worldM, materials, textures, imageToTexIdx,
                    accessors, bufferViews, bin, binOff, binLen, out, totalVertsCounter);
            }
        }

        JSONArray children = node.optJSONArray("children");
        if (children != null) {
            for (int i = 0; i < children.length(); i++) {
                traverseNode(children.optInt(i, -1), worldM, nodes, meshes, materials, textures, imageToTexIdx,
                    accessors, bufferViews, bin, binOff, binLen, out, totalVertsCounter);
            }
        }
    }

    private static void parseMesh(
        JSONObject mesh, float[] worldM, JSONArray materials, JSONArray textures, int[] imageToTexIdx,
        JSONArray accessors, JSONArray bufferViews,
        byte[] bin, int binOff, int binLen,
        LoadedScene out, int[] totalVertsCounter
    ) {
        if (mesh == null) return;
        JSONArray prims = mesh.optJSONArray("primitives");
        if (prims == null) return;

        // Upper 3x3 normal matrix (inverse-transpose of worldM; fallback to upper 3x3 if singular)
        float[] invM = new float[16];
        float[] normM = new float[16];
        if (Matrix.invertM(invM, 0, worldM, 0)) {
            Matrix.transposeM(normM, 0, invM, 0);
        } else {
            System.arraycopy(worldM, 0, normM, 0, 16);
        }

        for (int p = 0; p < prims.length(); p++) {
            JSONObject prim = prims.optJSONObject(p);
            if (prim == null) continue;
            int mode = prim.optInt("mode", 4);
            if (mode != 4) continue; // Triangles only
            JSONObject attrs = prim.optJSONObject("attributes");
            if (attrs == null || !attrs.has("POSITION")) continue;

            float[] posRaw = readFloatAccessor(accessors, bufferViews, bin, binOff, binLen, attrs.optInt("POSITION", -1), 3);
            if (posRaw == null || posRaw.length < 9) continue;
            int vCount = posRaw.length / 3;
            if (totalVertsCounter[0] + vCount > MAX_TOTAL_VERTS) continue;
            totalVertsCounter[0] += vCount;

            float[] normRaw = attrs.has("NORMAL")
                ? readFloatAccessor(accessors, bufferViews, bin, binOff, binLen, attrs.optInt("NORMAL", -1), 3)
                : null;
            float[] uvRaw = attrs.has("TEXCOORD_0")
                ? readFloatAccessor(accessors, bufferViews, bin, binOff, binLen, attrs.optInt("TEXCOORD_0", -1), 2)
                : null;
            int[] idx = prim.has("indices")
                ? readIndexAccessor(accessors, bufferViews, bin, binOff, binLen, prim.optInt("indices", -1))
                : sequentialIndices(vCount);
            if (idx == null || idx.length < 3) continue;

            float[] verts8 = new float[vCount * 8];
            for (int v = 0; v < vCount; v++) {
                float px = posRaw[v * 3];
                float py = posRaw[v * 3 + 1];
                float pz = posRaw[v * 3 + 2];
                float wx = worldM[0] * px + worldM[4] * py + worldM[8]  * pz + worldM[12];
                float wy = worldM[1] * px + worldM[5] * py + worldM[9]  * pz + worldM[13];
                float wz = worldM[2] * px + worldM[6] * py + worldM[10] * pz + worldM[14];
                if (wy < out.minY) out.minY = wy;
                if (wy > out.maxY) out.maxY = wy;

                float nx = 0f, ny = 1f, nz = 0f;
                if (normRaw != null && v * 3 + 2 < normRaw.length) {
                    float rnx = normRaw[v * 3];
                    float rny = normRaw[v * 3 + 1];
                    float rnz = normRaw[v * 3 + 2];
                    nx = normM[0] * rnx + normM[4] * rny + normM[8]  * rnz;
                    ny = normM[1] * rnx + normM[5] * rny + normM[9]  * rnz;
                    nz = normM[2] * rnx + normM[6] * rny + normM[10] * rnz;
                    float nl = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
                    if (nl > 1e-6f) { nx /= nl; ny /= nl; nz /= nl; }
                }

                float u = (uvRaw != null && v * 2 + 1 < uvRaw.length) ? uvRaw[v * 2] : 0f;
                float vv = (uvRaw != null && v * 2 + 1 < uvRaw.length) ? uvRaw[v * 2 + 1] : 0f;

                int o = v * 8;
                verts8[o]     = wx; verts8[o + 1] = wy; verts8[o + 2] = wz;
                verts8[o + 3] = nx; verts8[o + 4] = ny; verts8[o + 5] = nz;
                verts8[o + 6] = u;  verts8[o + 7] = vv;
            }

            if (normRaw == null) {
                computeSmoothNormals(verts8, idx);
            }

            // Material properties
            int texIdx = -1;
            float r = 1f, g = 1f, b = 1f, a = 1f;
            boolean unlit = false;
            int matIdx = prim.optInt("material", -1);
            if (materials != null && matIdx >= 0 && matIdx < materials.length()) {
                JSONObject mat = materials.optJSONObject(matIdx);
                if (mat != null) {
                    JSONObject exts = mat.optJSONObject("extensions");
                    if (exts != null && exts.has("KHR_materials_unlit")) {
                        unlit = true;
                    }
                    JSONObject pbr = mat.optJSONObject("pbrMetallicRoughness");
                    if (pbr != null) {
                        JSONArray bcf = pbr.optJSONArray("baseColorFactor");
                        if (bcf != null && bcf.length() >= 3) {
                            r = (float) bcf.optDouble(0, 1.0);
                            g = (float) bcf.optDouble(1, 1.0);
                            b = (float) bcf.optDouble(2, 1.0);
                            a = bcf.length() >= 4 ? (float) bcf.optDouble(3, 1.0) : 1f;
                        }
                        JSONObject bct = pbr.optJSONObject("baseColorTexture");
                        if (bct != null && textures != null) {
                            int tIdx = bct.optInt("index", -1);
                            if (tIdx >= 0 && tIdx < textures.length()) {
                                JSONObject texObj = textures.optJSONObject(tIdx);
                                int src = texObj != null ? texObj.optInt("source", -1) : -1;
                                if (src >= 0 && src < imageToTexIdx.length) {
                                    texIdx = imageToTexIdx[src];
                                }
                            }
                        }
                    }
                    // Fallback to emissiveTexture if baseColorTexture missing (common in baked Quest Home rooms!)
                    if (texIdx < 0 && textures != null) {
                        JSONObject emt = mat.optJSONObject("emissiveTexture");
                        if (emt != null) {
                            int tIdx = emt.optInt("index", -1);
                            if (tIdx >= 0 && tIdx < textures.length()) {
                                JSONObject texObj = textures.optJSONObject(tIdx);
                                int src = texObj != null ? texObj.optInt("source", -1) : -1;
                                if (src >= 0 && src < imageToTexIdx.length) {
                                    texIdx = imageToTexIdx[src];
                                    unlit = true;
                                }
                            }
                        }
                    }
                }
            }

            out.parts.add(new LoadedPart(verts8, idx, texIdx, r, g, b, a, unlit));
            out.totalTriangles += idx.length / 3;
        }
    }

    private static void computeSmoothNormals(float[] verts8, int[] idx) {
        int vCount = verts8.length / 8;
        for (int v = 0; v < vCount; v++) {
            verts8[v * 8 + 3] = 0f;
            verts8[v * 8 + 4] = 0f;
            verts8[v * 8 + 5] = 0f;
        }
        for (int i = 0; i + 2 < idx.length; i += 3) {
            int i0 = idx[i], i1 = idx[i + 1], i2 = idx[i + 2];
            if (i0 < 0 || i1 < 0 || i2 < 0 || i0 >= vCount || i1 >= vCount || i2 >= vCount) continue;
            int o0 = i0 * 8, o1 = i1 * 8, o2 = i2 * 8;
            float e1x = verts8[o1] - verts8[o0], e1y = verts8[o1 + 1] - verts8[o0 + 1], e1z = verts8[o1 + 2] - verts8[o0 + 2];
            float e2x = verts8[o2] - verts8[o0], e2y = verts8[o2 + 1] - verts8[o0 + 1], e2z = verts8[o2 + 2] - verts8[o0 + 2];
            float nx = e1y * e2z - e1z * e2y;
            float ny = e1z * e2x - e1x * e2z;
            float nz = e1x * e2y - e1y * e2x;
            verts8[o0 + 3] += nx; verts8[o0 + 4] += ny; verts8[o0 + 5] += nz;
            verts8[o1 + 3] += nx; verts8[o1 + 4] += ny; verts8[o1 + 5] += nz;
            verts8[o2 + 3] += nx; verts8[o2 + 4] += ny; verts8[o2 + 5] += nz;
        }
        for (int v = 0; v < vCount; v++) {
            int o = v * 8;
            float nx = verts8[o + 3], ny = verts8[o + 4], nz = verts8[o + 5];
            float nl = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
            if (nl > 1e-6f) {
                verts8[o + 3] = nx / nl; verts8[o + 4] = ny / nl; verts8[o + 5] = nz / nl;
            } else {
                verts8[o + 3] = 0f; verts8[o + 4] = 1f; verts8[o + 5] = 0f;
            }
        }
    }

    private static int[] sequentialIndices(int count) {
        int[] out = new int[count];
        for (int i = 0; i < count; i++) out[i] = i;
        return out;
    }

    private static float[] readFloatAccessor(
        JSONArray accessors, JSONArray bufferViews, byte[] bin, int binOff, int binLen,
        int accIdx, int comps
    ) {
        if (accIdx < 0 || accIdx >= accessors.length()) return null;
        JSONObject acc = accessors.optJSONObject(accIdx);
        if (acc == null) return null;
        int bvIdx = acc.optInt("bufferView", -1);
        int count = acc.optInt("count", 0);
        int compType = acc.optInt("componentType", 5126);
        boolean normalized = acc.optBoolean("normalized", false);
        if (bvIdx < 0 || bvIdx >= bufferViews.length() || count <= 0) return null;
        JSONObject bv = bufferViews.optJSONObject(bvIdx);
        if (bv == null) return null;

        int compBytes = (compType == 5126) ? 4 : (compType == 5123 || compType == 5122 ? 2 : 1);
        int elemBytes = compBytes * comps;
        int stride = bv.optInt("byteStride", elemBytes);
        if (stride < elemBytes) stride = elemBytes;
        int baseOff = binOff + bv.optInt("byteOffset", 0) + acc.optInt("byteOffset", 0);
        if (baseOff < binOff || baseOff + (long) (count - 1) * stride + elemBytes > binOff + binLen) return null;

        ByteBuffer bb = ByteBuffer.wrap(bin).order(ByteOrder.LITTLE_ENDIAN);
        float[] res = new float[count * comps];
        for (int i = 0; i < count; i++) {
            int o = baseOff + i * stride;
            for (int c = 0; c < comps; c++) {
                int co = o + c * compBytes;
                float val;
                if (compType == 5126) {
                    val = bb.getFloat(co);
                } else if (compType == 5123) {
                    int u16 = bb.getShort(co) & 0xFFFF;
                    val = normalized ? (u16 / 65535f) : u16;
                } else if (compType == 5121) {
                    int u8 = bb.get(co) & 0xFF;
                    val = normalized ? (u8 / 255f) : u8;
                } else if (compType == 5122) {
                    short s16 = bb.getShort(co);
                    val = normalized ? Math.max(-1f, s16 / 32767f) : s16;
                } else {
                    byte s8 = bb.get(co);
                    val = normalized ? Math.max(-1f, s8 / 127f) : s8;
                }
                res[i * comps + c] = val;
            }
        }
        return res;
    }

    private static int[] readIndexAccessor(
        JSONArray accessors, JSONArray bufferViews, byte[] bin, int binOff, int binLen, int accIdx
    ) {
        if (accIdx < 0 || accIdx >= accessors.length()) return null;
        JSONObject acc = accessors.optJSONObject(accIdx);
        if (acc == null) return null;
        int bvIdx = acc.optInt("bufferView", -1);
        int count = acc.optInt("count", 0);
        int compType = acc.optInt("componentType", 5123);
        if (bvIdx < 0 || bvIdx >= bufferViews.length() || count <= 0) return null;
        JSONObject bv = bufferViews.optJSONObject(bvIdx);
        if (bv == null) return null;

        int compBytes = (compType == 5125) ? 4 : (compType == 5123 ? 2 : 1);
        int stride = bv.optInt("byteStride", compBytes);
        if (stride < compBytes) stride = compBytes;
        int baseOff = binOff + bv.optInt("byteOffset", 0) + acc.optInt("byteOffset", 0);
        if (baseOff < binOff || baseOff + (long) (count - 1) * stride + compBytes > binOff + binLen) return null;

        ByteBuffer bb = ByteBuffer.wrap(bin).order(ByteOrder.LITTLE_ENDIAN);
        int[] res = new int[count];
        for (int i = 0; i < count; i++) {
            int o = baseOff + i * stride;
            if (compType == 5125) res[i] = bb.getInt(o);
            else if (compType == 5123) res[i] = bb.getShort(o) & 0xFFFF;
            else res[i] = bb.get(o) & 0xFF;
        }
        return res;
    }
}
