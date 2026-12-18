package com.rserene.chosen.server.login;

import com.rserene.chosen.server.RSLBL;
import com.rserene.chosen.server.auth.AuthResult;
import com.rserene.chosen.server.auth.LoginAuthResult;
import com.rserene.chosen.server.config.PluginConfig;
import com.rserene.chosen.server.main.RSLBCore;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.papermc.paper.network.ChannelAttributes;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import net.minecraft.SharedConstants;
import net.minecraft.network.Connection;
import net.minecraft.network.HandlerNames;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ServerboundChatSessionUpdatePacket;
import net.minecraft.network.protocol.login.ClientboundApplyOptionsPacket;
import net.minecraft.network.protocol.login.ClientboundKeyPacket;
import net.minecraft.network.protocol.login.ClientboundLoginDisconnectPacket;
import net.minecraft.network.protocol.login.ConnectionOptionsPacket;
import net.minecraft.network.protocol.login.ServerboundHelloPacket;
import net.minecraft.network.protocol.login.ServerboundKeyPacket;
import net.minecraft.network.protocol.login.ServerboundOptionsAppliedPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.server.network.ServerLoginPacketListenerImpl;
import net.minecraft.util.SignatureValidator;
import net.minecraft.util.crypto.CryptException;
import net.minecraft.util.crypto.PublicPeerInfo;
import net.minecraft.util.crypto.SessionKeyExchange;
import net.minecraft.util.crypto.SessionKeys;
import net.minecraft.util.crypto.StreamCryptoUtils;
import org.bukkit.Bukkit;

/**
 * 纯 NMS 多 Yggdrasil 登录拦截器（Paper 26.4.1 / Folia）。
 *
 * 通过包装 ServerBootstrapAcceptor 的 ChannelInitializer，使每个新连接在
 * initChannel 内（即客户端首个数据包被处理之前）就注入登录拦截器。
 *
 * 26.4 的登录加密已从单一 RSA/AES 共享密钥改为 X25519 + HKDF 的双向会话密钥
 * 协商（{@link SessionKeyExchange} / {@link SessionKeys}），并新增了
 * "客户端确认应用连接选项"（{@link ClientboundApplyOptionsPacket} /
 * {@link ServerboundOptionsAppliedPacket}）阶段。因此本拦截器按原版顺序重放握手：
 *
 *  1. ServerboundHelloPacket 被消费，用 {@code MinecraftServer#connectionPeerFactory()}
 *     生成服务端会话密钥对，回送携带 shouldAuthenticate=true 的
 *     {@link ClientboundKeyPacket}，强制客户端携带会话令牌调用 joinServer；
 *  2. ServerboundKeyPacket 被消费后校验 HMAC 完整性签名（防中间人），
 *     并用双方公钥派生出双向密钥，随后下发 ApplyOptions(FLAG_ENCRYPTION)；
 *  3. 客户端回 ServerboundOptionsAppliedPacket 时安装双向加密（等价于原版
 *     applyConnectionOptions），再以 {@code computeKeysAuthenticationDigest()}
 *     作为 serverId 调用 RSLBL 的 AuthHandler（hasJoined）逐个校验已配置的
 *     Yggdrasil 服务；
 *  4. 仅当返回 ALLOW 时，设置登录监听器的 resolvedUserProfile 与
 *     state = VERIFYING 恢复 vanilla 登录状态机（这两个字段自 26.4 起为 public，
 *     不再需要反射），由原生 tick() 驱动压缩、重名检查与 LoginFinished。
 *     未认证玩家在登录阶段即被断开，无法进入游戏。
 *
 * 26.2 起 AsyncPlayerPreLoginEvent 在原版会话校验任务（$1.run）内触发，
 * 而该任务随 key 包被本插件消费而跳过，因此 ALLOW 后需反射调用
 * callPlayerPreLoginEvents 补发预登录事件（LuckPerms 等权限插件依赖它
 * 预加载数据），再恢复状态机，顺序与原版一致。
 *
 * 同一拦截器贯穿到 play 阶段：按 settings.profile-key-verify 决定是否消费
 * ServerboundChatSessionUpdatePacket，跳过原版对会话公钥的签名校验，避免
 * 外置登录玩家因密钥非 Mojang 签发而被踢出。
 */
