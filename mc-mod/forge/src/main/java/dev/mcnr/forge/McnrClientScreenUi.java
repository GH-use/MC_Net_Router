package dev.mcnr.forge;

import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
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
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import dev.mcnr.McNetRouter;
import dev.mcnr.i18n.McnrI18n;

/**
 * 客户端原生游戏内按钮 UI（零 net.minecraft.* import，全部反射适配）：
 * 监听 Forge ScreenEvent.Init.Post、MouseButtonPressed.Pre、MouseButtonReleased.Pre 与 MouseButtonReleased.Post，
 * 按实时 width/height 相对锚点添加总开关、逐服开关与「高级设置面板」；点击「高级设置面板」仅切换展开/收起，
 * 展开后只显示「复制面板地址」与「在浏览器中打开」两个按钮，并在 Pre 阶段拦截我方面板区域鼠标事件防点击穿透。
 */
public final class McnrClientScreenUi {

    private static final Logger LOGGER = LoggerFactory.getLogger(McnrClientScreenUi.class);
    private static final String COMPONENT_CLASS = "net.minecraft.network.chat.Component";
    private static final String BUTTON_CLASS = "net.minecraft.client.gui.components.Button";
    private static final String SCREEN_INIT_EVENT = "net.minecraftforge.client.event.ScreenEvent$Init$Post";
    private static final String SCREEN_MOUSE_EVENT = "net.minecraftforge.client.event.ScreenEvent$MouseButtonReleased$Post";
    private static final String SCREEN_PRESS_PRE_EVENT = "net.minecraftforge.client.event.ScreenEvent$MouseButtonPressed$Pre";
    private static final String SCREEN_RELEASE_PRE_EVENT = "net.minecraftforge.client.event.ScreenEvent$MouseButtonReleased$Pre";
    private static final int BUTTON_HEIGHT = 20;
    private static final int MARGIN = 6;
    private static final int GAP = 6;
    private static final int ADVANCED_WIDTH = 126;
    private static final int TOGGLE_WIDTH = 104;
    private static final int SERVER_WIDTH = 154;
    private static final int COPY_WIDTH = 128;
    private static final int OPEN_WIDTH = 144;

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(1))
            .build();
    private static final Map<String, String> SERVER_MODES = new ConcurrentHashMap<>();
    private static final Map<Object, List<Object>> SCREEN_WIDGETS = new IdentityHashMap<>();
    private static final Set<String> LOGGED_KINDS = ConcurrentHashMap.newKeySet();
    private static final List<ButtonMeta> BUTTON_META = new ArrayList<>();

    private static boolean registered;
    private static boolean expanded;
    private static boolean copiedFeedback;
    private static boolean configSyncRequested;
    private static volatile boolean globalEnabled = true;
    private static WeakReference<Object> currentScreen = new WeakReference<>(null);
    private static Object currentInitEvent;
    private static String lastSelectedServer = "";

    private McnrClientScreenUi() {
    }

    /** 反射向 Forge 事件总线注册屏幕监听器；失败时展开 InvocationTargetException 真实原因。 */
    public static synchronized void register() {
        if (registered) {
            return;
        }
        registered = true;
        try {
            ClassLoader loader = McnrClientScreenUi.class.getClassLoader();
            Class<?> forgeClass = Class.forName("net.minecraftforge.common.MinecraftForge", false, loader);
            Object eventBus = forgeClass.getField("EVENT_BUS").get(null);
            Class<?> priorityClass = Class.forName("net.minecraftforge.eventbus.api.EventPriority", false, loader);
            Object normalPriority = priorityClass.getField("NORMAL").get(null);
            boolean initOk = registerEvent(eventBus, normalPriority, SCREEN_INIT_EVENT, loader);
            boolean mouseOk = registerEvent(eventBus, normalPriority, SCREEN_MOUSE_EVENT, loader);
            boolean pressOk = registerEvent(eventBus, normalPriority, SCREEN_PRESS_PRE_EVENT, loader);
            boolean releaseOk = registerEvent(eventBus, normalPriority, SCREEN_RELEASE_PRE_EVENT, loader);
            if (!pressOk || !releaseOk) {
                LOGGER.debug("当前版本部分鼠标 Pre 事件不可用，点击穿透拦截将优雅降级：Pressed.Pre={} Released.Pre={}",
                        pressOk, releaseOk);
            }
            if (initOk) {
                LOGGER.info("已注册 Forge 游戏内按钮监听器：Init.Post={} MouseButtonReleased.Post={} Pressed.Pre={} Released.Pre={}",
                        initOk, mouseOk, pressOk, releaseOk);
            } else {
                LOGGER.warn("注册 Forge 游戏内按钮监听器失败：Init.Post 未注册成功，MouseButtonReleased.Post={}", mouseOk);
            }
        } catch (ReflectiveOperationException | RuntimeException err) {
            LOGGER.warn("注册游戏内按钮 UI 失败（忽略）：{}", describeError(err));
        }
    }

    private static boolean registerEvent(Object eventBus, Object normalPriority, String eventClassName, ClassLoader loader) {
        try {
            Class<?> eventClass = Class.forName(eventClassName, false, loader);
            Consumer<Object> listener = McnrClientScreenUi::onEvent;
            for (Method method : eventBus.getClass().getMethods()) {
                if (!method.getName().equals("addListener") || method.getParameterCount() != 4) {
                    continue;
                }
                Class<?>[] params = method.getParameterTypes();
                if (!params[0].isInstance(normalPriority) || params[1] != boolean.class
                        || params[2] != Class.class || !Consumer.class.isAssignableFrom(params[3])) {
                    continue;
                }
                try {
                    method.setAccessible(true);
                    method.invoke(eventBus, normalPriority, false, eventClass, listener);
                    return true;
                } catch (InvocationTargetException err) {
                    LOGGER.warn("注册事件 {} 失败：{}", eventClassName, describeError(err));
                } catch (ReflectiveOperationException | RuntimeException err) {
                    LOGGER.warn("注册事件 {} 失败：{}", eventClassName, describeError(err));
                }
            }
            for (Method method : eventBus.getClass().getMethods()) {
                if (!method.getName().equals("addListener") || method.getParameterCount() != 2) {
                    continue;
                }
                Class<?>[] params = method.getParameterTypes();
                if (params[0] != Class.class || !Consumer.class.isAssignableFrom(params[1])) {
                    continue;
                }
                try {
                    method.setAccessible(true);
                    method.invoke(eventBus, eventClass, listener);
                    return true;
                } catch (InvocationTargetException err) {
                    LOGGER.warn("注册事件 {} 失败：{}", eventClassName, describeError(err));
                } catch (ReflectiveOperationException | RuntimeException err) {
                    LOGGER.warn("注册事件 {} 失败：{}", eventClassName, describeError(err));
                }
            }
        } catch (ReflectiveOperationException | RuntimeException err) {
            LOGGER.warn("加载或注册事件 {} 失败：{}", eventClassName, describeError(err));
        }
        return false;
    }

    private static String describeError(Throwable err) {
        if (err == null) {
            return "未知异常";
        }
        if (err instanceof InvocationTargetException) {
            Throwable target = ((InvocationTargetException) err).getTargetException();
            if (target != null) {
                String message = target.getMessage();
                return target.getClass().getName() + ": " + (message == null ? "(无消息)" : message);
            }
        }
        String message = err.getMessage();
        return err.getClass().getName() + ": " + (message == null ? "(无消息)" : message);
    }

    private static void onEvent(Object event) {
        try {
            String eventName = event.getClass().getName();
            if (SCREEN_INIT_EVENT.equals(eventName) || eventName.endsWith("ScreenEvent$Init$Post")) {
                Object screen = invokeNoArg(event, "getScreen");
                if (screen == null) {
                    return;
                }
                String kind = screenKind(screen);
                if (kind == null) {
                    // 进入非目标界面：自动收起「高级设置」并释放旧目标界面、事件与按钮元数据的强引用
                    expanded = false;
                    copiedFeedback = false;
                    clearButtonMeta();
                    currentScreen = new WeakReference<>(null);
                    currentInitEvent = null;
                    return;
                }
                Object previousScreen = currentScreen.get();
                if (previousScreen != screen) {
                    // 切换到不同目标界面：自动收起「高级设置」；同界面缩放或 F11 重绘时保留展开状态
                    expanded = false;
                    copiedFeedback = false;
                }
                currentScreen = new WeakReference<>(screen);
                currentInitEvent = event;
                if ("multiplayer".equals(kind)) {
                    String selected = readSelectedServer(screen);
                    lastSelectedServer = selected == null ? "" : selected;
                }
                maybeSyncConfig();
                rebuild(screen, kind, event);
                return;
            }
            if (SCREEN_PRESS_PRE_EVENT.equals(eventName) || eventName.endsWith("ScreenEvent$MouseButtonPressed$Pre")) {
                handleMousePressedPre(event);
                return;
            }
            if (SCREEN_RELEASE_PRE_EVENT.equals(eventName) || eventName.endsWith("ScreenEvent$MouseButtonReleased$Pre")) {
                handleMouseReleasedPre(event);
                return;
            }
            if (SCREEN_MOUSE_EVENT.equals(eventName) || eventName.endsWith("ScreenEvent$MouseButtonReleased$Post")) {
                Object screen = invokeNoArg(event, "getScreen");
                if (screen == null) {
                    return;
                }
                String kind = screenKind(screen);
                if (!"multiplayer".equals(kind)) {
                    return;
                }
                String selected = readSelectedServer(screen);
                String normalized = selected == null ? "" : selected;
                if (!normalized.equals(lastSelectedServer)) {
                    lastSelectedServer = normalized;
                    rebuild(screen, kind, eventForScreen(screen));
                }
            }
        } catch (RuntimeException err) {
            LOGGER.debug("处理屏幕事件失败（忽略）：{}", describeError(err));
        }
    }

    private static Object eventForScreen(Object screen) {
        Object active = currentScreen.get();
        if (active == screen && currentInitEvent != null) {
            return currentInitEvent;
        }
        return null;
    }

    /** 在鼠标按下 Pre 阶段拦截我方面板按钮区域，防止点击穿透到底层服务器列表或其他原版控件。 */
    private static void handleMousePressedPre(Object event) {
        Object screen = invokeNoArg(event, "getScreen");
        Object active = currentScreen.get();
        if (screen == null || active == null || active != screen) {
            return;
        }
        Double mouseX = invokeNoArgDouble(event, "getMouseX");
        Double mouseY = invokeNoArgDouble(event, "getMouseY");
        if (mouseX == null || mouseY == null) {
            return;
        }
        ButtonMeta hit = findButtonMeta(mouseX, mouseY);
        if (hit == null) {
            return;
        }
        cancelEvent(event);
        int button = readEventButton(event);
        if (button != 0) {
            return;
        }
        if (!invokeWidgetClick(hit.widget, mouseX, mouseY, button)) {
            if (hit.action != null) {
                hit.action.run();
            }
        }
    }

    /** 在鼠标抬起 Pre 阶段拦截我方面板按钮区域，避免底层控件收到释放事件。 */
    private static void handleMouseReleasedPre(Object event) {
        Object screen = invokeNoArg(event, "getScreen");
        Object active = currentScreen.get();
        if (screen == null || active == null || active != screen) {
            return;
        }
        Double mouseX = invokeNoArgDouble(event, "getMouseX");
        Double mouseY = invokeNoArgDouble(event, "getMouseY");
        if (mouseX == null || mouseY == null) {
            return;
        }
        if (findButtonMeta(mouseX, mouseY) != null) {
            cancelEvent(event);
        }
    }

    private static int readEventButton(Object event) {
        Object value = invokeNoArg(event, "getButton");
        return value instanceof Number ? ((Number) value).intValue() : 0;
    }

    private static void cancelEvent(Object event) {
        for (Method method : event.getClass().getMethods()) {
            if (!method.getName().equals("setCanceled") || method.getParameterCount() != 1
                    || method.getParameterTypes()[0] != boolean.class) {
                continue;
            }
            try {
                method.setAccessible(true);
                method.invoke(event, true);
            } catch (ReflectiveOperationException | RuntimeException err) {
                LOGGER.debug("取消屏幕鼠标事件失败（忽略）：{}", describeError(err));
            }
            return;
        }
    }

    private static boolean invokeWidgetClick(Object widget, double mouseX, double mouseY, int button) {
        if (widget == null) {
            return false;
        }
        for (Class<?> type = widget.getClass(); type != null && type != Object.class; type = type.getSuperclass()) {
            for (String name : new String[] {"mouseClicked", "m_6375_"}) {
                try {
                    Method method = type.getDeclaredMethod(name, double.class, double.class, int.class);
                    if (method.getReturnType() != void.class && method.getReturnType() != boolean.class) {
                        continue;
                    }
                    method.setAccessible(true);
                    method.invoke(widget, mouseX, mouseY, button);
                    return true;
                } catch (NoSuchMethodException ignored) {
                    // 继续向父类或下一个候选名查找
                } catch (InvocationTargetException err) {
                    LOGGER.warn("调用游戏内按钮点击方法失败：{}", describeError(err));
                    return true;
                } catch (ReflectiveOperationException | RuntimeException err) {
                    LOGGER.warn("调用游戏内按钮点击方法失败：{}", describeError(err));
                    return true;
                }
            }
        }
        return false;
    }

    private static void recordButtonMeta(Object widget, int x, int y, int width, int height, Runnable action) {
        if (widget == null) {
            return;
        }
        synchronized (BUTTON_META) {
            BUTTON_META.add(new ButtonMeta(widget, x, y, width, height, action));
        }
    }

    private static ButtonMeta findButtonMeta(double mouseX, double mouseY) {
        List<ButtonMeta> snapshot;
        synchronized (BUTTON_META) {
            snapshot = new ArrayList<>(BUTTON_META);
        }
        for (ButtonMeta meta : snapshot) {
            if (meta.contains(mouseX, mouseY)) {
                return meta;
            }
        }
        return null;
    }

    private static void clearButtonMeta() {
        synchronized (BUTTON_META) {
            BUTTON_META.clear();
        }
    }

    private static Double invokeNoArgDouble(Object target, String name) {
        Object value = invokeNoArg(target, name);
        if (value instanceof Number) {
            return ((Number) value).doubleValue();
        }
        return null;
    }

    private static final class ButtonMeta {
        private final Object widget;
        private final int x;
        private final int y;
        private final int width;
        private final int height;
        private final Runnable action;

        private ButtonMeta(Object widget, int x, int y, int width, int height, Runnable action) {
            this.widget = widget;
            this.x = x;
            this.y = y;
            this.width = width;
            this.height = height;
            this.action = action;
        }

        private boolean contains(double mouseX, double mouseY) {
            return mouseX >= x && mouseX < x + width && mouseY >= y && mouseY < y + height;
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

    private static void rebuild(Object screen, String kind, Object initEvent) {
        final Object eventRef = initEvent != null ? initEvent : eventForScreen(screen);
        removeAddedWidgets(screen, eventRef);
        clearButtonMeta();
        Integer width = readIntField(screen, "width", "f_96543_");
        Integer height = readIntField(screen, "height", "f_96544_");
        if (width == null || height == null) {
            LOGGER.debug("读取界面宽高失败，跳过游戏内按钮定位");
            return;
        }
        List<Object> widgets = new ArrayList<>();
        int right = width - MARGIN;
        int top = MARGIN;
        int x = right - ADVANCED_WIDTH;

        Runnable advancedAction = () -> {
            expanded = !expanded;
            copiedFeedback = false;
            rebuild(screen, kind, eventRef);
        };
        Object advanced = createButton(McnrI18n.translate("mcnr.panel.advanced"),
                x, top, ADVANCED_WIDTH, BUTTON_HEIGHT, advancedAction);
        addTrackedWidget(screen, advanced, x, top, ADVANCED_WIDTH, BUTTON_HEIGHT, advancedAction, widgets, eventRef);

        x -= GAP + TOGGLE_WIDTH;
        Runnable toggleAction = () -> {
            globalEnabled = !globalEnabled;
            sendToggle("{\"enabled\":" + globalEnabled + "}");
            rebuild(screen, kind, eventRef);
        };
        Object toggle = createButton(globalEnabled ? McnrI18n.translate("mcnr.route.on")
                : McnrI18n.translate("mcnr.route.off"), x, top, TOGGLE_WIDTH, BUTTON_HEIGHT, toggleAction);
        addTrackedWidget(screen, toggle, x, top, TOGGLE_WIDTH, BUTTON_HEIGHT, toggleAction, widgets, eventRef);

        if ("multiplayer".equals(kind)) {
            String server = readSelectedServer(screen);
            String mode = server == null ? "default" : SERVER_MODES.getOrDefault(server, "default");
            String serverLabel = server == null ? McnrI18n.translate("mcnr.server.unselected")
                    : McnrI18n.translate(serverModeKey(mode));
            x -= GAP + SERVER_WIDTH;
            Runnable serverAction = () -> {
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
                rebuild(screen, kind, eventRef);
            };
            Object serverButton = createButton(serverLabel, x, top, SERVER_WIDTH, BUTTON_HEIGHT, serverAction);
            addTrackedWidget(screen, serverButton, x, top, SERVER_WIDTH, BUTTON_HEIGHT, serverAction, widgets, eventRef);
        }

        if (expanded) {
            int actionsY = top + BUTTON_HEIGHT + 6;
            int openX = right - OPEN_WIDTH;
            int copyX = openX - GAP - COPY_WIDTH;
            Runnable copyAction = () -> {
                if (copyToClipboard(panelUrl())) {
                    copiedFeedback = true;
                    rebuild(screen, kind, eventRef);
                }
            };
            Object copy = createButton(copiedFeedback ? McnrI18n.translate("mcnr.panel.copied")
                    : McnrI18n.translate("mcnr.panel.copy"),
                    copyX, actionsY, COPY_WIDTH, BUTTON_HEIGHT, copyAction);
            addTrackedWidget(screen, copy, copyX, actionsY, COPY_WIDTH, BUTTON_HEIGHT, copyAction, widgets, eventRef);
            Runnable openAction = () -> openBrowser(panelUrl());
            Object open = createButton(McnrI18n.translate("mcnr.panel.open"),
                    openX, actionsY, OPEN_WIDTH, BUTTON_HEIGHT, openAction);
            addTrackedWidget(screen, open, openX, actionsY, OPEN_WIDTH, BUTTON_HEIGHT, openAction, widgets, eventRef);
        }
        if (!widgets.isEmpty()) {
            SCREEN_WIDGETS.put(screen, widgets);
            if (LOGGED_KINDS.add(kind)) {
                LOGGER.info("已向 {} 界面注入 {} 个游戏内按钮控件", kind, widgets.size());
            }
        }
    }

    private static void addTrackedWidget(Object screen, Object widget, int x, int y, int width, int height, Runnable action,
            List<Object> collector, Object initEvent) {
        if (widget == null) {
            return;
        }
        if (addWidget(screen, widget, collector, initEvent)) {
            recordButtonMeta(widget, x, y, width, height, action);
        }
    }

    private static boolean addWidget(Object screen, Object widget, List<Object> collector, Object initEvent) {
        if (widget == null) {
            return false;
        }
        if (initEvent != null && addViaEvent(initEvent, "addListener", widget)) {
            collector.add(widget);
            return true;
        }
        for (Class<?> type = screen.getClass(); type != null && type != Object.class; type = type.getSuperclass()) {
            for (Method method : type.getDeclaredMethods()) {
                if (!isWidgetAddMethod(method)) {
                    continue;
                }
                if (!method.getParameterTypes()[0].isInstance(widget)) {
                    continue;
                }
                try {
                    method.setAccessible(true);
                    method.invoke(screen, widget);
                    collector.add(widget);
                    return true;
                } catch (InvocationTargetException err) {
                    LOGGER.warn("添加游戏内按钮控件失败：{}", describeError(err));
                } catch (ReflectiveOperationException | RuntimeException err) {
                    LOGGER.warn("添加游戏内按钮控件失败：{}", describeError(err));
                }
            }
        }
        LOGGER.warn("向界面添加按钮控件失败：未找到可用的 Screen 注入方法");
        return false;
    }

    private static boolean isWidgetAddMethod(Method method) {
        if (method.getParameterCount() != 1) {
            return false;
        }
        String name = method.getName();
        return name.equals("addRenderableWidget") || name.equals("m_142416_");
    }

    private static boolean isWidgetRemoveMethod(Method method) {
        if (method.getParameterCount() != 1) {
            return false;
        }
        String name = method.getName();
        return name.equals("removeWidget") || name.equals("m_169411_");
    }

    private static boolean addViaEvent(Object event, String methodName, Object widget) {
        for (Method method : event.getClass().getMethods()) {
            if (!method.getName().equals(methodName) || method.getParameterCount() != 1) {
                continue;
            }
            if (!method.getParameterTypes()[0].isInstance(widget)) {
                continue;
            }
            try {
                method.setAccessible(true);
                method.invoke(event, widget);
                return true;
            } catch (InvocationTargetException err) {
                LOGGER.warn("通过事件 {} 操作控件失败：{}", methodName, describeError(err));
            } catch (ReflectiveOperationException | RuntimeException err) {
                LOGGER.warn("通过事件 {} 操作控件失败：{}", methodName, describeError(err));
            }
        }
        return false;
    }

    private static void removeAddedWidgets(Object screen, Object initEvent) {
        List<Object> widgets = SCREEN_WIDGETS.remove(screen);
        if (widgets == null || widgets.isEmpty()) {
            return;
        }
        for (Object widget : widgets) {
            if (initEvent != null && addViaEvent(initEvent, "removeListener", widget)) {
                continue;
            }
            for (Class<?> type = screen.getClass(); type != null && type != Object.class; type = type.getSuperclass()) {
                for (Method method : type.getDeclaredMethods()) {
                    if (!isWidgetRemoveMethod(method) || !method.getParameterTypes()[0].isInstance(widget)) {
                        continue;
                    }
                    try {
                        method.setAccessible(true);
                        method.invoke(screen, widget);
                    } catch (ReflectiveOperationException | RuntimeException ignored) {
                        // 忽略移除失败
                    }
                }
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
                LOGGER.warn("创建游戏内按钮失败：无法创建文本组件（{}）", label);
                return null;
            }
            Class<?> onPressType = findOnPressType(buttonClass);
            Object onPress = null;
            if (onPressType != null) {
                InvocationHandler handler = (proxy, method, args) -> {
                    if (method.getDeclaringClass() == Object.class) {
                        String name = method.getName();
                        if ("toString".equals(name)) {
                            return "McnrButtonOnPress";
                        }
                        if ("hashCode".equals(name)) {
                            return System.identityHashCode(proxy);
                        }
                        if ("equals".equals(name)) {
                            return args != null && args.length == 1 && proxy == args[0];
                        }
                        return null;
                    }
                    if (action != null) {
                        action.run();
                    }
                    return null;
                };
                onPress = Proxy.newProxyInstance(loader, new Class<?>[] {onPressType}, handler);
            }
            Object widget = null;
            if (onPress != null) {
                for (Method method : buttonClass.getMethods()) {
                    if (!isButtonBuilderMethod(method, component, buttonClass, onPressType)) {
                        continue;
                    }
                    try {
                        Object builder = method.invoke(null, component, onPress);
                        if (builder != null) {
                            Object bounded = invokeBuilderBounds(builder, x, y, width, height);
                            if (bounded != null) {
                                builder = bounded;
                            }
                            widget = invokeBuilderBuild(builder, buttonClass);
                            if (widget != null) {
                                break;
                            }
                        }
                    } catch (InvocationTargetException err) {
                        LOGGER.warn("调用游戏内按钮 builder 失败（{}）：{}", label, describeError(err));
                    } catch (ReflectiveOperationException | RuntimeException err) {
                        LOGGER.warn("调用游戏内按钮 builder 失败（{}）：{}", label, describeError(err));
                    }
                }
                if (widget == null) {
                    for (Constructor<?> constructor : buttonClass.getDeclaredConstructors()) {
                        Class<?>[] params = constructor.getParameterTypes();
                        if (params.length == 6 && params[0] == int.class && params[1] == int.class
                                && params[2] == int.class && params[3] == int.class
                                && params[4].isInstance(component) && params[5].isInstance(onPress)) {
                            try {
                                constructor.setAccessible(true);
                                widget = constructor.newInstance(x, y, width, height, component, onPress);
                                break;
                            } catch (ReflectiveOperationException | RuntimeException err) {
                                LOGGER.warn("通过构造器创建游戏内按钮失败（{}）：{}", label, describeError(err));
                            }
                        }
                    }
                }
            }
            if (widget != null && action == null) {
                deactivateButton(widget);
            }
            if (widget == null) {
                LOGGER.warn("创建游戏内按钮失败：未匹配到有效构造入口（{}）", label);
            }
            return widget;
        } catch (ReflectiveOperationException | RuntimeException err) {
            LOGGER.warn("创建游戏内按钮失败（{}）：{}", label, describeError(err));
        }
        return null;
    }

    private static boolean isButtonBuilderMethod(Method method, Object component, Class<?> buttonClass,
            Class<?> onPressType) {
        if (!Modifier.isStatic(method.getModifiers()) || method.getParameterCount() != 2) {
            return false;
        }
        Class<?>[] params = method.getParameterTypes();
        if (!params[0].isInstance(component)) {
            return false;
        }
        if (onPressType == null || !params[1].isAssignableFrom(onPressType)) {
            return false;
        }
        Class<?> returnType = method.getReturnType();
        if (returnType == void.class || returnType == Object.class) {
            return false;
        }
        return !buttonClass.isAssignableFrom(returnType);
    }

    private static Object invokeBuilderBounds(Object builder, int x, int y, int width, int height) {
        for (Method method : builder.getClass().getMethods()) {
            if (method.getParameterCount() != 4) {
                continue;
            }
            Class<?>[] params = method.getParameterTypes();
            if (params[0] != int.class || params[1] != int.class || params[2] != int.class || params[3] != int.class) {
                continue;
            }
            Class<?> returnType = method.getReturnType();
            if (returnType == void.class || !returnType.isAssignableFrom(builder.getClass())) {
                continue;
            }
            try {
                method.setAccessible(true);
                Object result = method.invoke(builder, x, y, width, height);
                return result != null ? result : builder;
            } catch (ReflectiveOperationException | RuntimeException err) {
                LOGGER.warn("设置游戏内按钮边界失败：{}", describeError(err));
                return null;
            }
        }
        return null;
    }

    private static Object invokeBuilderBuild(Object builder, Class<?> buttonClass) {
        for (Method method : builder.getClass().getMethods()) {
            if (method.getParameterCount() != 0) {
                continue;
            }
            Class<?> returnType = method.getReturnType();
            if (returnType == void.class || !buttonClass.isAssignableFrom(returnType)) {
                continue;
            }
            try {
                method.setAccessible(true);
                return method.invoke(builder);
            } catch (ReflectiveOperationException | RuntimeException err) {
                LOGGER.warn("构建游戏内按钮失败：{}", describeError(err));
                return null;
            }
        }
        return null;
    }

    private static void deactivateButton(Object button) {
        for (Class<?> type = button.getClass(); type != null && type != Object.class; type = type.getSuperclass()) {
            for (String name : new String[] {"active", "f_93623_"}) {
                try {
                    Field field = type.getDeclaredField(name);
                    if (field.getType() == boolean.class) {
                        field.setAccessible(true);
                        field.setBoolean(button, false);
                        return;
                    }
                } catch (NoSuchFieldException ignored) {
                    // 继续尝试其他候选字段名
                } catch (ReflectiveOperationException | RuntimeException ignored) {
                    return;
                }
            }
        }
    }

    private static Object createComponent(Class<?> componentClass, String text) {
        try {
            for (String name : new String[] {"literal", "m_237113_"}) {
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
            LOGGER.warn("创建文本组件失败：{}", describeError(err));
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
            // 继续扫描按钮类内部接口
        }
        for (Class<?> nested : buttonClass.getDeclaredClasses()) {
            if (!nested.isInterface()) {
                continue;
            }
            int abstractCount = 0;
            boolean buttonParam = false;
            for (Method method : nested.getMethods()) {
                if (!Modifier.isAbstract(method.getModifiers()) || Modifier.isStatic(method.getModifiers())) {
                    continue;
                }
                abstractCount++;
                if (method.getParameterCount() == 1
                        && method.getParameterTypes()[0].isAssignableFrom(buttonClass)) {
                    buttonParam = true;
                }
            }
            if (abstractCount == 1 && buttonParam) {
                return nested;
            }
        }
        return null;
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
        Object selectionList = null;
        for (Class<?> type = screen.getClass(); type != null && type != Object.class; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                Class<?> fieldType = field.getType();
                if (inheritsTypeName(fieldType, "ServerSelectionList")
                        || inheritsTypeName(fieldType, "AbstractSelectionList")) {
                    try {
                        field.setAccessible(true);
                        Object value = field.get(screen);
                        if (value != null) {
                            selectionList = value;
                            break;
                        }
                    } catch (ReflectiveOperationException | RuntimeException ignored) {
                        // 忽略单个字段读取失败
                    }
                }
            }
            if (selectionList != null) {
                break;
            }
        }
        if (selectionList == null) {
            return null;
        }
        Object entry = null;
        for (String name : new String[] {"getSelected", "m_93511_"}) {
            Object value = invokeNoArg(selectionList, name);
            if (value != null) {
                entry = value;
                break;
            }
        }
        if (entry == null) {
            for (Class<?> type = selectionList.getClass(); type != null && type != Object.class; type = type.getSuperclass()) {
                for (Field field : type.getDeclaredFields()) {
                    String name = field.getName();
                    if (!name.equals("selected") && !name.equals("f_93420_")
                            && !field.getType().getSimpleName().contains("Entry")) {
                        continue;
                    }
                    try {
                        field.setAccessible(true);
                        Object value = field.get(selectionList);
                        if (value != null && !(value instanceof String)) {
                            entry = value;
                            break;
                        }
                    } catch (ReflectiveOperationException | RuntimeException ignored) {
                        // 忽略单个字段读取失败
                    }
                }
                if (entry != null) {
                    break;
                }
            }
        }
        if (entry == null) {
            return null;
        }
        Object serverData = entry;
        if (!entry.getClass().getSimpleName().contains("ServerData")) {
            Object nested = null;
            for (Class<?> type = entry.getClass(); type != null && type != Object.class; type = type.getSuperclass()) {
                for (Field field : type.getDeclaredFields()) {
                    if (!field.getType().getSimpleName().contains("ServerData")) {
                        continue;
                    }
                    try {
                        field.setAccessible(true);
                        Object value = field.get(entry);
                        if (value != null) {
                            nested = value;
                            break;
                        }
                    } catch (ReflectiveOperationException | RuntimeException ignored) {
                        // 忽略单个字段读取失败
                    }
                }
                if (nested != null) {
                    break;
                }
            }
            if (nested == null) {
                return null;
            }
            serverData = nested;
        }
        for (String name : new String[] {"ip", "f_89908_"}) {
            for (Class<?> type = serverData.getClass(); type != null && type != Object.class; type = type.getSuperclass()) {
                try {
                    Field field = type.getDeclaredField(name);
                    if (field.getType() == String.class) {
                        field.setAccessible(true);
                        Object value = field.get(serverData);
                        if (value instanceof String && !((String) value).isBlank()) {
                            return ((String) value).trim().toLowerCase(Locale.ROOT);
                        }
                    }
                } catch (NoSuchFieldException ignored) {
                    // 继续向父类与下一个候选名查找
                } catch (ReflectiveOperationException | RuntimeException ignored) {
                    // 忽略单个字段读取失败
                }
            }
        }
        for (Class<?> type = serverData.getClass(); type != null && type != Object.class; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (field.getType() != String.class) {
                    continue;
                }
                String name = field.getName().toLowerCase(Locale.ROOT);
                if (name.contains("name")) {
                    continue;
                }
                try {
                    field.setAccessible(true);
                    Object value = field.get(serverData);
                    if (!(value instanceof String)) {
                        continue;
                    }
                    String text = ((String) value).trim();
                    if (!text.isEmpty() && (text.contains(".") || text.contains(":"))) {
                        return text.toLowerCase(Locale.ROOT);
                    }
                } catch (ReflectiveOperationException | RuntimeException ignored) {
                    // 忽略单个字段读取失败
                }
            }
        }
        return null;
    }

    private static boolean inheritsTypeName(Class<?> type, String fragment) {
        for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
            if (current.getSimpleName().contains(fragment)) {
                return true;
            }
        }
        return false;
    }

    private static String serverModeKey(String mode) {
        switch (mode) {
            case "proxy":
                return "mcnr.server.proxy";
            case "direct":
                return "mcnr.server.direct";
            default:
                return "mcnr.server.default";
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
        return McnrI18n.appendLanguage("http://127.0.0.1:" + apiPort + "/ui?token=" + token,
                McnrI18n.currentLanguageCode());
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
            LOGGER.warn("复制面板地址失败：{}", describeError(err));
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
            LOGGER.warn("获取 GLFW 窗口句柄失败：{}", describeError(err));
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
            LOGGER.warn("启动系统浏览器失败：{}", describeError(err));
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

    private static void maybeSyncConfig() {
        if (configSyncRequested) {
            return;
        }
        McNetRouter router = McNetRouter.getInstance();
        int apiPort = router.apiPort();
        String token = router.tokenHex();
        if (apiPort <= 0 || token == null || token.isEmpty()) {
            return;
        }
        configSyncRequested = true;
        Thread thread = new Thread(() -> {
            try {
                HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + apiPort + "/api/config"))
                        .timeout(Duration.ofSeconds(2))
                        .header("X-MCNR-Token", token)
                        .GET()
                        .build();
                HttpResponse<String> response = HTTP.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (response.statusCode() == 200) {
                    applyConfigJson(response.body());
                }
            } catch (Exception ignored) {
                // 配置同步失败时静默忽略，不打扰游戏界面
            }
        }, "mcnr-ui-config-sync");
        thread.setDaemon(true);
        thread.start();
    }

    private static void applyConfigJson(String json) {
        if (json == null) {
            return;
        }
        int enabledIndex = json.indexOf("\"enabled\"");
        if (enabledIndex >= 0) {
            int colon = json.indexOf(':', enabledIndex + 9);
            if (colon >= 0) {
                int cursor = colon + 1;
                while (cursor < json.length() && Character.isWhitespace(json.charAt(cursor))) {
                    cursor++;
                }
                if (json.startsWith("true", cursor)) {
                    globalEnabled = true;
                } else if (json.startsWith("false", cursor)) {
                    globalEnabled = false;
                }
            }
        }
        Map<String, String> overrides = parseServerOverrides(json);
        if (overrides != null) {
            SERVER_MODES.clear();
            SERVER_MODES.putAll(overrides);
        }
    }

    private static Map<String, String> parseServerOverrides(String json) {
        int keyIndex = json.indexOf("\"server_overrides\"");
        if (keyIndex < 0) {
            return null;
        }
        int brace = json.indexOf('{', keyIndex);
        if (brace < 0) {
            return null;
        }
        int end = findMatchingBrace(json, brace);
        if (end < 0) {
            return null;
        }
        Map<String, String> result = new HashMap<>();
        int cursor = brace + 1;
        while (cursor < end) {
            int keyStart = json.indexOf('"', cursor);
            if (keyStart < 0 || keyStart >= end) {
                break;
            }
            int keyEnd = findStringEnd(json, keyStart + 1, end);
            if (keyEnd < 0) {
                break;
            }
            String key = json.substring(keyStart + 1, keyEnd);
            int colon = json.indexOf(':', keyEnd + 1);
            if (colon < 0 || colon >= end) {
                break;
            }
            int valueStart = json.indexOf('"', colon + 1);
            if (valueStart < 0 || valueStart >= end) {
                break;
            }
            int valueEnd = findStringEnd(json, valueStart + 1, end);
            if (valueEnd < 0) {
                break;
            }
            String value = json.substring(valueStart + 1, valueEnd).toLowerCase(Locale.ROOT);
            if (!key.isBlank() && ("proxy".equals(value) || "direct".equals(value))) {
                result.put(key.trim().toLowerCase(Locale.ROOT), value);
            }
            cursor = valueEnd + 1;
        }
        return result;
    }

    private static int findMatchingBrace(String json, int openIndex) {
        int depth = 0;
        boolean inString = false;
        for (int index = openIndex; index < json.length(); index++) {
            char ch = json.charAt(index);
            if (ch == '"' && (index == 0 || json.charAt(index - 1) != '\\')) {
                inString = !inString;
                continue;
            }
            if (inString) {
                continue;
            }
            if (ch == '{') {
                depth++;
            } else if (ch == '}') {
                depth--;
                if (depth == 0) {
                    return index;
                }
            }
        }
        return -1;
    }

    private static int findStringEnd(String json, int start, int limit) {
        for (int index = start; index < limit; index++) {
            char ch = json.charAt(index);
            if (ch == '\\') {
                index++;
                continue;
            }
            if (ch == '"') {
                return index;
            }
        }
        return -1;
    }

    private static String escapeJson(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
