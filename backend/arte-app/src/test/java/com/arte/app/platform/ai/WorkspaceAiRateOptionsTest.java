package com.arte.app.platform.ai;

import com.arte.ai.pojo.budget.Money;
import com.arte.ai.pojo.control.ControlConfiguration.Rate;
import com.arte.ai.pojo.media.ImageRate;
import com.arte.app.platform.ai.AiControlData.BudgetRateOption;
import com.arte.app.platform.ai.AiControlData.Catalog;
import com.arte.app.platform.ai.AiControlData.Preset;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.core.pojo.reference.DefinitionRef;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Currency;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class WorkspaceAiRateOptionsTest {
    @Test
    void showsImagePricesWithTheirOriginalUnitsAndExactReferences() {
        DefinitionRef perImage = new DefinitionRef("rate", "reviewed-image", "v1");
        DefinitionRef perToken = new DefinitionRef("rate", "reviewed-image", "v2");
        Currency cny = Currency.getInstance("CNY");
        List<Rate> rates = List.of(
                new Rate(perImage, null, null, null,
                        new ImageRate(new Money(new BigDecimal("0.25"), cny), null, null, null, null, "image-price")),
                new Rate(perToken, null, null, null,
                        new ImageRate(null, new Money(BigDecimal.TWO, cny), new Money(BigDecimal.valueOf(8), cny),
                                100L, 100L, "token-price")));
        Catalog catalog = new Catalog(List.of(), List.of(), List.of(), rates, List.of(), List.of(),
                new Preset(false, List.of(), List.of()));

        assertEquals(List.of(
                        new BudgetRateOption(perImage, "MODEL", "CNY", false, null, null, null, "0.25"),
                        new BudgetRateOption(perToken, "MODEL", "CNY", false, "2", "8", null, null)),
                WorkspaceAiGovernanceRules.rateValues(new PlatformJson(), catalog, null));
    }
}