public final class LoginHandler {
    private static final String HANDLER_NAME = "rslb_login_handler";
    private static final String ACCEPTOR_CLASS = "io.netty.bootstrap.ServerBootstrap$ServerBootstrapAcceptor";
    /** 原版握手与密钥派生中使用的服务端名称常量（SessionKeyExchange#connectionParams）。 */
    private static final String SERVER_NAME = "server";
    private static final AtomicInteger AUTH_THREAD_ID = new AtomicInteger();

    private final RSLBL plugin;
    private final MinecraftServer server;
    private final Map<Connection, LoginSession> sessions = new ConcurrentHashMap<>();
    private final Set<Object> wrappedAcceptors = ConcurrentHashMap.newKeySet();
    private final ViaCompat viaCompat;

    private Method callPlayerPreLoginEventsMethod;

    private volatile io.papermc.paper.threadedregions.scheduler.ScheduledTask tickTask;

    public LoginHandler(RSLBL plugin) {
        this.plugin = plugin;
        this.server = getMinecraftServer();
        this.viaCompat = new ViaCompat(plugin.getLogger());
        try {
            this.callPlayerPreLoginEventsMethod =
                ServerLoginPacketListenerImpl.class.getDeclaredMethod("callPlayerPreLoginEvents", com.mojang.authlib.GameProfile.class);
            this.callPlayerPreLoginEventsMethod.setAccessible(true);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to resolve NMS fields for login interception", e);
        }
    }

    public void start() {
        this.wrapAcceptors();
        this.tickTask = Bukkit.getGlobalRegionScheduler().runAtFixedRate(plugin, task -> injectAll(), 1L, 1L);
        plugin.getLogger().info("Login interceptor enabled - all logins will be verified against configured Yggdrasil services");
    }

    public void stop() {
        if (this.tickTask != null) {
            this.tickTask.cancel();
        }
    }

    private static MinecraftServer getMinecraftServer() {
        try {
            Object craftServer = Bukkit.getServer();
            Method getServer = craftServer.getClass().getMethod("getServer");
            return (MinecraftServer) getServer.invoke(craftServer);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to access MinecraftServer", e);
        }
    }

    private void injectAll() {
        wrapAcceptors();
        try {
            List<Connection> connections = this.server.getConnection().getConnections();
            for (Connection connection : connections) {
                if (connection.isMemoryConnection()) {
                    continue;
                }
                Channel channel = connection.channel;
                if (channel == null) {
                    continue;
                }
                if (channel.pipeline().get(HANDLER_NAME) != null) {
                    continue;
                }
                channel.eventLoop().execute(() -> inject(channel));
            }
        } catch (Exception e) {
            plugin.logDebug("Login interceptor scan failed: " + e.getMessage());
        }
    }

