package dev.mcnr.net;

import java.io.ByteArrayOutputStream;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Objects;

/**
 * MCNR v1 本地二进制协议编解码（与 project-docs 第 5.3 节逐字节对齐，所有整数为大端序）。
 * <pre>
 * 请求帧：[Magic:2B(0x4D 0x43)][Version:1B(0x01)][Mode:1B][AuthToken:16B]
 *        [AddrType:1B][Addr:变长][Port:2B BE][MetaLen:2B BE][MetaJson:UTF-8]
 * 响应帧：[Magic:1B(0x4D)][Status:1B]
 * </pre>
 */
public final class McnrProtocol {

    /** 请求帧魔数首字节。 */
    public static final int MAGIC_BYTE_0 = 0x4D;
    /** 请求帧魔数次字节。 */
    public static final int MAGIC_BYTE_1 = 0x43;
    /** 协议版本号。 */
    public static final int VERSION = 0x01;
    /** TCP 原生流模式。 */
    public static final int MODE_TCP = 0x01;
    /** UDP 帧流模式。 */
    public static final int MODE_UDP = 0x02;
    /** 鉴权令牌字节长度。 */
    public static final int AUTH_TOKEN_LENGTH = 16;
    /** 元数据 JSON 最大字节数。 */
    public static final int MAX_META_LEN = 1024;
    /** 单帧 UDP 载荷上限。 */
    public static final int MAX_UDP_PAYLOAD = 65507;

    /** 响应状态：通道就绪。 */
    public static final int STATUS_OK = 0x00;
    /** 响应状态：鉴权失败。 */
    public static final int STATUS_AUTH_FAILED = 0x01;
    /** 响应状态：命中拒绝规则。 */
    public static final int STATUS_REJECTED_BY_RULE = 0x02;
    /** 响应状态：上游不可达。 */
    public static final int STATUS_UPSTREAM_UNREACHABLE = 0x03;
    /** 响应状态：协议错误。 */
    public static final int STATUS_PROTOCOL_ERROR = 0x04;

    private static final int ADDR_IPV4 = 0x01;
    private static final int ADDR_DOMAIN = 0x03;
    private static final int ADDR_IPV6 = 0x04;

    private McnrProtocol() {
    }

    /** 编码 MCNR 请求帧；参数非法时抛出 {@link IllegalArgumentException}。 */
    public static byte[] encodeRequest(String host, int port, byte[] authToken, int mode, String metaJson) {
        Objects.requireNonNull(host, "目标主机不能为空");
        Objects.requireNonNull(authToken, "鉴权令牌不能为空");
        if (authToken.length != AUTH_TOKEN_LENGTH) {
            throw new IllegalArgumentException("鉴权令牌长度必须为 16 字节，当前 " + authToken.length + " 字节");
        }
        if (port < 0 || port > 65535) {
            throw new IllegalArgumentException("目标端口越界：" + port);
        }
        if (mode != MODE_TCP && mode != MODE_UDP) {
            throw new IllegalArgumentException("工作模式非法：" + mode);
        }
        byte[] metaBytes = metaJson == null ? new byte[0] : metaJson.getBytes(StandardCharsets.UTF_8);
        if (metaBytes.length > MAX_META_LEN) {
            throw new IllegalArgumentException("元数据长度超限：" + metaBytes.length + " 字节");
        }
        if (host.isBlank()) {
            throw new IllegalArgumentException("目标主机不能为空");
        }

        ByteArrayOutputStream out = new ByteArrayOutputStream(64 + metaBytes.length);
        out.write(MAGIC_BYTE_0);
        out.write(MAGIC_BYTE_1);
        out.write(VERSION);
        out.write(mode);
        out.write(authToken, 0, AUTH_TOKEN_LENGTH);

        byte[] ipv4 = parseIpv4(host);
        byte[] ipv6 = ipv4 == null ? parseIpv6(host) : null;
        if (ipv4 != null) {
            out.write(ADDR_IPV4);
            out.write(ipv4, 0, ipv4.length);
        } else if (ipv6 != null) {
            out.write(ADDR_IPV6);
            out.write(ipv6, 0, ipv6.length);
        } else {
            byte[] domain = host.getBytes(StandardCharsets.UTF_8);
            if (domain.length == 0 || domain.length > 255) {
                throw new IllegalArgumentException("域名长度非法：" + domain.length + " 字节（要求 1..255）");
            }
            out.write(ADDR_DOMAIN);
            out.write(domain.length);
            out.write(domain, 0, domain.length);
        }

        out.write((port >>> 8) & 0xFF);
        out.write(port & 0xFF);
        out.write((metaBytes.length >>> 8) & 0xFF);
        out.write(metaBytes.length & 0xFF);
        out.write(metaBytes, 0, metaBytes.length);
        return out.toByteArray();
    }

