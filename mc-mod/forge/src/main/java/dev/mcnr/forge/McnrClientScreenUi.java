package dev.mcnr.forge;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import dev.mcnr.McNetRouter;

/**
 * 客户端原生游戏内按钮 UI（零 net.minecraft.* import，全部反射适配）：
 * 监听 Forge ScreenEvent.Init.Post，按实时 width/height 相对锚点添加总开关、逐服开关与「高级设置」；
 * 每次窗口缩放/切换全屏重新定位，点击「高级设置」只展开提示与三按钮，绝不直接弹出浏览器。
 */
public final class McnrClientScreenUi {

    private static final Logger LOGGER = LoggerFactory.getLogger(McnrClientScreenUi.class);
    private static final String COMPONENT_CLASS = "net.minecraft.network.chat.Component";
    private static final String BUTTON_CLASS = "net.minecraft.client.gui.components.Button";
    private static final String SCREEN_INIT_EVENT = "net.minecraftforge.client.event.ScreenEvent$Init$Post";
    private static final int BUTTON_HEIGHT = 20;
    private static final int MARGIN = 6;
    private static final int GAP = 4;

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(1))
            .build();
    private static final Map<String, String> SERVER_MODES = new ConcurrentHashMap<>();
    private static final Map<Object, List<Object>> SCREEN_WIDGETS = new IdentityHashMap<>();

    private static boolean registered;
    private static boolean expanded;
    private static boolean copiedFeedback;
    private static volatile boolean globalEnabled = true;

    private McnrClientScreenUi() {
    }

    /** 反射向 Forge 事件总线注册 ScreenEvent.Init.Post 监听器；失败只记录中文日志，不崩溃游戏。 */
    public static synchronized void register() {
        if (registered) {
            return;
        }
        registered = true;
        try {
            ClassLoader loader = McnrClientScreenUi.class.getClassLoader();
            Class<?> forgeClass = Class.forName("net.minecraftforge.common.MinecraftForge", false, loader);
            Field busField = forgeClass.getField("EVENT_BUS");
            Object eventBus = busField.get(null);
            Method addListener = null;
            for (Method method : eventBus.getClass().getMethods()) {
                if (method.getName().equals("addListener") && method.getParameterCount() == 1
                        && Consumer.class.isAssignableFrom(method.getParameterTypes()[0])) {
                    addListener = method;
                    break;
                }
            }
            if (addListener == null) {
                LOGGER.warn("未找到 Forge 事件总线 addListener 方法，游戏内按钮 UI 不可用");
                return;
            }
            Consumer<Object> listener = McnrClientScreenUi::onEvent;
            addListener.invoke(eventBus, listener);
            LOGGER.info("已注册 Forge ScreenEvent.Init.Post 游戏内按钮监听器");
        } catch (ReflectiveOperationException | RuntimeException err) {
            LOGGER.warn("注册游戏内按钮 UI 失败（忽略）：{}", err.getMessage());
        }
    }

    private static void onEvent(Object event) {
        try {
            String eventName = event.getClass().getName();
            if (!eventName.equals(SCREEN_INIT_EVENT) && !eventName.endsWith("ScreenEvent$Init$Post")) {
                return;
            }
            Object screen = invokeNoArg(event, "getScreen");
            if (screen == null) {
                return;
            }
            String kind = screenKind(screen);
            if (kind == null) {
                return;
            }
            rebuild(screen, kind);
        } catch (RuntimeException err) {
            LOGGER.debug("处理 ScreenEvent.Init.Post 失败（忽略）：{}", err.getMessage());
        }
    }

    private static String screenKind(Object screen) {
        for (Class<?> type = screen.getClass(); type != null && type != Object.class; type = type.getSuperclass()) {
            String simple = type.getSimpleName();
            if (simple.contains("JoinMultiplayerScreen") || simple.contains("MultiplayerScreen")) {
                return "multiplayer";
            }
            if (simple.contains("TitleScreen")) {
                return "title";
            }
            if (simple.contains("PauseScreen")) {
                return "pause";
            }
        }
        return null;
    }

    private static void rebuild(Object screen, String kind) {
        removeAddedWidgets(screen);
        Integer width = readIntField(screen, "width", "f_96543_");
        Integer height = readIntField(screen, "height", "f_96544_");
        if (width == null || height == null) {
            LOGGER.debug("读取界面宽高失败，跳过游戏内按钮定位");
            return;
        }
        List<Object> widgets = new ArrayList<>();
        int right = width - MARGIN;
        int top = MARGIN;
        int x = right - 92;

        Object advanced = createButton("高级设置", x, top, 92, BUTTON_HEIGHT, () -> {
            expanded = true;
            copiedFeedback = false;
            rebuild(screen, kind);
        });
        addWidget(screen, advanced, widgets);

        x -= GAP + 92;
        Object toggle = createButton(globalEnabled ? "路由: 开" : "路由: 关", x, top, 92, BUTTON_HEIGHT, () -> {
            globalEnabled = !globalEnabled;
            sendToggle("{\"enabled\":" + globalEnabled + "}");
            rebuild(screen, kind);
        });
        addWidget(screen, toggle, widgets);

        if ("multiplayer".equals(kind)) {
            String server = readSelectedServer(screen);
            if (server != null) {
                String mode = SERVER_MODES.getOrDefault(server, "default");
                x -= GAP + 116;
                Object serverButton = createButton("本服: " + modeLabel(mode), x, top, 116, BUTTON_HEIGHT, () -> {
                    String latest = readSelectedServer(screen);
                    if (latest == null) {
                        return;
                    }
                    String current = SERVER_MODES.getOrDefault(latest, "default");
                    String next = nextMode(current);
                    if ("default".equals(next)) {
                        SERVER_MODES.remove(latest);
                    } else {
                        SERVER_MODES.put(latest, next);
                    }
                    sendToggle("{\"server\":\"" + escapeJson(latest) + "\",\"mode\":\"" + next + "\"}");
                    rebuild(screen, kind);
                });
                addWidget(screen, serverButton, widgets);
            }
        }

        if (expanded) {
            int panelWidth = Math.min(440, Math.max(268, width - MARGIN * 2));
            int panelX = width - MARGIN - panelWidth;
            Object hint = createButton("高级配置面板通过本地浏览器打开，请选择操作",
                    panelX, top + BUTTON_HEIGHT + 6, panelWidth, BUTTON_HEIGHT, null);
            addWidget(screen, hint, widgets);
            int actionsY = top + BUTTON_HEIGHT * 2 + 10;
            int bx = panelX;
            Object copy = createButton(copiedFeedback ? "已复制地址" : "复制面板地址",
                    bx, actionsY, 112, BUTTON_HEIGHT, () -> {
                        if (copyToClipboard(panelUrl())) {
                            copiedFeedback = true;
                            rebuild(screen, kind);
                        }
                    });
            addWidget(screen, copy, widgets);
            bx += GAP + 112;
            Object open = createButton("在浏览器中打开", bx, actionsY, 132, BUTTON_HEIGHT,
                    () -> openBrowser(panelUrl()));
            addWidget(screen, open, widgets);
            bx += GAP + 132;
            Object collapse = createButton("收起", bx, actionsY, 72, BUTTON_HEIGHT, () -> {
                expanded = false;
                copiedFeedback = false;
                rebuild(screen, kind);
            });
            addWidget(screen, collapse, widgets);
        }
        if (!widgets.isEmpty()) {
            SCREEN_WIDGETS.put(screen, widgets);
        }
    }

    private static List<Object> addWidget(Object screen, Object widget, List<Object> collector) {
        if (widget == null) {
            return collector;
        }
        String[] names = {"addRenderableWidget", "m_142416_", "m_169065_"};
        for (String name : names) {
            for (Method method : screen.getClass().getMethods()) {
                if (!method.getName().equals(name) || method.getParameterCount() != 1) {
                    continue;
                }
                if (!method.getParameterTypes()[0].isInstance(widget)) {
                    continue;
                }
                try {
                    method.setAccessible(true);
                    method.invoke(screen, widget);
                    collector.add(widget);
                    return collector;
                } catch (ReflectiveOperationException | RuntimeException err) {
                    LOGGER.debug("添加按钮控件失败（{}）：{}", name, err.getMessage());
                }
            }
        }
        for (Method method : screen.getClass().getMethods()) {
            if (method.getParameterCount() != 1) {
                continue;
            }
            Class<?> paramType = method.getParameterTypes()[0];
            if (paramType == Object.class || !paramType.isInstance(widget)) {
                continue;
            }
            String name = method.getName().toLowerCase(Locale.ROOT);
            if (!name.contains("widget") && !method.getName().startsWith("m_")) {
                continue;
            }
            try {
                method.setAccessible(true);
                method.invoke(screen, widget);
                collector.add(widget);
                return collector;
            } catch (ReflectiveOperationException | RuntimeException ignored) {
                // 继续尝试其他候选方法
            }
        }
        LOGGER.debug("未能向当前界面添加按钮控件");
        return collector;
    }

    private static void removeAddedWidgets(Object screen) {
        List<Object> widgets = SCREEN_WIDGETS.remove(screen);
        if (widgets == null || widgets.isEmpty()) {
            return;
        }
        for (Object widget : widgets) {
            for (Method method : screen.getClass().getMethods()) {
                if (method.getParameterCount() != 1 || !method.getParameterTypes()[0].isInstance(widget)) {
                    continue;
                }
                String name = method.getName();
                String lower = name.toLowerCase(Locale.ROOT);
                if (!name.equals("removeWidget") && !name.equals("m_169411_") && !lower.contains("remove")) {
                    continue;
                }
                try {
                    method.setAccessible(true);
                    method.invoke(screen, widget);
                } catch (ReflectiveOperationException | RuntimeException ignored) {
                    // 忽略移除失败
                }
                break;
            }
        }
    }

    private static Object createButton(String label, int x, int y, int width, int height, Runnable action) {
        try {
            ClassLoader loader = McnrClientScreenUi.class.getClassLoader();
            Class<?> componentClass = Class.forName(COMPONENT_CLASS, false, loader);
            Class<?> buttonClass = Class.forName(BUTTON_CLASS, false, loader);
            Object component = createComponent(componentClass, label);
            if (component == null) {
                return null;
            }
            Class<?> onPressType = findOnPressType(buttonClass);
            Object onPress = null;
            if (onPressType != null) {
                InvocationHandler handler = (proxy, method, args) -> {
                    String name = method.getName();
                    if (name.equals("onPress") || name.startsWith("m_")) {
                        if (action != null) {
                            action.run();
                        }
                    }
                    return null;
                };
                onPress = Proxy.newProxyInstance(loader, new Class<?>[] {onPressType}, handler);
            }
            for (Method method : buttonClass.getMethods()) {
                if (!Modifier.isStatic(method.getModifiers()) || !method.getName().equals("builder")
                        || method.getParameterCount() != 2) {
                    continue;
                }
                Class<?>[] params = method.getParameterTypes();
                if (!params[0].isInstance(component) || (onPress != null && !params[1].isInstance(onPress))) {
                    continue;
                }
                Object builder = method.invoke(null, component, onPress);
                if (builder != null) {
                    invokeBounds(builder, x, y, width, height);
                    Object built = invokeNoArg(builder, "build");
                    if (built != null) {
                        return built;
                    }
                }
            }
            if (onPress != null) {
                for (Constructor<?> constructor : buttonClass.getConstructors()) {
                    Class<?>[] params = constructor.getParameterTypes();
                    if (params.length == 6 && params[0] == int.class && params[1] == int.class
                            && params[2] == int.class && params[3] == int.class
                            && params[4].isInstance(component) && params[5].isInstance(onPress)) {
                        constructor.setAccessible(true);
                        return constructor.newInstance(x, y, width, height, component, onPress);
                    }
                }
            }
        } catch (ReflectiveOperationException | RuntimeException err) {
            LOGGER.debug("创建游戏内按钮失败（忽略）：{}", err.getMessage());
        }
        return null;
    }

    private static Object createComponent(Class<?> componentClass, String text) {
        try {
            for (String name : new String[] {"literal", "m_237115_"}) {
                for (Method method : componentClass.getMethods()) {
                    if (!Modifier.isStatic(method.getModifiers()) || !method.getName().equals(name)
                            || method.getParameterCount() != 1 || method.getParameterTypes()[0] != String.class) {
                        continue;
                    }
                    method.setAccessible(true);
                    Object value = method.invoke(null, text);
                    if (value != null) {
                        return value;
                    }
                }
            }
            for (Method method : componentClass.getMethods()) {
                if (Modifier.isStatic(method.getModifiers()) && method.getParameterCount() == 1
                        && method.getParameterTypes()[0] == String.class
                        && componentClass.isAssignableFrom(method.getReturnType())) {
                    method.setAccessible(true);
                    return method.invoke(null, text);
                }
            }
        } catch (ReflectiveOperationException | RuntimeException err) {
            LOGGER.debug("创建文本组件失败（忽略）：{}", err.getMessage());
        }
        return null;
    }

    private static Class<?> findOnPressType(Class<?> buttonClass) {
        try {
            Class<?> direct = Class.forName(buttonClass.getName() + "$OnPress", false, buttonClass.getClassLoader());
            if (direct.isInterface()) {
                return direct;
            }
        } catch (ClassNotFoundException ignored) {
            // 继续拆包扫描
        }
        for (Class<?> nested : buttonClass.getDeclaredClasses()) {
            if (nested.isInterface() && nested.getSimpleName().contains("OnPress")) {
                return nested;
            }
        }
        return null;
    }

    private static void invokeBounds(Object builder, int x, int y, int width, int height) {
        for (Method method : builder.getClass().getMethods()) {
            if (!method.getName().equals("bounds") || method.getParameterCount() != 4) {
                continue;
            }
            Class<?>[] params = method.getParameterTypes();
            if (params[0] == int.class && params[1] == int.class && params[2] == int.class && params[3] == int.class) {
                try {
                    method.setAccessible(true);
                    method.invoke(builder, x, y, width, height);
                    return;
                } catch (ReflectiveOperationException | RuntimeException err) {
                    LOGGER.debug("设置按钮边界失败（忽略）：{}", err.getMessage());
                }
            }
        }
    }

    private static Object invokeNoArg(Object target, String name) {
        if (target == null) {
            return null;
        }
        for (Method method : target.getClass().getMethods()) {
            if (method.getName().equals(name) && method.getParameterCount() == 0) {
                try {
                    method.setAccessible(true);
                    return method.invoke(target);
                } catch (ReflectiveOperationException | RuntimeException err) {
                    return null;
                }
            }
        }
        return null;
    }

    private static Integer readIntField(Object target, String... names) {
        for (Class<?> type = target.getClass(); type != null && type != Object.class; type = type.getSuperclass()) {
            for (String name : names) {
                try {
                    Field field = type.getDeclaredField(name);
                    if (field.getType() == int.class) {
                        field.setAccessible(true);
                        return field.getInt(target);
                    }
                } catch (NoSuchFieldException ignored) {
                    // 继续查找其他候选字段名
                } catch (ReflectiveOperationException | RuntimeException err) {
                    return null;
                }
            }
        }
        return null;
    }

    private static String readSelectedServer(Object screen) {
        Object selected = null;
        for (Class<?> type = screen.getClass(); type != null && type != Object.class; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                String typeName = field.getType().getSimpleName();
                String fieldName = field.getName();
                if (typeName.contains("ServerData") || typeName.contains("ServerEntry")
                        || fieldName.equals("selected") || fieldName.equals("selectedServer")
                        || fieldName.equals("f_169758_")) {
                    try {
                        field.setAccessible(true);
                        Object value = field.get(screen);
                        if (value != null && !(value instanceof String)) {
                            selected = value;
                            break;
                        }
                    } catch (ReflectiveOperationException | RuntimeException ignored) {
                        // 忽略单个字段读取失败
                    }
                }
            }
            if (selected != null) {
                break;
            }
        }
        if (selected == null) {
            return null;
        }
        String fallback = null;
        for (Field field : selected.getClass().getDeclaredFields()) {
            if (field.getType() != String.class) {
                continue;
            }
            try {
                field.setAccessible(true);
                Object value = field.get(selected);
                if (!(value instanceof String)) {
                    continue;
                }
                String text = ((String) value).trim();
                if (text.isEmpty()) {
                    continue;
                }
                String name = field.getName().toLowerCase(Locale.ROOT);
                if (name.equals("ip") || name.contains("address") || name.contains("host")) {
                    return text;
                }
                if (fallback == null && (text.contains(".") || text.contains(":"))) {
                    fallback = text;
                }
            } catch (ReflectiveOperationException | RuntimeException ignored) {
                // 忽略单个字段读取失败
            }
        }
        return fallback;
    }

    private static String modeLabel(String mode) {
        switch (mode) {
            case "proxy":
                return "代理";
            case "direct":
                return "直连";
            default:
                return "默认";
        }
    }

    private static String nextMode(String current) {
        if ("proxy".equals(current)) {
            return "direct";
        }
        if ("direct".equals(current)) {
            return "default";
        }
        return "proxy";
    }

    private static String panelUrl() {
        McNetRouter router = McNetRouter.getInstance();
        int apiPort = router.apiPort();
        String token = router.tokenHex();
        if (apiPort <= 0 || token == null || token.isEmpty()) {
            LOGGER.warn("Sidecar 尚未就绪，无法生成高级配置面板地址");
            return "";
        }
        return "http://127.0.0.1:" + apiPort + "/ui?token=" + token;
    }

    private static boolean copyToClipboard(String text) {
        if (text == null || text.isEmpty()) {
            return false;
        }
        try {
            Class<?> glfw = Class.forName("org.lwjgl.glfw.GLFW", false, McnrClientScreenUi.class.getClassLoader());
            Long handle = currentWindowHandle();
            if (handle == null) {
                LOGGER.warn("无法获取 GLFW 窗口句柄，复制面板地址失败");
                return false;
            }
            Method method = glfw.getMethod("glfwSetClipboardString", long.class, CharSequence.class);
            method.invoke(null, handle, text);
            return true;
        } catch (ReflectiveOperationException | RuntimeException err) {
            LOGGER.warn("复制面板地址失败：{}", err.getMessage());
            return false;
        }
    }

    private static Long currentWindowHandle() {
        try {
            ClassLoader loader = McnrClientScreenUi.class.getClassLoader();
            Class<?> mcClass = Class.forName("net.minecraft.client.Minecraft", false, loader);
            Object client = null;
            for (Method method : mcClass.getMethods()) {
                if (Modifier.isStatic(method.getModifiers()) && method.getParameterCount() == 0
                        && mcClass.isAssignableFrom(method.getReturnType())) {
                    method.setAccessible(true);
                    client = method.invoke(null);
                    if (client != null) {
                        break;
                    }
                }
            }
            if (client == null) {
                return null;
            }
            Object window = null;
            for (Class<?> type = client.getClass(); type != null && type != Object.class; type = type.getSuperclass()) {
                for (Field field : type.getDeclaredFields()) {
                    if (field.getType().getSimpleName().contains("Window")) {
                        field.setAccessible(true);
                        window = field.get(client);
                        if (window != null) {
                            break;
                        }
                    }
                }
                if (window != null) {
                    break;
                }
            }
            if (window == null) {
                return null;
            }
            for (Method method : window.getClass().getMethods()) {
                if (method.getParameterCount() == 0 && method.getReturnType() == long.class) {
                    method.setAccessible(true);
                    Object value = method.invoke(window);
                    if (value instanceof Long) {
                        return (Long) value;
                    }
                }
            }
        } catch (ReflectiveOperationException | RuntimeException err) {
            LOGGER.debug("获取 GLFW 窗口句柄失败：{}", err.getMessage());
        }
        return null;
    }

    private static void openBrowser(String url) {
        if (url == null || url.isEmpty()) {
            return;
        }
        try {
            new ProcessBuilder("rundll32", "url.dll,FileProtocolHandler", url).start();
        } catch (Exception err) {
            LOGGER.warn("启动系统浏览器失败：{}", err.getMessage());
        }
    }

    private static void sendToggle(String json) {
        McNetRouter router = McNetRouter.getInstance();
        int apiPort = router.apiPort();
        String token = router.tokenHex();
        if (apiPort <= 0 || token == null || token.isEmpty()) {
            return;
        }
        Thread thread = new Thread(() -> {
            try {
                HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + apiPort + "/api/toggle"))
                        .timeout(Duration.ofSeconds(2))
                        .header("X-MCNR-Token", token)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                        .build();
                HTTP.send(request, HttpResponse.BodyHandlers.discarding());
            } catch (Exception err) {
                LOGGER.debug("发送 /api/toggle 失败（忽略）：{}", err.getMessage());
            }
        }, "mcnr-ui-toggle");
        thread.setDaemon(true);
        thread.start();
    }

    private static String escapeJson(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