    /**
     * Wraps the ChannelInitializer of every server bootstrap acceptor so that
     * each newly accepted connection gets the login interceptor installed
     * inside initChannel(), i.e. before the first packet of the client is ever
     * processed. A plain per-tick scan loses the race against local clients
     * whose handshake + LoginStart arrive within milliseconds of connect.
     */
    private void wrapAcceptors() {
        try {
            for (ChannelFuture future : getServerChannels()) {
                Channel serverChannel = future.channel();
                if (serverChannel == null) {
                    continue;
                }
                for (Map.Entry<String, ChannelHandler> entry : serverChannel.pipeline()) {
                    Class<?> acceptorType = findAcceptorType(entry.getValue().getClass());
                    if (acceptorType == null) {
                        continue;
                    }
                    ChannelHandler acceptor = entry.getValue();
                    if (this.wrappedAcceptors.contains(acceptor)) {
                        continue;
                    }
                    try {
                        Field childHandlerField = acceptorType.getDeclaredField("childHandler");
                        childHandlerField.setAccessible(true);
                        ChannelHandler original = (ChannelHandler) childHandlerField.get(acceptor);
                        if (original == null) {
                            continue;
                        }
                        ChannelInitializer<Channel> wrapper = new ChannelInitializer<Channel>() {
                            @Override
                            protected void initChannel(Channel ch) {
                                ch.pipeline().addLast(original);
                                inject(ch);
                            }
                        };
                        childHandlerField.set(acceptor, wrapper);
                        this.wrappedAcceptors.add(acceptor);
                        plugin.logDebug("Wrapped server bootstrap acceptor - login interception installed before first packet");
                    } catch (Exception e) {
                        plugin.logDebug("Failed to wrap server bootstrap acceptor: " + e.getMessage());
                    }
                }
            }
        } catch (Exception e) {
            plugin.logDebug("Acceptor wrap scan failed: " + e.getMessage());
        }
    }

    private List<ChannelFuture> getServerChannels() {
        try {
            Field channelsField = net.minecraft.server.network.ServerConnectionListener.class.getDeclaredField("channels");
            channelsField.setAccessible(true);
            return (List<ChannelFuture>) channelsField.get(this.server.getConnection());
        } catch (Exception e) {
            return List.of();
        }
    }

    private static Class<?> findAcceptorType(Class<?> clazz) {
        while (clazz != null && clazz != Object.class) {
            if (clazz.getName().equals(ACCEPTOR_CLASS)) {
                return clazz;
            }
            clazz = clazz.getSuperclass();
        }
        return null;
    }

    private void inject(Channel channel) {
        try {
            ChannelHandler packetHandler = channel.pipeline().get(HandlerNames.PACKET_HANDLER);
            if (!(packetHandler instanceof Connection connection)) {
                return;
            }
            if (connection.isMemoryConnection()) {
                return;
            }
            if (channel.pipeline().get(HANDLER_NAME) != null) {
                return;
            }
            channel.pipeline().addBefore(HandlerNames.PACKET_HANDLER, HANDLER_NAME, new Interceptor(connection));
            plugin.logDebug("Injected login interceptor for " + channel.remoteAddress());
        } catch (Exception e) {
            plugin.logDebug("Failed to inject login interceptor: " + e.getMessage());
        }
    }

    private final class Interceptor extends ChannelInboundHandlerAdapter {
        private final Connection connection;

        Interceptor(Connection connection) {
            this.connection = connection;
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            if (msg instanceof ServerboundHelloPacket packet) {
                handleHello(packet);
                return;
            }
            if (msg instanceof ServerboundKeyPacket packet) {
                handleKey(packet);
                return;
            }
            if (msg instanceof ServerboundOptionsAppliedPacket packet) {
                if (handleOptionsApplied()) {
                    return;
                }
                ctx.fireChannelRead(packet);
                return;
            }
            if (msg instanceof ServerboundChatSessionUpdatePacket packet) {
                if (shouldDropChatSession(packet)) {
                    return;
                }
            }
            ctx.fireChannelRead(msg);
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) throws Exception {
            sessions.remove(this.connection);
            ctx.fireChannelInactive();
        }

        /**
         * 消费 LoginStart，改为由服务端主导的会话密钥协商（等价于原版
         * ServerLoginPacketListenerImpl#handleHello 中 usesAuthentication 分支）。
         */
        private void handleHello(ServerboundHelloPacket packet) {
            if (sessions.containsKey(this.connection)) {
                return;
            }
            String username = packet.name();
            try {
                int protocolVersion = resolveKeyExchangeProtocolVersion();
                SessionKeyExchange exchange = server.connectionPeerFactory()
                    .createServerSide(this.connection.channelId(), SERVER_NAME, protocolVersion, true);
                LoginSession session = new LoginSession(username, getIp(), exchange);
                sessions.put(this.connection, session);
                this.connection.send(new ClientboundKeyPacket(
                    exchange.commonInfo().salt(), SERVER_NAME, exchange.publicKey(), true
                ));
                plugin.logDebug(
                    "Intercepted login start from " + username + " [" + session.getIp() + "], sent key exchange (shouldAuthenticate=true)"
                );
            } catch (Exception e) {
                plugin.getLogger().log(Level.SEVERE, "Failed to start key exchange for " + username, e);
                kick(username, "认证过程发生错误，请重试");
            }
        }

