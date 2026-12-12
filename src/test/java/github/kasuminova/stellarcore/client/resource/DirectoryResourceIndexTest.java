package github.kasuminova.stellarcore.client.resource;

import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.file.Files;
import java.util.stream.IntStream;

import static org.junit.Assert.*;

public class DirectoryResourceIndexTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    @After public void reset() {
        DirectoryResourceIndex.disable();
        System.clearProperty("stellarcore.verifyDirectoryResourceIndex");
    }

    @Test public void matchesFileAndDirectoryQueriesIncludingNativeCaseRules() throws Exception {
        File root = temporary.newFolder();
        File folder = new File(root, "test/models");
        assertTrue(folder.mkdirs());
        File model = new File(folder, "Case.json");
        assertTrue(model.createNewFile());
        DirectoryResourceIndex.enable();
        for (String name : new String[]{"test/models", "test/models/Case.json", "test/models/case.json", "absent.json"}) {
            File original = new File(root, name);
            assertEquals(original.isFile(), DirectoryResourceIndex.query(root, name, true));
            assertEquals(original.exists(), DirectoryResourceIndex.query(root, name, false));
        }
    }

    @Test public void rebuildsAfterReloadAndFallsBackOutsideTheModelWindow() throws Exception {
        File root = temporary.newFolder();
        File added = new File(root, "added.json");
        assertNull(DirectoryResourceIndex.query(root, "added.json", true));
        DirectoryResourceIndex.enable();
        assertEquals(false, DirectoryResourceIndex.query(root, "added.json", true));
        assertTrue(added.createNewFile());
        DirectoryResourceIndex.disable();
        assertNull(DirectoryResourceIndex.query(root, "added.json", true));
        DirectoryResourceIndex.enable();
        assertEquals(true, DirectoryResourceIndex.query(root, "added.json", true));
        Files.delete(added.toPath());
        DirectoryResourceIndex.enable();
        assertEquals(false, DirectoryResourceIndex.query(root, "added.json", true));
    }

    @Test public void specialPathsAndUnreadableRootsUseOriginalQueries() {
        File root = temporary.getRoot();
        DirectoryResourceIndex.enable();
        for (String path : new String[]{"", "../outside", "absent/../test", "test/./file", "/test", "test/", "test//file", "test\\file", "C:/file", "test/file.", "test/file "}) {
            assertNull(path, DirectoryResourceIndex.query(root, path, false));
            assertNull(path, DirectoryResourceIndex.resolveExactFile(root, path));
        }
        assertNull(DirectoryResourceIndex.query(new File(root, "absent"), "test", true));
        assertNull(DirectoryResourceIndex.resolveDomainPath(new File(root, "absent"), "test", "a.png", true));
    }

    @Test public void parallelPacksShareOneSnapshotUntilReload() throws Exception {
        File root = temporary.newFolder();
        File sameRoot = new File(root, ".");
        assertTrue(new File(root, "old").createNewFile());
        DirectoryResourceIndex.enable();
        DirectoryResourceIndex.preload(root);
        assertEquals(true, DirectoryResourceIndex.query(root, "old", true));
        assertTrue(new File(root, "new").createNewFile());
        IntStream.range(0, 1000).parallel().forEach(i -> {
            assertEquals(true, DirectoryResourceIndex.query(sameRoot, "old", true));
            assertEquals(false, DirectoryResourceIndex.query(sameRoot, "new", true));
        });
    }

    @Test public void diagnosticModeReturnsOriginalResultsAfterDirectoryChanges() throws Exception {
        File root = temporary.newFolder();
        System.setProperty("stellarcore.verifyDirectoryResourceIndex", "true");
        DirectoryResourceIndex.enable();
        assertEquals(false, DirectoryResourceIndex.query(root, "generated", true));
        assertTrue(new File(root, "generated").createNewFile());
        assertEquals(true, DirectoryResourceIndex.query(root, "generated", true));
        // resolveDomainPath / resolveExactFile 诊断模式也交回原查询，不提前短路。
        assertNull(DirectoryResourceIndex.resolveExactFile(root, "generated"));
        assertNull(DirectoryResourceIndex.resolveDomainPath(root, "missingdomain", "a.json", true));
    }

    @Test public void resolveDomainPathRejectsAbsentDomainsAndTracksLeafCase() throws Exception {
        File root = temporary.newFolder();
        File models = new File(root, "mymod/models");
        assertTrue(models.mkdirs());
        assertTrue(new File(models, "ItemCase.json").createNewFile());
        DirectoryResourceIndex.enable();

        DirectoryResourceIndex.Entry absentDomain = DirectoryResourceIndex.resolveDomainPath(root, "other", "models/x.json", true);
        assertSame(DirectoryResourceIndex.Entry.MISSING, absentDomain);

        DirectoryResourceIndex.Entry absentDirAsFile = DirectoryResourceIndex.resolveDomainPath(root, "mymod", "models", true);
        assertSame(DirectoryResourceIndex.Entry.MISSING, absentDirAsFile);

        DirectoryResourceIndex.Entry exact = DirectoryResourceIndex.resolveDomainPath(root, "mymod", "models/ItemCase.json", true);
        assertNotNull(exact);
        assertTrue(exact.isPresent());
        assertEquals("mymod/models/ItemCase.json", exact.getExactRelativePath());
        assertTrue(exact.matchesLeafName("models/ItemCase.json"));

        if (DirectoryResourceIndex.CASE_INSENSITIVE_FS) {
            DirectoryResourceIndex.Entry wrongCase = DirectoryResourceIndex.resolveDomainPath(root, "mymod", "models/itemcase.json", true);
            assertNotNull(wrongCase);
            assertTrue(wrongCase.isPresent());
            assertEquals("ItemCase.json", wrongCase.getExactFileName());
            assertFalse(wrongCase.matchesLeafName("models/itemcase.json"));
        }

        // 含非 ASCII 字符或非法段交回原方法（null）。
        assertNull(DirectoryResourceIndex.resolveDomainPath(root, "my/mod", "models/ItemCase.json", true));
        assertNull(DirectoryResourceIndex.resolveDomainPath(root, "mymod", "models/中文.json", true));
    }

    @Test public void resolveExactFileEnforcesCaseSensitiveCanonicalSuffixSemantics() throws Exception {
        File root = temporary.newFolder();
        File texDir = new File(root, "assets/mymod/textures");
        assertTrue(texDir.mkdirs());
        assertTrue(new File(texDir, "Block.png").createNewFile());
        DirectoryResourceIndex.enable();

        DirectoryResourceIndex.Entry exact = DirectoryResourceIndex.resolveExactFile(root, "assets/mymod/textures/Block.png");
        assertNotNull(exact);
        assertTrue(exact.isPresent());
        assertEquals("assets/mymod/textures/Block.png", exact.getExactRelativePath());

        DirectoryResourceIndex.Entry wrongCase = DirectoryResourceIndex.resolveExactFile(root, "assets/mymod/textures/block.png");
        assertSame(DirectoryResourceIndex.Entry.MISSING, wrongCase);

        DirectoryResourceIndex.Entry dirEntry = DirectoryResourceIndex.resolveExactFile(root, "assets/mymod/textures");
        assertSame(DirectoryResourceIndex.Entry.MISSING, dirEntry);

        DirectoryResourceIndex.Entry missing = DirectoryResourceIndex.resolveExactFile(root, "assets/mymod/textures/absent.png");
        assertSame(DirectoryResourceIndex.Entry.MISSING, missing);
    }
}
