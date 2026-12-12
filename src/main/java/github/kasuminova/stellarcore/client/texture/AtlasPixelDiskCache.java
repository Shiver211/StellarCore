package github.kasuminova.stellarcore.client.texture;

import com.google.common.hash.Hasher;
import com.google.common.hash.Hashing;
import github.kasuminova.stellarcore.client.cache.ParallelChunkCodec;
import github.kasuminova.stellarcore.client.cache.StartupPackFingerprint;
import github.kasuminova.stellarcore.client.model.bakedcache.BakedModelDiskCache;
import github.kasuminova.stellarcore.common.config.StellarCoreConfig;
import github.kasuminova.stellarcore.common.config.category.Performance;
import github.kasuminova.stellarcore.common.util.StellarLog;
import github.kasuminova.stellarcore.mixin.minecraft.atlaspixelcache.AccessorTextureAtlasSprite;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.Stitcher;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.renderer.texture.TextureMap;
import net.minecraft.client.renderer.texture.TextureUtil;
import net.minecraft.client.resources.IResourceManager;
import net.minecraft.client.resources.data.AnimationFrame;
import net.minecraft.client.resources.data.AnimationMetadataSection;
import net.minecraft.util.ResourceLocation;
import net.minecraftforge.fml.client.FMLClientHandler;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * 跨启动主贴图图集（blocks/items TextureMap）像素与 Mipmap 磁盘缓存。
 *
 * 原理：
 * 1. 冷启动时在 finishLoading 末尾将拼合后的全图集各 Mipmap 层像素、标准精灵元数据、
 *    动画精灵额外帧、Actinium/Embeddium 透明度等级与缺失精灵表并行分块压缩落盘。
 * 2. 热启动按全局指纹和纹理配置预解码，注册后按名称匹配并校验布局：
 *    - 完全跳过 46,000+ 张标准 PNG 的磁盘读取、解码、getRGB、Actinium 透明边缘处理与 Mipmap 生成；
 *    - 并行从图集金字塔切片恢复每个精灵的 framesTextureData（保证 FoamFix Dynamic3DItemModel 等读取帧像素 100% 兼容）；
 *    - 校验 Stitcher 布局与缓存一致后，整张 8192x4096 图集一次上传 GPU，跳过 46,000+ 次逐精灵 glTexSubImage2D；
 *    - 自定义加载器精灵（hasCustomLoader=true，如 TCon/Betweenlands/Clock/Compass）仍走原版加载与叠加上传。
 */
public final class AtlasPixelDiskCache {

    private static final int MAGIC = 0x53434150; // 'SCAP'
    private static final int FORMAT_VERSION = 3;
    private static final String CACHE_FILE_NAME = "stellarcore-atlas-pixels.dat";
    private static final String LOG_PREFIX = "[StellarCore-AtlasPixelCache] ";

    private static final EmbeddiumTransparencyAccess TRANSPARENCY = EmbeddiumTransparencyAccess.init();

    private static CompletableFuture<DecodedAtlas> pendingRead;
    private static String pendingKey;
    private static volatile AtlasSession active;
    private static volatile boolean startupConsumed;

    private AtlasPixelDiskCache() {}

    public static boolean isEnabled() {
        Performance.Vanilla cfg = StellarCoreConfig.PERFORMANCE.vanilla;
        return cfg.atlasPixelDiskCache
                && cfg.parallelTextureLoad
                && cfg.stitcherCache
                && !FMLClientHandler.instance().hasOptifine();
    }

    public static void preload(Path gameDir) {
        if (isEnabled()) StartupPackFingerprint.preload(gameDir);
    }

    /** 仅在主线程确认资源来源后预解码；后台不访问 Sprite 或 GL。 */
    public static void beginDecode(IResourceManager manager) {
        if (startupConsumed || pendingRead != null || !isEnabled()) return;
        Minecraft mc = Minecraft.getMinecraft();
        if (mc.gameSettings == null || mc.getResourceManager() != manager) return;
        String fp = StartupPackFingerprint.resolve(manager);
        if (fp == null) return;
        String key = buildHeaderKey(fp, mc.gameSettings.mipmapLevels, mc.gameSettings.anaglyph);
        Path file = StartupPackFingerprint.gameDir().resolve("cache").resolve(CACHE_FILE_NAME);
        pendingKey = key;
        pendingRead = CompletableFuture.supplyAsync(() -> readAtlas(file, key));
    }

