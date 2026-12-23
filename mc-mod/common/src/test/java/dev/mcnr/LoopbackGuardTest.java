package dev.mcnr;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import dev.mcnr.net.LoopbackGuard;

/**
 * 回环旁路检查单元测试：保证 127.0.0.1 / ::1 / localhost 与本地 Sidecar 端口始终直连放行。
 */
class LoopbackGuardTest {

    @Test
    void testLoopbackHostsAreRecognized() {
        assertTrue(LoopbackGuard.isLoopbackHost("127.0.0.1"));
        assertTrue(LoopbackGuard.isLoopbackHost("127.0.0.5"));
        assertTrue(LoopbackGuard.isLoopbackHost("localhost"));
        assertTrue(LoopbackGuard.isLoopbackHost("LOCALHOST"));
        assertTrue(LoopbackGuard.isLoopbackHost("::1"));
        assertTrue(LoopbackGuard.isLoopbackHost("[::1]"));
    }

    @Test
    void testRemoteHostsAreNotLoopback() {
        assertFalse(LoopbackGuard.isLoopbackHost(null));
        assertFalse(LoopbackGuard.isLoopbackHost(""));
        assertFalse(LoopbackGuard.isLoopbackHost("example.com"));
        assertFalse(LoopbackGuard.isLoopbackHost("play.mc.example.com"));
        assertFalse(LoopbackGuard.isLoopbackHost("10.0.0.1"));
        assertFalse(LoopbackGuard.isLoopbackHost("192.168.1.10"));
    }

    @Test
    void testShouldBypassLoopbackAndSidecarPort() {
        assertTrue(LoopbackGuard.shouldBypass("127.0.0.1", 25565, 54321));
        assertTrue(LoopbackGuard.shouldBypass("localhost", 8080));
        assertTrue(LoopbackGuard.shouldBypass("example.com", 54321, 54321), "本地 Sidecar 端口必须直接放行");
        assertFalse(LoopbackGuard.shouldBypass("example.com", 443, 54321));
    }
}
