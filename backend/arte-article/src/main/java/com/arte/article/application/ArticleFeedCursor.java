package com.arte.article.application;

import com.arte.article.contract.ArticleContracts;
import com.arte.article.infrastructure.ArticleJdbcStore.Cursor;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.pojo.platform.Scope;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/**
 * 短期、绑定查询与操作者的全局候选扫描位置。每次交付重新检查 ACL。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/11 20:44 ✾
 */
final class ArticleFeedCursor {

    private static final long TTL_SECONDS = 600;
    private final SecureRandom random = new SecureRandom();
    private final SecretKeySpec key;

    ArticleFeedCursor() {
        this(null);
    }

    ArticleFeedCursor(String configuredKey) {
        byte[] bytes;
        if (configuredKey == null || configuredKey.isBlank()) {
            bytes = new byte[32];
            random.nextBytes(bytes);
        } else {
            bytes = Base64.getUrlDecoder().decode(configuredKey);
            if (bytes.length != 32) {
                throw new IllegalArgumentException("Article search cursor key must decode to 32 bytes");
            }
        }
        key = new SecretKeySpec(bytes, "AES");
    }

    String encode(Cursor cursor, String subject, List<Scope> filters) {
        byte[] iv = new byte[12];
        random.nextBytes(iv);
        try {
            byte[] encrypted = cipher(Cipher.ENCRYPT_MODE, iv, subject, filters).doFinal(
                    (cursor.updatedAt() + "\n" + cursor.articleId() + "\n" + Instant.now().plusSeconds(TTL_SECONDS))
                            .getBytes(StandardCharsets.UTF_8));
            ByteBuffer value = ByteBuffer.allocate(iv.length + encrypted.length).put(iv).put(encrypted);
            return Base64.getUrlEncoder().withoutPadding().encodeToString(value.array());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Cannot create article cursor", e);
        }
    }

    Cursor decode(String encoded, String subject, List<Scope> filters) {
        if (encoded == null) {
            return null;
        }
        try {
            if (encoded.length() > 4096) {
                throw new IllegalArgumentException("invalid cursor length");
            }
            ByteBuffer value = ByteBuffer.wrap(Base64.getUrlDecoder().decode(encoded));
            byte[] iv = new byte[12];
            value.get(iv);
            byte[] payload = new byte[value.remaining()];
            value.get(payload);
            String[] fields = new String(cipher(Cipher.DECRYPT_MODE, iv, subject, filters).doFinal(payload),
                    StandardCharsets.UTF_8).split("\n", -1);
            if (fields.length != 3 || !Instant.parse(fields[2]).isAfter(Instant.now())) {
                throw new IllegalArgumentException("invalid cursor");
            }
            ArticleContracts.resourceId(fields[1]);
            return new Cursor(Instant.parse(fields[0]), fields[1]);
        } catch (GeneralSecurityException | RuntimeException e) {
            throw new IllegalArgumentException("文章列表游标已失效，请刷新");
        }
    }

    private Cipher cipher(int mode, byte[] iv, String subject, List<Scope> filters) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, key, new GCMParameterSpec(128, iv));
        List<String> binding = new ArrayList<>();
        binding.add(subject);
        filters.forEach(scope -> {
            binding.add(scope.tenantId());
            binding.add(scope.workspaceId());
        });
        cipher.updateAAD(DefaultCommandExecutor.digest(binding).getBytes(StandardCharsets.US_ASCII));
        return cipher;
    }
}
