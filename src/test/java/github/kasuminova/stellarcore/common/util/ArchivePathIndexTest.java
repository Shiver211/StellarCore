package github.kasuminova.stellarcore.common.util;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class ArchivePathIndexTest {

    @Rule
    public TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void indexesNestedDirectoriesAndFactoriesWithoutOpeningFileSystems() throws Exception {
        File archive = jar("mod.jar",
                "assets/example/recipes/_factories.json",
                "assets/example/base/recipe_system/shaped.json",
                "assets/example/empty_dir/");
        ArchivePathIndex.clear();

        assertTrue(ArchivePathIndex.mayContainPath(archive, "assets/example/base/recipe_system"));
        assertTrue(ArchivePathIndex.mayContainPath(archive, "/assets/example/base/"));
        assertTrue(ArchivePathIndex.mayContainPath(archive, "assets/example/empty_dir"));
        assertTrue(ArchivePathIndex.mayContainPath(archive, "assets/example/recipes/_factories.json"));

        assertFalse(ArchivePathIndex.mayContainPath(archive, "assets/example/avaritia_recipes/extreme"));
        assertFalse(ArchivePathIndex.mayContainPath(archive, "assets/example/avaritia_recipes/_factories.json"));
        assertFalse(ArchivePathIndex.mayContainPath(archive, "assets/example/base/recipe_system/_factories.json"));
        assertFalse(ArchivePathIndex.mayContainPath(archive, "assets/other/recipes"));
    }

    @Test
    public void nonFileOrUnreadableArchiveFailsOpen() throws Exception {
        File dir = temporary.newFolder("exploded");
        File corrupt = temporary.newFile("corrupt.jar");
        Files.write(corrupt.toPath(), new byte[]{1, 2, 3, 4});
        ArchivePathIndex.clear();

        assertTrue(ArchivePathIndex.mayContainPath(dir, "assets/anything/recipes"));
        assertTrue(ArchivePathIndex.mayContainPath(corrupt, "assets/anything/recipes"));
        assertTrue(ArchivePathIndex.mayContainPath(null, "assets/anything/recipes"));
    }

    private File jar(String name, String... entries) throws IOException {
        File file = new File(temporary.getRoot(), name);
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(file.toPath()))) {
            for (String entry : entries) {
                output.putNextEntry(new JarEntry(entry));
                if (!entry.endsWith("/")) {
                    output.write("{}".getBytes(StandardCharsets.UTF_8));
                }
                output.closeEntry();
            }
        }
        return file;
    }
}
