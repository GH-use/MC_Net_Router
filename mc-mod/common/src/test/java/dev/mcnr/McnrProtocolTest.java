package dev.mcnr;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;

import org.junit.jupiter.api.Test;

import dev.mcnr.net.McnrProtocol;

/**
 * MCNR v1 二进制协议编解码单元测试：逐字节核对请求帧头、地址类型、大端端口与状态码。
 */
class McnrProtocolTest {

    private static final byte[] TOKEN = HexFormat.of().parseHex("00112233445566778899aabbccddeeff");

    @Test
    void testEncodeDomainRequestFrame() {
        String host = "mc.example.com";
        String meta = McnrProtocol.encodeMetaJson("minecraft", "netty_tcp", "e2e");
        byte[] frame = McnrProtocol.encodeRequest(host, 25565, TOKEN, McnrProtocol.MODE_TCP, meta);

        int index = 0;
        assertEquals(0x4D, frame[index++] & 0xFF, "魔数首字节应为 0x4D");
        assertEquals(0x43, frame[index++] & 0xFF, "魔数次字节应为 0x43");
        assertEquals(0x01, frame[index++] & 0xFF, "版本号应为 0x01");
        assertEquals(0x01, frame[index++] & 0xFF, "工作模式应为 TCP");
        for (int i = 0; i < 16; i++) {
            assertEquals(TOKEN[i] & 0xFF, frame[index++] & 0xFF, "鉴权令牌第 " + i + " 字节不一致");
        }
        assertEquals(0x03, frame[index++] & 0xFF, "域名地址类型应为 0x03");
        assertEquals(host.length(), frame[index++] & 0xFF, "域名长度前缀不一致");
        byte[] hostBytes = new byte[host.length()];
        System.arraycopy(frame, index, hostBytes, 0, host.length());
        assertEquals(host, new String(hostBytes, StandardCharsets.UTF_8));
        index += host.length();
        assertEquals(0x63, frame[index++] & 0xFF, "端口高字节应为 0x63");
        assertEquals(0xDD, frame[index++] & 0xFF, "端口低字节应为 0xDD");
        byte[] metaBytes = meta.getBytes(StandardCharsets.UTF_8);
        assertEquals((metaBytes.length >>> 8) & 0xFF, frame[index++] & 0xFF);
        assertEquals(metaBytes.length & 0xFF, frame[index++] & 0xFF);
        byte[] actualMeta = new byte[frame.length - index];
        System.arraycopy(frame, index, actualMeta, 0, actualMeta.length);
        assertArrayEquals(metaBytes, actualMeta, "元数据应逐字节一致");
    }

    @Test
    void testEncodeIpv4AndIpv6AddressTypes() {
        byte[] ipv4 = McnrProtocol.encodeRequest("127.0.0.1", 25565, TOKEN, McnrProtocol.MODE_TCP, "");
        assertEquals(0x01, ipv4[20] & 0xFF, "IPv4 地址类型应为 0x01");
        assertEquals(127, ipv4[21] & 0xFF);
        assertEquals(0, ipv4[22] & 0xFF);
        assertEquals(0, ipv4[23] & 0xFF);
        assertEquals(1, ipv4[24] & 0xFF);

        byte[] ipv6 = McnrProtocol.encodeRequest("::1", 25565, TOKEN, McnrProtocol.MODE_TCP, "");
        assertEquals(0x04, ipv6[20] & 0xFF, "IPv6 地址类型应为 0x04");
        assertEquals(0x00, ipv6[21] & 0xFF);
        assertEquals(0x01, ipv6[36] & 0xFF, "::1 最后一字节应为 0x01");
    }

    @Test
    void testEncodeRejectsInvalidArguments() {
        assertThrows(IllegalArgumentException.class,
                () -> McnrProtocol.encodeRequest("mc.example.com", 25565, new byte[15], McnrProtocol.MODE_TCP, ""));
        assertThrows(IllegalArgumentException.class,
                () -> McnrProtocol.encodeRequest("mc.example.com", 70000, TOKEN, McnrProtocol.MODE_TCP, ""));
        assertThrows(IllegalArgumentException.class,
                () -> McnrProtocol.encodeRequest("mc.example.com", 25565, TOKEN, 0x09, ""));
        assertThrows(IllegalArgumentException.class,
                () -> McnrProtocol.encodeRequest("mc.example.com", 25565, TOKEN, McnrProtocol.MODE_TCP, "a".repeat(1025)));
        assertThrows(IllegalArgumentException.class,
                () -> McnrProtocol.encodeRequest(" ", 25565, TOKEN, McnrProtocol.MODE_TCP, ""));
    }

    @Test
    void testStatusDecodingMatchesRustContract() {
        assertEquals(McnrProtocol.STATUS_OK, McnrProtocol.statusOf(new byte[] {0x4D, 0x00}));
        assertTrue(McnrProtocol.isOk(new byte[] {0x4D, 0x00}));
        assertEquals(McnrProtocol.STATUS_AUTH_FAILED, McnrProtocol.statusOf(new byte[] {0x4D, 0x01}));
        assertEquals(McnrProtocol.STATUS_REJECTED_BY_RULE, McnrProtocol.statusOf(new byte[] {0x4D, 0x02}));
        assertEquals(McnrProtocol.STATUS_UPSTREAM_UNREACHABLE, McnrProtocol.statusOf(new byte[] {0x4D, 0x03}));
        assertEquals(McnrProtocol.STATUS_PROTOCOL_ERROR, McnrProtocol.statusOf(new byte[] {0x4D, 0x04}));
        assertEquals(-1, McnrProtocol.statusOf(new byte[] {0x00, 0x00}), "魔数不匹配必须返回 -1");
        assertEquals(-1, McnrProtocol.statusOf(new byte[] {0x4D}), "长度不足必须返回 -1");
        assertFalse(McnrProtocol.isOk(new byte[] {0x4D, 0x02}));
        assertTrue(McnrProtocol.statusName(McnrProtocol.STATUS_OK).contains("就绪"));
    }

    @Test
    void testEncodeUdpFrameBigEndianLength() {
        byte[] frame = McnrProtocol.encodeUdpFrame(new byte[] {(byte) 0xAA, (byte) 0xBB});
        assertArrayEquals(new byte[] {0x00, 0x02, (byte) 0xAA, (byte) 0xBB}, frame);
        assertThrows(IllegalArgumentException.class,
                () -> McnrProtocol.encodeUdpFrame(new byte[McnrProtocol.MAX_UDP_PAYLOAD + 1]));
    }

    @Test
    void testMetaJsonEscapesSpecialCharacters() {
        String meta = McnrProtocol.encodeMetaJson("mod\"x", "layer\\y", "提示\n");
        assertEquals("{\"mod\":\"mod\\\"x\",\"layer\":\"layer\\\\y\",\"hint\":\"提示\\n\"}", meta);
    }
}
