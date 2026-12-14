package ch.plum.tmturbo.recomp;

import android.content.SharedPreferences;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Clean-room GBX v6 reader/patcher for Trackmania Turbo's Default.SystemConfig.Gbx.
 *
 * Patches only CSystemConfigDisplay (chunk 0x0b005020 -> 0x0b013xxx) while keeping all
 * other user/profile/audio/input chunks intact. Uses Customize=1 and Preset=0 (None) so
 * the engine applies every chosen setting without AutoScale overwriting it on startup.
 */
final class SystemConfigGbx {
    private static final int CLASS_SYSTEM_CONFIG = 0x0b005000;
    private static final int CHUNK_DISPLAY       = 0x0b005020;
    private static final int CHUNK_SKIP_TAG      = 0x534B4950; // "PIKS" LE
    private static final int CHUNK_END           = 0xFACADE01;

    private static final int CHUNK_WATER_POSTFX  = 0x0b013009; // 4 u32: waterReflect, unk, postFxEnable, unk
    private static final int CHUNK_AA_BLOOM      = 0x0b013025; // 2 u32: deferredAA, bloomHdr
    private static final int CHUNK_QUALITY       = 0x0b01302a; // 7 u32: autoScale, customize, preset, textures, shaders, shadows, filterAniso
    private static final int CHUNK_VEH_REFLECT   = 0x0b01302c; // 1 u32: vehicleReflect
    private static final int CHUNK_MOTION_BLUR   = 0x0b01302d; // 1 u32: motionBlur
    private static final int CHUNK_SCREEN        = 0x0b013036; // 11 u32: ver, w, h, bpp, adapter, msaa, hz, vsync, mode, tripleBuf, unk
    private static final int CHUNK_GEOMETRY      = 0x0b01303a; // 1 u32: geometryQuality

    static final String PREF_RES      = "gfx_res";
    static final String PREF_ASPECT   = "gfx_aspect";
    static final String PREF_PRESET   = "gfx_preset";
    static final String PREF_SHADERS  = "gfx_shaders";
    static final String PREF_TEXTURES = "gfx_textures";
    static final String PREF_SHADOWS  = "gfx_shadows";
    static final String PREF_FILTER   = "gfx_filter";
    static final String PREF_GEOM     = "gfx_geom";
    static final String PREF_AA       = "gfx_aa";
    static final String PREF_BLOOM    = "gfx_bloom";
    static final String PREF_BLUR     = "gfx_blur";
    static final String PREF_WATER    = "gfx_water";
    static final String PREF_VREFL    = "gfx_vrefl";
    static final String PREF_VSYNC    = "gfx_vsync";

    static final class Config {
        final String preset;
        final int resHeight;      // 0 = native, else 1080 / 900 / 720 / 540
        final String aspect;      // auto | 4:3 | 16:10 | 16:9 | stretch
        final int shaders;        // 0..3
        final int textures;       // 0..3
        final int shadows;        // 0..4
        final int filterAniso;    // 0..5
        final int geometry;       // 0..3
        final String aa;          // off | fxaa | msaa2 | msaa4
        final int bloom;          // 0..2
        final int motionBlur;     // 0..1
        final int waterReflect;   // 0..2
        final int vehicleReflect; // 0..2
        final int vsync;          // 0..2

        Config(String preset, int resHeight, String aspect, int shaders, int textures, int shadows,
               int filterAniso, int geometry, String aa, int bloom, int motionBlur,
               int waterReflect, int vehicleReflect, int vsync) {
            this.preset = preset;
            this.resHeight = resHeight;
            this.aspect = aspect;
            this.shaders = shaders;
            this.textures = textures;
            this.shadows = shadows;
            this.filterAniso = filterAniso;
            this.geometry = geometry;
            this.aa = aa;
            this.bloom = bloom;
            this.motionBlur = motionBlur;
            this.waterReflect = waterReflect;
            this.vehicleReflect = vehicleReflect;
            this.vsync = vsync;
        }

        int deferredAa() { return "fxaa".equals(aa) ? 1 : 0; }
        int msaa() {
            if ("msaa2".equals(aa)) return 1;
            if ("msaa4".equals(aa)) return 2;
            return 0;
        }
        int postFxEnable() { return (bloom > 0 || motionBlur > 0) ? 1 : 0; }