    private static DecodedAtlas readAtlas(Path file, String key) {
        long start = System.nanoTime();
        try {
            ParallelChunkCodec.CompressedBlob blob = ParallelChunkCodec.readCompressed(file, MAGIC, FORMAT_VERSION, key);
            if (blob == null || !key.equals(blob.headerKey())) return null;
            try (DataInputStream in = blob.openStream()) {
                DecodedAtlas decoded = decodeAtlas(in);
                if (in.read() != -1) throw new IOException("Trailing atlas data");
                StellarLog.LOG.info(LOG_PREFIX + "Decoded {} MiB in {}ms.", blob.totalLength() >>> 20, elapsedMs(start));
                return decoded;
            }
        } catch (IOException | RuntimeException failure) {
            StellarLog.LOG.warn(LOG_PREFIX + "Cannot read atlas, rebuilding.", failure);
            return null;
        }
    }
    /**
     * 在 TextureMap.loadSprites 注册完所有精灵后调用。
     * @return true 表示热命中并已并行恢复标准精灵，调用方可跳过原 ParallelTextureLoad PNG 预读。
     */
    public static boolean tryBeginAtlas(
            TextureMap map,
            IResourceManager resourceManager,
            Map<String, TextureAtlasSprite> registeredSprites,
            int mipmapLevels,
            Function<TextureAtlasSprite, ResourceLocation> locationResolver
    ) {
        if (startupConsumed || !isEnabled() || !FMLClientHandler.instance().isLoading()) {
            return false;
        }
        Minecraft mc = Minecraft.getMinecraft();
        if (mc == null || mc.getTextureMapBlocks() != map || mc.getResourceManager() != resourceManager) {
            return false;
        }
        startupConsumed = true;

        long start = System.nanoTime();
        String globalFp = StartupPackFingerprint.resolve(resourceManager);
        if (globalFp == null || globalFp.isEmpty()) {
            pendingRead = null;
            return false;
        }

        // 不把动态注册的自定义精灵数量绑死进头部签名，避免 1~2 个动态精灵波动导致整份 44k 图集缓存失效；
        // 图集坐标一致性由 onAtlasAllocated 逐精灵校验，未命中的新精灵会自动回退原版加载。
        String expectedHeader = buildHeaderKey(globalFp, mipmapLevels, mc.gameSettings != null && mc.gameSettings.anaglyph);
        Path cacheFile = StartupPackFingerprint.gameDir().resolve("cache").resolve(CACHE_FILE_NAME);

        CompletableFuture<DecodedAtlas> future = pendingRead;
        pendingRead = null;
        try {
            DecodedAtlas decoded = future != null && expectedHeader.equals(pendingKey)
                    ? future.join() : readAtlas(cacheFile, expectedHeader);
            if (decoded != null && decoded.mipmapLevels == mipmapLevels) {
                AtlasSession session = hydrateWarmSession(map, resourceManager, registeredSprites, locationResolver, decoded);
                active = session;
                StellarLog.LOG.info(LOG_PREFIX + "Warm atlas HIT: {}x{} (mips={}), hydrated {} sprites ({} missing skipped, {} custom), wait + hydration {}ms.",
                        decoded.atlasWidth, decoded.atlasHeight, mipmapLevels,
                        session.cachedSprites.size(), session.missingSprites.size(), session.customSpriteCount, elapsedMs(start));
                return true;
            }
        } catch (RuntimeException failure) {
            StellarLog.LOG.warn(LOG_PREFIX + "Failed to restore atlas, rebuilding.", failure);
        }

        // 冷启动记录会话：记录哪些精灵使用了 customLoader，便于 finishLoading 时精确落盘
        Set<String> customNames = Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());
        registeredSprites.values().parallelStream().forEach(sprite -> {
            try {
                ResourceLocation loc = locationResolver.apply(sprite);
                if (sprite.hasCustomLoader(resourceManager, loc)) {
                    customNames.add(sprite.getIconName());
                }
            } catch (Throwable ignored) {
                customNames.add(sprite.getIconName());
            }
        });
        active = AtlasSession.cold(map, cacheFile, expectedHeader, mipmapLevels, customNames, registeredSprites.keySet());
        return false;
    }

    public static boolean isWarmSpriteCached(TextureMap map, TextureAtlasSprite sprite) {
        AtlasSession s = active;
        return s != null && s.map == map && s.warm && s.cachedSprites.contains(sprite);
    }

    public static boolean isWarmSpriteMissing(TextureMap map, TextureAtlasSprite sprite) {
        AtlasSession s = active;
        return s != null && s.map == map && s.warm && s.missingSprites.contains(sprite);
    }

    /**
     * 在 TextureUtil.allocateTextureImpl 之后调用：校验图集布局一致后整张图集一次上传 GPU。
     */
    public static void onAtlasAllocated(TextureMap map, Stitcher stitcher, int mipmapLevels) {
        AtlasSession s = active;
        if (s == null || s.map != map || !s.warm || s.decoded == null) {
            return;
        }
        DecodedAtlas d = s.decoded;
        if (stitcher.getCurrentWidth() != d.atlasWidth
                || stitcher.getCurrentHeight() != d.atlasHeight
                || mipmapLevels != d.mipmapLevels) {
            StellarLog.LOG.warn(LOG_PREFIX + "Stitched atlas dimensions changed ({}x{} vs cached {}x{}), falling back to per-sprite upload.",
                    stitcher.getCurrentWidth(), stitcher.getCurrentHeight(), d.atlasWidth, d.atlasHeight);
            return;
        }

        List<TextureAtlasSprite> slots = stitcher.getStichSlots();
        for (TextureAtlasSprite sp : slots) {
            if (!s.cachedSprites.contains(sp)) {
                continue;
            }
            SpriteMeta meta = d.metaByName.get(sp.getIconName());
            if (meta == null
                    || meta.originX != sp.getOriginX()
                    || meta.originY != sp.getOriginY()
                    || meta.width != sp.getIconWidth()
                    || meta.height != sp.getIconHeight()
                    || ((AccessorTextureAtlasSprite) sp).stellar_core$isRotated()) {
                StellarLog.LOG.warn(LOG_PREFIX + "Sprite `{}` stitch position changed, falling back to per-sprite upload.", sp.getIconName());
                return;
            }
        }

        long start = System.nanoTime();
        TextureUtil.uploadTextureMipmap(d.atlasMipLevels, d.atlasWidth, d.atlasHeight, 0, 0, false, false);
        s.bulkUploaded = true;
        StellarLog.LOG.info(LOG_PREFIX + "Uploaded full {}x{} mipmap pyramid in {}ms (skipping {} per-sprite GPU uploads).",
                d.atlasWidth, d.atlasHeight, elapsedMs(start), s.cachedSprites.size());
    }

    public static boolean shouldSkipPerSpriteUpload(TextureMap map, TextureAtlasSprite sprite) {
        AtlasSession s = active;
        return s != null && s.map == map && s.warm && s.bulkUploaded && s.cachedSprites.contains(sprite);
    }

    /**
     * 在 finishLoading 尾部（onTextureStitchedPost 前）调用：释放热缓存或捕获冷启动图集并延迟落盘。
     */
    public static void finishAtlas(TextureMap map, Stitcher stitcher, Map<String, TextureAtlasSprite> uploadedSprites, TextureAtlasSprite missingSprite) {
        AtlasSession s = active;
        if (s == null || s.map != map) {
            return;
        }
        active = null;
        if (s.warm) {
            s.decoded = null;
            return;
        }

        // 冷启动：快速在内存并行拼合全图集金字塔 + 精灵元数据，再延后到模型重载完成后压缩写盘
        long start = System.nanoTime();
        int atlasW = stitcher.getCurrentWidth();
        int atlasH = stitcher.getCurrentHeight();
        int mips = s.mipmapLevels;
        if (atlasW <= 0 || atlasH <= 0) {
            return;
        }

        try {
            int[][] atlasLevels = allocateAtlasPyramid(atlasW, atlasH, mips);
            List<TextureAtlasSprite> spritesToSave = new ArrayList<>(uploadedSprites.size());
            Set<String> uploadedNames = new HashSet<>(uploadedSprites.size());

            for (TextureAtlasSprite sp : uploadedSprites.values()) {
                uploadedNames.add(sp.getIconName());
                if (sp == missingSprite) continue;
                if (s.customSpriteNames.contains(sp.getIconName())) continue;
                if (((AccessorTextureAtlasSprite) sp).stellar_core$isRotated()) continue;
                if (sp.getFrameCount() <= 0 || sp.getIconWidth() <= 0 || sp.getIconHeight() <= 0) continue;
                if (sp.getOriginX() < 0 || sp.getOriginY() < 0
                        || sp.getOriginX() + sp.getIconWidth() > atlasW
                        || sp.getOriginY() + sp.getIconHeight() > atlasH) continue;
                spritesToSave.add(sp);
            }

            // 缺失的标准精灵集合
            List<String> missingNames = new ArrayList<>();
            for (String regName : s.registeredNames) {
                if (!uploadedNames.contains(regName) && !s.customSpriteNames.contains(regName)) {
                    missingNames.add(regName);
                }
            }

            // 并行将每个标准精灵的 Frame 0 各 Mip 层写入全图集缓冲，同时抓取元数据与动画额外帧
            SpriteCapture[] captures = new SpriteCapture[spritesToSave.size()];
            java.util.stream.IntStream.range(0, spritesToSave.size()).parallel().forEach(idx -> {
                TextureAtlasSprite sp = spritesToSave.get(idx);
                int[][] frame0 = sp.getFrameTextureData(0);
                if (frame0 == null || frame0.length == 0 || frame0[0] == null) {
                    return;
                }
                int w = sp.getIconWidth();
                int h = sp.getIconHeight();
                int ox = sp.getOriginX();
                int oy = sp.getOriginY();
                blitSpriteToAtlas(frame0, w, h, ox, oy, atlasLevels, atlasW, atlasH, mips);

                byte transparency = TRANSPARENCY.readOrdinal(sp);
                AnimationMetadataSection anim = ((AccessorTextureAtlasSprite) sp).stellar_core$getAnimationMetadata();
                int frameCount = sp.getFrameCount();
                int[][][] extraFrames = null;
                if (frameCount > 1) {
                    extraFrames = new int[frameCount - 1][][];
                    for (int f = 1; f < frameCount; f++) {
                        int[][] fd = sp.getFrameTextureData(f);
                        if (fd != null) {
                            int[][] copy = new int[fd.length][];
                            for (int lv = 0; lv < fd.length; lv++) {
                                copy[lv] = fd[lv] == null ? null : Arrays.copyOf(fd[lv], fd[lv].length);
                            }
                            extraFrames[f - 1] = copy;
                        }
                    }
                }
                captures[idx] = new SpriteCapture(sp.getIconName(), w, h, ox, oy, transparency, anim, frameCount, extraFrames);
            });

            List<SpriteCapture> validCaptures = new ArrayList<>(captures.length);
            for (SpriteCapture c : captures) {
                if (c != null) validCaptures.add(c);
            }
            long captureMs = elapsedMs(start);
            StellarLog.LOG.info(LOG_PREFIX + "Captured {}x{} atlas ({} sprites, {} missing) in {}ms; deferring disk write.",
                    atlasW, atlasH, validCaptures.size(), missingNames.size(), captureMs);

            final Path cacheFile = s.cacheFile;
            final String headerKey = s.headerKey;
            Runnable saveTask = () -> {
                long saveStart = System.nanoTime();
                try {
                    int bytes = ParallelChunkCodec.writeStream(cacheFile, MAGIC, FORMAT_VERSION, headerKey,
                            out -> encodeAtlas(out, atlasW, atlasH, mips, atlasLevels, validCaptures, missingNames));
                    StellarLog.LOG.info(LOG_PREFIX + "Saved atlas pixel cache ({} MiB raw) in {}ms.",
                            String.format("%.1f", bytes / (1024.0 * 1024.0)), elapsedMs(saveStart));
                } catch (Throwable t) {
                    StellarLog.LOG.warn(LOG_PREFIX + "Failed to save atlas pixel cache.", t);
                }
            };
            if (BakedModelDiskCache.active() != null) {
                StartupPackFingerprint.deferSave(saveTask);
            } else {
                CompletableFuture.runAsync(saveTask);
            }
        } catch (Throwable t) {
            StellarLog.LOG.warn(LOG_PREFIX + "Failed to capture cold atlas pixels.", t);
        }
    }

    private static AtlasSession hydrateWarmSession(
            TextureMap map,
            IResourceManager resourceManager,
            Map<String, TextureAtlasSprite> registeredSprites,
            Function<TextureAtlasSprite, ResourceLocation> locationResolver,
            DecodedAtlas decoded
    ) {
        Set<TextureAtlasSprite> cached = Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());
        Set<TextureAtlasSprite> missing = Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());
        java.util.concurrent.atomic.AtomicInteger customCount = new java.util.concurrent.atomic.AtomicInteger();
        Set<String> missingNameSet = new ObjectOpenHashSet<>(decoded.missingNames);

        registeredSprites.values().parallelStream().forEach(sprite -> {
            String name = sprite.getIconName();
            ResourceLocation loc = locationResolver.apply(sprite);
            if (sprite.hasCustomLoader(resourceManager, loc) || !sprite.getDependencies().isEmpty()) {
                customCount.incrementAndGet();
                return;
            }
            if (missingNameSet.contains(name)) {
                missing.add(sprite);
                return;
            }
            SpriteMeta meta = decoded.metaByName.get(name);
            if (meta == null) {
                return;
            }

            sprite.setIconWidth(meta.width);
            sprite.setIconHeight(meta.height);
            ((AccessorTextureAtlasSprite) sprite).stellar_core$setAnimationMetadata(meta.animation);

            int[][] frame0 = sliceSpriteFromAtlas(
                    decoded.atlasMipLevels, decoded.atlasWidth, decoded.atlasHeight, decoded.mipmapLevels,
                    meta.originX, meta.originY, meta.width, meta.height
            );
            List<int[][]> frames = new ArrayList<>(Math.max(1, meta.frameCount));
            frames.add(frame0);
            if (meta.extraFrames != null) {
                Collections.addAll(frames, meta.extraFrames);
            }
            sprite.setFramesTextureData(frames);

            if (meta.transparencyOrdinal >= 0) {
                TRANSPARENCY.writeOrdinal(sprite, meta.transparencyOrdinal);
            }
            cached.add(sprite);
        });

        return AtlasSession.warm(map, decoded, new ReferenceOpenHashSet<>(cached), new ReferenceOpenHashSet<>(missing), customCount.get());
    }

    static int[][] allocateAtlasPyramid(int atlasW, int atlasH, int mipmapLevels) {
        int[][] levels = new int[mipmapLevels + 1][];
        for (int lvl = 0; lvl <= mipmapLevels; lvl++) {
            int w = atlasW >> lvl;
            int h = atlasH >> lvl;
            levels[lvl] = (w > 0 && h > 0) ? new int[w * h] : new int[0];
        }
        return levels;
    }

    static void blitSpriteToAtlas(
            int[][] frame0, int spriteW, int spriteH, int originX, int originY,
            int[][] atlasLevels, int atlasW, int atlasH, int mipmapLevels
    ) {
        int maxLvl = Math.min(mipmapLevels, frame0.length - 1);
        for (int lvl = 0; lvl <= maxLvl; lvl++) {
            int[] src = frame0[lvl];
            int sw = spriteW >> lvl;
            int sh = spriteH >> lvl;
            int aw = atlasW >> lvl;
            int ah = atlasH >> lvl;
            if (src == null || sw <= 0 || sh <= 0 || aw <= 0 || ah <= 0) break;
            if (src.length < sw * sh) break;
            int ox = originX >> lvl;
            int oy = originY >> lvl;
            if (ox + sw > aw || oy + sh > ah) break;
            int[] dst = atlasLevels[lvl];
            for (int row = 0; row < sh; row++) {
                System.arraycopy(src, row * sw, dst, (oy + row) * aw + ox, sw);
            }
        }
    }

    static int[][] sliceSpriteFromAtlas(
            int[][] atlasLevels, int atlasW, int atlasH, int mipmapLevels,
            int originX, int originY, int spriteW, int spriteH
    ) {
        int[][] frame0 = new int[mipmapLevels + 1][];
        for (int lvl = 0; lvl <= mipmapLevels; lvl++) {
            int sw = spriteW >> lvl;
            int sh = spriteH >> lvl;
            int aw = atlasW >> lvl;
            int ah = atlasH >> lvl;
            if (sw <= 0 || sh <= 0 || aw <= 0 || ah <= 0) {
                frame0[lvl] = new int[0];
                continue;
            }
            int ox = originX >> lvl;
            int oy = originY >> lvl;
            int[] src = atlasLevels[lvl];
            int[] dst = new int[sw * sh];
            for (int row = 0; row < sh; row++) {
                System.arraycopy(src, (oy + row) * aw + ox, dst, row * sw, sw);
            }
            frame0[lvl] = dst;
        }
        return frame0;
    }

    static byte[] encodeAtlas(
            int atlasW, int atlasH, int mipmapLevels,
            int[][] atlasLevels, List<SpriteCapture> sprites, List<String> missingNames
    ) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        encodeAtlas(new DataOutputStream(baos), atlasW, atlasH, mipmapLevels, atlasLevels, sprites, missingNames);
        return baos.toByteArray();
    }

    static void encodeAtlas(DataOutputStream out, int atlasW, int atlasH, int mipmapLevels,
                            int[][] atlasLevels, List<SpriteCapture> sprites, List<String> missingNames) throws IOException {
        byte[] scratch = new byte[65536];
        out.writeInt(atlasW);
        out.writeInt(atlasH);
        out.writeInt(mipmapLevels);

        // 1. 缺失精灵表
        out.writeInt(missingNames.size());
        for (String m : missingNames) {
            out.writeUTF(m);
        }

        // 2. 标准精灵元数据与动画额外帧
        out.writeInt(sprites.size());
        for (SpriteCapture c : sprites) {
            out.writeUTF(c.iconName);
            out.writeInt(c.width);
            out.writeInt(c.height);
            out.writeInt(c.originX);
            out.writeInt(c.originY);
            out.writeByte(c.transparencyOrdinal);
            out.writeInt(c.frameCount);
            writeAnimationMetadata(out, c.animation);

            int extraCount = c.extraFrames == null ? 0 : c.extraFrames.length;
            out.writeInt(extraCount);
            for (int f = 0; f < extraCount; f++) {
                int[][] frame = c.extraFrames[f];
                if (frame == null) {
                    out.writeInt(0);
                } else {
                    out.writeInt(frame.length);
                    for (int[] lvlData : frame) {
                        writeIntArrayFast(out, lvlData, scratch);
                    }
                }
            }
        }

        // 3. 全图集各 Mipmap 层原始像素
        for (int lvl = 0; lvl <= mipmapLevels; lvl++) {
            writeIntArrayFast(out, atlasLevels[lvl], scratch);
        }
    }

    static DecodedAtlas decodeAtlas(byte[] payload) throws IOException {
        return decodeAtlas(new DataInputStream(new ByteArrayInputStream(payload)));
    }

    static DecodedAtlas decodeAtlas(DataInputStream in) throws IOException {
        byte[] scratch = new byte[65536];
        int atlasW = in.readInt();
        int atlasH = in.readInt();
        int mipmapLevels = in.readInt();

        int missingCount = in.readInt();
        String[] missingNames = new String[missingCount];
        for (int i = 0; i < missingCount; i++) {
            missingNames[i] = in.readUTF();
        }

        int spriteCount = in.readInt();
        Map<String, SpriteMeta> metaByName = new HashMap<>(spriteCount * 4 / 3 + 16);
        for (int i = 0; i < spriteCount; i++) {
            String name = in.readUTF();
            int w = in.readInt();
            int h = in.readInt();
            int ox = in.readInt();
            int oy = in.readInt();
            byte trans = in.readByte();
            int frameCount = in.readInt();
            AnimationMetadataSection anim = readAnimationMetadata(in);

            int extraCount = in.readInt();
            int[][][] extraFrames = extraCount == 0 ? null : new int[extraCount][][];
            for (int f = 0; f < extraCount; f++) {
                int lvlCount = in.readInt();
                if (lvlCount == 0) {
                    extraFrames[f] = null;
                } else {
                    int[][] frame = new int[lvlCount][];
                    for (int lv = 0; lv < lvlCount; lv++) {
                        frame[lv] = readIntArrayFast(in, scratch);
                    }
                    extraFrames[f] = frame;
                }
            }
            metaByName.put(name, new SpriteMeta(name, w, h, ox, oy, trans, anim, frameCount, extraFrames));
        }

        int[][] atlasLevels = new int[mipmapLevels + 1][];
        for (int lvl = 0; lvl <= mipmapLevels; lvl++) {
            atlasLevels[lvl] = readIntArrayFast(in, scratch);
            if (atlasLevels[lvl] == null || atlasLevels[lvl].length != (long) (atlasW >> lvl) * (atlasH >> lvl)) {
                throw new IOException("Invalid atlas level " + lvl);
            }
        }

        return new DecodedAtlas(atlasW, atlasH, mipmapLevels, missingNames, metaByName, atlasLevels);
    }

    private static void writeAnimationMetadata(DataOutputStream out, AnimationMetadataSection anim) throws IOException {
        if (anim == null) {
            out.writeBoolean(false);
            return;
        }
        out.writeBoolean(true);
        out.writeInt(anim.getFrameWidth());
        out.writeInt(anim.getFrameHeight());
        out.writeInt(anim.getFrameTime());
        out.writeBoolean(anim.isInterpolate());
        int count = anim.getFrameCount();
        out.writeInt(count);
        for (int i = 0; i < count; i++) {
            out.writeInt(anim.getFrameIndex(i));
            boolean hasTime = anim.frameHasTime(i);
            out.writeBoolean(hasTime);
            if (hasTime) {
                out.writeInt(anim.getFrameTimeSingle(i));
            }
        }
    }

    private static AnimationMetadataSection readAnimationMetadata(DataInputStream in) throws IOException {
        if (!in.readBoolean()) {
            return null;
        }
        int fw = in.readInt();
        int fh = in.readInt();
        int ft = in.readInt();
        boolean interp = in.readBoolean();
        int count = in.readInt();
        List<AnimationFrame> frames = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            int idx = in.readInt();
            boolean hasTime = in.readBoolean();
            frames.add(hasTime ? new AnimationFrame(idx, in.readInt()) : new AnimationFrame(idx));
        }
        return new AnimationMetadataSection(frames, fw, fh, ft, interp);
    }

    private static void writeIntArrayFast(DataOutputStream out, int[] data, byte[] buf) throws IOException {
        if (data == null) {
            out.writeInt(-1);
            return;
        }
        out.writeInt(data.length);
        if (data.length == 0) {
            return;
        }
        int intsPerChunk = buf.length / 4;
        ByteBuffer bb = ByteBuffer.wrap(buf);
        IntBuffer ib = bb.asIntBuffer();
        int off = 0;
        while (off < data.length) {
            int count = Math.min(intsPerChunk, data.length - off);
            ib.clear();
            ib.put(data, off, count);
            out.write(buf, 0, count * 4);
            off += count;
        }
    }

    private static int[] readIntArrayFast(DataInputStream in, byte[] buf) throws IOException {
        int len = in.readInt();
        if (len < 0) return null;
        if (len == 0) return new int[0];
        int[] data = new int[len];
        int intsPerChunk = buf.length / 4;
        IntBuffer ib = ByteBuffer.wrap(buf).asIntBuffer();
        int off = 0;
        while (off < len) {
            int count = Math.min(intsPerChunk, len - off);
            in.readFully(buf, 0, count * 4);
            ib.clear();
            ib.get(data, off, count);
            off += count;
        }
        return data;
    }

    static String hashSpriteNames(Set<String> names) {
        String[] sorted = names.toArray(new String[0]);
        Arrays.sort(sorted);
        Hasher hasher = Hashing.sha256().newHasher();
        hasher.putInt(sorted.length);
        for (String n : sorted) {
            byte[] b = n.getBytes(StandardCharsets.UTF_8);
            hasher.putInt(b.length);
            hasher.putBytes(b);
        }
        return hasher.hash().toString();
    }

    static String buildHeaderKey(String globalFp, int mipmapLevels, boolean anaglyph) {
        return globalFp + "|" + mipmapLevels + "|" + (anaglyph ? "1" : "0") + "|" + (TRANSPARENCY.available ? "E1" : "E0");
    }

    private static long elapsedMs(long startNano) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNano);
    }

    private static final class AtlasSession {
        final TextureMap map;
        final boolean warm;

        // Warm fields
        DecodedAtlas decoded;
        final Set<TextureAtlasSprite> cachedSprites;
        final Set<TextureAtlasSprite> missingSprites;
        final int customSpriteCount;
        boolean bulkUploaded;

        // Cold fields
        final Path cacheFile;
        final String headerKey;
        final int mipmapLevels;
        final Set<String> customSpriteNames;
        final Set<String> registeredNames;

        private AtlasSession(
                TextureMap map, boolean warm, DecodedAtlas decoded,
                Set<TextureAtlasSprite> cachedSprites, Set<TextureAtlasSprite> missingSprites, int customSpriteCount,
                Path cacheFile, String headerKey, int mipmapLevels, Set<String> customSpriteNames, Set<String> registeredNames
        ) {
            this.map = map;
            this.warm = warm;
            this.decoded = decoded;
            this.cachedSprites = cachedSprites;
            this.missingSprites = missingSprites;
            this.customSpriteCount = customSpriteCount;
            this.cacheFile = cacheFile;
            this.headerKey = headerKey;
            this.mipmapLevels = mipmapLevels;
            this.customSpriteNames = customSpriteNames;
            this.registeredNames = registeredNames;
        }

        static AtlasSession warm(TextureMap map, DecodedAtlas decoded, Set<TextureAtlasSprite> cached, Set<TextureAtlasSprite> missing, int customCount) {
            return new AtlasSession(map, true, decoded, cached, missing, customCount, null, null, decoded.mipmapLevels, null, null);
        }

        static AtlasSession cold(TextureMap map, Path cacheFile, String headerKey, int mipmapLevels, Set<String> customNames, Set<String> registered) {
            return new AtlasSession(map, false, null, Collections.emptySet(), Collections.emptySet(), 0,
                    cacheFile, headerKey, mipmapLevels, customNames, new HashSet<>(registered));
        }
    }

    static final class SpriteCapture {
        final String iconName;
        final int width, height, originX, originY;
        final byte transparencyOrdinal;
        final AnimationMetadataSection animation;
        final int frameCount;
        final int[][][] extraFrames;

        SpriteCapture(String iconName, int width, int height, int originX, int originY,
                      byte transparencyOrdinal, AnimationMetadataSection animation, int frameCount, int[][][] extraFrames) {
            this.iconName = iconName;
            this.width = width;
            this.height = height;
            this.originX = originX;
            this.originY = originY;
            this.transparencyOrdinal = transparencyOrdinal;
            this.animation = animation;
            this.frameCount = frameCount;
            this.extraFrames = extraFrames;
        }
    }

    static final class SpriteMeta {
        final String iconName;
        final int width, height, originX, originY;
        final byte transparencyOrdinal;
        final AnimationMetadataSection animation;
        final int frameCount;
        final int[][][] extraFrames;

        SpriteMeta(String iconName, int width, int height, int originX, int originY,
                   byte transparencyOrdinal, AnimationMetadataSection animation, int frameCount, int[][][] extraFrames) {
            this.iconName = iconName;
            this.width = width;
            this.height = height;
            this.originX = originX;
            this.originY = originY;
            this.transparencyOrdinal = transparencyOrdinal;
            this.animation = animation;
            this.frameCount = frameCount;
            this.extraFrames = extraFrames;
        }
    }

    static final class DecodedAtlas {
        final int atlasWidth, atlasHeight, mipmapLevels;
        final String[] missingNames;
        final Map<String, SpriteMeta> metaByName;
        final int[][] atlasMipLevels;

        DecodedAtlas(int atlasWidth, int atlasHeight, int mipmapLevels,
                     String[] missingNames, Map<String, SpriteMeta> metaByName, int[][] atlasMipLevels) {
            this.atlasWidth = atlasWidth;
            this.atlasHeight = atlasHeight;
            this.mipmapLevels = mipmapLevels;
            this.missingNames = missingNames;
            this.metaByName = metaByName;
            this.atlasMipLevels = atlasMipLevels;
        }
    }

    /**
     * 兼容 Actinium / Celeritas / Embeddium 添加到 TextureAtlasSprite 的透明度分级字段。
     */
    private static final class EmbeddiumTransparencyAccess {
        final boolean available;
        final Field field;
        final Object[] constants;

        private EmbeddiumTransparencyAccess(Field field, Object[] constants) {
            this.available = field != null && constants != null;
            this.field = field;
            this.constants = constants;
        }

        static EmbeddiumTransparencyAccess init() {
            try {
                Field f = TextureAtlasSprite.class.getDeclaredField("embeddium$transparencyLevel");
                f.setAccessible(true);
                Object[] c = f.getType().getEnumConstants();
                return new EmbeddiumTransparencyAccess(f, c);
            } catch (Throwable ignored) {
                return new EmbeddiumTransparencyAccess(null, null);
            }
        }

        byte readOrdinal(TextureAtlasSprite sprite) {
            if (!available) return -1;
            try {
                Object val = field.get(sprite);
                if (val instanceof Enum<?>) {
                    return (byte) ((Enum<?>) val).ordinal();
                }
            } catch (Throwable ignored) {
            }
            return -1;
        }

        void writeOrdinal(TextureAtlasSprite sprite, byte ordinal) {
            if (!available || ordinal < 0 || ordinal >= constants.length) return;
            try {
                field.set(sprite, constants[ordinal]);
            } catch (Throwable ignored) {
            }
        }
    }
}
