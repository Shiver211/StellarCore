package github.kasuminova.stellarcore.client.resource;

import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** A single open resource pack. Keep only GeckoLib candidates, not every name in a mod jar. */
public final class ZipAssetIndex {
    public interface Provider {
        ZipAssetIndex stellar_core$index(ZipFile zip);
    }

    private static final String ASSETS = "assets/";
    private final ZipFile source;
    private final Set<String> domains = new HashSet<>();
    private final List<String> animations = new ArrayList<>();
    private final List<String> geometry = new ArrayList<>();

    public ZipAssetIndex(ZipFile zip, Consumer<String> invalidDomain) {
        source = zip;
        Enumeration<? extends ZipEntry> entries = zip.entries();
        String previous = null;
        while (entries.hasMoreElements()) {
            String name = entries.nextElement().getName();
            if (!name.startsWith(ASSETS)) continue;
            // FileResourcePack's splitter omits empty path segments; GeckoLib uses literal paths.
            int start = ASSETS.length();
            while (start < name.length() && name.charAt(start) == '/') start++;
            if (start == name.length()) continue;
            int slash = name.indexOf('/', start);
            int end = slash < 0 ? name.length() : slash;
            if (previous == null || previous.length() != end - start || !name.startsWith(previous, start)) {
                previous = name.substring(start, end);
                if (previous.equals(previous.toLowerCase(Locale.ROOT))) domains.add(previous);
                else invalidDomain.accept(previous);
            }
            if (start != ASSETS.length() || slash < 0) continue;
            if (name.startsWith("animations/", slash + 1)) animations.add(name);
            else if (name.startsWith("geo/", slash + 1)) geometry.add(name);
        }
    }

    public boolean matches(ZipFile zip) {
        return source == zip;
    }

    public Set<String> domains() {
        return new HashSet<>(domains);
    }

    public boolean collect(String folder, Set<String> visible, Predicate<String> filter, BiConsumer<String, String> out) {
        List<String> paths;
        if ("animations".equals(folder)) paths = animations;
        else if ("geo".equals(folder)) paths = geometry;
        else return false;
        for (String name : paths) {
            int slash = name.indexOf('/', ASSETS.length());
            String domain = name.substring(ASSETS.length(), slash);
            if (visible.contains(domain) && filter.test(name)) out.accept(domain, name.substring(slash + 1));
        }
        return true;
    }
}