        String summary() {
            String r = resHeight > 0 ? (resHeight + "p") : "native";
            if ("auto".equals(preset)) return "preset=auto res=" + r + " aspect=" + aspect;
            return "preset=" + preset + " res=" + r + " aspect=" + aspect
                    + " sh=" + shaders + " tex=" + textures + " shd=" + shadows
                    + " af=" + filterAniso + " geo=" + geometry + " aa=" + aa
                    + " bloom=" + bloom + " blur=" + motionBlur
                    + " water=" + waterReflect + " vrefl=" + vehicleReflect
                    + " vsync=" + vsync;
        }
    }

    /** Maps legacy 16:9 width pref values (1920/1600/1280/960) to aspect-independent height tiers. */
    static int normalizeResHeight(String raw) {
        int v = parseInt(raw, 0);
        if (v == 1920) return 1080;
        if (v == 1600) return 900;
        if (v == 1280) return 720;
        if (v == 960)  return 540;
        if (v == 1080 || v == 900 || v == 720 || v == 540) return v;
        return 0;
    }

    static void migrateLegacyResPref(SharedPreferences p) {
        String raw = p.getString(PREF_RES, "0");
        int h = normalizeResHeight(raw);
        String norm = String.valueOf(h);
        if (!norm.equals(raw)) p.edit().putString(PREF_RES, norm).apply();
    }

    static void applyPresetToPrefs(SharedPreferences prefs, String preset) {
        SharedPreferences.Editor ed = prefs.edit().putString(PREF_PRESET, preset);
        if ("very_fast".equals(preset)) {
            ed.putString(PREF_SHADERS, "0").putString(PREF_TEXTURES, "1")
              .putString(PREF_SHADOWS, "0").putString(PREF_FILTER, "1")
              .putString(PREF_GEOM, "0").putString(PREF_AA, "off")
              .putString(PREF_BLOOM, "0").putString(PREF_BLUR, "0")
              .putString(PREF_WATER, "0").putString(PREF_VREFL, "0")
              .putString(PREF_VSYNC, "1");
        } else if ("fast".equals(preset)) {
            ed.putString(PREF_SHADERS, "1").putString(PREF_TEXTURES, "2")
              .putString(PREF_SHADOWS, "1").putString(PREF_FILTER, "2")
              .putString(PREF_GEOM, "1").putString(PREF_AA, "off")
              .putString(PREF_BLOOM, "0").putString(PREF_BLUR, "0")
              .putString(PREF_WATER, "0").putString(PREF_VREFL, "0")
              .putString(PREF_VSYNC, "1");
        } else if ("nice".equals(preset)) {
            ed.putString(PREF_SHADERS, "2").putString(PREF_TEXTURES, "2")
              .putString(PREF_SHADOWS, "2").putString(PREF_FILTER, "3")
              .putString(PREF_GEOM, "2").putString(PREF_AA, "fxaa")
              .putString(PREF_BLOOM, "1").putString(PREF_BLUR, "0")
              .putString(PREF_WATER, "1").putString(PREF_VREFL, "1")
              .putString(PREF_VSYNC, "1");
        } else if ("very_nice".equals(preset)) {
            ed.putString(PREF_SHADERS, "3").putString(PREF_TEXTURES, "3")
              .putString(PREF_SHADOWS, "4").putString(PREF_FILTER, "5")
              .putString(PREF_GEOM, "3").putString(PREF_AA, "msaa4")
              .putString(PREF_BLOOM, "2").putString(PREF_BLUR, "1")
              .putString(PREF_WATER, "2").putString(PREF_VREFL, "2")
              .putString(PREF_VSYNC, "1");
        }
        ed.apply();
    }

