package dev.mcnr.sidecar;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * SidecarManager 缓存旧哈希目录清理的纯本地单元测试。
 */
class SidecarManagerTest {

    @Test
    void testCleanupRemovesOldHashDirectories(@TempDir Path tempDir) throws Exception {
        String currentHash = "0123456789abcdef";
        Path currentDir = tempDir.resolve(currentHash);
        Files.createDirectories(currentDir);
        Path currentExe = currentDir.resolve(SidecarConfig.EXECUTABLE_FILE_NAME);
        Files.writeString(currentExe, "current");

        Path oldDirA = tempDir.resolve("aaaaaaaaaaaaaaaa");
        Files.createDirectories(oldDirA);
        Files.writeString(oldDirA.resolve(SidecarConfig.EXECUTABLE_FILE_NAME), "old-a");
        Path oldDirB = tempDir.resolve("bbbbbbbbbbbbbbbb");
        Files.createDirectories(oldDirB.resolve("nested"));
        Files.writeString(oldDirB.resolve("nested").resolve("junk.tmp"), "old-b");

        SidecarManager.cleanupOldCacheDirs(tempDir, currentHash);

        assertTrue(Files.isDirectory(currentDir), "当前哈希目录必须保留");
        assertTrue(Files.isRegularFile(currentExe), "当前可执行文件必须保留");
        assertFalse(Files.exists(oldDirA), "第一个旧哈希目录应被移除");
        assertFalse(Files.exists(oldDirB), "第二个旧哈希目录（含嵌套文件）应被移除");
    }
}
