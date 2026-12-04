package com.arte.app.api.rbac;

import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import org.springframework.dao.DataAccessException;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.transaction.TransactionException;

import java.io.Serial;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeoutException;

/**
 * 改密依赖不可用，记录事务的提交结果是否可以确定。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/04 04:28 ✾
 */
public final class PasswordChangeUnavailable extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 6552367828946905910L;

    private final boolean commitMayHaveStarted;

    public PasswordChangeUnavailable(Throwable cause, boolean commitMayHaveStarted) {
        super(cause.getClass().getSimpleName());
        this.commitMayHaveStarted = commitMayHaveStarted;
    }

    public String commitStatus() {
        return commitMayHaveStarted ? "UNKNOWN" : "NOT_COMMITTED";
    }

    public static boolean isAvailabilityFailure(Throwable error) {
        return error instanceof DataAccessException || error instanceof TransactionException
                || error instanceof AuthenticationServiceException || error instanceof RejectedExecutionException
                || error instanceof TimeoutException || (error instanceof PlatformException platform
                        && platform.getCode() == PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE);
    }
}
