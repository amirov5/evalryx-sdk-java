package com.evalryx.sdk;

import java.math.BigDecimal;
import java.util.List;

/**
 * The answer to "may this customer make another call?" (Evalryx backend ADR-0058).
 *
 * @param decision {@code allow}, {@code degrade} (switch to a cheaper mode) or {@code deny}
 * @param budgetKey the budget that decided, or null when the customer has none
 * @param reasons such as {@code no_budget}, {@code warning_reached}, {@code limit_reached}, {@code unpriced_calls}
 */
public record Admission(String decision, String budgetKey, String currency, BigDecimal spent, BigDecimal limit,
                        BigDecimal warningAmount, String periodEnd, boolean coverageComplete, List<String> reasons) {

    public boolean allowed() {
        return !"deny".equals(decision);
    }

    public boolean degraded() {
        return "degrade".equals(decision);
    }
}