    static Config fromPrefs(SharedPreferences p) {
        String preset = p.getString(PREF_PRESET, "auto");
        int res = normalizeResHeight(p.getString(PREF_RES, "0"));
        String aspect = p.getString(PREF_ASPECT, "auto");
        if (!"auto".equals(aspect) && !"4:3".equals(aspect) && !"16:10".equals(aspect)
                && !"16:9".equals(aspect) && !"stretch".equals(aspect)) {
            aspect = "auto";
        }
        int sh  = clamp(parseInt(p.getString(PREF_SHADERS, "2"), 2), 0, 3);
        int tex = clamp(parseInt(p.getString(PREF_TEXTURES, "2"), 2), 0, 3);
        int shd = clamp(parseInt(p.getString(PREF_SHADOWS, "2"), 2), 0, 4);
        int af  = clamp(parseInt(p.getString(PREF_FILTER, "3"), 3), 0, 6);
        int geo = clamp(parseInt(p.getString(PREF_GEOM, "2"), 2), 0, 3);
        String aa = p.getString(PREF_AA, "fxaa");
        int bloom = clamp(parseInt(p.getString(PREF_BLOOM, "1"), 1), 0, 2);
        int blur  = clamp(parseInt(p.getString(PREF_BLUR, "0"), 0), 0, 1);
        int water = clamp(parseInt(p.getString(PREF_WATER, "1"), 1), 0, 2);
        int vrefl = clamp(parseInt(p.getString(PREF_VREFL, "1"), 1), 0, 2);
        int vsync = clamp(parseInt(p.getString(PREF_VSYNC, "1"), 1), 0, 2);
        return new Config(preset, res, aspect, sh, tex, shd, af, geo, aa, bloom, blur, water, vrefl, vsync);
    }

    static File configFile(File userDir) {
        return new File(userDir, "Users/Player/Documents/TrackmaniaTurbo/Config/Default.SystemConfig.Gbx");
    }

    /**
     * Applies launcher graphics preferences to Default.SystemConfig.Gbx before game start.
     * Returns a short status string for logging.
     */
    static String apply(File userDir, SharedPreferences prefs) throws IOException {
        Config cfg = fromPrefs(prefs);
        File file = configFile(userDir);
        boolean autoPreset = "auto".equals(cfg.preset);
        if (autoPreset && cfg.resHeight == 0 && "auto".equals(cfg.aspect)) {
            return "unchanged (" + cfg.summary() + ")";
        }
        if (autoPreset && !file.isFile()) {
            return "unchanged (no existing gbx, " + cfg.summary() + ")";
        }

        byte[] existingBody = null;
        if (file.isFile() && file.length() >= 33) {
            try {
                existingBody = readGbxBody(readFile(file));
            } catch (Exception ignored) {
                existingBody = null;
            }
        }
        if (autoPreset) {
            // Only clear any hardcoded ScreenSize so Launcher fixed-size SurfaceView takes effect.
            if (existingBody == null) return "unchanged (unparseable gbx, " + cfg.summary() + ")";
            byte[] patched = patchScreenSizeZeroOnly(existingBody);
            if (patched == null) return "unchanged (screen size already auto, " + cfg.summary() + ")";
            writeGbxAtomic(file, patched);
            return "cleared hardcoded ScreenSize (" + cfg.summary() + ")";
        }

        byte[] newBody = buildOrPatchBody(existingBody, cfg);
        writeGbxAtomic(file, newBody);
        return (existingBody != null ? "patched " : "created ") + file.getName() + " (" + cfg.summary() + ")";
    }

    // ---- GBX chunk patching --------------------------------------------------

    private static final class Chunk {
        final int id;
        byte[] data;
        Chunk(int id, byte[] data) { this.id = id; this.data = data; }
    }

    private static List<Chunk> parseSkipChunks(byte[] body, int offset) throws IOException {
        List<Chunk> out = new ArrayList<>();
        int p = offset;
        while (p + 4 <= body.length) {
            int id = rd32(body, p);
            p += 4;
            if (id == CHUNK_END) return out;
            if (p + 8 > body.length) throw new IOException("truncated chunk header");
            int tag = rd32(body, p);
            int size = rd32(body, p + 4);
            p += 8;
            if (tag != CHUNK_SKIP_TAG || size < 0 || p + size > body.length) {
                throw new IOException(String.format("non-skippable or invalid chunk 0x%08x tag=0x%08x size=%d", id, tag, size));
            }
            out.add(new Chunk(id, Arrays.copyOfRange(body, p, p + size)));
            p += size;
        }
        throw new IOException("missing 0xFACADE01 terminator");
    }

