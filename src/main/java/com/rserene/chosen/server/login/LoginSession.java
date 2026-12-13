package com.rserene.chosen.server.login;

import net.minecraft.util.crypto.SessionKeyExchange;
import net.minecraft.util.crypto.SessionKeys;
import net.minecraft.util.crypto.StreamCryptoUtils;

/**
 * 单个登录连接在握手期间的会话状态。
 *
 * 26.4 起原版握手改为 X25519 + HKDF 的双向会话密钥协商，因此这里持有：
 *  - exchange：服务端侧密钥协商上下文（由 MinecraftServer#connectionPeerFactory 生成）；
 *  - keys：客户端公钥送达后派生的双向流密钥与 HMAC 校验密钥；
 *  - ivPair：由完整性签名派生的一对 IV（客户端→服务端 / 服务端→客户端）；
 *  - encryptionApplied：是否已响应 ApplyOptions，避免重复安装加密。
 */
public class LoginSession {
    private final String username;
    private final String ip;
    private final SessionKeyExchange exchange;

    private SessionKeys keys;
    private StreamCryptoUtils.IVPair ivPair;
    private boolean encryptionApplied;

    public LoginSession(String username, String ip, SessionKeyExchange exchange) {
        this.username = username;
        this.ip = ip;
        this.exchange = exchange;
    }

    public String getUsername() {
        return username;
    }

    public String getIp() {
        return ip;
    }

    public SessionKeyExchange getExchange() {
        return exchange;
    }

    public SessionKeys getKeys() {
        return keys;
    }

    public void setKeys(SessionKeys keys) {
        this.keys = keys;
    }

    public StreamCryptoUtils.IVPair getIvPair() {
        return ivPair;
    }

    public void setIvPair(StreamCryptoUtils.IVPair ivPair) {
        this.ivPair = ivPair;
    }

    public boolean isEncryptionApplied() {
        return encryptionApplied;
    }

    public void setEncryptionApplied(boolean encryptionApplied) {
        this.encryptionApplied = encryptionApplied;
    }
}