    /** 解析响应帧状态码；非 2 字节或魔数不匹配返回 -1。 */
    public static int statusOf(byte[] response) {
        if (response == null || response.length < 2) {
            return -1;
        }
        if ((response[0] & 0xFF) != MAGIC_BYTE_0) {
            return -1;
        }
        return response[1] & 0xFF;
    }

    /** 响应帧是否为 OK（{@code 0x4D 0x00}）。 */
    public static boolean isOk(byte[] response) {
        return statusOf(response) == STATUS_OK;
    }

    /** 状态码对应的中文描述。 */
    public static String statusName(int status) {
        switch (status) {
            case STATUS_OK:
                return "通道就绪";
            case STATUS_AUTH_FAILED:
                return "鉴权失败";
            case STATUS_REJECTED_BY_RULE:
                return "命中拒绝规则";
            case STATUS_UPSTREAM_UNREACHABLE:
                return "上游不可达";
            case STATUS_PROTOCOL_ERROR:
                return "协议错误";
            default:
                return "未知状态(" + status + ")";
        }
    }

    /** 编码一帧 UDP 载荷：{@code [PayloadLen:2B BE][Payload]}。 */
    public static byte[] encodeUdpFrame(byte[] payload) {
        Objects.requireNonNull(payload, "UDP 载荷不能为空");
        if (payload.length > MAX_UDP_PAYLOAD) {
            throw new IllegalArgumentException("UDP 载荷超长：" + payload.length + " 字节");
        }
        byte[] frame = new byte[payload.length + 2];
        frame[0] = (byte) ((payload.length >>> 8) & 0xFF);
        frame[1] = (byte) (payload.length & 0xFF);
        System.arraycopy(payload, 0, frame, 2, payload.length);
        return frame;
    }

    /** 构建 MetaJson 字符串（字段名与 Rust 侧一致：mod / layer / hint）。 */
    public static String encodeMetaJson(String modId, String layer, String hint) {
        StringBuilder sb = new StringBuilder(96);
        sb.append("{\"mod\":\"").append(escapeJson(modId)).append('"');
        sb.append(",\"layer\":\"").append(escapeJson(layer)).append('"');
        sb.append(",\"hint\":\"").append(escapeJson(hint)).append("\"}");
        return sb.toString();
    }

    /** JSON 字符串转义。 */
    public static String escapeJson(String value) {
        if (value == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(value.length() + 8);
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            switch (ch) {
                case '"':
                    sb.append("\\\"");
                    break;
                case '\\':
                    sb.append("\\\\");
                    break;
                case '\n':
                    sb.append("\\n");
                    break;
                case '\r':
                    sb.append("\\r");
                    break;
                case '\t':
                    sb.append("\\t");
                    break;
                default:
                    if (ch < 0x20) {
                        sb.append(String.format(Locale.ROOT, "\\u%04x", (int) ch));
                    } else {
                        sb.append(ch);
                    }
                    break;
            }
        }
        return sb.toString();
    }

    private static byte[] parseIpv4(String host) {
        String[] parts = host.split("\\.", -1);
        if (parts.length != 4) {
            return null;
        }
        byte[] out = new byte[4];
        for (int i = 0; i < 4; i++) {
            String part = parts[i];
            if (part.isEmpty() || part.length() > 3) {
                return null;
            }
            for (int j = 0; j < part.length(); j++) {
                if (!Character.isDigit(part.charAt(j))) {
                    return null;
                }
            }
            int value = Integer.parseInt(part);
            if (value < 0 || value > 255) {
                return null;
            }
            out[i] = (byte) value;
        }
        return out;
    }

    private static byte[] parseIpv6(String host) {
        if (host.indexOf(':') < 0) {
            return null;
        }
        try {
            InetAddress address = InetAddress.getByName(host);
            if (address instanceof Inet6Address) {
                return address.getAddress();
            }
        } catch (UnknownHostException err) {
            return null;
        }
        return null;
    }
}