    private static byte[] serializeSkipChunks(byte[] prefix, List<Chunk> chunks) {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(256);
        if (prefix != null && prefix.length > 0) bos.write(prefix, 0, prefix.length);
        for (Chunk c : chunks) {
            wr32(bos, c.id);
            wr32(bos, CHUNK_SKIP_TAG);
            wr32(bos, c.data.length);
            bos.write(c.data, 0, c.data.length);
        }
        wr32(bos, CHUNK_END);
        return bos.toByteArray();
    }

    private static byte[] patchScreenSizeZeroOnly(byte[] body) {
        try {
            List<Chunk> top = parseSkipChunks(body, 0);
            for (Chunk c : top) {
                if (c.id == CHUNK_DISPLAY && c.data.length >= 8) {
                    byte[] dispPrefix = Arrays.copyOfRange(c.data, 0, 4);
                    List<Chunk> disp = parseSkipChunks(c.data, 4);
                    for (Chunk dc : disp) {
                        if (dc.id == CHUNK_SCREEN && dc.data.length >= 12) {
                            if (rd32(dc.data, 4) == 0 && rd32(dc.data, 8) == 0) return null;
                            put32(dc.data, 4, 0);
                            put32(dc.data, 8, 0);
                            c.data = serializeSkipChunks(dispPrefix, disp);
                            return serializeSkipChunks(null, top);
                        }
                    }
                }
            }
        } catch (Exception ignored) { }
        return null;
    }

    static byte[] buildOrPatchBody(byte[] existingBody, Config cfg) {
        List<Chunk> top;
        try {
            top = existingBody != null ? parseSkipChunks(existingBody, 0) : new ArrayList<>();
        } catch (Exception e) {
            top = new ArrayList<>();
        }

        Chunk displayChunk = null;
        for (Chunk c : top) {
            if (c.id == CHUNK_DISPLAY) { displayChunk = c; break; }
        }
        byte[] dispPrefix = new byte[4];
        List<Chunk> disp;
        if (displayChunk != null && displayChunk.data.length >= 8) {
            try {
                dispPrefix = Arrays.copyOfRange(displayChunk.data, 0, 4);
                disp = parseSkipChunks(displayChunk.data, 4);
            } catch (Exception e) {
                disp = new ArrayList<>();
            }
        } else {
            disp = new ArrayList<>();
        }

        Map<Integer, Chunk> byId = new LinkedHashMap<>();
        for (Chunk c : disp) byId.put(c.id, c);

        // 0x0b013009: [0]=waterReflect, [1]=orig(0), [2]=postFxEnable, [3]=orig(0)
        byte[] c09 = getOrNew(byId, CHUNK_WATER_POSTFX, 16);
        put32(c09, 0, cfg.waterReflect);
        put32(c09, 8, cfg.postFxEnable());
        upsert(disp, byId, CHUNK_WATER_POSTFX, c09);

        // 0x0b013025: [0]=deferredAA, [1]=bloomHdr
        byte[] c25 = getOrNew(byId, CHUNK_AA_BLOOM, 8);
        put32(c25, 0, cfg.deferredAa());
        put32(c25, 4, cfg.bloom);
        upsert(disp, byId, CHUNK_AA_BLOOM, c25);

        // 0x0b01302a: [0]=autoScale(1), [1]=customize(1), [2]=preset(0=None),
        //             [3]=textures, [4]=shaders, [5]=shadows, [6]=filterAniso
        boolean had2a = byId.containsKey(CHUNK_QUALITY) && byId.get(CHUNK_QUALITY).data.length >= 28;
        byte[] c2a = getOrNew(byId, CHUNK_QUALITY, 28);
        if (!had2a) put32(c2a, 0, 1); // AutoScale = Normal
        put32(c2a, 4, 1);             // Customize = 1 (prevents AutoScale overwrite)
        put32(c2a, 8, 0);             // Preset = None (honors all individual fields)
        put32(c2a, 12, cfg.textures);
        put32(c2a, 16, cfg.shaders);
        put32(c2a, 20, cfg.shadows);
        put32(c2a, 24, cfg.filterAniso);
        upsert(disp, byId, CHUNK_QUALITY, c2a);

        // 0x0b01302c: [0]=vehicleReflect
        byte[] c2c = getOrNew(byId, CHUNK_VEH_REFLECT, 4);
        put32(c2c, 0, cfg.vehicleReflect);
        upsert(disp, byId, CHUNK_VEH_REFLECT, c2c);

        // 0x0b01302d: [0]=motionBlur
        byte[] c2d = getOrNew(byId, CHUNK_MOTION_BLUR, 4);
        put32(c2d, 0, cfg.motionBlur);
        upsert(disp, byId, CHUNK_MOTION_BLUR, c2d);

        // 0x0b013036: [0]=ver(1), [1]=w(0), [2]=h(0), [3]=bpp(0), [4]=adapter(orig),
        //             [5]=msaa, [6]=hz(0), [7]=vsync, [8]=mode(0=fullscreen), [9]=tripleBuf(1), [10]=0
        boolean had36 = byId.containsKey(CHUNK_SCREEN) && byId.get(CHUNK_SCREEN).data.length >= 44;
        byte[] c36 = getOrNew(byId, CHUNK_SCREEN, 44);
        if (!had36) {
            put32(c36, 0, 1);
            put32(c36, 36, 1); // TripleBuffer = 1
        }
        put32(c36, 4, 0);      // ScreenSize W = match SurfaceView
        put32(c36, 8, 0);      // ScreenSize H = match SurfaceView
        put32(c36, 20, cfg.msaa());
        put32(c36, 28, cfg.vsync);
        put32(c36, 32, 0);     // Fullscreen
        upsert(disp, byId, CHUNK_SCREEN, c36);

        // 0x0b01303a: [0]=geometryQuality
        byte[] c3a = getOrNew(byId, CHUNK_GEOMETRY, 4);
        put32(c3a, 0, cfg.geometry);
        upsert(disp, byId, CHUNK_GEOMETRY, c3a);

        byte[] newDispData = serializeSkipChunks(dispPrefix, disp);
        if (displayChunk != null) {
            displayChunk.data = newDispData;
        } else {
            top.add(new Chunk(CHUNK_DISPLAY, newDispData));
        }
        return serializeSkipChunks(null, top);
    }