        /**
         * 校验客户端公钥的 HMAC 完整性签名并派生双向会话密钥，
         * 随后要求客户端确认应用加密选项（26.4 新增的握手阶段）。
         */
        private void handleKey(ServerboundKeyPacket packet) {
            LoginSession session = sessions.get(this.connection);
            if (session == null) {
                plugin.getLogger().warning("Received key packet without a login session");
                return;
            }
            if (session.getKeys() != null) {
                plugin.getLogger().warning("Received duplicate key packet from " + session.getUsername());
                return;
            }
            try {
                SessionKeyExchange exchange = Objects.requireNonNull(session.getExchange(), "Not in key negotiation");
                PublicPeerInfo clientInfo = new PublicPeerInfo(packet.clientKey(), session.getUsername());
                SessionKeys keys = exchange.createSessionKeys(clientInfo);
                byte[] integrityDigest = keys.computeIntegrityDigest();
                if (!MessageDigest.isEqual(integrityDigest, packet.signature())) {
                    plugin.getLogger().warning("Signature mismatch, potential tampering detected: " + session.getUsername());
                    kick(session.getUsername(), "验证失败，请重新连接");
                    return;
                }
                session.setKeys(keys);
                session.setIvPair(new StreamCryptoUtils.IVGenerator(integrityDigest).generatePair());
                this.connection.send(new ClientboundApplyOptionsPacket(ConnectionOptionsPacket.FLAG_ENCRYPTION));
                plugin.logDebug("Key exchange verified for " + session.getUsername() + ", waiting for options acknowledgement");
            } catch (Exception e) {
                plugin.getLogger().log(Level.SEVERE, "Failed to process key packet for " + session.getUsername(), e);
                kick(session.getUsername(), "认证过程发生错误，请重试");
            }
        }

        /**
         * 客户端确认应用加密选项后安装双向密钥（等价于原版 applyConnectionOptions），
         * 并启动异步 hasJoined 校验。
         */
        private boolean handleOptionsApplied() {
            LoginSession session = sessions.get(this.connection);
            if (session == null || session.getKeys() == null || session.isEncryptionApplied()) {
                return false;
            }
            session.setEncryptionApplied(true);
            SessionKeys keys = session.getKeys();
            StreamCryptoUtils.IVPair ivPair = session.getIvPair();
            try {
                this.connection.setEncryptionKey(
                    keys.inboundStreamKey(SessionKeyExchange.DEFAULT_SERVER_SIDE), ivPair.clientToServer(),
                    keys.outboundStreamKey(SessionKeyExchange.DEFAULT_SERVER_SIDE), ivPair.serverToClient()
                );
                plugin.logDebug("Encryption enabled for " + session.getUsername());
            } catch (CryptException e) {
                plugin.getLogger().log(Level.SEVERE, "Failed to enable encryption for " + session.getUsername(), e);
                kick(session.getUsername(), "认证过程发生错误，请重试");
                return true;
            }
            authAsync(session, keys.computeKeysAuthenticationDigest());
            return true;
        }

