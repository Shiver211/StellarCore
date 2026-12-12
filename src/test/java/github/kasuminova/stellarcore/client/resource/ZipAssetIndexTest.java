package github.kasuminova.stellarcore.client.resource;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.*;

public class ZipAssetIndexTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    @Test public void retainsPackOrderAndPassesFullPathsToGeckoPredicates() throws Exception {
        File file = temp.newFile();
        try (ZipOutputStream out = new ZipOutputStream(new FileOutputStream(file))) {
            for (String name : Arrays.asList("assets/", "assets/Upper/geo/a.json", "assets//other/geo/extra.json",
                    "assets/z/geo/sub/z.json", "assets/a/geo/not.png", "assets/z/geology/other.json",
                    "assets/a/geo/a.json", "assets/z/animations/b.json", "assets/empty", "pack.mcmeta")) {
                out.putNextEntry(new ZipEntry(name));
                out.closeEntry();
            }
        }
        List<String> rejected = new ArrayList<>();
        List<String> found = new ArrayList<>();
        try (ZipFile zip = new ZipFile(file); ZipFile reopened = new ZipFile(file)) {
            ZipAssetIndex index = new ZipAssetIndex(zip, rejected::add);
            assertTrue(index.matches(zip));
            assertFalse(index.matches(reopened));
            index.domains().clear();
            assertEquals(new HashSet<>(Arrays.asList("other", "z", "a", "empty")), index.domains());
            assertEquals(Collections.singletonList("Upper"), rejected);
            assertTrue(index.collect("geo", index.domains(), path -> path.startsWith("assets/") && path.endsWith(".json"),
                    (domain, path) -> found.add(domain + ":" + path)));
            assertEquals(Arrays.asList("z:geo/sub/z.json", "a:geo/a.json"), found);
            found.clear();
            assertTrue(index.collect("animations", index.domains(), path -> true, (domain, path) -> found.add(path)));
            assertEquals(Collections.singletonList("animations/b.json"), found);
            assertFalse(index.collect("other", index.domains(), path -> true, (domain, path) -> fail()));
        }
    }
}