    private static byte[] getOrNew(Map<Integer, Chunk> map, int id, int minSize) {
        Chunk c = map.get(id);
        if (c != null && c.data.length >= minSize) return Arrays.copyOf(c.data, c.data.length);
        byte[] b = new byte[minSize];
        if (c != null) System.arraycopy(c.data, 0, b, 0, Math.min(c.data.length, minSize));
        return b;
    }

    private static void upsert(List<Chunk> list, Map<Integer, Chunk> map, int id, byte[] data) {
        Chunk existing = map.get(id);
        if (existing != null) {
            existing.data = data;
        } else {
            Chunk created = new Chunk(id, data);
            list.add(created);
            map.put(id, created);
        }
    }

    // ---- GBX v6 container + LZO1X-1 codec ------------------------------------

    static byte[] readGbxBody(byte[] file) throws IOException {
        if (file.length < 25 || file[0] != 'G' || file[1] != 'B' || file[2] != 'X') {
            throw new IOException("not a GBX file");
        }
        int ver = (file[3] & 0xFF) | ((file[4] & 0xFF) << 8);
        if (ver != 6) throw new IOException("unsupported GBX version " + ver);
        byte bodyComp = file[7]; // 'C' = LZO1X, 'U' = uncompressed
        int cls = rd32(file, 9);
        if (cls != CLASS_SYSTEM_CONFIG) throw new IOException(String.format("unexpected GBX class 0x%08x", cls));
        int p = 13;
        int udSize = rd32(file, p);
        p += 4 + udSize;
        if (p + 8 > file.length) throw new IOException("truncated GBX header");
        p += 4; // numNodes
        int ext = rd32(file, p);
        p += 4;
        if (ext != 0) throw new IOException("unexpected external nodes: " + ext);
        if (bodyComp == 'C') {
            if (p + 8 > file.length) throw new IOException("truncated LZO header");
            int usize = rd32(file, p);
            int csize = rd32(file, p + 4);
            p += 8;
            if (usize < 0 || csize < 0 || p + csize > file.length) throw new IOException("invalid LZO lengths");
            return lzo1xDecompress(file, p, csize, usize);
        }
        return Arrays.copyOfRange(file, p, file.length);
    }