        private void authAsync(LoginSession session, String serverId) {
            // 低版本客户端经 ViaBackwards 接入时，会话服务器记录的是旧版 SHA-1 serverHash，
            // 需要向 Via 查询 26.4 digest 对应的旧 hash 再发起 hasJoined。
            final String effectiveServerId = LoginHandler.this.viaCompat.resolveServerId(serverId);
            if (!effectiveServerId.equals(serverId)) {
                plugin.logDebug("ViaBackwards client detected for " + session.getUsername()
                    + ", using legacy session hash for hasJoined");
            }
            new Thread(() -> {
                try {
                    LoginAuthResult authResult = (LoginAuthResult) plugin.getCoreAPI().getAuthHandler().auth(session.getUsername(), effectiveServerId, session.getIp());
                    if (authResult.getResult() == AuthResult.Result.ALLOW) {
                        com.rserene.chosen.server.profile.GameProfile profile = authResult.getResponse();
                        com.mojang.authlib.GameProfile mojangProfile = toMojangProfile(profile);
                        Object listener = this.connection.getPacketListener();
                        if (!(listener instanceof ServerLoginPacketListenerImpl loginListener)) {
                            plugin.getLogger().warning("Packet listener is not a login listener for " + session.getUsername() + ": " + listener);
                            return;
                        }
                        if (!this.connection.isConnected()) {
                            return;
                        }
                        try {
                            mojangProfile = firePlayerPreLoginEvents(loginListener, mojangProfile);
                        } catch (Exception e) {
                            plugin.getLogger().log(Level.SEVERE,"Failed to fire pre-login events for " + session.getUsername(), e);
                            kick(session.getUsername(), "认证过程发生错误，请重试");
                            return;
                        }
                        plugin.logDebug(
                            "Authenticated " + session.getUsername() + " -> " + mojangProfile.id() + " via RSLBL"
                        );
                        final com.mojang.authlib.GameProfile acceptedProfile = mojangProfile;
                        Bukkit.getGlobalRegionScheduler().run(plugin, task -> completeLogin(acceptedProfile));
                    } else {
                        String reason = authResult.getKickMessage();
                        com.rserene.chosen.server.util.MessageUtil.sendLegacy(Bukkit.getConsoleSender(), reason);
                        kick(session.getUsername(), reason);
                    }
                } catch (Exception e) {
                    plugin.getLogger().log(Level.SEVERE,"Auth error for " + session.getUsername(), e);
                    kick(session.getUsername(), "认证过程发生错误，请重试");
                }
            }, "RSLBL Auth #" + AUTH_THREAD_ID.incrementAndGet()).start();
        }

        private void completeLogin(com.mojang.authlib.GameProfile profile) {
            Object listener = this.connection.getPacketListener();
            if (!(listener instanceof ServerLoginPacketListenerImpl loginListener)) {
                plugin.getLogger().warning("Packet listener is not a login listener: " + listener);
                return;
            }
            try {
                // 26.4 起 resolvedUserProfile / state 均为 public 字段，可直接赋值。
                loginListener.resolvedUserProfile = profile;
                loginListener.state = ServerLoginPacketListenerImpl.State.VERIFYING;
                plugin.logDebug(
                    "Login for " + profile.name() + " [" + profile.id() + "] handed to vanilla login state machine"
                );
            } catch (Exception e) {
                plugin.getLogger().log(Level.SEVERE,"Failed to set login listener state for " + profile.name(), e);
            }
        }

        private void kick(String username, String message) {
            try {
                Component reason = Component.literal(
                    message.replaceAll("&([0-9a-fk-or])", "\u00a7$1")
                );
                this.connection.send(new ClientboundLoginDisconnectPacket(reason));
                this.connection.disconnect(reason);
            } catch (Exception e) {
                plugin.getLogger().log(Level.SEVERE, "Failed to kick " + username, e);
            } finally {
                sessions.remove(this.connection);
            }
        }

        private com.mojang.authlib.GameProfile firePlayerPreLoginEvents(
            ServerLoginPacketListenerImpl loginListener, com.mojang.authlib.GameProfile profile
        ) throws Exception {
            return (com.mojang.authlib.GameProfile) LoginHandler.this.callPlayerPreLoginEventsMethod.invoke(loginListener, profile);
        }

