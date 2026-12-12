package pl.kuba6000.ae2webintegration.core.icons;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTBase;
import net.minecraft.nbt.NBTTagCompound;

import com.google.common.reflect.TypeToken;
import com.google.gson.Gson;

import pl.kuba6000.ae2webintegration.core.AE2WebIntegration;
import pl.kuba6000.ae2webintegration.core.interfaces.IItemStack;

public class IconCache {

    private static final int NO_ICON = -1;

    private static Path atlasZipFile;

    /** Immutable snapshot of the loaded atlas, swapped atomically on reload. */
    private static final class AtlasState {

        final ZipFile zip;
        final Map<String, List<IconInfo>> byRegistry;
        final String version;
        final int size;

        AtlasState(ZipFile zip, Map<String, List<IconInfo>> byRegistry, String version, int size) {
            this.zip = zip;
            this.byRegistry = byRegistry;
            this.version = version;
            this.size = size;
        }
    }

    private static volatile AtlasState state = null;

    /** AE stack hashcode -> atlas element id (or NO_ICON). Cleared on every reload. */
    private static final ConcurrentHashMap<Integer, Integer> resolvedIcons = new ConcurrentHashMap<>();

    public static void init(final File configDir) {
        atlasZipFile = configDir.toPath()
            .resolve("ae2webintegration")
            .resolve("atlas.zip");
    }

    public static int loadCache() {
        AtlasState newState = null;
        int result;

        if (Files.exists(atlasZipFile)) {
            newState = loadAtlas(atlasZipFile);
            result = newState == null ? -1 : newState.size;
        } else {
            AE2WebIntegration.LOG.atWarn()
                .log(
                    "Error while loading icon cache : {} not found",
                    atlasZipFile.toFile()
                        .getAbsolutePath());
            result = -1;
        }

        AtlasState oldState = state;
        state = newState;
        resolvedIcons.clear();

        if (oldState != null) {
            try {
                oldState.zip.close();
            } catch (IOException e) {
                AE2WebIntegration.LOG.atWarn()
                    .withThrowable(e)
                    .log("Error while closing previous icon atlas");
            }
        }
        return result;
    }

    private static AtlasState loadAtlas(final Path zipPath) {
        ZipFile zip = null;
        try {
            zip = new ZipFile(zipPath.toFile());

            ZipEntry infoEntry = zip.getEntry("info.json");
            if (infoEntry == null) {
                throw new IOException("info.json not found inside " + zipPath);
            }
            byte[] infoBytes;
            try (InputStream is = zip.getInputStream(infoEntry)) {
                infoBytes = readAllBytes(is);
            }

            Type listType = new TypeToken<List<IconInfo>>() {}.getType();
            List<IconInfo> icons = new Gson().fromJson(new String(infoBytes, StandardCharsets.UTF_8), listType);
            if (icons == null) icons = Collections.emptyList();

            Map<String, List<IconInfo>> byRegistry = new HashMap<>();
            for (IconInfo info : icons) {
                if (info == null || info.registryName == null) continue;
                info.extractNbtInfos();
                byRegistry.computeIfAbsent(info.registryName, k -> new ArrayList<>(1))
                    .add(info);
            }

            CRC32 crc = new CRC32();
            crc.update(infoBytes);
            String version = String.format("%08x", crc.getValue());

            return new AtlasState(zip, byRegistry, version, icons.size());
        } catch (Exception e) {
            AE2WebIntegration.LOG.atError()
                .withThrowable(e)
                .log("Error while loading icon cache :");
            if (zip != null) {
                try {
                    zip.close();
                } catch (IOException ignored) {}
            }
            return null;
        }
    }

    public static boolean isActive() {
        AtlasState s = state;
        return s != null && s.size > 0;
    }

    /** Current atlas version, or null when no atlas is loaded. */
    public static String getVersion() {
        AtlasState s = state;
        return s == null ? null : s.version;
    }

    /**
     * Returns the icon key ("version/elementId") for the given stack, or null if no icon matches.
     * Must be called from the server thread (reads the underlying ItemStack).
     */
    public static String getIconKey(final IItemStack stack) {
        AtlasState s = state;
        if (s == null || stack == null) return null;

        int hash = stack.hashCode();
        Integer elementId = resolvedIcons.get(hash);
        if (elementId == null) {
            IconInfo info = resolve(s, stack.web$getItemStack());
            elementId = info == null ? NO_ICON : info.elementId;
            resolvedIcons.put(hash, elementId);
        }
        return elementId == NO_ICON ? null : s.version + "/" + elementId;
    }

    /**
     * Reads the PNG bytes of an atlas element. Thread-safe, can be called from HTTP threads.
     *
     * @return the PNG bytes, or null if the version does not match the loaded atlas or the element doesn't exist
     */
    public static byte[] readPng(final String version, final int elementId) {
        AtlasState s = state;
        if (s == null || !s.version.equals(version)) return null;

        try {
            ZipEntry entry = s.zip.getEntry(elementId + ".png");
            if (entry == null) return null;
            try (InputStream is = s.zip.getInputStream(entry)) {
                return readAllBytes(is);
            }
        } catch (Exception e) {
            // Can happen if the atlas is being reloaded concurrently
            AE2WebIntegration.LOG.atDebug()
                .withThrowable(e)
                .log("Error while reading texture {} from zip", elementId);
            return null;
        }
    }

