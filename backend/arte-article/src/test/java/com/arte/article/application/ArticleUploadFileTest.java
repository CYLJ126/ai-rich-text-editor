package com.arte.article.application;

import com.arte.article.contract.ArticleFailure;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.file.Files;
import java.util.Arrays;

import static com.arte.article.contract.ArticleErrorCode.ATTACHMENT_UPLOAD_MISMATCH;
import static com.arte.article.contract.ArticleErrorCode.LIMIT_EXCEEDED;
import static org.junit.jupiter.api.Assertions.*;

class ArticleUploadFileTest {

    @Test
    void streamsExactly512MiBAndVerifiesTheDigest() throws Exception {
        long size = ArticleAttachmentService.MAX_BYTES;
        var file = ArticleUploadFile.create();
        try (file) {
            file.receive(new Zeros(size), size, size);
            assertEquals(536_870_912L, Files.size(file.path()));
            assertEquals("9acca8e8c22201155389f65abbf6bc9723edc7384ead80503839f49dcc56d767", file.digest());
        }
        assertFalse(Files.exists(file.path()));
    }

    @Test
    void rejectsOverflowAndIncompleteUploads() throws Exception {
        try (var file = ArticleUploadFile.create()) {
            assertEquals(LIMIT_EXCEEDED, assertThrows(ArticleFailure.class,
                    () -> file.receive(new Zeros(2), 1, 1)).code());
            assertEquals(ATTACHMENT_UPLOAD_MISMATCH, assertThrows(ArticleFailure.class,
                    () -> file.receive(new Zeros(1), 2, 2)).code());
        }
    }

    private static final class Zeros extends InputStream {
        private long remaining;

        private Zeros(long size) {
            remaining = size;
        }

        @Override
        public int read() {
            if (remaining == 0) return -1;
            remaining--;
            return 0;
        }

        @Override
        public int read(byte[] bytes, int offset, int length) {
            if (length == 0) return 0;
            if (remaining == 0) return -1;
            int count = (int) Math.min(remaining, length);
            Arrays.fill(bytes, offset, offset + count, (byte) 0);
            remaining -= count;
            return count;
        }
    }
}