        /**
         * 解析参与会话密钥派生（HKDF 的 {@code protocol=} 参数）的协议版本。
         *
         * 26.4.1 起原版改为优先读取 {@link ChannelAttributes#KEY_EXCHANGE_PROTOCOL_VERSION}：
         * 客户端会用"自己的协议版本"签名密钥交换，当握手包里的协议版本被代理/协议转换插件
         * （如 ViaVersion + ViaBackwards 为低版本客户端改写握手）改动时，服务端必须使用
         * 同一版本号，否则签名/密钥派生不一致会导致登录失败。未设置时回退到服务端自身版本。
         */
        private int resolveKeyExchangeProtocolVersion() {
            Integer override = this.connection.channel != null
                ? this.connection.channel.attr(ChannelAttributes.KEY_EXCHANGE_PROTOCOL_VERSION).get()
                : null;
            return override != null ? override : SharedConstants.getCurrentVersion().protocolVersion();
        }

        private String getIp() {
            if (this.connection.getRemoteAddress() instanceof InetSocketAddress inet) {
                return inet.getAddress().getHostAddress();
            }
            return "";
        }

        /**
         * 判断是否丢弃客户端的聊天会话公钥更新包（ServerboundChatSessionUpdatePacket）。
         *
         * settings.profile-key-verify 关闭（默认）时一律丢弃，跳过原版对公钥签名的校验，
         * 效仿 Lophine 等分支"不校验公钥"的行为，避免外置登录（如 LittleSkin）玩家的
         * 密钥因非 Mojang 签发而被原版校验踢出（"Invalid signature for profile public key"）。
         * 开启后则先自行验签：签名合法（正版玩家）照常放行并保留安全聊天，
         * 仅丢弃验签失败的会话更新。无法取得档案或校验器时放行，交由原版处理。
         */
        private boolean shouldDropChatSession(ServerboundChatSessionUpdatePacket packet) {
            if (!isProfileKeyVerifyEnabled()) {
                return true;
            }
            try {
                SignatureValidator validator = server.services().profileKeySignatureValidator();
                if (validator == null) {
                    return false;
                }
                Object listener = this.connection.getPacketListener();
                if (!(listener instanceof ServerGamePacketListenerImpl gameListener) || gameListener.player == null) {
                    return false;
                }
                packet.chatSession().validate(gameListener.player.getGameProfile(), validator);
                return false;
            } catch (Exception e) {
                return true;
            }
        }

        private boolean isProfileKeyVerifyEnabled() {
            if (plugin.getCoreAPI() instanceof RSLBCore core) {
                PluginConfig config = core.getPluginConfig();
                return config != null && config.isProfileKeyVerify();
            }
            return false;
        }
    }

    private static com.mojang.authlib.GameProfile toMojangProfile(com.rserene.chosen.server.profile.GameProfile profile) {
        com.google.common.collect.ImmutableMultimap.Builder<String, com.mojang.authlib.properties.Property> builder =
            com.google.common.collect.ImmutableMultimap.builder();
        Map<String, com.rserene.chosen.server.profile.Property> source = profile.getPropertyMap();
        if (source != null) {
            for (Map.Entry<String, com.rserene.chosen.server.profile.Property> entry : source.entrySet()) {
                com.rserene.chosen.server.profile.Property p = entry.getValue();
                if (p == null) {
                    continue;
                }
                if (p.getSignature() != null && !p.getSignature().isEmpty()) {
                    builder.put(entry.getKey(), new com.mojang.authlib.properties.Property(p.getName(), p.getValue(), p.getSignature()));
                } else {
                    builder.put(entry.getKey(), new com.mojang.authlib.properties.Property(p.getName(), p.getValue()));
                }
            }
        }
        return new com.mojang.authlib.GameProfile(profile.getId(), profile.getName(), new com.mojang.authlib.properties.PropertyMap(builder.build()));
    }
}
