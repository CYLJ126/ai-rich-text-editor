package com.arte.ai.pojo.media;

import com.arte.ai.common.validation.ContractChecks;
import com.arte.ai.pojo.budget.Money;

import java.io.Serializable;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Objects;

/**
 * 审核后的单张静态图费率。按张和按 token 收费在账本分别表达。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/3 13:25 ✾
 */
public record ImageRate(Money perImage, Money inputPerMillion, Money outputPerMillion,
                        Long inputBound, Long outputBound, String evidence) implements Serializable {
    public ImageRate {
        ContractChecks.id(evidence, "pricing evidence");
        if (perImage != null) {
            ContractChecks.require(inputPerMillion == null && outputPerMillion == null
                    && inputBound == null && outputBound == null, "Image pricing units cannot be mixed");
        } else {
            Objects.requireNonNull(inputPerMillion);
            Objects.requireNonNull(outputPerMillion);
            ContractChecks.require(inputPerMillion.currency().equals(outputPerMillion.currency()), "Rate currency mismatch");
            ContractChecks.range(Objects.requireNonNull(inputBound), "inputBound", 1, 10_000_000);
            ContractChecks.range(Objects.requireNonNull(outputBound), "outputBound", 1, 10_000_000);
        }
    }

    public Money maximum() {
        return perImage == null ? tokens(inputBound, outputBound) : perImage;
    }

    public Money tokens(long input, long output) {
        BigDecimal amount = inputPerMillion.amount().multiply(BigDecimal.valueOf(input))
                .add(outputPerMillion.amount().multiply(BigDecimal.valueOf(output)))
                .movePointLeft(6).setScale(18, RoundingMode.CEILING);
        return new Money(amount, inputPerMillion.currency());
    }
}
