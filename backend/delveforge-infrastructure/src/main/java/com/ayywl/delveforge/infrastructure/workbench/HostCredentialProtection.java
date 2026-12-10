package com.ayywl.delveforge.infrastructure.workbench;

import com.sun.jna.Platform;
import com.sun.jna.platform.win32.Crypt32Util;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.function.Function;

/** 按用途和归属加密宿主凭据，继续读取既有模型凭据的密文格式。 */
public final class HostCredentialProtection {
    private final Function<String, String> environment;
    private final SecureRandom random = new SecureRandom();

    public HostCredentialProtection(Function<String, String> environment) {
        this.environment = environment;
    }

    /** 加密时清除传入的明文字节，解密时由调用方清除结果。 */
    public byte[] transform(byte[] value, String binding, boolean encrypt) {
        byte[] scope = binding.getBytes(StandardCharsets.UTF_8);
        try {
            if (Platform.isWindows()) {
                return encrypt ? Crypt32Util.cryptProtectData(value, scope, 1, "DelveForge", null)
                        : Crypt32Util.cryptUnprotectData(value, scope, 1, null);
            }
            String master = environment.apply("DELVEFORGE_CREDENTIAL_MASTER_KEY");
            if (master == null || master.isBlank()) {
                throw new IllegalStateException("请配置宿主密钥 DELVEFORGE_CREDENTIAL_MASTER_KEY，或使用提供方环境变量");
            }
            byte[] key = Base64.getDecoder().decode(master);
            if (key.length != 32) {
                throw new IllegalStateException("宿主加密密钥须为 32 字节的 Base64 编码");
            }
            try {
                byte[] iv = encrypt ? new byte[12] : Arrays.copyOf(value, 12);
                if (encrypt) {
                    random.nextBytes(iv);
                }
                if (!encrypt && value.length < 28) {
                    throw new java.security.GeneralSecurityException();
                }
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(encrypt ? Cipher.ENCRYPT_MODE : Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"),
                        new GCMParameterSpec(128, iv));
                cipher.updateAAD(scope);
                if (!encrypt) {
                    return cipher.doFinal(value, 12, value.length - 12);
                }
                byte[] sealed = cipher.doFinal(value);
                return ByteBuffer.allocate(iv.length + sealed.length).put(iv).put(sealed).array();
            } finally {
                Arrays.fill(key, (byte) 0);
            }
        } catch (java.security.GeneralSecurityException | IllegalArgumentException | LinkageError
                | com.sun.jna.platform.win32.Win32Exception unavailable) {
            throw new IllegalStateException("宿主凭据存储不可用，请检查当前系统账户或使用提供方环境变量");
        } finally {
            if (encrypt) {
                Arrays.fill(value, (byte) 0);
            }
        }
    }
}