    private static IconInfo resolve(final AtlasState s, final ItemStack toSearch) {
        if (toSearch == null || toSearch.getItem() == null
            || toSearch.getItem()
                .getRegistryName() == null)
            return null;

        // Search with registry name
        String nameToSearch = toSearch.getItem()
            .getRegistryName()
            .toString();
        List<IconInfo> listSearchByRegistry = s.byRegistry.get(nameToSearch);

        if (listSearchByRegistry == null || listSearchByRegistry.isEmpty()) {
            return null;
        } else if (listSearchByRegistry.size() == 1) {
            return listSearchByRegistry.get(0);
        }

        // Multiple elements have the same registry name, searching with damage value
        int damage = toSearch.getItemDamage();
        List<IconInfo> listSearchByDamage = new ArrayList<>();
        for (IconInfo info : listSearchByRegistry) {
            if (info.damageValue == damage) listSearchByDamage.add(info);
        }

        if (listSearchByDamage.isEmpty()) {
            // Instead of returning null, we return the first available texture by registry id
            return listSearchByRegistry.get(0);
        } else if (listSearchByDamage.size() == 1) {
            return listSearchByDamage.get(0);
        }

        // Multiples textures share the same damage value, searching with NBT
        NBTTagCompound itemTags = toSearch.getTagCompound();
        if (itemTags == null) {
            // first element returned by damage
            return listSearchByDamage.get(0);
        }

        // Score each candidate by the number of matching NBT keys, keep the best one (first wins on ties)
        IconInfo best = listSearchByDamage.get(0);
        int bestScore = -1;
        for (IconInfo iconInfo : listSearchByDamage) {
            if (iconInfo.nbtInfos == null) {
                if (bestScore < 0) {
                    best = iconInfo;
                    bestScore = 0;
                }
                continue;
            }
            int score = 0;
            for (String tagKey : itemTags.getKeySet()) {
                byte tagType = itemTags.getTagId(tagKey);
                try {
                    if (compareValue(itemTags, iconInfo.nbtInfos, tagKey, tagType)) {
                        score++;
                    }
                } catch (Exception ignore) {
                    AE2WebIntegration.LOG.atWarn()
                        .withThrowable(ignore)
                        .log("Error while comparing NBT (key: {}) for item {}", tagKey, nameToSearch);
                }
            }
            if (score > bestScore) {
                best = iconInfo;
                bestScore = score;
            }
        }

        return best;
    }

    private static boolean compareValue(NBTTagCompound a, NBTTagCompound b, String key, byte type) {
        switch (type) {
            case NBTType.BYTE:
                return a.getByte(key) == b.getByte(key);

            case NBTType.SHORT:
                return a.getShort(key) == b.getShort(key);

            case NBTType.INT:
                return a.getInteger(key) == b.getInteger(key);

            case NBTType.LONG:
                return a.getLong(key) == b.getLong(key);

            case NBTType.FLOAT:
                return a.getFloat(key) == b.getFloat(key);

            case NBTType.DOUBLE:
                return a.getDouble(key) == b.getDouble(key);

            case NBTType.STRING:
                return a.getString(key)
                    .equals(b.getString(key));

            case NBTType.COMPOUND:
                return a.getCompoundTag(key)
                    .equals(b.getCompoundTag(key));

            case NBTType.LIST:
                return a.getTagList(key, 0)
                    .equals(b.getTagList(key, 0));

            case NBTType.BYTE_ARRAY:
                return Arrays.equals(a.getByteArray(key), b.getByteArray(key));

            case NBTType.INT_ARRAY:
                return Arrays.equals(a.getIntArray(key), b.getIntArray(key));

            case NBTType.LONG_ARRAY:
                NBTBase tagA = a.getTag(key);
                NBTBase tagB = b.getTag(key);
                return tagA.equals(tagB);

            default:
                return false;
        }
    }

    public static final class NBTType {

        public static final byte END = 0;
        public static final byte BYTE = 1;
        public static final byte SHORT = 2;
        public static final byte INT = 3;
        public static final byte LONG = 4;
        public static final byte FLOAT = 5;
        public static final byte DOUBLE = 6;
        public static final byte BYTE_ARRAY = 7;
        public static final byte STRING = 8;
        public static final byte LIST = 9;
        public static final byte COMPOUND = 10;
        public static final byte INT_ARRAY = 11;
        public static final byte LONG_ARRAY = 12;

        private NBTType() {}
    }

    private static byte[] readAllBytes(final InputStream is) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        byte[] buffer = new byte[8192];
        int len;
        while ((len = is.read(buffer)) != -1) {
            out.write(buffer, 0, len);
        }

        return out.toByteArray();
    }
}