    static byte[] encodeGbx(byte[] body) {
        byte[] comp = lzo1xEncodeLiteral(body);
        ByteArrayOutputStream out = new ByteArrayOutputStream(33 + comp.length);
        out.write('G'); out.write('B'); out.write('X');
        out.write(6); out.write(0); // version 6 LE
        out.write('B'); out.write('U'); out.write('C'); out.write('R');
        wr32(out, CLASS_SYSTEM_CONFIG);
        wr32(out, 0); // userDataSize
        wr32(out, 1); // numNodes
        wr32(out, 0); // numExternalNodes
        wr32(out, body.length);
        wr32(out, comp.length);
        out.write(comp, 0, comp.length);
        return out.toByteArray();
    }

    /**
     * Spec-compliant LZO1X-1 literal-only encoding (exact inverse of minilzo lzo1x_decompress).
     */
    static byte[] lzo1xEncodeLiteral(byte[] data) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(data.length + 16);
        int len = data.length;
        if (len >= 19) {
            out.write(0); // enters literal-run state with extended length
            int rem = len - 18;
            while (rem > 255) {
                out.write(0);
                rem -= 255;
            }
            out.write(rem);
            out.write(data, 0, len);
        } else if (len >= 4) {
            out.write(len - 3);
            out.write(data, 0, len);
        } else if (len > 0) {
            out.write(17 + len);
            out.write(data, 0, len);
        }
        // LZO1X-1 EOF marker (M4 with dist == 0)
        out.write(0x11);
        out.write(0x00);
        out.write(0x00);
        return out.toByteArray();
    }

    static byte[] lzo1xDecompress(byte[] src, int offset, int len, int outLen) throws IOException {
        byte[] dst = new byte[Math.max(outLen, 64)];
        int op = 0;
        int ip = offset;
        int end = offset + len;

        int t = src[ip] & 0xFF;
        boolean haveT = false;
        int state = 0;

        if (t > 17) {
            ip++;
            t -= 17;
            dst = ensure(dst, op + t);
            System.arraycopy(src, ip, dst, op, t);
            op += t;
            ip += t;
            t = src[ip++] & 0xFF;
            if (t < 16) {
                int dist = 1 + 0x0800 + (t >> 2) + ((src[ip++] & 0xFF) << 2);
                dst = copyMatch(dst, op, dist, 3);
                op += 3;
                int lit = src[ip - 2] & 3;
                if (lit > 0) {
                    dst = ensure(dst, op + lit);
                    System.arraycopy(src, ip, dst, op, lit);
                    op += lit;
                    ip += lit;
                    state = 4;
                } else {
                    state = 0;
                }
            } else {
                haveT = true;
            }
        }

        while (ip < end || haveT) {
            if (!haveT) {
                t = src[ip++] & 0xFF;
                if (t < 16) {
                    if (state == 0) {
                        if (t == 0) {
                            while (src[ip] == 0) {
                                t += 255;
                                ip++;
                            }
                            t += 15 + (src[ip++] & 0xFF);
                        }
                        t += 3;
                        dst = ensure(dst, op + t);
                        System.arraycopy(src, ip, dst, op, t);
                        op += t;
                        ip += t;
                        state = 4;
                        t = src[ip++] & 0xFF;
                        if (t < 16) {
                            int dist = 1 + 0x0800 + (t >> 2) + ((src[ip++] & 0xFF) << 2);
                            dst = copyMatch(dst, op, dist, 3);
                            op += 3;
                            int lit = src[ip - 2] & 3;
                            if (lit > 0) {
                                dst = ensure(dst, op + lit);
                                System.arraycopy(src, ip, dst, op, lit);
                                op += lit;
                                ip += lit;
                                state = 4;
                            } else {
                                state = 0;
                            }
                            continue;
                        }
                        // else fall through to match handling with t >= 16
                    } else {
                        int dist = 1 + (t >> 2) + ((src[ip++] & 0xFF) << 2);
                        dst = copyMatch(dst, op, dist, 2);
                        op += 2;
                        int lit = src[ip - 2] & 3;
                        if (lit > 0) {
                            dst = ensure(dst, op + lit);
                            System.arraycopy(src, ip, dst, op, lit);
                            op += lit;
                            ip += lit;
                            state = 4;
                        } else {
                            state = 0;
                        }
                        continue;
                    }
                }
            }
            haveT = false;

            int dist;
            int n;
            if (t >= 64) {
                dist = 1 + ((t >> 2) & 7) + ((src[ip++] & 0xFF) << 3);
                n = (t >> 5) - 1 + 2;
            } else if (t >= 32) {
                n = t & 31;
                if (n == 0) {
                    while (src[ip] == 0) {
                        n += 255;
                        ip++;
                    }
                    n += 31 + (src[ip++] & 0xFF);
                }
                n += 2;
                dist = 1 + ((src[ip] & 0xFF) >> 2) + ((src[ip + 1] & 0xFF) << 6);
                ip += 2;
            } else {
                dist = (t & 8) << 11;
                n = t & 7;
                if (n == 0) {
                    while (src[ip] == 0) {
                        n += 255;
                        ip++;
                    }
                    n += 7 + (src[ip++] & 0xFF);
                }
                n += 2;
                dist += ((src[ip] & 0xFF) >> 2) + ((src[ip + 1] & 0xFF) << 6);
                ip += 2;
                if (dist == 0) break; // EOF
                dist += 0x4000;
            }

            dst = copyMatch(dst, op, dist, n);
            op += n;
            int lit = src[ip - 2] & 3;
            if (lit > 0) {
                dst = ensure(dst, op + lit);
                System.arraycopy(src, ip, dst, op, lit);
                op += lit;
                ip += lit;
                state = 4;
            } else {
                state = 0;
            }
        }
        return Arrays.copyOf(dst, op);
    }

    private static byte[] ensure(byte[] buf, int need) {
        if (need <= buf.length) return buf;
        int cap = Math.max(need, buf.length * 2);
        return Arrays.copyOf(buf, cap);
    }

    private static byte[] copyMatch(byte[] dst, int op, int dist, int n) throws IOException {
        int p = op - dist;
        if (p < 0) throw new IOException("invalid LZO back-reference");
        dst = ensure(dst, op + n);
        for (int i = 0; i < n; i++) dst[op + i] = dst[p + i];
        return dst;
    }

    private static void writeGbxAtomic(File file, byte[] body) throws IOException {
        File parent = file.getParentFile();
        if (parent != null) parent.mkdirs();
        File tmp = new File(parent, file.getName() + ".tmp");
        byte[] gbx = encodeGbx(body);
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(gbx);
            fos.getFD().sync();
        }
        if (!tmp.renameTo(file)) {
            try (FileOutputStream fos = new FileOutputStream(file)) {
                fos.write(gbx);
                fos.getFD().sync();
            }
            tmp.delete();
        }
    }

    private static byte[] readFile(File f) throws IOException {
        byte[] b = new byte[(int) f.length()];
        try (FileInputStream fis = new FileInputStream(f)) {
            int off = 0;
            while (off < b.length) {
                int r = fis.read(b, off, b.length - off);
                if (r < 0) break;
                off += r;
            }
            return off == b.length ? b : Arrays.copyOf(b, off);
        }
    }

    private static int rd32(byte[] b, int o) {
        return (b[o] & 0xFF) | ((b[o + 1] & 0xFF) << 8)
                | ((b[o + 2] & 0xFF) << 16) | ((b[o + 3] & 0xFF) << 24);
    }

    private static void put32(byte[] b, int o, int v) {
        b[o]     = (byte) (v & 0xFF);
        b[o + 1] = (byte) ((v >>> 8) & 0xFF);
        b[o + 2] = (byte) ((v >>> 16) & 0xFF);
        b[o + 3] = (byte) ((v >>> 24) & 0xFF);
    }

    private static void wr32(ByteArrayOutputStream out, int v) {
        out.write(v & 0xFF);
        out.write((v >>> 8) & 0xFF);
        out.write((v >>> 16) & 0xFF);
        out.write((v >>> 24) & 0xFF);
    }

    private static int parseInt(String s, int def) {
        try { return Integer.parseInt(s); } catch (Exception e) { return def; }
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
