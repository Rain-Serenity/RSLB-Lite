package com.rserene.chosen.server.login;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.bukkit.Bukkit;
import org.bukkit.plugin.Plugin;

/**
 * ViaVersion / ViaBackwards 兼容层（软兼容，无编译期依赖）。
 *
 * 背景：26.4 的登录握手改为 X25519 + HKDF 后，低版本客户端（如 1.20.4）需要经由
 * ViaBackwards 才能连接 26.4 服务端。ViaBackwards 会代替客户端完成 26.4 密钥协商，
 * 同时用旧的 RSA 握手与低版本客户端通信。低版本客户端调用 joinServer 时提交的是
 * 旧版 SHA-1 serverHash，而 26.4 服务端算出来的是新的 Base32 authenticationDigest，
 * 两者不一致。
 *
 * 原版服务端由 ViaVersion 通过包装 MinecraftSessionService 来修正：
 * {@code BukkitSessionAuthenticationProvider#redirectSessionCheck} 会记录
 * "新 digest -> 旧 serverHash" 的映射，服务端调用 hasJoinedServer 时由代理替换。
 * 但 RSLB-Lite 使用自己的 HTTP 客户端（Yggdrasil hasJoined）校验会话，不经过服务端的
 * SessionService，因此需要主动向 Via 查询这个映射；否则低版本玩家会因"新 digest
 * 在会话服务器上查不到"而被踢（无效的会话）。
 *
 * 这里全部用反射访问 Via 的内部实现，任何一步失败都会静默回退到原 digest，
 * 不影响未安装 Via 或 Via 版本不匹配时的正常登录。
 */
final class ViaCompat {
    private static final String VIA_API_CLASS = "com.viaversion.viaversion.api.Via";
    private static final String SESSION_AUTH_PROVIDER_CLASS =
        "com.viaversion.viaversion.protocols.v26_3to26_4.provider.SessionAuthenticationProvider";

    private final Logger logger;
    private volatile boolean resolved;
    private volatile Map<String, String> redirects;

    ViaCompat(Logger logger) {
        this.logger = logger;
    }

    /**
     * 将 26.4 的 authenticationDigest 转换为低版本客户端实际提交给会话服务器的旧版
     * serverHash；没有 Via 重定向时原样返回。
     */
    String resolveServerId(String authenticationDigest) {
        Map<String, String> map = redirects();
        if (map == null) {
            return authenticationDigest;
        }
        try {
            String legacy = map.get(authenticationDigest);
            return legacy != null && !legacy.isEmpty() ? legacy : authenticationDigest;
        } catch (Exception e) {
            return authenticationDigest;
        }
    }

    private Map<String, String> redirects() {
        if (resolved) {
            return redirects;
        }
        synchronized (this) {
            if (!resolved) {
                try {
                    redirects = install();
                } catch (Throwable t) {
                    redirects = null;
                    logger.log(Level.FINE, "Via compat unavailable: " + t);
                }
                resolved = true;
            }
            return redirects;
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, String> install() throws Exception {
        Plugin viaPlugin = Bukkit.getPluginManager().getPlugin("ViaVersion");
        if (viaPlugin == null || !viaPlugin.isEnabled()) {
            return null;
        }
        ClassLoader viaLoader = viaPlugin.getClass().getClassLoader();

        Class<?> viaClass = viaLoader.loadClass(VIA_API_CLASS);
        Object manager = viaClass.getMethod("getManager").invoke(null);
        Object providers = manager.getClass().getMethod("getProviders").invoke(manager);
        Class<?> providerType = viaLoader.loadClass(SESSION_AUTH_PROVIDER_CLASS);
        Method getProvider = providers.getClass().getMethod("get", Class.class);
        Object provider = getProvider.invoke(providers, providerType);
        if (provider == null) {
            return null;
        }

        Field redirectsField = provider.getClass().getDeclaredField("redirects");
        redirectsField.setAccessible(true);
        Object value = redirectsField.get(provider);
        if (value instanceof Map<?, ?> map) {
            logger.info("Via compat enabled - legacy session hash redirect available for ViaBackwards clients");
            return (Map<String, String>) map;
        }
        return null;
    }
}
